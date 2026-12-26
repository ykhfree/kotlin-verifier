package kv.frontend

import kv.kvir.Pos
import kv.lower.outsideProperty
import kv.lower.sourceText
import kv.model.TrustedModels
import kv.sidecar.ClassDecl
import kv.sidecar.EnumDecl
import kv.sidecar.HoleDecl
import kv.sidecar.KeyArg
import kv.sidecar.KeyItem
import kv.sidecar.KeyPartDecl
import kv.sidecar.KeySource
import kv.sidecar.Name as SidecarName
import kv.sidecar.FieldDecl
import kv.sidecar.FreeItem
import kv.sidecar.FreeSource
import kv.sidecar.OperationDecl
import kv.sidecar.SPos
import kv.sidecar.Selector
import kv.sidecar.Sidecar
import kv.sidecar.SidecarError
import kv.sidecar.StateDecl
import kv.sidecar.StateKind
import kv.sidecar.TrustedDecl
import kv.sidecar.TrustedKind
import kv.sidecar.reviewFingerprint
import kv.sidecar.stripComments
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirAnonymousInitializer
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirResolvedImport
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertyAccessor
import org.jetbrains.kotlin.fir.declarations.utils.isConst
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirDoWhileLoop
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.FirWhileLoop
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.ScopeSession
import org.jetbrains.kotlin.fir.resolve.providers.firProvider
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.scopes.unsubstitutedScope
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirEnumEntrySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeFlexibleType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.lowerBoundIfFlexible
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.fir.unwrapFakeOverrides
import org.jetbrains.kotlin.fir.unwrapSubstitutionOverrides
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import kotlin.reflect.KClass

/** A sidecar name bound to a Kotlin declaration. [kotlinPos] is null for a library declaration. */
data class Binding(
    val sidecar: String,
    val at: SPos,
    val kotlin: String,
    val kotlinPos: Pos?,
)

/** An operation v0 does not translate. Not a sidecar error: the module verdict becomes INCOMPLETE (U2, U3). */
data class UnsupportedOperation(
    val operation: String,
    val at: SPos,
    val reason: String,
    /** The selected Kotlin function. */
    val kotlinPos: Pos?,
)

data class Resolution(
    val bindings: List<Binding>,
    /** Each translatable operation's action: its compute call. */
    val actions: Map<String, ActionSite>,
    val unsupported: List<UnsupportedOperation>,
    /** Findings that are no errors, such as key-part-empty (DESIGN-v0.md 4.2 "key part"). */
    val warnings: List<SidecarError> = emptyList(),
)

private val CHM = ClassId.fromString("java/util/concurrent/ConcurrentHashMap")
private val ATOMIC_LONG = ClassId.fromString("java/util/concurrent/atomic/AtomicLong")
private val STRING = ClassId.fromString("kotlin/String")
private val ENUM_NAME = CallableId(ClassId.fromString("kotlin/Enum"), Name.identifier("name"))

private val LONG = ClassId.fromString("kotlin/Long")
private val INT = ClassId.fromString("kotlin/Int")
private val BOOLEAN = ClassId.fromString("kotlin/Boolean")

/** Packages of the JDK and the Kotlin library: a trusted fun there has no source, so its signature is reviewed. */
private val JDK_PACKAGES = listOf("java.", "javax.", "kotlin.")

/** A suspend function type `suspend (P1, ..., Pn) -> R`: K2 names it `kotlin.coroutines.SuspendFunctionN` (DESIGN-E5 2 row 12). */
internal fun isSuspendFunctionClass(id: ClassId?): Boolean = id != null && id.packageFqName.asString() == "kotlin.coroutines" && id.shortClassName.asString().startsWith("SuspendFunction")

/** A Kotlin function type: `kotlin.FunctionN`, or a suspend one ([isSuspendFunctionClass]). */
internal fun isFunctionClass(id: ClassId?): Boolean = id != null && (id.packageFqName.asString() == "kotlin" && id.shortClassName.asString().startsWith("Function") || isSuspendFunctionClass(id))

/** The class [fqn] if [file] declares it, at any nesting depth. */
@OptIn(DirectDeclarationsAccess::class)
fun findClass(
    file: FirFile,
    fqn: String,
): FirRegularClass? {
    fun search(classes: List<FirRegularClass>): FirRegularClass? =
        classes.firstNotNullOfOrNull { c ->
            if (c.symbol.classId.asSingleFqName().asString() == fqn) c else search(c.declarations.filterIsInstance<FirRegularClass>())
        }
    return search(file.declarations.filterIsInstance<FirRegularClass>())
}

/**
 * Binds every Kotlin name of a checked sidecar to a FIR symbol (DESIGN-v0.md 2.1 step 1, 2.2, 4.2 rule 3).
 * Runs in the checker phase on the file that declares the module object. [computes] are that file's compute calls.
 */
@OptIn(DirectDeclarationsAccess::class)
class SidecarResolver(
    private val sidecar: Sidecar,
    private val file: FirFile,
    private val session: FirSession,
    private val computes: List<FoundAction>,
    private val module: FirRegularClass,
    /** The req-shield checkout, where the source of a library trusted fun is found (B6); null if unknown. */
    private val reviewRoot: java.io.File? = null,
) {
    private val errors = mutableListOf<SidecarError>()
    private val warnings = mutableListOf<SidecarError>()
    private val bindings = mutableListOf<Binding>()
    private val unsupported = mutableListOf<UnsupportedOperation>()
    private val actions = linkedMapOf<String, ActionSite>()
    private val positions = Positions(file)
    private val outer = module.symbol.classId.outerClassId?.let(::classSymbol)
    private val pkg = file.packageDirective.packageFqName
    // The symbols behind the bindings, for the lowering. Valid only while the compiler session runs.
    internal val classes = mutableMapOf<String, FirRegularClassSymbol>()
    internal val trusted = mutableMapOf<String, FirNamedFunctionSymbol>()
    internal val states = mutableMapOf<String, FirPropertySymbol>()

    /** Property name of each `key part` to its Kotlin property. */
    private val keyParts = mutableMapOf<String, FirPropertySymbol>()

    /** Each key function with the key parts its `reads` names, in order; missing if one did not resolve. */
    internal val keyReads = mutableMapOf<FirNamedFunctionSymbol, List<FirPropertySymbol>>()

    /** Sidecar class and field name to the Kotlin property. */
    internal val fields = mutableMapOf<Pair<String, String>, FirPropertySymbol>()

    /** Sidecar class and field name to the trusted model of a flattened field, which the Kotlin type chooses. */
    internal val fieldModels = mutableMapOf<Pair<String, String>, String>()

    /** Operation name to its action call. */
    internal val computeOf = mutableMapOf<String, FoundAction>()

    /** The functions `fun` operations select, translatable or not (DESIGN-B.md 3.3 rule 2). */
    internal val operationFunctions = mutableSetOf<FirNamedFunctionSymbol>()

    /** Operation name to the Kotlin declaration each `free` item names: a local, parameter, property or call. */
    internal val freeOf = mutableMapOf<String, MutableList<Pair<FreeItem, Any>>>()

    private fun err(
        pos: SPos,
        code: String,
        message: String,
    ) {
        errors += SidecarError(pos, code, message)
    }

    fun resolve(): Pair<Resolution, List<SidecarError>> {
        val decl = sidecar.modules.single()
        bind("module ${decl.fqn.text}", decl.pos, module.symbol)
        // DESIGN-B.md 2.1: a class is an instance module (each instance is one module).
        if (module.classKind != ClassKind.OBJECT && module.classKind != ClassKind.CLASS) {
            err(decl.fqn.pos, "kotlin-kind", "module ${decl.fqn.text} must be an object, a companion object or a class")
        }
        if (sidecar.client) {
            resolveClient()
            return Resolution(bindings, actions, unsupported) to errors
        }
        sidecar.classes.forEach(::cls)
        sidecar.states.forEach(::state)
        sidecar.keyParts.forEach(::keyPart)
        sidecar.trusted.forEach(::trustedFun)
        val claimed = mutableMapOf<FoundAction, String>()
        sidecar.operations.forEach { operation(it, claimed) }
        return Resolution(bindings, actions, unsupported, warnings) to errors
    }

    // ---- client modules (DESIGN-E 6.1, 6.2, 6.10 E1) ----

    /** Sidecar enum name to its Kotlin enum class and entry names in declaration order. */
    internal val enums = linkedMapOf<String, Pair<FirRegularClassSymbol, List<String>>>()

    /** Short name of each `trusted value` to its function-typed property. */
    internal val trustedValues = mutableMapOf<String, FirPropertySymbol>()

    /** Kotlin name (`FUN.PARAM`) of each `trusted param` to its function-typed parameter (DESIGN-E5, JE9). */
    internal val trustedParams = mutableMapOf<String, FirValueParameterSymbol>()

    /** Client operation name to its entry function. */
    internal val entryOf = linkedMapOf<String, FirNamedFunctionSymbol>()

    /** Client operation name to its free values, each with the parameter or the property path it reads. */
    internal val clientFree = mutableMapOf<String, MutableList<Pair<FreeItem, List<FirCallableSymbol<*>>>>>()

    /** Each `hole loop` with the loop it names (a FirWhileLoop or FirDoWhileLoop). */
    internal val loopHoles = mutableMapOf<HoleDecl, FirElement>()

    private fun resolveClient() {
        sidecar.enums.forEach(::enumDecl)
        sidecar.classes.forEach(::cls)
        sidecar.trusted.forEach {
            when (it.kind) {
                TrustedKind.FUN -> trustedFun(it)
                TrustedKind.VALUE -> trustedValue(it)
                TrustedKind.PARAM -> trustedParam(it)
            }
        }
        sidecar.operations.forEach(::entry)
        sidecar.holes.filter { it.loop != null }.forEach(::loopHole)
    }

    private fun enumDecl(e: EnumDecl) {
        val sym = lookupClass(e.kclass.text.split('.')) ?: classSymbol(ClassId.topLevel(FqName(e.kclass.text)))
        if (sym == null || sym.classKind != ClassKind.ENUM_CLASS) {
            err(e.kclass.pos, "unresolved", "no enum class '${e.kclass.text}' in the module's package or the imports of ${file.name}")
            return
        }
        enums[e.name.text] = sym to sym.declarationSymbols.filterIsInstance<FirEnumEntrySymbol>().map { it.name.asString() }
        bind("enum ${e.name.text}", e.pos, sym)
    }

    /**
     * True if the sidecar value type [type] (DESIGN-E 6.2, `?` for nullable) stands for Kotlin type [t]: Int for Int,
     * Long or a type parameter (an arbitrary value of it), Bool for Boolean, a sidecar type for String, an enum for its
     * Kotlin enum class, a class for its Kotlin class. Nullability must agree, except for a Java (flexible) type and a
     * type parameter.
     */
    private fun stands(
        type: String,
        t: ConeKotlinType,
    ): Boolean {
        val nullable = type.endsWith("?")
        val base = type.removeSuffix("?")
        val low = t.lowerBoundIfFlexible()
        if (low is ConeTypeParameterType) return base == "Int"
        if (t !is ConeFlexibleType && low.isMarkedNullable != nullable) return false
        val id = low.classId ?: return false
        return when {
            base == "Int" -> id == INT || id == LONG
            base == "Bool" -> id == BOOLEAN
            sidecar.types.any { it.name.text == base } -> id == (sidecar.types.first { it.name.text == base }.kclass?.let { ClassId.topLevel(FqName(it.text)) } ?: STRING)
            base in enums -> id == enums.getValue(base).first.classId
            base in classes -> id == classes.getValue(base).classId
            else -> false
        }
    }

    /** A client class field (DESIGN-E 6.2): its sidecar type stands for the Kotlin property type ([stands]). */
    private fun clientField(
        c: ClassDecl,
        f: FieldDecl,
        prop: FirPropertySymbol,
    ) {
        val type = f.type.text + if (f.nullable) "?" else ""
        if (!stands(type, prop.resolvedReturnType)) {
            err(f.kname.pos, "kotlin-type", "field ${f.name.text}: $type does not stand for '${f.kname.text}', a Kotlin ${typeText(prop.resolvedReturnType)}")
        }
    }

    /** One parameter or result list position: a named one must [stand][stands] for its Kotlin type, a bare one name it. */
    private fun matches(
        t: TrustedDecl,
        index: Int,
        kotlin: ConeKotlinType,
    ): Boolean {
        val named = t.named.getOrNull(index)
        return if (named != null) stands(named.type.text, kotlin) else t.params[index].text == typeText(kotlin)
    }

    /** The result type of [t] stands for [kotlin], or [t] has no result. */
    private fun resultMatches(
        t: TrustedDecl,
        kotlin: ConeKotlinType,
    ): Boolean = t.returns.isEmpty() || t.returns.size == 1 && stands(t.returns[0].type.text, kotlin)

    /**
     * A `trusted fun` of a client module: a bare parameter names its Kotlin type, as in an object module; a named one
     * must stand for it ([stands]); the result must stand for the Kotlin result type.
     */
    private fun clientTrustedFun(t: TrustedDecl) {
        val path = t.fn.text.split('.')
        val candidates = lookupMember(path, FirNamedFunctionSymbol::class).ifEmpty { fqnFunctions(path) }.flatMap(::enhanced)
        val match =
            candidates.filter { f ->
                f.valueParameterSymbols.size == t.params.size &&
                    f.valueParameterSymbols.withIndex().all { (i, p) -> matches(t, i, p.resolvedReturnType) } && resultMatches(t, f.resolvedReturnType)
            }
        when {
            match.size == 1 -> {
                trusted[t.shortName] = match.single()
                bind("trusted ${t.shortName}", t.pos, match.single())
                cancelKind(t, match.single().resolvedStatus.isSuspend)
                reviewed(t, match.single())
            }
            candidates.isEmpty() -> err(t.fn.pos, "unresolved", "no function '${t.fn.text}'")
            else -> err(t.fn.pos, "kotlin-type", "no '${t.fn.text}' takes (${t.params.joinToString { it.text }}) and returns ${t.returns.map { it.type.text }}; candidates take ${candidates.map { "${signature(it)} -> ${typeText(it.resolvedReturnType)}" }}")
        }
    }

    /**
     * DESIGN-E5 2.2 (JE10): a cancellation may end the call of a suspend function or a suspend function value, so its
     * `throws` lists CANCEL; the call of another one is no cancellation point, so its `throws` does not.
     */
    private fun cancelKind(
        t: TrustedDecl,
        suspend: Boolean,
    ) {
        val what = "trusted ${t.kind.keyword} ${t.fn.text}"
        val cancel = t.throwKinds.firstOrNull { it.text == "CANCEL" }
        when {
            suspend && cancel == null -> err(t.fn.pos, "cancel-kind", "$what suspends, so a cancellation may end its call: its throws lists CANCEL (DESIGN-E5 2.2)")
            !suspend && cancel != null -> err(cancel.pos, "cancel-kind", "$what does not suspend, so no cancellation ends its call: its throws does not list CANCEL (DESIGN-E5 2.2)")
        }
    }

    /**
     * A Java method as the use-site scope of its class gives it: with its types enhanced, so that its result type can
     * be read (the declared Java member computes it lazily, which the checker phase cannot). Any other function as is.
     */
    private fun enhanced(f: FirNamedFunctionSymbol): List<FirNamedFunctionSymbol> {
        if (f.origin !is FirDeclarationOrigin.Java) return listOf(f)
        val cls = f.callableId.classId?.let(::classSymbol) ?: return listOf(f)
        val out = mutableListOf<FirNamedFunctionSymbol>()
        cls.unsubstitutedScope(session, ScopeSession(), false, null).processFunctionsByName(f.name) { out += it }
        return out.filter { it.valueParameterSymbols.size == f.valueParameterSymbols.size }.ifEmpty { listOf(f) }
    }

    /**
     * `trusted value KNAME(PARAMS)` (DESIGN-E 6.2): a property of a Kotlin function type `(P1, ..., Pn) -> R`, or of a
     * suspend one (DESIGN-E5 2 row 12); each parameter and the result must match ([functionType]).
     */
    private fun trustedValue(t: TrustedDecl) {
        val prop = lookupMember(t.fn.text.split('.'), FirPropertySymbol::class).firstOrNull() ?: return err(t.fn.pos, "unresolved", "no property '${t.fn.text}'")
        bind("trusted value ${t.shortName}", t.pos, prop)
        if (!functionType(t, prop.resolvedReturnType)) return
        trustedValues[t.shortName] = prop
        reviewedValue(t, prop)
    }

    /**
     * `trusted param FUN.PARAM(PARAMS)` (DESIGN-E5 2 row 12, JE9): a function-typed parameter of a function, such as the
     * supplier `callable: suspend () -> T?` an entry takes. Its type must match as a trusted value's does ([functionType]).
     */
    private fun trustedParam(t: TrustedDecl) {
        val path = t.fn.text.split('.')
        val fns = if (path.size < 2) emptyList() else lookupMember(path.dropLast(1), FirNamedFunctionSymbol::class)
        val found = fns.flatMap { f -> f.valueParameterSymbols.filter { it.name.asString() == path.last() }.map { f to it } }
        val (fn, param) =
            found.singleOrNull() ?: return err(
                t.fn.pos,
                if (found.isEmpty()) "unresolved" else "ambiguous",
                "${if (found.isEmpty()) "no" else "${found.size}"} parameter(s) '${path.last()}' of a function '${path.dropLast(1).joinToString(".")}'",
            )
        bind("trusted param ${t.shortName}", t.pos, param)
        if (!functionType(t, param.resolvedReturnType)) return
        trustedParams[t.fn.text] = param
        reviewedParam(t, fn, param)
    }

    /**
     * [type], the Kotlin type of trusted value or param [t], is a function type ([isFunctionClass]) whose parameters
     * and result match those of [t] ([matches], [resultMatches]), and [t] lists CANCEL if it suspends ([cancelKind]).
     * False after an error.
     */
    private fun functionType(
        t: TrustedDecl,
        type: ConeKotlinType,
    ): Boolean {
        val what = "trusted ${t.kind.keyword} ${t.fn.text}"
        val low = type.lowerBoundIfFlexible()
        val args = low.typeArguments.map { it.type }
        if (!isFunctionClass(low.classId) || args.any { it == null }) {
            err(t.fn.pos, "kotlin-type", "$what: '${t.fn.text}' is a ${typeText(low)}, not a Kotlin function type")
            return false
        }
        val params = args.dropLast(1).map { it!! }
        val ok = params.size == t.params.size && params.withIndex().all { (i, p) -> matches(t, i, p) } && resultMatches(t, args.last()!!)
        if (!ok) {
            val want = "(${t.params.joinToString { it.text }}) -> ${t.returns.singleOrNull()?.type?.text ?: "any"}"
            err(t.fn.pos, "kotlin-type", "$what is declared $want, but '${t.fn.text}' is a ${typeText(low)}")
            return false
        }
        cancelKind(t, isSuspendFunctionClass(low.classId))
        return true
    }

    /**
     * DESIGN-E5 (JE9): a trusted param has no body, so its `reviewed` note records the fingerprint of the parameter in
     * its function's declaration, from its first modifier keyword (else its name) to its end.
     */
    private fun reviewedParam(
        t: TrustedDecl,
        fn: FirNamedFunctionSymbol,
        param: FirValueParameterSymbol,
    ) {
        if (t.reviewed == null) return // reported as unreviewed, or not required in a client draft
        val at = t.reviewPos ?: t.pos
        val path = runCatching { session.firProvider.getFirCallableContainerFile(fn) }.getOrNull()?.sourceFile?.path
        val found = path?.let { ReviewedSource.parameters(java.io.File(it)) }.orEmpty().filter { it.function == fn.source?.startOffset && it.name == param.name.asString() }
        val decl = found.singleOrNull() ?: return err(at, "review-source", "trusted param ${t.shortName}: ${found.size} source declaration(s) of parameter ${param.name} of ${fn.callableId.asSingleFqName()}")
        fingerprint(t, "trusted param", decl.reviewedText, "the parameter at ${decl.where}")
    }

    /**
     * DESIGN-E 2.5: a trusted value has no body, so its `reviewed` note records the fingerprint of its declaration, a
     * property or a constructor `val` parameter, from its first modifier keyword (else `val`/`var`) to its end.
     */
    private fun reviewedValue(
        t: TrustedDecl,
        prop: FirPropertySymbol,
    ) {
        if (t.reviewed == null) return // reported as unreviewed, or not required in a client draft
        val at = t.reviewPos ?: t.pos
        val id = prop.callableId ?: return err(at, "review-source", "trusted value ${t.shortName} is a local property")
        val classes = id.className?.pathSegments()?.map { it.asString() }.orEmpty()
        val path = runCatching { session.firProvider.getFirCallableContainerFile(prop) }.getOrNull()?.sourceFile?.path
        val found = path?.let { ReviewedSource.values(java.io.File(it)) }.orEmpty().filter { it.classes == classes && it.name == prop.name.asString() }
        val decl = found.singleOrNull() ?: return err(at, "review-source", "trusted value ${t.shortName}: ${found.size} source declaration(s) of ${id.asSingleFqName()}")
        fingerprint(t, "trusted value", decl.reviewedText, "the declaration at ${decl.where}")
    }

    /** A client operation: a public function of the module class (DESIGN-E 6.1), and its free values (3.6 layer 1). */
    private fun entry(op: OperationDecl) {
        val sel = op.selector as? Selector.Fun ?: return err(op.selector.target.pos, "client-item", "a client operation selects a public function: `fun CLASS.NAME` (DESIGN-E 6.1)")
        val fns = lookupMember(sel.target.text.split('.'), FirNamedFunctionSymbol::class)
        val fn =
            when (fns.size) {
                0 -> return err(sel.target.pos, "unresolved", "no function '${sel.target.text}'")
                1 -> fns.single()
                else -> return err(sel.target.pos, "ambiguous", "'${sel.target.text}' names ${fns.size} overloads")
            }
        if (fn.callableId.classId != module.symbol.classId || fn.resolvedStatus.visibility != Visibilities.Public) {
            return err(sel.target.pos, "client-entry", "fun ${sel.target.text} is not a public function of module class ${module.symbol.classId.asSingleFqName()} (DESIGN-E 6.1)")
        }
        entryOf[op.name.text] = fn
        bind("entry ${op.name.text}", op.pos, fn)
        for (item in op.free) clientFreeValue(op, item, fn)
    }

    /** A free value of a client entry: a parameter, or a path of `val` properties from `this` (an instance value). */
    private fun clientFreeValue(
        op: OperationDecl,
        item: FreeItem,
        fn: FirNamedFunctionSymbol,
    ) {
        val what = "free ${op.name.text}.${item.names.joinToString(", ") { it.text }}"
        val src = item.source
        val path: List<FirCallableSymbol<*>> =
            when (src) {
                is FreeSource.Param -> listOf(fn.valueParameterSymbols.find { it.name.asString() == src.name.text } ?: return err(src.name.pos, "unresolved", "fun ${fn.name} has no parameter '${src.name.text}'"))
                is FreeSource.This -> {
                    var owner: FirRegularClassSymbol? = module.symbol
                    src.name.text.split('.').map { seg ->
                        val prop = owner?.let { members(it, seg, FirPropertySymbol::class).firstOrNull() } ?: return err(src.name.pos, "unresolved", "no property '$seg' in ${owner?.classId?.asSingleFqName() ?: "a value without a class"} (path this.${src.name.text})")
                        if (!prop.isVal) return err(src.name.pos, "free-var", "$what: '$seg' is a var; an instance value is a path of vals (DESIGN-v0.md 2.12)")
                        owner = prop.resolvedReturnType.lowerBoundIfFlexible().classId?.let(::classSymbol)
                        prop
                    }
                }
                else -> return // a sidecar error (ClientChecks)
            }
        val t = path.last().resolvedReturnType
        val id = t.lowerBoundIfFlexible().classId
        val annotation = item.type
        val ok =
            when {
                id == STRING -> annotation != null && stands(annotation.text, t)
                annotation != null -> false
                else -> id == INT || id == LONG || id == BOOLEAN || enums.values.any { it.first.classId == id }
            }
        if (!ok) {
            val fix = if (id == STRING) "a String value names its sidecar type (: Key)" else "a free value is an Int, Long, Boolean or sidecar enum value; only a String takes ': TYPE'"
            return err(item.names[0].pos, "free-type", "$what: '${src.name.text}' is a Kotlin ${typeText(t)}; $fix")
        }
        // The same path, compared as the lowering compares it (ClientLowering: callableId per segment).
        fun ids(p: List<FirCallableSymbol<*>>) = p.map { it.callableId.toString() }
        if (duplicateFree(op, item, ids(path), clientFree[op.name.text].orEmpty().map { it.first to ids(it.second) })) return
        bind(what, item.pos, path.last(), posOf(path.last()))
        clientFree.getOrPut(op.name.text) { mutableListOf() } += item to path
    }

    /**
     * `hole loop KNAME [#N]` (DESIGN-E 6.8, 12.5): the loops of function KNAME of the module class, in source pre-order
     * (outer before inner), are its FirWhileLoop and FirDoWhileLoop nodes, those in its lambdas too. KNAME names the
     * only one, KNAME#N the N-th. Two holes may not name one loop.
     */
    private fun loopHole(h: HoleDecl) {
        val loop = h.loop!!
        val fn = lookupMember(loop.fn.text.split('.'), FirNamedFunctionSymbol::class).singleOrNull() ?: return err(loop.fn.pos, "unresolved", "no single function '${loop.fn.text}'")
        val decl = module.declarations.filterIsInstance<FirNamedFunction>().find { it.symbol == fn } ?: return err(loop.fn.pos, "unresolved", "fun ${loop.fn.text} is not a function of module class ${module.name}")
        val loops = mutableListOf<FirElement>()
        decl.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (element is FirWhileLoop || element is FirDoWhileLoop) loops += element
                    element.acceptChildren(this)
                }
            },
        )
        val what = "hole loop ${loop.label}: fun ${fn.name}"
        val at =
            when {
                loop.ordinal != null -> loops.getOrNull(loop.ordinal - 1) ?: return err(h.pos, "no-loop", "$what has ${loops.size} loop(s), so #${loop.ordinal} names none")
                loops.isEmpty() -> return err(h.pos, "no-loop", "$what has no loop")
                loops.size > 1 -> {
                    val names = loops.indices.map { "${loop.fn.text}#${it + 1}" }
                    val lines = loops.joinToString { positions.of(it.source)?.line?.toString() ?: "?" }
                    return err(h.pos, "ambiguous", "$what has ${loops.size} loops (lines $lines); name one: ${names.dropLast(1).joinToString()} or ${names.last()}")
                }
                else -> loops.single()
            }
        loopHoles.entries.find { it.value === at }?.let { (other, _) ->
            return err(h.pos, "duplicate-decl", "hole loop ${loop.label} names the loop of hole loop ${other.loop!!.label} at ${other.pos}")
        }
        loopHoles[h] = at
        bindings += Binding("hole loop ${loop.label}", h.pos, "loop of fun ${fn.callableId.asSingleFqName()}", positions.of(at.source))
    }

    // ---- symbols ----

    private fun classSymbol(id: ClassId): FirRegularClassSymbol? = session.symbolProvider.getClassLikeSymbolByClassId(id) as? FirRegularClassSymbol

    private fun nested(
        cls: FirRegularClassSymbol,
        name: String,
    ) = classSymbol(cls.classId.createNestedClassId(Name.identifier(name)))

    private fun <T : FirBasedSymbol<*>> members(
        cls: FirRegularClassSymbol,
        name: String,
        kind: KClass<T>,
    ): List<T> =
        cls.declarationSymbols.filter { kind.isInstance(it) && memberName(it) == name }.map {
            @Suppress("UNCHECKED_CAST")
            it as T
        }

    private fun memberName(sym: FirBasedSymbol<*>): String? = (sym as? FirCallableSymbol<*>)?.name?.asString()

    private fun <T : FirCallableSymbol<*>> topLevel(
        name: String,
        kind: KClass<T>,
    ): List<T> =
        session.symbolProvider.getTopLevelCallableSymbols(pkg, Name.identifier(name)).filter { kind.isInstance(it) }.map {
            @Suppress("UNCHECKED_CAST")
            it as T
        }

    /**
     * A short class name: nested in the module object, nested in its outer class, in the module's package, or
     * imported by the module file (DESIGN-B.md 2.2 rule 6).
     */
    private fun lookupClass(path: List<String>): FirRegularClassSymbol? {
        val first =
            listOfNotNull(module.symbol, outer).firstNotNullOfOrNull { nested(it, path[0]) }
                ?: classSymbol(ClassId(pkg, Name.identifier(path[0])))
                ?: imported(path[0])
                ?: return null
        return path.drop(1).fold(first as FirRegularClassSymbol?) { c, n -> c?.let { nested(it, n) } }
    }

    /** The class an explicit (not `*`) import of the module file names [name], under its alias if it has one. */
    private fun imported(name: String): FirRegularClassSymbol? =
        file.imports.filterIsInstance<FirResolvedImport>().filter { !it.isAllUnder }.firstNotNullOfOrNull { import ->
            val simple = import.importedName ?: return@firstNotNullOfOrNull null
            if ((import.aliasName ?: simple).asString() != name) return@firstNotNullOfOrNull null
            classSymbol(import.resolvedParentClassId?.createNestedClassId(simple) ?: ClassId(import.packageFqName, simple))
        }

    /** A short member name: in the module object, its outer class, then the package; `C.m` is member m of class C. */
    private fun <T : FirCallableSymbol<*>> lookupMember(
        path: List<String>,
        kind: KClass<T>,
    ): List<T> {
        if (path.size > 1) return lookupClass(path.dropLast(1))?.let { members(it, path.last(), kind) }.orEmpty()
        return listOfNotNull(module.symbol, outer).map { members(it, path[0], kind) }.firstOrNull { it.isNotEmpty() }
            ?: topLevel(path[0], kind)
    }

    /** A function written as a fully qualified name: package, then classes, then the function. */
    private fun fqnFunctions(path: List<String>): List<FirNamedFunctionSymbol> {
        for (k in path.size - 1 downTo 1) {
            val pkgName = FqName(path.take(k).joinToString("."))
            val rest = path.drop(k)
            val found =
                if (rest.size == 1) {
                    session.symbolProvider.getTopLevelFunctionSymbols(pkgName, Name.identifier(rest[0]))
                } else {
                    classSymbol(ClassId(pkgName, FqName(rest.dropLast(1).joinToString(".")), false))
                        ?.let { members(it, rest.last(), FirNamedFunctionSymbol::class) }
                        .orEmpty()
                }
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun typeText(t: ConeKotlinType): String {
        val low = t.lowerBoundIfFlexible()
        return (low.classId?.asSingleFqName()?.asString() ?: low.toString()) + if (low.isMarkedNullable) "?" else ""
    }

    private fun signature(f: FirNamedFunctionSymbol) = f.valueParameterSymbols.map { typeText(it.resolvedReturnType) }

    // ---- bindings ----

    private fun posOf(sym: FirBasedSymbol<*>): Pos? {
        val source = sym.source ?: return null
        val container =
            when {
                sym is FirValueParameterSymbol || sym is FirPropertySymbol && sym.isLocal -> file
                sym is FirClassLikeSymbol<*> -> session.firProvider.getFirClassifierContainerFileIfAny(sym)
                sym is FirCallableSymbol<*> -> runCatching { session.firProvider.getFirCallableContainerFile(sym) }.getOrNull()
                else -> null
            } ?: return null
        return Positions(container).ofDeclaration(source)
    }

    private fun describe(sym: FirBasedSymbol<*>): String =
        when (sym) {
            is FirRegularClassSymbol -> "class ${sym.classId.asSingleFqName()}"
            is FirPropertySymbol -> if (sym.isLocal) "local ${sym.name}" else "property ${sym.callableId?.asSingleFqName()}"
            is FirValueParameterSymbol -> "param ${sym.name}"
            is FirNamedFunctionSymbol -> "fun ${sym.callableId.asSingleFqName()}(${signature(sym).joinToString()})"
            else -> sym.toString()
        }

    private fun bind(
        what: String,
        at: SPos,
        sym: FirBasedSymbol<*>,
        kotlinPos: Pos? = posOf(sym),
    ) {
        bindings += Binding(what, at, describe(sym), kotlinPos)
    }

    // ---- declarations ----

    private fun cls(c: ClassDecl) {
        val sym = lookupClass(c.kname.text.split('.'))
        if (sym == null) {
            err(c.kname.pos, "unresolved", "no class '${c.kname.text}' in the module object, its outer class, package $pkg or the imports of ${file.name}")
            return
        }
        classes[c.name.text] = sym
        bind("class ${c.name.text}", c.pos, sym)
        c.fields.forEach { f ->
            val prop = members(sym, f.kname.text, FirPropertySymbol::class).firstOrNull()
            if (prop == null) {
                err(f.kname.pos, "missing-kotlin-field", "class ${sym.classId.asSingleFqName()} has no property '${f.kname.text}'")
            } else {
                bind("field ${c.name.text}.${f.name.text}", f.name.pos, prop)
                fields[c.name.text to f.name.text] = prop
                if (sidecar.client) clientField(c, f, prop) else fieldType(c, f, prop)
            }
        }
    }

    /**
     * The Kotlin type of field [f] (DESIGN-v0.md 4.2, FTYPE): a flattened type binds a Kotlin class of one of its
     * models, and that class chooses the model (TrustedModels.fieldModels); Long binds kotlin.Long; a sidecar type binds
     * String. A Semaphore field's chosen model must be declared with `use`, since two models share the type.
     */
    private fun fieldType(
        c: ClassDecl,
        f: FieldDecl,
        prop: FirPropertySymbol,
    ) {
        val t = prop.resolvedReturnType.lowerBoundIfFlexible()
        val models = TrustedModels.fieldModels[f.type.text].orEmpty()
        val expected = models.keys.map(ClassId::fromString).ifEmpty { listOf(if (f.type.text == "Long") LONG else STRING) }
        if (t.classId !in expected || t.isMarkedNullable != f.nullable) {
            val want = expected.joinToString(" or ") { it.asSingleFqName().asString() + if (f.nullable) "?" else "" }
            err(f.kname.pos, "kotlin-type", "field ${f.name.text}: ${f.type.text}${if (f.nullable) "?" else ""} needs a Kotlin $want, but '${f.kname.text}' is ${typeText(t)}")
            return
        }
        val model = models[t.classId!!.asString()] ?: return
        fieldModels[c.name.text to f.name.text] = model
        if (f.type.text == "Semaphore" && sidecar.uses.none { it.model.text == model }) {
            err(f.type.pos, "missing-use", "field ${f.name.text}: '${f.kname.text}' is a ${typeText(t)}, whose trusted model is $model; the sidecar needs `use $model`")
        }
    }

    private fun state(st: StateDecl) {
        val prop = lookupMember(st.kname.text.split('.'), FirPropertySymbol::class).firstOrNull()
        if (prop == null) {
            err(st.kname.pos, "unresolved", "no property '${st.kname.text}' in the module object, its outer class or package $pkg")
            return
        }
        bind("state ${st.name.text}", st.pos, prop)
        states[st.name.text] = prop
        val t = prop.resolvedReturnType.lowerBoundIfFlexible()
        // The key class: the Kotlin class an opaque type binds (DESIGN-B.md 2.2), else String (DESIGN-v0.md 2.13).
        val keyClass = (st.kind as? StateKind.MapOf)?.let { kind -> sidecar.types.find { it.name.text == kind.key.text }?.kclass?.let { ClassId.topLevel(FqName(it.text)) } } ?: STRING
        val ok =
            when (val kind = st.kind) {
                StateKind.Counter -> t.classId == ATOMIC_LONG
                is StateKind.MapOf -> {
                    val args = t.typeArguments.map { it.type?.lowerBoundIfFlexible()?.classId }
                    val value = classes[kind.value.text]?.classId
                    t.classId == CHM && args.size == 2 && args[0] == keyClass && (value == null || args[1] == value)
                }
            }
        if (!ok) {
            val want = if (st.kind == StateKind.Counter) "an AtomicLong" else "a ConcurrentHashMap<${keyClass.asSingleFqName().asString().removePrefix("kotlin.")}, ${(st.kind as StateKind.MapOf).value.text}>"
            val args = t.typeArguments.joinToString { it.type?.let(::typeText) ?: "*" }
            err(st.kname.pos, "kotlin-type", "state ${st.name.text} needs $want, but '${st.kname.text}' is ${typeText(t)}${if (args.isEmpty()) "" else "<$args>"}")
        }
        // DESIGN-B.md 2.1 rule 6: the audit covers the module file for a private field and every source file for an
        // internal one; code outside the sources could reach any other field.
        val visibility = prop.resolvedStatus.visibility
        if (visibility != Visibilities.Private && visibility != Visibilities.Internal) {
            err(st.kname.pos, "state-visibility", "state ${st.name.text}: '${st.kname.text}' is ${visibility.name}; a state field must be private (the module file is audited) or internal (every source file is audited)")
        }
    }

    private fun trustedFun(t: TrustedDecl) {
        if (sidecar.client) return clientTrustedFun(t)
        val path = t.fn.text.split('.')
        val candidates = lookupMember(path, FirNamedFunctionSymbol::class).ifEmpty { fqnFunctions(path) }
        val wanted = t.params.map { it.text }
        val match = candidates.filter { signature(it) == wanted }
        when {
            match.size == 1 -> {
                trusted[t.shortName] = match.single()
                bind("trusted ${t.shortName}", t.pos, match.single())
                freshType(t, match.single())
                reviewed(t, match.single())
                if (t.key) keyFunction(t, match.single())
            }
            candidates.isEmpty() -> err(t.fn.pos, "unresolved", "no function '${t.fn.text}'")
            else -> err(t.fn.pos, "unresolved", "no '${t.fn.text}' takes ($wanted); candidates take ${candidates.map(::signature)}")
        }
    }

    /**
     * B6 (DESIGN-v0.md 8.3 "reviewed 지문"): the `reviewed` note of [t] records the fingerprint of the Kotlin
     * declaration of [fn] from its first modifier keyword (else `fun`) to its end. A function of the compiled sources is read from its file; a library
     * function from its source under [reviewRoot] ([ReviewedSource.library]). A missing fingerprint, a stale one
     * (`stale-review`) and a source that cannot be found are errors; the messages carry the fingerprint of the text now.
     * The unit of a `= unique` generator (G1) also holds the declarations of [ReviewedSource.closure]. A generator that is
     * not a top-level function, or whose unit names a declaration with state that is not private, is `unique-closure`.
     */
    private fun reviewed(
        t: TrustedDecl,
        fn: FirNamedFunctionSymbol,
    ) {
        if (t.reviewed == null) return // reported as unreviewed
        val at = t.reviewPos ?: t.pos
        val id = fn.callableId
        val classes = id.className?.pathSegments()?.map { it.asString() }.orEmpty()
        val source = fn.source
        // DESIGN-E 2.5: a JDK or Kotlin library function has no source here; its reviewed unit is its signature.
        if (source == null && JDK_PACKAGES.any { id.packageName.asString().startsWith(it) }) {
            val text = "${id.asSingleFqName()}(${signature(fn).joinToString()}): ${typeText(fn.resolvedReturnType)}"
            return fingerprint(t, "trusted fun", text, "the library signature $text")
        }
        val found =
            if (source != null) {
                val path = runCatching { session.firProvider.getFirCallableContainerFile(fn) }.getOrNull()?.sourceFile?.path
                val all = path?.let { ReviewedSource.declarations(java.io.File(it)) }.orEmpty()
                listOfNotNull(all.find { it.start == source.startOffset })
            } else if (reviewRoot != null) {
                ReviewedSource.library(reviewRoot, id.packageName.asString(), classes, id.callableName.asString(), fn.valueParameterSymbols.size)
            } else {
                return err(at, "review-source", "trusted fun ${t.shortName} is a library function, and no req-shield root is given to find its source")
            }
        val decl =
            found.singleOrNull() ?: return err(
                at,
                "review-source",
                "trusted fun ${t.shortName}: ${if (found.isEmpty()) "no" else "${found.size}"} source declaration(s) of ${id.asSingleFqName()} with ${fn.valueParameterSymbols.size} parameter(s)" +
                    (reviewRoot?.let { " under $it" } ?: ""),
            )
        if (t.unique == null) return fingerprint(t, "trusted fun", decl.reviewedText, "the declaration at ${decl.where}")
        // G1: a generator keeps its state in private top-level declarations, so its unit holds them and the code that uses them.
        if (decl.classes.isNotEmpty()) {
            return err(at, "unique-closure", "generator ${t.shortName} at ${decl.where} is a member of ${decl.classes.joinToString(".")}: the review covers only state in private top-level declarations. Make it a top-level function")
        }
        val (own, open) = ReviewedSource.closure(decl)
        if (open.isNotEmpty()) {
            return err(at, "unique-closure", "generator ${t.shortName} at ${decl.where} and its reviewed declarations name ${open.joinToString { it.name }}, which can hold state and is not private: code outside the review can change that state, so the review cannot vouch that no call repeats a value")
        }
        val kotlin = (listOf(decl.reviewedText) + own.map { it.reviewedText }).joinToString("\n")
        fingerprint(t, "trusted fun", kotlin, "the declaration at ${decl.where} and the ${own.size} top-level declaration(s) of its file that it names or that use its private state (${own.joinToString { it.name }})")
    }

    /**
     * Compares the fingerprint of the reviewed unit of [t] with the one its note records (B6). The unit is [kotlin], the
     * Kotlin text that [unit] names. Under `review intent` (DESIGN-E 12.4, T-A) it is the contract text of [t] without
     * comments, a newline, then [kotlin]: a changed `throws`, `creates` or `ensures` needs a new review too.
     */
    private fun fingerprint(
        t: TrustedDecl,
        what: String,
        kotlin: String,
        unit: String,
    ) = fingerprint("$what ${t.shortName}", t.contract, t.sha256, t.reviewPos ?: t.pos, kotlin, unit)

    /** [fingerprint] of the declaration [subject] with [contract], whose note records [sha256] at [at]. */
    private fun fingerprint(
        subject: String,
        contract: String,
        sha256: String?,
        at: SPos,
        kotlin: String,
        unit: String,
    ) {
        val now = reviewFingerprint(if (sidecar.reviewIntent) stripComments(contract) + "\n" + kotlin else kotlin)
        val covered = if (sidecar.reviewIntent) "the contract and $unit" else unit
        when (sha256) {
            null -> err(at, "missing-fingerprint", "the reviewed note of $subject has no fingerprint: write sha256 \"$now\" ($covered) after it once a person has read it")
            now -> Unit
            else -> err(at, "stale-review", "$subject changed after its review: the note records sha256 \"$sha256\", $covered now has sha256 \"$now\"; a person must review it again")
        }
    }

    /** `returns fresh C`: the Kotlin function returns C's class; type arguments are ignored (DESIGN-B.md 2.2 rule 5). */
    private fun freshType(
        t: TrustedDecl,
        fn: FirNamedFunctionSymbol,
    ) {
        val cls = t.fresh ?: return
        val want = classes[cls.text] ?: return // the class did not resolve; that error is reported
        val got = fn.resolvedReturnType.lowerBoundIfFlexible()
        if (got.classId != want.classId || got.isMarkedNullable) {
            err(cls.pos, "kotlin-type", "trusted fun ${t.shortName} returns fresh ${cls.text}, a ${want.classId.asSingleFqName()}, but ${t.fn.text} returns ${typeText(got)}")
        }
    }

    // ---- key parts and key functions (DESIGN-v0.md 4.2 "key part") ----

    /**
     * `key part this.P prefix-free`: P is a private property with the default getter, of the module class or its outer
     * class. Only its initializer, and the constructors and init blocks of its class on `this`, may write it. So a key
     * that one object computes twice is the same key. The note's fingerprint covers the contract, the property
     * declaration and the constructors and init blocks that write P, not the code that calls the constructors.
     */
    @OptIn(SymbolInternals::class)
    private fun keyPart(p: KeyPartDecl) {
        val what = "key part this.${p.property.text}"
        val (cls, prop) =
            listOfNotNull(module.symbol, outer).firstNotNullOfOrNull { c -> members(c, p.property.text, FirPropertySymbol::class).firstOrNull()?.let { c to it } }
                ?: return err(p.property.pos, "unresolved", "$what: neither module class ${module.name} nor its outer class has a property '${p.property.text}'")
        bind(what, p.pos, prop)
        // A property without a backing field has a custom getter or a delegate, so the getter test covers it.
        val customGetter = prop.fir.getter.let { it != null && it !is FirDefaultPropertyAccessor }
        if (prop.resolvedStatus.visibility != Visibilities.Private || customGetter) {
            return err(p.property.pos, "key-part", "$what: '${p.property.text}' must be a private property with a backing field and the default getter, so that only its class writes it and each read gives the stored value")
        }
        val writes = keyPartWrites(cls.fir, prop, p)
        keyParts[p.property.text] = prop
        val other = writes.firstOrNull { (writer, write) -> writer is FirConstructor && (write.rValue as? FirLiteralExpression)?.value != "" }
        if ((prop.fir.initializer as? FirLiteralExpression)?.value == "" && other != null) {
            warnings += SidecarError(p.pos, "key-part-empty", "$what: its initializer is \"\", and a constructor writes another value at ${file.name}:${positions.of(other.second.source)?.line}. If an object keeps \"\", the values are not prefix-free, because \"\" is a prefix of every value")
        }
        if (p.reviewed == null) return // under review intent reported as unreviewed
        val path = file.sourceFile?.path ?: return err(p.pos, "review-source", "$what: the module file has no path")
        val classes = cls.classId.relativeClassName.pathSegments().map { it.asString() }
        val decl =
            ReviewedSource.values(java.io.File(path)).singleOrNull { it.classes == classes && it.name == p.property.text }
                ?: return err(p.pos, "review-source", "$what: no single source declaration of '${p.property.text}' in ${file.name}")
        val inits = ReviewedSource.initializers(java.io.File(path))
        val writers = writes.map { it.first }.distinct().map { w -> inits.find { it.start == w.source?.startOffset } ?: return err(p.pos, "review-source", "$what: no source text of a writer in ${file.name}") }
        val kotlin = (listOf(decl.reviewedText) + writers.sortedBy { it.start }.map { it.reviewedText }).joinToString("\n")
        fingerprint(what, p.contract, p.sha256, p.reviewPos ?: p.pos, kotlin, "the declaration at ${decl.where} and the ${writers.size} constructor(s) and init block(s) that write it")
    }

    /**
     * The writes of [prop], the property of key part [p], in [cls], each with the constructor or init block of [cls] it
     * is in. A write elsewhere or on another object, and a reference to [prop], is an error.
     */
    private fun keyPartWrites(
        cls: FirRegularClass,
        prop: FirPropertySymbol,
        p: KeyPartDecl,
    ): List<Pair<FirDeclaration, FirVariableAssignment>> {
        val writes = mutableListOf<Pair<FirDeclaration, FirVariableAssignment>>()
        val bad = mutableListOf<FirElement>()
        // The enclosing functions, init blocks and classes, outermost first.
        val scopes = ArrayDeque<FirElement>()
        cls.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    val scope = element is FirFunction || element is FirAnonymousInitializer || element is FirClass
                    if (scope) scopes.addLast(element)
                    if (element is FirVariableAssignment && (element.lValue as? FirQualifiedAccessExpression)?.calleeReference?.toResolvedCallableSymbol() == prop) {
                        val writer = scopes.last()
                        val own = (writer is FirConstructor || writer is FirAnonymousInitializer) && scopes[scopes.size - 2] === cls
                        if (own && isOwnThis((element.lValue as FirQualifiedAccessExpression).dispatchReceiver, cls.symbol)) writes += writer as FirDeclaration to element else bad += element
                    }
                    if (element is FirCallableReferenceAccess && element.calleeReference.toResolvedCallableSymbol() == prop) bad += element
                    element.acceptChildren(this)
                    if (scope) scopes.removeLast()
                }
            },
        )
        bad.forEach {
            val at = positions.of(it.source)?.let { pos -> "${pos.line}:${pos.col}" }
            err(p.property.pos, "key-part", "key part this.${p.property.text}: ${file.name}:$at writes or refers to '${prop.name}' outside the constructors and init blocks of ${cls.name}, or on another object. Only its initializer, and those on `this`, may write it")
        }
        return writes
    }

    /**
     * The `reads` of key function [t] (DESIGN-v0.md 4.2 "key part"). If the body is one string template or
     * concatenation ([receiverReads]), the properties it reads on `this` must be the `reads` entries (key-reads). The
     * tool does not check a body of another form; the signature covers it. A call of [t] is a key only on the
     * operation's own `this` ([keyAtoms]), so [t] reads the key parts of that object.
     */
    @OptIn(SymbolInternals::class)
    private fun keyFunction(
        t: TrustedDecl,
        fn: FirNamedFunctionSymbol,
    ) {
        val reads = t.reads.map { keyParts[it.text] ?: return } // the key part is missing or wrong; that error is reported
        keyReads[fn] = reads
        val result = (fn.fir.body?.statements?.singleOrNull() as? FirReturnExpression)?.result ?: return
        val inBody = receiverReads(result) ?: return
        if (inBody != reads.toSet()) {
            fun names(ps: Collection<FirPropertySymbol>) = ps.joinToString(prefix = "[", postfix = "]") { "this.${it.name}" }
            err(t.reads.firstOrNull()?.pos ?: t.fn.pos, "key-reads", "key function ${t.shortName} reads ${names(inBody)} in its body, but its 'reads' names ${names(reads)}. Correct the code, or correct 'reads' and let a person review it")
        }
    }

    /**
     * The properties that the string template or concatenation [e] reads on `this`, if its operands are only literals,
     * parameters, `.name` of enum parameters, `const val`s, such reads and nested templates or concatenations; null for
     * another form.
     */
    private fun receiverReads(e: FirExpression): Set<FirPropertySymbol>? {
        val out = mutableSetOf<FirPropertySymbol>()
        for (part in concatenationParts(e) ?: return null) {
            if (part is FirLiteralExpression) continue
            if (concatenationParts(part) != null) {
                out += receiverReads(part) ?: return null
                continue
            }
            val read = part as? FirPropertyAccessExpression ?: return null
            when (val sym = readSymbol(read)) {
                is FirValueParameterSymbol -> Unit
                is FirPropertySymbol ->
                    when {
                        sym.isConst -> Unit
                        sym.unwrapFakeOverrides().callableId == ENUM_NAME && read.explicitReceiver?.let(::parameterRead) != null -> Unit
                        read.dispatchReceiver is FirThisReceiverExpression && read.extensionReceiver == null -> out += sym
                        else -> return null
                    }
                else -> return null
            }
        }
        return out
    }

    // ---- operations ----

    private fun operation(
        op: OperationDecl,
        claimed: MutableMap<FoundAction, String>,
    ) {
        val sel = op.selector
        val target = sel.target
        val found: FoundAction =
            when (sel) {
                is Selector.Fun -> {
                    val fns = lookupMember(target.text.split('.'), FirNamedFunctionSymbol::class)
                    when {
                        fns.isEmpty() -> return err(target.pos, "unresolved", "no function '${target.text}'")
                        fns.size > 1 -> return err(target.pos, "ambiguous", "'${target.text}' names ${fns.size} overloads")
                    }
                    val fn = fns.single()
                    operationFunctions += fn
                    bind("operation ${op.name.text}", op.pos, fn)
                    val fnFile = runCatching { session.firProvider.getFirCallableContainerFile(fn) }.getOrNull()
                    if (fnFile != file) {
                        // Decision 6: v0 translates only operations whose function is in the module's file.
                        val where = fnFile?.sourceFile?.name ?: "a library"
                        unsupported += UnsupportedOperation(op.name.text, target.pos, "fun ${target.text} is declared in $where, outside the module file ${file.name}; v0 translates operations of the module file only", posOf(fn))
                        return
                    }
                    val inFun = computes.filter { it.inFunction?.symbol == fn }
                    if (inFun.size != 1) {
                        // U2: an operation has exactly one action call; otherwise the operation is unsupported.
                        unsupported += UnsupportedOperation(op.name.text, target.pos, "fun ${target.text} has ${inFun.size} action calls ${inFun.map { at(it) }}; an operation has exactly one (DESIGN-v0.md 8.3 U2)", posOf(fn))
                        return
                    }
                    inFun.single()
                }
                is Selector.ComputeIn -> {
                    val cls = lookupClass(target.text.split('.')) ?: return err(target.pos, "unresolved", "no class '${target.text}'")
                    bind("operation ${op.name.text}", op.pos, cls)
                    val inCls = computes.filter { it.inClass?.symbol == cls }
                    if (inCls.size != 1) {
                        return err(target.pos, "ambiguous-selector", "compute in ${target.text} matches ${inCls.size} action calls ${inCls.map { at(it) }}; it must match exactly one")
                    }
                    inCls.single()
                }
            }
        claimed[found]?.let { return err(target.pos, "selector-overlap", "the compute call at ${at(found)} is already the action of operation $it") }
        claimed[found] = op.name.text
        actions[op.name.text] = found.site
        computeOf[op.name.text] = found
        bindings += Binding("action ${op.name.text}", op.pos, "${found.kind.method} call", found.site.pos)
        op.key?.let { key(op, it, found) }
        op.free.forEach { free(op, it, found) }
    }

    /**
     * The key clause of [op] (DESIGN-v0.md 4.2 "key"): the key argument of the action must be the value that the clause
     * names. Without this check, code that uses a wrong key is PROVEN, because the model takes the key as given.
     */
    private fun key(
        op: OperationDecl,
        item: KeyItem,
        found: FoundAction,
    ) {
        val params = found.inFunction?.symbol?.valueParameterSymbols.orEmpty()

        fun param(n: SidecarName) = params.find { it.name.asString() == n.text }.also { if (it == null) err(n.pos, "unresolved", "fun ${found.site.inFunction} has no parameter '${n.text}'") }
        val matches =
            when (val src = item.source) {
                is KeySource.Param -> parameterRead(found.key) == (param(src.name) ?: return)
                is KeySource.Local -> isIterated(found.key)
                is KeySource.Call -> {
                    val fn = trusted[src.fn.text] ?: return // the key function did not resolve; that error is reported
                    val reads = keyReads[fn] ?: return // a key part of its `reads` did not resolve; that error is reported
                    val want =
                        src.args.map { a ->
                            when (a) {
                                is KeyArg.Param -> param(a.name) ?: return
                                is KeyArg.This -> keyParts[a.name.text] ?: return // that error is reported
                            }
                        }
                    keyAtoms(found.key, fn, reads, found.inClass?.symbol) == want
                }
            }
        val code = origin(found.key)
        val at = positions.of(code.source)?.let { "${it.line}:${it.col}" }
        if (!matches) {
            err(item.pos, "key-mismatch", "the action of ${op.name.text} uses the key `${sourceText(code)}` (${file.name}:$at), but the key clause says `${item.text}`. Correct the code, or correct the clause and let a person review it")
            return
        }
        bindings += Binding("key ${op.name.text}", item.pos, sourceText(code), positions.of(code.source))
    }

    private fun at(c: FoundAction) = "${c.site.pos.line}:${c.site.pos.col}"

    private fun free(
        op: OperationDecl,
        item: FreeItem,
        found: FoundAction,
    ) {
        val what = "free ${op.name.text}.${item.names.joinToString(", ") { it.text }}"
        val src = item.source
        val name = src.name.text
        when (src) {
            is FreeSource.Local -> {
                // The innermost visible declaration is the one the Kotlin code reads.
                val local = visibleLocals(found).lastOrNull { it.name.asString() == name }
                if (local == null) err(src.name.pos, "unresolved", "no local '$name' is visible at the compute call at ${at(found)}") else freeBinding(op, item, local.symbol, what)
            }
            is FreeSource.Param -> {
                val param = found.scopes.asReversed().flatMap { it.valueParameters }.firstOrNull { it.name.asString() == name }
                if (param == null) err(src.name.pos, "unresolved", "no parameter '$name' encloses the compute call at ${at(found)}") else freeBinding(op, item, param.symbol, what)
            }
            is FreeSource.This -> {
                val cls = found.inClass?.symbol
                val prop = cls?.let { members(it, name, FirPropertySymbol::class).firstOrNull() }
                if (prop == null) err(src.name.pos, "unresolved", "class ${cls?.classId?.asSingleFqName()} has no property '$name'") else freeBinding(op, item, prop, what)
            }
            is FreeSource.Call -> {
                val fn = trusted[name] ?: return // the trusted function did not resolve; that error is reported
                // DESIGN-B.md 5.3 rule 6: the names bind the first call of the operation; without a call they are
                // parameters the code does not use (INFO, reported by the lowering).
                val call = callsIn(operationScope(op, found), fn).firstOrNull()
                if (call != null && duplicateFree(op, item, call, freeOf[op.name.text].orEmpty().map { it.first to it.second })) return
                bind(what, item.pos, fn, call?.let { positions.of(it.source) } ?: posOf(fn))
                if (call != null) freeOf.getOrPut(op.name.text) { mutableListOf() } += item to call
            }
            is FreeSource.Read -> {
                // DESIGN-v0.md 2.12 rule 8: the property is one whose read the lowering turns into a free value.
                val prop = lookupMember(name.split('.'), FirPropertySymbol::class).firstOrNull()
                when {
                    prop == null -> err(src.name.pos, "unresolved", "no property '$name' in the module object, its outer class, package $pkg or the imports of ${file.name}")
                    !outsideProperty(prop, module.symbol.classId) ->
                        err(src.name.pos, "free-read", "$what: ${describe(prop)} is not a free value when read; a read names an Int, Long or Boolean property of another object or file, with no custom getter (DESIGN-v0.md 2.12 rules 6, 8)")
                    // An instance property, such as one of the outer class, is a field of some object, not an outside read.
                    prop.callableId?.classId?.let { classSymbol(it)?.classKind != ClassKind.OBJECT } == true ->
                        err(src.name.pos, "free-read", "$what: ${describe(prop)} is a property of a class instance; a read names a property of an object or a top-level property (DESIGN-v0.md 2.12 rule 8)")
                    else -> freeBinding(op, item, prop, what)
                }
            }
        }
    }

    private fun freeBinding(
        op: OperationDecl,
        item: FreeItem,
        sym: FirCallableSymbol<*>,
        what: String,
    ) {
        if (duplicateFree(op, item, sym, freeOf[op.name.text].orEmpty().map { it.first to it.second })) return
        bind(what, item.pos, sym)
        freeOf.getOrPut(op.name.text) { mutableListOf() } += item to sym
        freeType(item, sym)
    }

    /**
     * JG4 B1 (DESIGN-C.md 10.16): two free items of one operation may not bind one value. Each name of a clause would
     * then be the same value, and today such a sidecar resolves and fails later with no pointer to the free line.
     * [bound] holds the items of [op] bound so far with their targets. True if [item] repeats one; the error is reported.
     */
    private fun duplicateFree(
        op: OperationDecl,
        item: FreeItem,
        target: Any,
        bound: List<Pair<FreeItem, Any>>,
    ): Boolean {
        val first = bound.find { it.second == target }?.first ?: return false
        fun names(i: FreeItem) = "free ${op.name.text}.${i.names.joinToString(", ") { it.text }}"
        err(item.names[0].pos, "free-duplicate", "${names(item)} binds the value that ${names(first)} binds (${first.source.name.text}); each free item of an operation names its own value")
        return true
    }

    /**
     * DESIGN-v0.md 4.2 restriction 4: a free value whose Kotlin type is String or String? names its abstract type,
     * and no other free value does. The lowering adds the type to the 2.13 inference as a fixed point.
     */
    private fun freeType(
        item: FreeItem,
        sym: FirCallableSymbol<*>,
    ) {
        val t = sym.resolvedReturnType.lowerBoundIfFlexible()
        val name = item.names[0]
        val annotation = item.type
        val kotlin = "'${item.source.name.text}' is a Kotlin ${typeText(t)}"
        if (t.classId == STRING && annotation == null) {
            val fix = sidecar.types.joinToString(" or ") { ": ${it.name.text}" }.ifEmpty { "a sidecar type" }
            err(name.pos, "free-type", "free ${name.text}: $kotlin, so it needs an abstract type; add $fix to free ${name.text}")
        } else if (t.classId != STRING && annotation != null) {
            err(annotation.pos, "free-type", "free ${name.text}: $kotlin, not a String; only a String free value takes an abstract type, so remove ': ${annotation.text}'")
        }
    }

    /** Local properties declared before [found]'s call in the blocks that enclose it, outermost first. */
    private fun visibleLocals(found: FoundAction): List<FirProperty> {
        val outermost = found.scopes.firstOrNull() ?: return emptyList()
        val blocks = ArrayDeque<MutableList<FirProperty>>()
        var visible: List<FirProperty>? = null
        outermost.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (visible == null) element.acceptChildren(this)
                }

                override fun visitBlock(block: FirBlock) {
                    blocks.addLast(mutableListOf())
                    visitElement(block)
                    blocks.removeLast()
                }

                override fun visitProperty(property: FirProperty) {
                    visitElement(property)
                    if (property.isLocal) blocks.lastOrNull()?.add(property)
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    if (functionCall === found.call) visible = blocks.flatten() else visitElement(functionCall)
                }
            },
        )
        return visible.orEmpty()
    }

    /** Where an operation's calls are: the function of a `fun` operation, else the action's lambda. */
    private fun operationScope(
        op: OperationDecl,
        found: FoundAction,
    ): FirElement? = if (op.selector is Selector.Fun) found.inFunction else found.lambda

    /** The calls of [fn] in [scope], in source order. */
    private fun callsIn(
        scope: FirElement?,
        fn: FirNamedFunctionSymbol,
    ): List<FirFunctionCall> {
        val calls = mutableListOf<FirFunctionCall>()
        scope?.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) = element.acceptChildren(this)

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    if (functionCall.calleeReference.toResolvedCallableSymbol()?.unwrapSubstitutionOverrides() == fn) calls += functionCall
                    functionCall.acceptChildren(this)
                }
            },
        )
        return calls
    }
}
