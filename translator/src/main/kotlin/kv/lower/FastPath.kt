package kv.lower

import kv.kvir.MapVar
import kv.model.Role
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.contracts.description.LogicOperationKind
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirWhenBranch
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.types.ConstantValueKind

/** What [findFastPath] found: a fast path that has the shape of DESIGN-v0.md 2.15, or why it breaks the shape. */
internal sealed interface FastFound

/** Why the early return of an operation is not a fast path (DESIGN-v0.md 2.15), at [at]. */
internal class FastRejected(
    val reason: String,
    val at: FirElement,
) : FastFound

/**
 * A fast path in FIR (DESIGN-v0.md 2.15): [statements] of the operation scope before the action, one get [get] of the
 * action's map whose value [binder] names, the null test [nullTest] of the `if (e != null && c)` form (null for
 * `?.let`), the condition [cond] (null if the null test is the whole condition), and the early return [ret] of the
 * literal [lit]. [fieldRead] is the one read of a field of the value in [cond], if any.
 */
internal class FastSite(
    val statements: List<FirStatement>,
    val get: FirFunctionCall,
    val binder: FirBasedSymbol<*>,
    val nullTest: FirExpression?,
    val cond: FirExpression?,
    val ret: FirReturnExpression,
    val lit: FirLiteralExpression,
    val fieldRead: FirPropertyAccessExpression?,
) : FastFound

/**
 * The fast path of an operation whose function or Mono.fromCallable lambda [scope] holds the action call [call] on
 * [map]: the code before the action that holds the early return of [scope]. Two forms: `map[k]?.let { if (c) return L }`
 * and `val e = map[k]` with a later `if (e != null && c) return L`; without c, `map[k]?.let { return L }` and
 * `if (e != null) return L`. Null if [scope] returns only at its end.
 */
internal fun findFastPath(
    ctx: ModuleContext,
    scope: FirFunction,
    call: FirFunctionCall,
    map: MapVar,
): FastFound? {
    val index = ctx.index
    val block = scope.body ?: return null
    val returns = mutableListOf<FirReturnExpression>()
    block.accept(
        object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (element is FirReturnExpression && element.target.labeledElement === scope && element !== block.statements.lastOrNull()) returns += element
                element.acceptChildren(this)
            }
        },
    )
    val ret = returns.firstOrNull() ?: return null
    if (returns.size > 1) return FastRejected("${scope.label()} returns early at ${returns.size} places; a fast path has one early return", returns[1])

    fun statementOf(e: FirElement): Int {
        var x = e
        while (index.parent(x) !== block) x = index.parent(x) ?: return -1
        return block.statements.indexOf(x)
    }
    val at = statementOf(ret)
    if (at < 0 || at >= statementOf(call)) return FastRejected("the early return is not before the action call; a fast path runs before the action", ret)
    val lit = unwrap(ret.result) as? FirLiteralExpression ?: return FastRejected("the early return gives `${sourceText(ret.result)}`, not a literal (item 4)", ret)
    val taken = index.parent(ret) as? FirBlock
    val branch = taken?.let { index.parent(it) } as? FirWhenBranch
    val w = branch?.let { index.parent(it) } as? FirWhenExpression
    val elseEmpty = w?.branches?.drop(1)?.all { it.condition is FirElseIfTrueCondition && it.result.statements.isEmpty() } == true
    // Without an `if`, the return is the only statement of a let lambda: `map[k]?.let { return L }`.
    val bare = branch == null && taken != null && index.parent(taken) is FirAnonymousFunction
    if (taken?.statements?.singleOrNull() !== ret || !bare && (w == null || w.subjectVariable != null || w.branches.first() !== branch || w.branches.size > 2 || !elseEmpty)) {
        return FastRejected("the early return is not the only statement of the taken branch of an `if (c) return L` (item 4)", ret)
    }
    val statement = block.statements[at]
    val (site, why) = letForm(ctx, w ?: ret, statement, ret, lit) ?: valForm(ctx, w, statement, block.statements.take(at), ret, lit)
    if (site == null) return FastRejected(why!!, statement)
    val g = site.get
    if (ctx.stateRead(g.dispatchReceiver) != map || ctx.entriesOf(g).none { it.role == Role.RACY_READ && it.name == "get" }) {
        return FastRejected("the fast path does not read ${map.kotlin} with get (item 1)", g)
    }
    val other = site.statements.flatMap { index.subtree(it) }.map { index.nodes[it] }.firstOrNull { it is FirQualifiedAccessExpression && it !== g && ctx.stateRead(it.dispatchReceiver) == map }
    if (other != null) return FastRejected("the fast path reads ${map.kotlin} more than once (item 1)", other)
    val reads = site.cond?.let { binderReads(ctx, it, site.binder) }.orEmpty()
    val field = reads.firstOrNull()
    if (field != null && ctx.fieldOf(ctx.calleeOf(field))?.takeIf { it.model == null } == null) {
        return FastRejected("the fast path reads ${sourceText(field)}, which is not a plain field of the sidecar class (item 2)", field)
    }
    return FastSite(site.statements, g, site.binder, site.nullTest, site.cond, ret, lit, field)
}

private fun FirFunction.label(): String = if (this is FirAnonymousFunction) "the Mono.fromCallable lambda" else "the operation function"

/**
 * `map[k]?.let { if (c) return L }`: [only] is the only statement of the let lambda, the `if` or the bare return, and
 * [statement] the safe call.
 */
private fun letForm(
    ctx: ModuleContext,
    only: FirStatement,
    statement: FirStatement,
    ret: FirReturnExpression,
    lit: FirLiteralExpression,
): Pair<FastSite?, String?>? {
    val safe = statement as? FirSafeCallExpression ?: return null
    val let = safe.selector as? FirFunctionCall
    val id = let?.let { ctx.calleeOf(it) }?.callableId
    val lambda = (let?.arguments?.singleOrNull() as? FirAnonymousFunctionExpression)?.anonymousFunction
    if (id?.classId != null || id?.packageName?.asString() != "kotlin" || id.callableName.asString() != "let" || lambda == null) {
        return null to "the early return is in a safe call that is not `?.let { }` (item 2)"
    }
    if (lambda.invocationKind != EventOccurrencesRange.EXACTLY_ONCE) return null to "the compiler does not prove that the let lambda runs exactly once"
    // The compiler wraps the lambda's last expression in a return of the lambda.
    val body = lambda.body?.statements?.singleOrNull()?.let { s -> if (s is FirReturnExpression && s.source?.kind is KtFakeSourceElementKind && s.target.labeledElement === lambda) s.result else s }
    if (body !== only) return null to "the let lambda holds more than `if (c) return L` (item 4)"
    val get = unwrap(safe.receiver) as? FirFunctionCall ?: return null to "the receiver of ?.let is not a get of the map (item 1)"
    val binder = lambda.valueParameters.singleOrNull()?.symbol ?: return null to "the let lambda has no parameter"
    return FastSite(listOf(statement), get, binder, null, (only as? FirWhenExpression)?.branches?.first()?.condition, ret, lit, null) to null
}

/** `val e = map[k]` in [before], then [statement] = [w] = `if (e != null && c) return L` or `if (e != null) return L`. */
private fun valForm(
    ctx: ModuleContext,
    w: FirWhenExpression?,
    statement: FirStatement,
    before: List<FirStatement>,
    ret: FirReturnExpression,
    lit: FirLiteralExpression,
): Pair<FastSite?, String?> {
    val shape = "the early return is neither in `map[k]?.let { if (c) return L }` nor in `if (e != null && c) return L` after `val e = map[k]` (item 2)"
    if (w == null || statement !== w) return null to shape
    val condition = w.branches.first().condition
    val and = (condition as? FirBooleanOperatorExpression)?.takeIf { it.kind == LogicOperationKind.AND }
    val test = (and?.leftOperand ?: condition) as? FirEqualityOperatorCall
    val (a, b) = test?.takeIf { it.operation == FirOperation.NOT_EQ }?.arguments?.map { unwrap(it) } ?: return null to shape
    val read = (a as? FirPropertyAccessExpression)?.takeIf { b is FirLiteralExpression && b.kind == ConstantValueKind.Null } ?: return null to shape
    val decl = before.filterIsInstance<FirProperty>().find { it.isVal && it.symbol == ctx.calleeOf(read) } ?: return null to shape
    val get = unwrap(decl.initializer) as? FirFunctionCall ?: return null to "val ${decl.name} is not a get of the map (item 1)"
    return FastSite(listOf(decl, statement), get, decl.symbol, test, and?.rightOperand, ret, lit, null) to null
}

/** The property reads in [cond] whose receiver is a read of [binder], in source order. */
private fun binderReads(
    ctx: ModuleContext,
    cond: FirExpression,
    binder: FirBasedSymbol<*>,
): List<FirPropertyAccessExpression> {
    val out = mutableListOf<FirPropertyAccessExpression>()
    cond.accept(
        object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) {
                val receiver = (element as? FirPropertyAccessExpression)?.dispatchReceiver?.let(::unwrap) as? FirPropertyAccessExpression
                if (receiver != null && ctx.calleeOf(receiver) == binder) out += element as FirPropertyAccessExpression
                element.acceptChildren(this)
            }
        },
    )
    return out
}
