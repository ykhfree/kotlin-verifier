package kv.verify

import kv.emit.BranchProbe
import kv.emit.Emitted

/**
 * The result of the branch reachability check (DESIGN-v0.md 5.4 item 4, M9). [unreachable] are the branches whose
 * `refute false` held, so no execution under MI reaches them; they are INFO only, and no verdict reads them. [vacuous]
 * are the actions whose preconditions contradict each other; they change the verdict ([withReachability]).
 * [notChecked] says why the run gave no full answer; [vacuous] may still name actions then, because a refute that held
 * is an answer of its own. [note] says what may make a branch look unreachable.
 */
data class Reachability(
    val probed: Int,
    val unreachable: List<BranchProbe>,
    val notChecked: String? = null,
    val note: String? = null,
    val vacuous: List<String> = emptyList(),
)

/**
 * Reads the Silicon [run] of the reachability program [emitted] (5.7 table, M9 row): each "Refute holds in all
 * cases or could not be reached" error marks its branch unreachable, or the action of its entry probe vacuous. A
 * killed or abnormal run, a prover timeout, or a refute error that maps to no probe leaves the check without an
 * answer, but a prover timeout keeps the vacuous actions the run did find. Other verification errors (failures that the
 * verified program reports too) are kept as a note: after one of them, a branch may look unreachable.
 */
fun reachability(
    emitted: Emitted,
    run: SiliconRun,
    budget: SiliconBudget,
): Reachability {
    val probed = emitted.branches.size

    fun none(reason: String) = Reachability(probed, emptyList(), notChecked = reason)
    val code = run.exitCode ?: return none("killed at the wall clock limit of ${budget.wallSeconds} s")
    if (JAVA_EXCEPTION.containsMatchIn(run.output) || ABORTED.containsMatchIn(run.output)) return none("Silicon stopped abnormally")
    val errors = parseErrors(run.output)
    when (code) {
        0 -> return if (SUCCESS.containsMatchIn(run.output) && errors.isEmpty()) Reachability(probed, emptyList()) else none("exit code 0 without the success line")
        1 -> if (SUMMARY.find(run.output)?.groupValues?.get(1)?.toInt() != errors.size) return none("the error summary does not match the error lines")
        else -> return none("exit code $code")
    }
    val (refutes, others) = errors.partition { it.isRefute }
    val lines = refutes.filter { !it.isTimeout }.map { it.line }.toSet()
    val vacuous = emitted.entries.filter { it.line in lines }
    if (errors.any { it.isTimeout }) return none("a prover query was canceled").copy(vacuous = vacuous.map { it.action })
    if (others.any { !it.isVerification }) return none("Silicon reported a parse, type or consistency error")
    val unreachable = emitted.branches.filter { it.line in lines }
    (lines - unreachable.map { it.line } - vacuous.map { it.line }).firstOrNull()?.let { return none("a refute at Viper line $it is no branch probe or entry probe") }
    val note = others.takeIf { it.isNotEmpty() }?.let { "the clone also reported ${it.size} other error(s); a branch after one of them may look unreachable" }
    return Reachability(probed, unreachable, note = note, vacuous = vacuous.map { it.action })
}
