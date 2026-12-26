package kv.lower

import kv.kvir.Captured
import kv.kvir.DiagnosticKind
import kv.kvir.FreeValue
import kv.kvir.KType
import kv.kvir.Module
import kv.kvir.OutsideRead
import kv.sidecar.checkSidecar
import kv.sidecar.parseSidecar
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.12 rule 8: `free NAME = read OWNER.PROP` names the one read of an outside property that the
 * operation translates. A second read is unsupported; no read leaves NAME a parameter with an INFO.
 */
class NamedReadTest {
    @TempDir
    lateinit var dir: File

    /** The default operation with [free] added as its last free item. */
    private fun operation(free: String = "free cap     = read Limits.max") =
        """operation run = fun Lock.run {
  free now     = param now
  free timeout = this.timeout
  $free
}"""

    private fun fixture(
        body: String,
        free: String = "free cap     = read Limits.max",
        before: String = "",
        companion: String = "",
        otherFiles: Map<String, String> = emptyMap(),
    ) = LockFixture(body, before = before, companion = companion, topLevel = OutsideReadTest.LIMITS, operations = operation(free), otherFiles = otherFiles)

    private fun reads(m: Module): List<FreeValue> = m.run.free.filter { it.origin is OutsideRead }

    private fun infos(m: Module) = m.diagnostics.filter { it.kind == DiagnosticKind.INFO }.map { it.message }

    @Test
    fun `N1 - the one read of the property is the named free value`() {
        val m = fixture("if (e != null) e.expiresAt = Limits.max\ne").lower(dir)
        val text = assertSupported(m)
        val read = reads(m).single()
        assertEquals("cap" to "cap", read.local.name to read.sidecarName, text)
        assertTrue(shape(text).any { it.endsWith(".expiresAt := cap") }, text)
        assertEquals(emptyList(), infos(m))
    }

    @Test
    fun `N1 - a bare name reads a top-level property`() {
        val cap = mapOf("Cap.kt" to "package fixture\n\n@Volatile var globalCap: Long = 0\n")
        val m = fixture("if (e != null) e.expiresAt = globalCap\ne", free = "free cap     = read globalCap", otherFiles = cap).lower(dir)
        assertSupported(m)
        assertEquals("cap", reads(m).single().sidecarName)
    }

    @Test
    fun `N2 - a second read of the named property is unsupported at the second read`() {
        val f = fixture("if (e != null) {\n    e.expiresAt = Limits.max\n    e.expiresAt = Limits.max + 1\n}\ne")
        val u = assertUnsupported(f.lower(dir), "second read of Limits.max", f.at("Limits.max + 1"))
        assertTrue("free cap names one read" in u.reason, u.reason)
    }

    @Test
    fun `N3 - a helper that reads the named property, inlined twice, is a second read`() {
        val f = fixture("if (e != null && capOn() && capOn()) e.expiresAt = now\ne", companion = "        private fun capOn(): Boolean = Limits.max != 0L")
        assertUnsupported(f.lower(dir), "second read of Limits.max", f.at("Limits.max"))
    }

    @Test
    fun `N4 - an unnamed read in a helper inlined twice is two free values`() {
        val f = LockFixture("if (e != null && capOn() && capOn()) e.expiresAt = now\ne", companion = "        private fun capOn(): Boolean = Limits.max != 0L", topLevel = OutsideReadTest.LIMITS)
        val m = f.lower(dir)
        // assertSupported checks W1-W14: before the fix the second inlining replaced the first value (W4).
        val text = assertSupported(m)
        val reads = reads(m)
        assertEquals(2, reads.size, reads.toString())
        assertEquals(2, reads.map { it.local.name }.toSet().size, reads.toString())
        assertTrue(reads.all { it.sidecarName == null }, reads.toString())
        assertEquals(reads.map { it.local.name }.toSet(), Regex("""max__\d+b?""").findAll(text).map { it.value }.toSet(), text)
    }

    @Test
    fun `N5 - with no read the name is a parameter of the property's type, and an INFO says so`() {
        val m = fixture("e").lower(dir)
        assertSupported(m)
        val cap = reads(m).single()
        assertEquals(Triple("cap", "cap", KType.IntT), Triple(cap.local.name, cap.sidecarName, cap.local.type))
        assertTrue(infos(m).single().let { "free cap = read Limits.max: operation run makes no read of it" in it }, infos(m).toString())
        val on = fixture("e", free = "free on      = read Limits.on").lower(dir)
        assertEquals(KType.BoolT, reads(on).single().local.type)
    }

    @Test
    fun `N6 - a read outside the lambda is not the named read`() {
        val f = fixture("if (e != null) e.expiresAt = c\ne", before = "        val c = Limits.max")
        val m = f.lower(dir)
        assertSupported(m)
        val captured = m.run.free.single { it.origin is Captured && it.kotlin == "c" }
        assertNull(captured.sidecarName)
        assertEquals("cap", reads(m).single().sidecarName)
        assertTrue(infos(m).single().let { "makes no read of it" in it }, infos(m).toString())
    }

    @Test
    fun `N7 - a read of another property stays unnamed`() {
        val m = fixture("if (e != null) {\n    e.expiresAt = Limits.max\n    e.expiresAt = Limits.min\n}\ne").lower(dir)
        assertSupported(m)
        val (named, unnamed) = reads(m).partition { it.sidecarName != null }
        assertEquals("cap" to "Limits.max", named.single().local.name to (named.single().origin as OutsideRead).property)
        assertEquals("Limits.min", (unnamed.single().origin as OutsideRead).property)
        assertTrue(unnamed.single().local.name.startsWith("min__"), unnamed.toString())
    }

    // ---- sidecar checks and the resolver ----

    private fun resolveErrors(
        free: String,
        companion: String = "",
    ) = fixture("e", free = free, companion = companion).frontend(dir).sidecarErrors

    @Test
    fun `R1 - a read of a property that does not exist is unresolved`() {
        val errors = resolveErrors("free cap     = read Limits.nope")
        assertEquals(listOf("unresolved"), errors.map { it.code }, errors.toString())
        assertTrue("no property 'Limits.nope'" in errors.single().message, errors.single().message)
    }

    @Test
    fun `R2 - two read items of one property bind one value`() {
        val errors = resolveErrors("free cap     = read Limits.max\n  free cap2    = read Limits.max")
        assertEquals(listOf("free-duplicate"), errors.map { it.code }, errors.toString())
        assertTrue("free run.cap2 binds the value that free run.cap binds" in errors.single().message, errors.single().message)
    }

    @Test
    fun `R3 - a read item has exactly one name`() {
        val sidecar = fixture("e", free = "free cap, cap2 = read Limits.max").sidecar
        val errors = checkSidecar(parseSidecar("Lock.kv", sidecar))
        assertEquals(listOf("free-arity"), errors.map { it.code }, errors.toString())
        assertTrue("read Limits.max gives one value; the free item names 2" in errors.single().message, errors.single().message)
    }

    @Test
    fun `R4 - a read value takes no abstract type`() {
        val errors = resolveErrors("free cap: Key = read Limits.max")
        assertEquals(listOf("free-type"), errors.map { it.code }, errors.toString())
    }

    @Test
    fun `R5 - a property whose read is no free value is a free-read error`() {
        for (prop in listOf("Limits.ratio", "Limits.computed", "Limits.lazyMax", "Limits.maybe")) {
            val errors = resolveErrors("free cap     = read $prop")
            assertEquals(listOf("free-read"), errors.map { it.code }, "$prop: $errors")
        }
        val module = resolveErrors("free cap     = read cap", companion = "        @Volatile var cap: Long = 0")
        assertEquals(listOf("free-read"), module.map { it.code }, module.toString())
        assertTrue("property fixture.Lock.Companion.cap is not a free value when read" in module.single().message, module.single().message)
        // An instance val of the outer class is a field of a Lock object, not an outside read.
        val instance = resolveErrors("free cap     = read timeout")
        assertEquals(listOf("free-read"), instance.map { it.code }, instance.toString())
        assertTrue("is a property of a class instance" in instance.single().message, instance.single().message)
    }
}
