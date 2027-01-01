package kv.lower

import kv.kvir.DiagnosticKind
import kv.kvir.OutsideRead
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.12: reads of properties outside the model inside an action, and the sizing constructors of the
 * module map (req-shield 9364fcd reads LocalLockLimit.maxEntries and makes its map with an initial capacity).
 */
class OutsideReadTest {
    @TempDir
    lateinit var dir: File

    private fun outsideReads(f: LockFixture) = f.lower(dir).run.free.filter { it.origin is OutsideRead }

    @Test
    fun `two reads of a var of another object are two free values`() {
        val f = LockFixture("if (e != null) {\n    e.expiresAt = Limits.max\n    e.expiresAt = Limits.max\n}\ne", topLevel = LIMITS)
        assertSupported(f.lower(dir))
        val reads = outsideReads(f)
        assertEquals(2, reads.size, reads.toString())
        assertEquals(2, reads.map { it.local.name }.toSet().size, "each read is its own value: $reads")
        assertTrue(reads.all { (it.origin as OutsideRead).property.contains("max") }, reads.toString())
    }

    @Test
    fun `a top-level var of another file is a free value`() {
        val f = LockFixture("if (e != null) e.expiresAt = globalCap\ne", otherFiles = mapOf("Cap.kt" to "package fixture\n\n@Volatile var globalCap: Long = 0\n"))
        assertSupported(f.lower(dir))
        assertEquals(1, outsideReads(f).size)
    }

    @Test
    fun `a const of another object is its value`() {
        val f = LockFixture("if (e != null) e.expiresAt = Limits.OFF\ne", topLevel = LIMITS)
        val text = assertSupported(f.lower(dir))
        assertTrue(shape(text).any { it.endsWith(".expiresAt := 7") }, text)
        assertEquals(0, outsideReads(f).size)
    }

    @Test
    fun `a var of the module object stays unsupported`() {
        val f = LockFixture("if (e != null) e.expiresAt = cap\ne", companion = "        @Volatile private var cap: Long = 0")
        assertUnsupported(f.lower(dir), "read of", f.at("= cap") .let { it.first to it.second + 2 })
    }

    @Test
    fun `a var of the module object read through its class name stays unsupported`() {
        val f = LockFixture("if (e != null) e.expiresAt = Lock.cap\ne", companion = "        @Volatile var cap: Long = 0")
        assertUnsupported(f.lower(dir), "read of", f.at("Lock.cap"))
    }

    @Test
    fun `a Double of another object stays unsupported`() {
        val f = LockFixture("if (e != null && Limits.ratio > 0.1) e.expiresAt = now\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "read of", f.at("Limits.ratio"))
    }

    @Test
    fun `a property with a custom getter stays unsupported`() {
        val f = LockFixture("if (e != null) e.expiresAt = Limits.computed\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "read of", f.at("Limits.computed"))
    }

    @Test
    fun `a delegated property stays unsupported`() {
        val f = LockFixture("if (e != null) e.expiresAt = Limits.lazyMax\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "read of", f.at("Limits.lazyMax"))
    }

    @Test
    fun `an extension property stays unsupported`() {
        val f = LockFixture("if (e != null) e.expiresAt = now.later\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "read of", f.at("now.later"))
    }

    @Test
    fun `a nullable Long of another object stays unsupported`() {
        val f = LockFixture("if (e != null && Limits.maybe == null) e.expiresAt = now\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "read of", f.at("Limits.maybe"))
    }

    @Test
    fun `a Double const stays unsupported`() {
        val f = LockFixture("if (e != null && Limits.HALF > 0.1) e.expiresAt = now\ne", topLevel = LIMITS)
        assertUnsupported(f.lower(dir), "HALF", f.at("Limits.HALF"))
    }

    private fun mapProblem(init: String): List<String> =
        LockFixture("e", mapInit = init, topLevel = "val seed = ConcurrentHashMap<String, Any>()").lower(dir).diagnostics
            .filter { it.kind == DiagnosticKind.UNSUPPORTED && "state m" in it.message }.map { it.message }

    @Test
    fun `a map made with an initial capacity is empty`() {
        assertEquals(emptyList(), mapProblem("ConcurrentHashMap<String, Info>(1024)"))
    }

    @Test
    fun `a map made with capacity, load factor and concurrency level is empty`() {
        assertEquals(emptyList(), mapProblem("ConcurrentHashMap<String, Info>(16, 0.75f, 4)"))
    }

    @Test
    fun `a map copied from another map is not empty`() {
        val problems = mapProblem("ConcurrentHashMap<String, Info>(seed as Map<String, Info>)")
        assertEquals(1, problems.size, problems.toString())
        assertTrue("sizing arguments" in problems.single(), problems.single())
    }

    companion object {
        /** The outside properties of the fixtures: one object of each kind of property, and an extension. */
        val LIMITS =
            """
            |object Limits {
            |    @Volatile var max: Long = 0
            |    @Volatile var min: Long = 0
            |    @Volatile var on: Boolean = false
            |    const val OFF = 7L
            |    @Volatile var ratio: Double = 0.5
            |    val computed: Long get() = System.nanoTime()
            |    val lazyMax: Long by lazy { 5L }
            |    @Volatile var maybe: Long? = null
            |    const val HALF = 0.5
            |}
            |
            |val Long.later: Long get() = this + 1
            """.trimMargin()
    }
}
