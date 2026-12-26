package kv.verify

import kv.emit.Source
import kv.emit.Workspace
import kv.kvir.DiagnosticKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.12 rule 8 with Silicon, on a temp copy of the core KeyLocalLock. The code reads the cap before it
 * asks rejectsNewEntry, as req-shield 9364fcd does. Spec A names that read `cap` and lets cap_unbacked hold only
 * while a cap is set. These tests fail, not skip, without Silicon.
 */
class NamedReadVerifyTest {
    @TempDir
    lateinit var dir: File

    private lateinit var ws: Workspace

    @BeforeEach
    fun setUp() {
        Silicon.check(Silicon.defaultHome())
        ws = Workspace(dir)
    }

    /** The sidecar IDs of the failing obligations of [label]. */
    private fun Report.failing(label: String) = row(label).findings.map { (it.source as Source.Sidecar).id }.toSet()

    /** Replaces the refusal condition of the core tryLock with [condition]. */
    private fun refusal(condition: String) = ws.editKotlin("core", "if (LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())) {", "if ($condition) {")

    private fun specA() = specA(ws)

    private fun assertProven(r: Report) {
        val text = r.render()
        assertEquals(ModuleVerdict.PROVEN, r.verdict, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.map { it.verdict }.distinct(), text)
    }

    private fun assertCapUnbacked(r: Report) {
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        assertEquals(setOf("cap_unbacked"), r.failing("tryLock"), text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.filter { it.label != "tryLock" }.map { it.verdict }.distinct(), text)
    }

    @Test
    fun `V1 - the guarded refusal is proven under spec A`() {
        refusal(GUARDED)
        specA()
        assertProven(ws.verify("core"))
    }

    @Test
    fun `V2 - under the signed spec the guarded refusal fails cap_unbacked`() {
        refusal(GUARDED)
        assertCapUnbacked(ws.verify("core"))
    }

    @Test
    fun `V3 - a guard that refuses only without a cap fails cap_unbacked under spec A`() {
        refusal("LocalLockLimit.maxEntries == 0L && LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())")
        specA()
        assertCapUnbacked(ws.verify("core"))
    }

    @Test
    fun `V4 - the pin without the guard is proven under spec A, and cap is an unused parameter`() {
        specA()
        val (m, _) = ws.lower("core")
        val info = m.diagnostics.filter { it.kind == DiagnosticKind.INFO && "free cap = read LocalLockLimit.maxEntries" in it.message }
        assertEquals(1, info.size, m.diagnostics.toString())
        assertTrue("operation tryLock makes no read of it" in info.single().message, info.single().message)
        val r = ws.verify("core")
        assertProven(r)
        // The verify report shows the INFO, so a user who runs only verify sees it.
        assertTrue("INFO KeyLocalLock.kt:" in r.render() && "operation tryLock makes no read of it" in r.render(), r.render())
        // Without a fast path, no probe changes a verdict, and the header says so without an exception.
        assertTrue("Branch reachability (INFO, not part of any verdict; DESIGN-v0.md 5.4):" in r.render(), r.render())
    }

    @Test
    fun `V5 - two reads of the named property make tryLock unsupported and the module INCOMPLETE`() {
        refusal("LocalLockLimit.maxEntries != 0L && (LocalLockLimit.maxEntries == 0L || LocalLockLimit.rejectsNewEntry(lockMap.mappingCount()))")
        specA()
        val r = ws.verify("core")
        val text = r.render()
        assertEquals(ModuleVerdict.INCOMPLETE, r.verdict, text)
        val tryLock = r.row("tryLock")
        assertEquals(Verdict.UNSUPPORTED, tryLock.verdict, text)
        assertTrue("UNSUPPORTED second read of LocalLockLimit.maxEntries" in tryLock.note!!, tryLock.note)
        assertTrue("ERROR" !in text, text)
    }

    internal companion object {
        /** The refusal condition of req-shield 9364fcd, with the constant UNLIMITED_LOCK_ENTRIES written as 0L. */
        const val GUARDED = "LocalLockLimit.maxEntries != 0L && LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())"

        /** Spec A: the named read, cap_unbacked only while a cap is set, and cap = 0 in the probe; re-signed. */
        fun specA(ws: Workspace) {
            ws.editSpec("keylocallock.common.kv", "  free rej, limit = call rejectsNewEntry\n", "  free rej, limit = call rejectsNewEntry\n  free cap        = read LocalLockLimit.maxEntries\n")
            ws.editSpec("keylocallock.common.kv", "ensures cap_unbacked: !old(has(S, k)) && rej ==>", "ensures cap_unbacked: !old(has(S, k)) && cap != 0 && rej ==>")
            for (t in listOf("t1", "t2")) ws.editSpec("keylocallock.common.kv", "$t := tryLock(k, now = now, timeout = timeout, rej = false, limit = 0)", "$t := tryLock(k, now = now, timeout = timeout, rej = false, limit = 0, cap = 0)")
            ws.rereview("keylocallock.common.kv")
        }
    }
}
