package kv.verify

import kv.emit.Emitted
import kv.emit.MethodKind
import kv.emit.Workspace
import kv.emit.emitViper
import kv.emit.lowerReqShield
import kv.lower.AspectFixture
import kv.lower.bindGhosts
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9 (DESIGN-v0.md 5.4 item 4, section 7): the branch reachability clone, how its Silicon run is read (fake runs),
 * and, with Silicon, the acceptance test: on the coroutine variant the unreachable branches are exactly the CAS
 * failures at 161:49, 213:44 and 104:49. An unreachable branch is INFO and changes no verdict; contradictory
 * preconditions of an action are ERROR, and no answer about them is INCOMPLETE. The Silicon tests fail, not skip,
 * without Silicon.
 */
class ReachabilityTest {
    @TempDir
    lateinit var dir: File

    private val budget = SiliconBudget()
    private val banner = "Silicon 1.1-SNAPSHOT (6b540aa4@(detached))\n"

    private fun clone(variant: String): Emitted = lowerReqShield(variant).let { (m, s) -> emitViper(bindGhosts(m, s), s, reach = true) }

    /** A Silicon run that refutes the probes on [lines] and reports [others] as further error lines. */
    private fun refuting(
        lines: List<Int>,
        others: List<String> = emptyList(),
    ): SiliconRun {
        val refutes = lines.map { "Refute holds in all cases or could not be reached (e.g. see Silicon `numberOfErrorsToReport`). Assertion false definitely holds. (r.vpr@$it.7--$it.11)" }
        val all = refutes + others
        val text = all.withIndex().joinToString("") { (i, e) -> "  [$i] $e\n\n" }
        return SiliconRun(1, banner + "Silicon found ${all.size} errors in 4.1s:\n" + text, 4.1)
    }

    @Test
    fun `the clone opens each method and each branch with refute false and has no postconditions, init, lemma or probe`() {
        val c = clone("coroutine")
        assertEquals(listOf("tryLock", "unLock", "sweep"), c.methods.map { it.name })
        val text = c.text
        assertTrue(text.lines().none { it.trim().startsWith("ensures") } && "method init" !in text && "method probe" !in text && "method lemma" !in text, text)
        assertEquals(c.entries.size + c.branches.size, text.lines().count { it.trim().startsWith("refute false") })
        assertEquals(listOf("tryLock", "unLock", "sweep"), c.entries.map { it.action })
        for (e in c.entries) assertEquals(listOf("{", "refute false"), text.lines().subList(e.line - 2, e.line).map { it.trim().substringBefore("  //") }, e.action)
        for (b in c.branches) assertTrue(text.lines()[b.line - 1].trim().startsWith("refute false"), "probe ${b.what} at Viper line ${b.line}")
        // The CAS at 161:49 is a branch (its result is read); the tryAcquire at 189:17 is not (its result is not).
        assertEquals(listOf("compareAndSet succeeds", "compareAndSet fails"), c.branches.filter { it.pos.line == 161 && it.pos.col == 49 }.map { it.what })
        assertEquals(emptyList(), c.branches.filter { it.pos.line == 189 })
        // The verified program has no probe.
        val (m, s) = lowerReqShield("coroutine")
        assertTrue("refute" !in emitViper(bindGhosts(m, s), s).text)
    }

    @Test
    fun `each refute error marks its probe unreachable, and a clean run marks none`() {
        val c = clone("coroutine")
        val fails = c.branches.filter { it.what == "compareAndSet fails" }
        val r = reachability(c, refuting(fails.map { it.line }), budget)
        assertNull(r.notChecked)
        assertEquals(c.branches.size, r.probed)
        assertEquals(fails, r.unreachable)
        val clean = reachability(c, SiliconRun(0, banner + "Silicon finished verification successfully in 4.0s.\n", 4.0), budget)
        assertEquals(Reachability(c.branches.size, emptyList()), clean)
    }

    @Test
    fun `a refuted entry probe names its action as vacuous and is no branch`() {
        val c = clone("coroutine")
        val entry = c.entries.single { it.action == "unLock" }
        val branch = c.branches.first { it.action == "unLock" }
        val r = reachability(c, refuting(listOf(entry.line, branch.line)), budget)
        assertNull(r.notChecked)
        assertEquals(listOf("unLock"), r.vacuous)
        assertEquals(listOf(branch), r.unreachable)
    }

    @Test
    fun `a run without an answer leaves the check unanswered, never all reachable`() {
        val c = clone("core")
        val probe = c.branches.first().line
        assertTrue("wall clock" in reachability(c, SiliconRun(null, banner, 300.0), budget).notChecked!!)
        assertTrue("no branch probe" in reachability(c, refuting(listOf(1)), budget).notChecked!!)
        val parse = "Parse error: Expected (parens | atom):3:1, found \"{\". (r.vpr@3.1--3.1)"
        assertTrue("parse" in reachability(c, refuting(listOf(probe), listOf(parse)), budget).notChecked!!)
        val canceled = SiliconRun(1, banner + "Silicon found 1 error in 4s:\n  [0] Assert might fail. Assertion x might not hold. (r.vpr@9.1--9.2)\nPotential prover incompleteness: canceled\n", 4.0)
        assertTrue("canceled" in reachability(c, canceled, budget).notChecked!!)
    }

    @Test
    fun `another verification error is kept as a note next to the unreachable branches`() {
        val c = clone("coroutine")
        val probe = c.branches.first()
        val r = reachability(c, refuting(listOf(probe.line), listOf("Assert might fail. Assertion 0 <= n might not hold. (r.vpr@120.14--120.26)")), budget)
        assertEquals(listOf(probe), r.unreachable)
        assertTrue("1 other error" in r.note!!, r.note)
    }

    /** A coroutine report with [verdict] and [error], whose rows are all PROVEN. No Silicon runs. */
    private fun report(
        verdict: ModuleVerdict,
        error: String? = null,
    ): Report {
        val (m, s) = lowerReqShield("coroutine")
        val rows =
            listOf(MethodKind.ACTION to "tryLock", MethodKind.ACTION to "unLock", MethodKind.INIT to "init", MethodKind.LEMMA to "lemma P3c")
                .map { (kind, label) -> Row(kind, label, null, Verdict.PROVEN, emptyList()) }
        return Report(m, s, verdict, rows, error, emptyList(), emptyList(), emptyList(), 1.0)
    }

    private fun Report.verdicts() = rows.associate { it.label to it.verdict }

    @Test
    fun `a vacuous action makes a PROVEN or INCOMPLETE module ERROR, and no row reads PROVEN`() {
        for (before in listOf(ModuleVerdict.PROVEN, ModuleVerdict.INCOMPLETE)) {
            val r = report(before).withReachability(Reachability(3, emptyList(), vacuous = listOf("unLock")))
            assertEquals(ModuleVerdict.ERROR, r.verdict, "$before")
            assertEquals("the preconditions of unLock contradict each other", r.error)
            assertEquals(setOf(Verdict.ERROR), r.verdicts().values.toSet(), "$before")
            assertEquals(listOf("unLock"), r.rows.filter { it.note != null }.map { it.label })
        }
    }

    @Test
    fun `a vacuous action keeps a FAILED module FAILED and an earlier error as it was`() {
        val vacuous = Reachability(3, emptyList(), vacuous = listOf("unLock"))
        val failed = report(ModuleVerdict.FAILED).withReachability(vacuous)
        assertEquals(ModuleVerdict.FAILED to null, failed.verdict to failed.error)
        assertEquals(mapOf("tryLock" to Verdict.PROVEN, "unLock" to Verdict.ERROR, "init" to Verdict.PROVEN, "lemma P3c" to Verdict.PROVEN), failed.verdicts())
        val error = report(ModuleVerdict.ERROR, "Silicon stopped abnormally").withReachability(vacuous)
        assertEquals(ModuleVerdict.ERROR to "Silicon stopped abnormally", error.verdict to error.error)
    }

    @Test
    fun `a canceled query elsewhere does not hide an action that is known to be vacuous`() {
        val c = clone("coroutine")
        val entry = c.entries.single { it.action == "unLock" }.line
        val other = c.entries.single { it.action == "sweep" }.line
        val refute = { line: Int -> "Refute holds in all cases or could not be reached (e.g. see Silicon `numberOfErrorsToReport`). Assertion false definitely holds. (r.vpr@$line.7--$line.11)" }
        val canceled = "Potential prover incompleteness: canceled"

        fun run(vararg lines: String) = SiliconRun(1, banner + "Silicon found 2 errors in 4.1s:\n" + lines.joinToString("\n") + "\n", 4.1)
        val assert = "Assert might fail. Assertion 0 <= n might not hold. (r.vpr@9.1--9.2)"
        val r = reachability(c, run("  [0] ${refute(entry)}", "  [1] $assert", canceled), budget)
        assertTrue("canceled" in r.notChecked!!)
        assertEquals(listOf("unLock"), r.vacuous)
        val report = report(ModuleVerdict.PROVEN).withReachability(r)
        assertEquals(ModuleVerdict.ERROR, report.verdict)
        assertTrue("the preconditions of unLock contradict each other" in report.render() && "may be vacuous" !in report.render(), report.render())

        // A refute that was itself canceled is no answer.
        assertEquals(listOf("unLock"), reachability(c, run("  [0] ${refute(entry)}", "  [1] ${refute(other)}", canceled), budget).vacuous)
    }

    @Test
    fun `without an answer a PROVEN module is INCOMPLETE, and every other verdict stays`() {
        val line = "Contradictory preconditions (ERROR if found; DESIGN-v0.md 5.4): not checked"
        val r = report(ModuleVerdict.PROVEN).withReachability(Reachability(3, emptyList(), notChecked = "a prover query was canceled"))
        assertEquals(ModuleVerdict.INCOMPLETE, r.verdict)
        assertEquals(setOf(Verdict.PROVEN), r.verdicts().values.toSet())
        assertTrue(line in r.render() && "module: INCOMPLETE" in r.render(), r.render())
        for (verdict in listOf(ModuleVerdict.FAILED, ModuleVerdict.INCOMPLETE, ModuleVerdict.ERROR)) {
            assertEquals(verdict, report(verdict).withReachability(Reachability(3, emptyList(), notChecked = "exit code 2")).verdict)
        }
        val answered = report(ModuleVerdict.PROVEN).withReachability(Reachability(3, emptyList()))
        assertEquals(ModuleVerdict.PROVEN, answered.verdict)
        assertTrue(line !in answered.render(), answered.render())
    }

    // ---- with Silicon ----

    /** Replaces the mapped value on every call, so it breaks set-once P_stable. */
    private val replacing = "    fun getOrCreate(jp: Any): Shield =\n        shieldMap.compute(target(jp)) { _, _ -> create(jp) }!!"

    @Test
    fun `contradictory preconditions are ERROR, not PROVEN`() {
        Silicon.check(Silicon.defaultHome())
        // Without the contradiction, the same code fails.
        val control = AspectFixture(op = replacing, hole = AspectFixture.CREATED_ARE_MAPPED).verify(File(dir, "control"))
        assertEquals(ModuleVerdict.FAILED, control.verdict, control.render())
        assertEquals(emptyList(), control.reach!!.vacuous, control.render())

        val contradiction = AspectFixture.DEFAULT_TRUSTED.replace("  throws\n", "  throws\n  ensures thrown && !thrown\n")
        val r = AspectFixture(op = replacing, hole = AspectFixture.CREATED_ARE_MAPPED, trusted = contradiction).verify(File(dir, "vacuous"))
        val text = r.render()
        assertEquals(ModuleVerdict.ERROR, r.verdict, text)
        assertEquals(Verdict.ERROR, r.rows.single { it.label == "getOrCreate" }.verdict, text)
        assertEquals(listOf("getOrCreate"), r.reach!!.vacuous, text)
        assertTrue("ERROR: the preconditions of getOrCreate contradict each other; this run proves nothing" in text, text)
    }

    @Test
    fun `a hole that no state satisfies stays FAILED at init, and no action row reads PROVEN`() {
        Silicon.check(Silicon.defaultHome())
        val r = AspectFixture(op = replacing, hole = "false").verify(dir)
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        assertEquals(mapOf("init" to Verdict.FAILED, "getOrCreate" to Verdict.ERROR), r.rows.associate { it.label to it.verdict }, text)
    }

    /** The unreachable branches of [r] as `action line:col what`. */
    private fun unreachable(r: Report) = r.reach!!.unreachable.map { "${it.action} ${it.pos.line}:${it.pos.col} ${it.what}" }

    @Test
    fun `M9 - the unreachable coroutine branches are exactly the three CAS failures, as INFO in a PROVEN report`() {
        Silicon.check(Silicon.defaultHome())
        val r = Workspace(dir).verify("coroutine")
        val text = r.render()
        assertEquals(ModuleVerdict.PROVEN, r.verdict, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.map { it.verdict }.distinct(), text)
        assertNull(r.reach!!.notChecked, text)
        assertEquals(listOf("tryLock 161:49 compareAndSet fails", "unLock 213:44 compareAndSet fails", "sweep 104:49 compareAndSet fails"), unreachable(r), text)
        assertTrue("  INFO unreachable branch: tryLock KeyLocalLock.kt:161:49 compareAndSet fails\n" in text, text)
        assertTrue(File(dir, "coroutine.reach.vpr").isFile)
    }

    @Test
    fun `M9 on core finds the same three CAS failures at their core positions`() {
        Silicon.check(Silicon.defaultHome())
        val r = Workspace(dir).verify("core")
        assertEquals(ModuleVerdict.PROVEN, r.verdict, r.render())
        assertEquals(listOf("tryLock 179:49 compareAndSet fails", "unLock 232:44 compareAndSet fails", "sweep 116:37 compareAndSet fails"), unreachable(r), r.render())
    }

    @Test
    fun `without the sweep CAS (SB5b) its failure branch is gone, and the verdict stays PROVEN`() {
        Silicon.check(Silicon.defaultHome())
        val ws = Workspace(dir)
        ws.editKotlin("coroutine", "if (lockInfo.isHeld.compareAndSet(true, false)) {", "if (true) {")
        val r = ws.verify("coroutine")
        assertEquals(ModuleVerdict.PROVEN, r.verdict, r.render())
        assertEquals(listOf("tryLock 161:49 compareAndSet fails", "unLock 213:44 compareAndSet fails"), unreachable(r), r.render())
    }
}
