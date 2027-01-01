package kv.verify

import kv.emit.Source
import kv.emit.Workspace
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.15 (G3) with Silicon, on a temp copy of the core KeyLocalLock: the fast path of req-shield 9364fcd
 * before compute, and the FP rows of latest/PREREGISTER.md round G3 as edits of it. Only the method fast_tryLock
 * fails in the FP rows; the action method does not change. These tests fail, not skip, without Silicon.
 */
class FastPathVerifyTest {
    @TempDir
    lateinit var dir: File

    private lateinit var ws: Workspace

    @BeforeEach
    fun setUp() {
        Silicon.check(Silicon.defaultHome())
        ws = Workspace(dir)
        ws.editSpec("keylocallock.common.kv", "use jdk.ConcurrentHashMap.racyRead\n", "use jdk.ConcurrentHashMap.racyRead\nuse jdk.ConcurrentHashMap.linearizableGet\n")
    }

    /** Puts [line] before the compute call of the core tryLock. */
    private fun fast(line: String) = ws.editKotlin("core", "        val acquiredToken = AtomicReference<String?>(null)\n", "        val acquiredToken = AtomicReference<String?>(null)\n        $line\n")

    /** The sidecar IDs of the failing obligations of [label]. */
    private fun Report.failing(label: String) = row(label).findings.map { (it.source as? Source.Sidecar)?.id ?: "${it.source}" }.toSet()

    private fun assertOnlyFastFails(
        r: Report,
        ids: Set<String>,
    ) {
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        assertEquals(ids, r.failing(FAST), text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.filter { it.label != FAST }.map { it.verdict }.distinct(), text)
    }

    @Test
    fun `original - the fast path of 9364fcd is proven, and the report names its trust`() {
        fast(ORIGINAL)
        val r = ws.verify("core")
        val text = r.render()
        assertEquals(ModuleVerdict.PROVEN, r.verdict, text)
        assertEquals(Verdict.PROVEN, r.row(FAST).verdict, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.map { it.verdict }.distinct(), text)
        assertTrue(text.lines().any { it.startsWith("  Fast path (DESIGN-v0.md 2.15): T1 a ConcurrentHashMap get is linearizable") }, text)
        // The early return is reachable: the probe is not reported.
        assertTrue(r.reach!!.unreachable.none { it.fast }, text)
        assertTrue("Branch reachability (INFO, not part of any verdict except the early return of a fast path (DESIGN-v0.md 2.15);" in text, text)
    }

    @Test
    fun `FP1 - an early return for any mapped entry fails expired_takeover`() {
        fast("lockMap[completeKey]?.let { return null }")
        assertOnlyFastFails(ws.verify("core"), setOf("expired_takeover"))
    }

    @Test
    fun `FP2 - an early return for an expired entry fails expired_takeover`() {
        fast("lockMap[completeKey]?.let { if (now > it.expiresAt) return null }")
        assertOnlyFastFails(ws.verify("core"), setOf("expired_takeover"))
    }

    @Test
    fun `FP3 - a read of another key reads an arbitrary key and fails the clauses of an unmapped k`() {
        fast("lockMap[buildLockKey(key, LockType.CREATE)]?.let { if (now <= it.expiresAt) return null }")
        assertOnlyFastFails(ws.verify("core"), setOf("progress_free", "cap_unbacked", "expired_takeover"))
    }

    @Test
    fun `FP4 - one millisecond past the lease fails expired_takeover`() {
        fast("lockMap[completeKey]?.let { if (now <= it.expiresAt + 1) return null }")
        assertOnlyFastFails(ws.verify("core"), setOf("expired_takeover"))
    }

    @Test
    fun `FP5 - an early return less often is proven`() {
        fast("lockMap[completeKey]?.let { if (now < it.expiresAt) return null }")
        val r = ws.verify("core")
        assertEquals(ModuleVerdict.PROVEN, r.verdict, r.render())
    }

    @Test
    fun `an early return that no state reaches makes the module INCOMPLETE`() {
        fast("lockMap[completeKey]?.let { if (now <= it.expiresAt && false) return null }")
        val r = ws.verify("core")
        val text = r.render()
        assertEquals(ModuleVerdict.INCOMPLETE, r.verdict, text)
        val row = r.row(FAST)
        assertEquals(Verdict.UNSUPPORTED, row.verdict, text)
        assertTrue("early return of the fast path is unreachable" in row.note!!, text)
        assertTrue(text.lines().any { it.startsWith("  UNSUPPORTED unreachable fast-path return: tryLock ") }, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.filter { it.label != FAST }.map { it.verdict }.distinct(), text)
    }

    private companion object {
        const val FAST = "tryLock (fast path)"
        const val ORIGINAL = "lockMap[completeKey]?.let { if (now <= it.expiresAt) return null }"
    }
}
