package kv.frontend

import kv.lower.unwrap
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirComponentCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.unwrapSubstitutionOverrides

// What the key argument of an action is, for the key clause (DESIGN-v0.md 4.2 "key"). Symbols are compared, not names.

/**
 * The expression that gives [e] its value: smart casts and local `val`s are followed to their initializer. The variable
 * of a `for` loop has no such expression, so a read of it is the result.
 */
@OptIn(SymbolInternals::class)
internal fun origin(e: FirExpression): FirExpression {
    var x = unwrap(e)!!
    while (true) {
        val local = (readSymbol(x) as? FirPropertySymbol)?.fir ?: return x
        if (!local.isLocal || !local.isVal || isLoopVariable(local)) return x
        x = unwrap(local.initializer) ?: return x
    }
}

private fun readSymbol(e: FirExpression) = (e as? FirPropertyAccessExpression)?.calleeReference?.toResolvedCallableSymbol()

/** K2 turns `for (x in xs)` into a loop whose body starts with `val x = <iterator>.next()`. */
private fun isLoopVariable(p: FirProperty): Boolean = p.initializer?.source?.kind is KtFakeSourceElementKind.DesugaredForLoop

/** The value parameter that [e] reads, through local `val`s; null for another expression. */
internal fun parameterRead(e: FirExpression): FirValueParameterSymbol? = readSymbol(origin(e)) as? FirValueParameterSymbol

/** True if [e] is a lambda parameter or a loop variable, or a component of one (`for ((k, v) in map)`). */
@OptIn(SymbolInternals::class)
internal fun isIterated(e: FirExpression): Boolean {
    var x = origin(e)
    while (x is FirComponentCall) x = origin(x.explicitReceiver)
    return when (val sym = readSymbol(x)) {
        is FirValueParameterSymbol -> sym.containingDeclarationSymbol is FirAnonymousFunctionSymbol
        is FirPropertySymbol -> isLoopVariable(sym.fir)
        else -> false
    }
}

/**
 * The parameters that [e] passes to [fn], in the order [fn] declares them. Null if [e] is not a direct call of [fn], if
 * the receiver is an object other than `this` of a class or a singleton, or if an argument is missing or is not a parameter.
 */
internal fun keyCallArguments(
    e: FirExpression,
    fn: FirNamedFunctionSymbol,
): List<FirValueParameterSymbol>? {
    val call = origin(e) as? FirFunctionCall ?: return null
    val callee = call.calleeReference.toResolvedCallableSymbol() as? FirNamedFunctionSymbol ?: return null
    if (callee.unwrapSubstitutionOverrides() != fn || call.extensionReceiver != null || call.contextArguments.isNotEmpty()) return null
    val ownReceiver =
        when (val r = call.dispatchReceiver) {
            null, is FirResolvedQualifier -> true
            // `this` of a lambda such as with(other) { ... } is another object.
            is FirThisReceiverExpression -> r.calleeReference.boundSymbol is FirClassSymbol<*>
            else -> false
        }
    if (!ownReceiver) return null
    val given = call.resolvedArgumentMapping.orEmpty().entries.associate { (arg, param) -> param.symbol to arg }
    return callee.valueParameterSymbols.map { p -> given[p]?.let(::parameterRead) ?: return null }
}
