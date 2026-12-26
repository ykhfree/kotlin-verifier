package kv.emit

import kv.lower.bindGhosts
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.15 (G3): the method fast_<op> of a fast path, on a temp copy of the core KeyLocalLock. Its ensures are
 * the action's, each but MI_PERMS under `done ==> (...)`, with positions that map back; the reachability clone probes
 * the early return; a module without a fast path emits the same program as before.
 */
class FastPathEmitTest {
    @TempDir
    lateinit var dir: File

    private fun workspace(
        fast: String? = ORIGINAL,
        use: Boolean = true,
        sub: String = "ws",
    ): Workspace {
        val ws = Workspace(File(dir, sub).apply { mkdirs() })
        if (fast != null) ws.editKotlin("core", "        val acquiredToken = AtomicReference<String?>(null)\n", "        val acquiredToken = AtomicReference<String?>(null)\n        $fast\n")
        if (use) ws.editSpec("keylocallock.common.kv", "use jdk.ConcurrentHashMap.racyRead\n", "use jdk.ConcurrentHashMap.racyRead\nuse jdk.ConcurrentHashMap.linearizableGet\n")
        return ws
    }

    /** The lines of method fast_tryLock in [e], up to its closing brace. */
    private fun fastMethod(e: Emitted): List<String> {
        val lines = e.text.lines()
        val start = lines.indexOfFirst { it.startsWith("method fast_tryLock(") }
        check(start >= 0) { "no fast_tryLock in:\n${e.text}" }
        return lines.subList(start, lines.size).let { it.subList(0, it.indexOf("}") + 1) }
    }

    @Test
    fun `E1 - fast_tryLock matches the reviewed golden text`() {
        val actual = fastMethod(workspace().emit("core")).joinToString("\n", postfix = "\n")
        val name = "fast/core.fast_tryLock.vpr"
        val expected = FastPathEmitTest::class.java.getResource("/golden/$name")?.readText()
        if (expected != actual) File("build/golden-actual/$name").apply { parentFile.mkdirs() }.writeText(actual)
        assertEquals(expected, actual, "fast_tryLock differs from golden/$name; actual text: build/golden-actual/$name")
    }

    @Test
    fun `E2 - a guarded ensures maps done to the clause and its inner text column by column`() {
        val e = workspace().emit("core")
        val fast = e.methods.single { it.kind == MethodKind.FAST }
        assertEquals("fast_tryLock" to "tryLock (fast path)", fast.name to fast.label)
        val line = (fast.range.line..fast.range.endLine).first { e.text.lines()[it - 1].startsWith("  ensures done ==> (old(has(S, k)) && now > old(S.m[k].expiresAt)") }
        // The column of `done`, where Silicon reports a failing postcondition: the clause without an inner position.
        val outer = e.sourceAt(line, e.colOf(line, "done"))?.source as Source.Sidecar
        assertEquals("expired_takeover", outer.id)
        assertNull(outer.expr)
        // A column inside the clause text maps to that text, shifted by the inserted `done ==> (`.
        val inner = e.sourceAt(line, e.colOf(line, "now > old"))!!
        assertEquals("expired_takeover", (inner.source as Source.Sidecar).id)
        assertEquals(e.colOf(line, "old(has(S, k))"), inner.range.col)
        assertEquals(e.text.lines()[line - 1].length - 1, inner.range.endCol, "the inner range ends before the closing parenthesis")
        // A tool fact keeps its source; its trailing comment stays after the closing parenthesis.
        val frame = (fast.range.line..fast.range.endLine).first { "tool fact FRAME" in e.text.lines()[it - 1] }
        assertTrue(e.text.lines()[frame - 1].contains("old(S.m[qk])))  // tool fact FRAME"), e.text.lines()[frame - 1])
        assertEquals(Source.Generated("tool fact FRAME"), e.sourceAt(frame, e.colOf(frame, "done"))!!.source)
        // MI_PERMS is not guarded: the method must keep the permissions on every path.
        assertTrue("  ensures MI_PERMS(S)" in fastMethod(e), fastMethod(e).joinToString("\n"))
        assertEquals(1, fastMethod(e).count { it.startsWith("  ensures ") && !it.startsWith("  ensures done ==> (") })
    }

    @Test
    fun `E3 - the reachability clone probes the early return and has no ensures`() {
        val (m, s) = workspace().lower("core")
        val reach = emitViper(bindGhosts(m, s), s, reach = true)
        val probes = reach.branches.filter { it.fast }
        assertEquals(1, probes.size, reach.branches.toString())
        val probe = probes.single()
        assertEquals("tryLock (fast path)" to "early return", probe.action to probe.what)
        assertTrue(reach.text.lines()[probe.line - 1].trim().startsWith("refute false"))
        val method = fastMethod(reach)
        assertTrue(method.none { it.trimStart().startsWith("ensures") }, method.joinToString("\n"))
        // The probe opens the taken branch: the line before it is `if (now <= x) {`.
        assertTrue(reach.text.lines()[probe.line - 2].trim().matches(Regex("""if \(now <= expiresAt_\d+_\d+\) \{""")))
        // The action probes stay non-fast.
        assertTrue(reach.branches.any { !it.fast && it.action == "tryLock" })
    }

    @Test
    fun `E4 - without a fast path the use line changes no byte, in each variant`() {
        val ws = workspace(fast = null, use = false)
        val without = listOf("core", "coroutine", "reactor").associateWith { ws.emit(it) }
        ws.editSpec("keylocallock.common.kv", "use jdk.ConcurrentHashMap.racyRead\n", "use jdk.ConcurrentHashMap.racyRead\nuse jdk.ConcurrentHashMap.linearizableGet\n")
        for ((variant, e) in without) {
            val with = ws.emit(variant)
            assertEquals(e.text, with.text, variant)
            // The use line moves the sidecar lines below it, so only the Viper side of each range is compared.
            assertEquals(e.ranges.map { it.range }, with.ranges.map { it.range }, variant)
        }
    }

    @Test
    fun `E5 - a read of another key adds the arbitrary key as the last parameter`() {
        val e = workspace(fast = "lockMap[buildLockKey(key, LockType.CREATE)]?.let { if (now <= it.expiresAt) return null }").emit("core")
        val method = fastMethod(e)
        val kr = Regex("""method fast_tryLock\(S: Ref, k: Key, now: Int, timeout: Int, rej: Bool, limit: Int, (key_\d+_\d+): Key\) returns \(res: Int, done: Bool\)""").find(method[0])?.groupValues?.get(1)
        assertTrue(kr != null, method[0])
        assertTrue(method.any { it.trimStart().startsWith("var v_") && "has(S, $kr) ? S.m[$kr] : null" in it }, method.joinToString("\n"))
    }

    @Test
    fun `E6 - the fast method adds no sidecar clause record, and the action method does not change`() {
        val withFast = workspace().emit("core")
        val without = workspace(fast = null, sub = "plain").emit("core")
        assertEquals(without.clauses.map { it.action to it.name }, withFast.clauses.map { it.action to it.name })
        // The fast line moves the Kotlin lines below it by one, so numbers are left out of the comparison.
        fun tryLock(e: Emitted) = e.text.lines().let { l -> l.drop(l.indexOfFirst { it.startsWith("method tryLock(") }).let { m -> m.subList(0, m.indexOf("}") + 1) } }.map { it.replace(Regex("""\d+"""), "N") }
        assertEquals(tryLock(without), tryLock(withFast))
    }

    private companion object {
        const val ORIGINAL = "lockMap[completeKey]?.let { if (now <= it.expiresAt) return null }"
    }
}
