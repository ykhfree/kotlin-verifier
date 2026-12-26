package kv.frontend

import kv.lower.unwrap
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirComponentCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirStringConcatenationCall
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.unwrapSubstitutionOverrides
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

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

internal fun readSymbol(e: FirExpression) = (e as? FirPropertyAccessExpression)?.calleeReference?.toResolvedCallableSymbol()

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
 * The atoms of the key [e] (DESIGN-v0.md 4.2 "key part"), if [e] is a direct call of the key function [fn]: first the key
 * parts [reads] that [fn] reads, then the atoms of each argument, in the order [fn] declares its parameters. An argument
 * is a parameter read, or a property read on the operation's own `this` ([own]) and then a parameter read, as `P + param`
 * or `"$P$param"`. A property that is no key part never equals an atom of a key clause. Null if [e] is no such call, if
 * an argument is missing or has another form, or if the receiver is wrong: an object other than `this` of a class or a
 * singleton, or other than [own] when [fn] reads key parts.
 */
internal fun keyAtoms(
    e: FirExpression,
    fn: FirNamedFunctionSymbol,
    reads: List<FirPropertySymbol>,
    own: FirClassSymbol<*>?,
): List<FirCallableSymbol<*>>? {
    val call = origin(e) as? FirFunctionCall ?: return null
    val callee = call.calleeReference.toResolvedCallableSymbol() as? FirNamedFunctionSymbol ?: return null
    if (callee.unwrapSubstitutionOverrides() != fn || call.extensionReceiver != null || call.contextArguments.isNotEmpty()) return null
    val r = call.dispatchReceiver
    val ownReceiver =
        if (reads.isNotEmpty()) {
            isOwnThis(r, own)
        } else {
            when (r) {
                null, is FirResolvedQualifier -> true
                // `this` of a lambda such as with(other) { ... } is another object.
                is FirThisReceiverExpression -> r.calleeReference.boundSymbol is FirClassSymbol<*>
                else -> false
            }
        }
    if (!ownReceiver) return null
    val given = call.resolvedArgumentMapping.orEmpty().entries.associate { (arg, param) -> param.symbol to arg }
    return reads + callee.valueParameterSymbols.flatMap { p -> given[p]?.let { argumentAtoms(it, own) } ?: return null }
}

/** `[param]` for a parameter read, `[P, param]` for a property P on [own] concatenated with one; else null. */
private fun argumentAtoms(
    arg: FirExpression,
    own: FirClassSymbol<*>?,
): List<FirCallableSymbol<*>>? {
    parameterRead(arg)?.let { return listOf(it) }
    val (head, tail) = concatenationParts(origin(arg))?.takeIf { it.size == 2 } ?: return null
    val read = origin(head) as? FirPropertyAccessExpression ?: return null
    val part = (readSymbol(read) as? FirPropertySymbol)?.takeIf { isOwnThis(read.dispatchReceiver, own) } ?: return null
    return listOf(part, parameterRead(tail) ?: return null)
}

/** True if [r] is `this` of the class [own]. */
internal fun isOwnThis(
    r: FirExpression?,
    own: FirClassSymbol<*>?,
): Boolean = own != null && r is FirThisReceiverExpression && r.calleeReference.boundSymbol == own

private val STRING_PLUS = CallableId(ClassId.fromString("kotlin/String"), Name.identifier("plus"))

/** The operands of a string template, or of `a + b` on a String; null for another expression. */
internal fun concatenationParts(e: FirExpression): List<FirExpression>? =
    when {
        e is FirStringConcatenationCall -> e.argumentList.arguments
        e is FirFunctionCall && e.calleeReference.toResolvedCallableSymbol()?.callableId == STRING_PLUS -> listOfNotNull(e.explicitReceiver, e.arguments.singleOrNull())
        else -> null
    }
