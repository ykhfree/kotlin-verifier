package kv.lower

import kv.frontend.FoundAction
import kv.frontend.MapCall
import kv.frontend.keyAtoms
import kv.kvir.ActionKind
import kv.kvir.Computed
import kv.kvir.Elvis
import kv.kvir.Fast
import kv.kvir.Fresh
import kv.kvir.Generate
import kv.kvir.ModuleKind
import kv.kvir.NullLit
import kv.kvir.RacyGet
import kv.kvir.Raise
import kv.kvir.Return
import kv.kvir.RunAction
import kv.kvir.walk
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import java.util.Collections
import kv.kvir.Action
import kv.kvir.ActionKey
import kv.kvir.And
import kv.kvir.Arith
import kv.kvir.ArithOp
import kv.kvir.Assign
import kv.kvir.BoolLit
import kv.kvir.Captured
import kv.kvir.Cell
import kv.kvir.Cmp
import kv.kvir.CmpOp
import kv.kvir.Diagnostic
import kv.kvir.DiagnosticKind
import kv.kvir.Exit
import kv.kvir.ExitResult
import kv.kvir.Expr
import kv.kvir.FieldRead
import kv.kvir.FieldTarget
import kv.kvir.FieldWrite
import kv.kvir.FreeValue
import kv.kvir.If
import kv.kvir.InstanceVal
import kv.kvir.IntLit
import kv.kvir.KType
import kv.kvir.Let
import kv.kvir.Local
import kv.kvir.MapVar
import kv.kvir.ModelOp
import kv.kvir.New
import kv.kvir.Nondet
import kv.kvir.NondetCall
import kv.kvir.Not
import kv.kvir.ObjClass
import kv.kvir.Or
import kv.kvir.OutsideRead
import kv.kvir.Pos
import kv.kvir.RacyRead
import kv.kvir.Reservation
import kv.kvir.Reserve
import kv.kvir.Ite
import kv.kvir.StateTarget
import kv.kvir.Status
import kv.kvir.Stmt
import kv.kvir.TokenOf
import kv.kvir.Unsupported
import kv.kvir.Var
import kv.model.Entry
import kv.model.Returns
import kv.model.Role
import kv.model.TrustedModels
import kv.sidecar.FreeSource
import kv.sidecar.KeySource
import kv.sidecar.OperationDecl
import kv.sidecar.Selector
import kv.sidecar.TrustedDecl
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.contracts.description.LogicOperationKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertyAccessor
import org.jetbrains.kotlin.fir.declarations.utils.isConst
import org.jetbrains.kotlin.fir.declarations.utils.isInterface
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirBooleanOperatorExpression
import org.jetbrains.kotlin.fir.expressions.FirCheckNotNullCall
import org.jetbrains.kotlin.fir.expressions.FirCheckedSafeCallSubject
import org.jetbrains.kotlin.fir.expressions.FirComparisonExpression
import org.jetbrains.kotlin.fir.expressions.FirDoWhileLoop
import org.jetbrains.kotlin.fir.expressions.impl.FirElseIfTrueCondition
import org.jetbrains.kotlin.fir.expressions.FirElvisExpression
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSafeCallExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirStatement
import org.jetbrains.kotlin.fir.expressions.FirStringConcatenationCall
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWhileLoop
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.lowerBoundIfFlexible
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.types.ConstantValueKind
import java.util.IdentityHashMap

/** One lowered action, with the operation parts that come from the same function. */
internal class Lowered(
    val action: Action,
    val cells: List<Cell>,
    /** The sidecar result, with its type; null without one or after an unsupported construct. */
    val result: Local?,
    /** The operation section (DESIGN-B.md 2.6); `run action; return` for an object module or a stray action. */
    val body: List<Stmt>,
    /** Declarations whose values the action reads as free values (its key variable included). */
    val freeSources: Set<FirBasedSymbol<*>>,
    /** Cells of the operation. */
    val cellSymbols: Set<FirBasedSymbol<*>>,
    /** Module-file functions the action inlined. */
    val helpers: Set<FirNamedFunction>,
    /** The action's inputs, each with the FIR element its value comes from ([checkInputs]). */
    val inputs: List<Pair<String, FirElement>>,
    /** The operation's reserve step (DESIGN-D.md 6.2); null without one. */
    val reserve: Reserve? = null,
    /** G3: the operation's fast path (DESIGN-v0.md 2.15); null without one. */
    val fast: Fast? = null,
)

/** A Kotlin position for a report: `File.kt:line:col`. */
internal fun where(p: Pos) = "${p.file.substringAfterLast('/')}:${p.line}:${p.col}"

/** The UNSUPPORTED diagnostic of [u] in action [action] (DESIGN-v0.md 1.5). */
internal fun unsupportedDiagnostic(
    u: Unsupported,
    action: String,
) = Diagnostic("U${u.pos.line}_${u.pos.col}", DiagnosticKind.UNSUPPORTED, "UNSUPPORTED ${u.what} in action $action at ${where(u.pos)}: ${u.reason}", u.pos)

/** The value classes of an outside property that a read turns into a free value ([outsideProperty]). */
private val SCALAR_CLASSES = setOf("kotlin/Int", "kotlin/Long", "kotlin/Boolean")

/**
 * True if [sym] is a property of another object or a top-level property, with an Int, Long or Boolean value
 * (DESIGN-v0.md 2.12 rule 6), read through its backing field: no custom getter, no delegate, no extension receiver.
 * The properties of [moduleClass] stay out: a forgotten `state` line must not turn into an arbitrary value.
 * The lowering and the resolver of `free NAME = read P` (rule 8) both use it.
 */
@OptIn(SymbolInternals::class)
internal fun outsideProperty(
    sym: FirPropertySymbol,
    moduleClass: ClassId,
): Boolean {
    if (sym.isLocal || sym.callableId?.classId == moduleClass) return false
    // A custom getter runs unaudited code inside the action. A delegated or extension property has one too.
    if (sym.fir.getter.let { it != null && it !is FirDefaultPropertyAccessor }) return false
    val type = sym.resolvedReturnType
    return !type.isMarkedNullable && type.classId?.asString() in SCALAR_CLASSES
}

/** How the statements of a block end: no path exits, every path exits, one branch of its last `if` exits, or other. */
private enum class Exits { NONE, ALL, SPLIT, MIXED }

private val OPERATOR_SYMBOLS = mapOf("times" to "*", "div" to "/", "rem" to "%", "inc" to "++", "dec" to "--", "unaryMinus" to "unary -", "shl" to "shl", "shr" to "shr", "ushr" to "ushr", "and" to "and", "or" to "or", "xor" to "xor")

/**
 * Lowers one map action call to a KVIR action (DESIGN-v0.md 2.2-2.11, DESIGN-B.md 2.3, 2.5, 2.7, 5.3) and, for a
 * `fun` operation of an instance module, the operation section around it (DESIGN-B.md 2.6). [op] is the sidecar
 * operation that selects it; null for a stray action. Every construct the model does not cover becomes an
 * Unsupported statement with its Kotlin position, and lowering goes on to collect all of them (1.5). An unsupported
 * action is never emitted (W12), so its body keeps only the Unsupported statements, in the order lowering found them.
 * [reserveSite] is the operation's reserve step (DESIGN-D.md 6.3), whose val the action reads as an exact value.
 */
internal class ActionLowering(
    private val ctx: ModuleContext,
    private val found: FoundAction,
    private val op: OperationDecl?,
    private val id: String,
    private val map: MapVar,
    private val reserveSite: ReserveSite? = null,
) {
    private val call = found.call
    private val lambda = found.lambda
    private val problems = mutableListOf<Unsupported>()
    private val translated = mutableSetOf<Int>()
    private val names = mutableSetOf<String>()
    private val nameOwners = mutableMapOf<String, FirBasedSymbol<*>>()
    private val locals = IdentityHashMap<FirBasedSymbol<*>, Local>()
    private val free = LinkedHashMap<Any, FreeValue>()
    private val freeSources = mutableSetOf<FirBasedSymbol<*>>()
    private val cells = LinkedHashMap<FirBasedSymbol<*>, Cell>()

    /** The cell each helper parameter names while the helper is inlined (DESIGN-v0.md 2.5 rule 7), by parameter. */
    private val cellParams = IdentityHashMap<FirBasedSymbol<*>, FirPropertySymbol>()
    private val helpers = mutableSetOf<FirNamedFunction>()
    private val inlining = ArrayDeque<FirNamedFunctionSymbol>()
    private val reportedSlots = mutableSetOf<Any>()
    private var out = mutableListOf<Stmt>()
    private val at = ctx.posOf(call)

    /** The action kind; `m[k] = v` is a put, and getOrPut runs a putIfAbsent action (DESIGN-B.md 2.3, 2.5). */
    private val kind =
        when (found.kind) {
            MapCall.COMPUTE -> ActionKind.COMPUTE
            MapCall.COMPUTE_IF_ABSENT -> ActionKind.COMPUTE_IF_ABSENT
            MapCall.PUT_IF_ABSENT, MapCall.GET_OR_PUT -> ActionKind.PUT_IF_ABSENT
            MapCall.PUT, MapCall.SET -> ActionKind.PUT
            MapCall.REMOVE -> ActionKind.REMOVE
        }

    /** True while the operation section is lowered (DESIGN-B.md 2.6), false inside the action. */
    private var section = false

    /** True if the action ran earlier on the path being lowered (DESIGN-B.md 2.4 rule 3, W16). */
    private var ran = false

    /** What the section found at the action call: the action body, the value and the out local. */
    private var actionBody: List<Stmt>? = null
    private var actionValue: Expr? = null
    private var actionOut: Local? = null

    /** The statements of the operation function the section lowers (DESIGN-B.md 2.6); see [relevance]. */
    private var relevant: Set<FirElement> = emptySet()

    /** Sidecar names of this operation's free values, by the Kotlin declaration or call they name. */
    private val named: List<Pair<kv.sidecar.FreeItem, Any>> = op?.let { ctx.resolver.freeOf[it.name.text] }.orEmpty()

    // ---- bookkeeping ----

    private fun mark(e: FirElement?) {
        e?.let { ctx.index.id(it) }?.let { translated += it }
    }

    /** Marks [e] and the nodes below it, except those of the action's key argument, which the ledger holds (W14). */
    private fun markAll(e: FirElement?) {
        e?.let { translated += ctx.index.subtree(it) - keyArgNodes }
    }

    private val keyArgNodes: Set<Int> by lazy { call.arguments.firstOrNull()?.let { ctx.index.subtree(it).toSet() }.orEmpty() }

    /**
     * Reports [e] as an unsupported construct (DESIGN-v0.md 1.5) and marks its nodes as handled by the action, unless
     * [e] is outside the action ([inAction] false). Returns null, the value of an unsupported expression.
     */
    private fun unsupported(
        what: String,
        reason: String,
        e: FirElement,
        inAction: Boolean = true,
    ): Nothing? {
        if (inAction) markAll(e)
        val pos = ctx.posOf(e)
        if (problems.none { it.what == what && it.pos == pos }) problems += Unsupported(what, reason, pos)
        return null
    }

    private fun collect(f: () -> Unit): List<Stmt> {
        val saved = out
        out = mutableListOf()
        f()
        return out.also { out = saved }
    }

    /** A fresh action-unique name: [base], or [base] with suffix b, c, ... when an inlined helper repeats it. */
    private fun fresh(base: String): String {
        var name = base
        var suffix = 'b'
        while (!names.add(name)) name = base + suffix++
        return name
    }

    /**
     * The local for Kotlin declaration [sym]: `<name>__<line>`, or `<name>__<line>_<col>` if another declaration has
     * that name. Reads of [sym] then read the local, unless it is a cell ([variable] false), which is read by `get`.
     */
    private fun declare(
        sym: FirBasedSymbol<*>,
        name: String,
        type: KType,
        pos: Pos,
        variable: Boolean = true,
    ): Local {
        var base = "${name}__${pos.line}"
        if (nameOwners[base]?.let { it != sym } == true) base += "_${pos.col}"
        nameOwners.putIfAbsent(base, sym)
        return Local(fresh(base), type, pos).also { if (variable) locals[sym] = it }
    }

    private fun temp(
        prefix: String,
        type: KType,
        pos: Pos,
    ) = Local(fresh("${prefix}_${pos.line}_${pos.col}"), type, pos)

    // ---- types ----

    /** The KVIR type of Kotlin type [t]; [slot] is the abstraction slot of a String value. Null if unsupported. */
    private fun ktype(
        t: ConeKotlinType,
        slot: Any?,
        e: FirElement,
        inAction: Boolean = true,
    ): KType? {
        val low = t.lowerBoundIfFlexible()
        val nullable = low.isMarkedNullable
        return when (val id = low.classId?.asString()) {
            "kotlin/Long", "kotlin/Int", "kotlin/Boolean" ->
                when {
                    nullable -> unsupported("nullable ${id.removePrefix("kotlin/")}", "v0 models Long, Int and Boolean values without null", e, inAction)
                    id == "kotlin/Boolean" -> KType.BoolT
                    else -> KType.IntT
                }
            "kotlin/String" -> abstraction(slot, nullable, e, inAction)
            else ->
                ctx.absOfType(low) ?: ctx.classOfType(low)?.let { KType.RefT(it.name, nullable) }
                    ?: unsupported("value of type ${low.classId?.asFqNameString() ?: low}", "the type is not part of the model", e, inAction)
        }
    }

    /** The abstract type of a String value in [slot]'s class (DESIGN-v0.md 2.13 rule 3). */
    private fun abstraction(
        slot: Any?,
        nullable: Boolean,
        e: FirElement,
        inAction: Boolean = true,
    ): KType? {
        val types = slot?.let { ctx.abstraction.types(it) }.orEmpty()
        if (types.size == 1) return KType.Abs(types.keys.single(), nullable)
        val root = slot?.let { ctx.abstraction.find(it) }
        if (root != null && !reportedSlots.add(root)) return null
        if (types.isEmpty()) return unsupported("String value", "String value with unknown abstraction: no compute key, template or sidecar field fixes it as Key or Token", e, inAction)
        val where = types.entries.joinToString { (t, p) -> "$t at ${p.line}:${p.col}" }
        return unsupported("String abstraction", "String used as both ${types.keys.sorted().joinToString(" and ")} ($where)", e, inAction)
    }

    // ---- the action ----

    private lateinit var key: FreeValue
    private lateinit var entry: Local

    fun run(): Lowered {
        mark(call)
        markAll(found.receiver)
        key = keyValue(found.key)
        names += "k"
        val local = found.scopes.find { it is FirNamedFunction && it.visibility == Visibilities.Local }
        if (local != null) {
            // Decision 5: a compute inside a local function is out of v0 scope; it is reported, never dropped.
            // Reported at the call without marking it: its key argument belongs to the ledger.
            unsupported("compute in local function ${(local as FirNamedFunction).name}", "v0 does not translate a compute call inside a local function", call, inAction = false)
        }
        // compute names the entry after its lambda parameter; the other kinds have a current value cur_<line>_<col> (DESIGN-B.md 5.4).
        entry = if (kind == ActionKind.COMPUTE) Local("entry__${at.line}", KType.RefT(map.valueClass, true), at) else temp("cur", KType.RefT(map.valueClass, true), at)
        val fn = found.inFunction
        val result: Local?
        val opBody: List<Stmt>
        val body: List<Stmt>
        var fast: Fast? = null
        if (ctx.kind == ModuleKind.INSTANCE && op?.selector is Selector.Fun && fn != null) {
            // DESIGN-B.md 2.6: the section is lowered in source order; the action where its call is.
            result = sectionResult(fn)
            opBody = keepRaises(section(fn), pending = false).first
            body = actionBody ?: emptyList()
            if (actionBody == null && problems.isEmpty()) unsupported("operation ${op.name.text}", "the operation section never reaches its action call", call, inAction = false)
        } else {
            body = actionBody()
            actionValue = actionValueOutside()
            val scope = operationScope()
            val site = fastSite(scope)
            // After a fast path that breaks the shape, the action is unsupported: its returns need no second report.
            val r = if (site is FastRejected) null else operationResult(scope, (site as? FastSite)?.ret)
            result = r?.first
            opBody = listOf(RunAction(at), Return(r?.second, r?.second?.pos ?: at))
            // An early return without its fast path would be dropped: a fast path without a translation is unsupported.
            fast = (site as? FastSite)?.let { lowerFast(it, r?.first?.type) ?: unsupported("fast path", "a part of the fast path has no translation", it.statements.last(), inAction = false) }
        }
        namedFreeValues()
        // DESIGN-D.md 6.2: the reserved val is a parameter of the action method even if nothing reads it.
        val reserved = reserveSite?.let { reservedValue(it, it.decl, inAction = false) }
        if (problems.isNotEmpty()) {
            markAll(lambda)
            // The lambda's conversion nodes, if the lowering never reached the action.
            call.arguments.getOrNull(1)?.let(::mark)
            lambda?.let { ctx.index.parent(it)?.let(::mark) }
            helpers.forEach(::markAll)
        }
        val diagnostics = problems.map { unsupportedDiagnostic(it, id) }
        val freeValues = free.values.sortedBy { fv -> named.indexOfFirst { (item, _) -> fv.sidecarName in item.names.map { it.text } }.let { if (it < 0) Int.MAX_VALUE else it } }
        val ok = problems.isEmpty()
        val action =
            Action(
                id = id,
                pos = at,
                map = map,
                key = key,
                entry = entry,
                free = freeValues,
                // A throwing call leaves an `if (flag) raise` that more statements follow; they move into its else.
                body = if (!ok) problems.toList() else if (body.walk().any { it is Raise }) normalize(body) else body,
                commit = emptyList(),
                status = if (ok) Status.Supported else Status.Unsupported(diagnostics),
                translated = translated,
                kind = kind,
                value = actionValue.takeIf { ok },
                out = actionOut.takeIf { ok },
            )
        // After an unsupported construct the section is not emitted (W12): it keeps the plain shape.
        val section = if (ok) normalize(opBody) else listOf(RunAction(at), Return(null, at))
        val reserve = reserveSite?.let { site -> reserved?.let { reserve(site, it) } }
        return Lowered(action, cells.values.toList(), result.takeIf { ok }, section, freeSources, cells.keys, helpers, inputs(), reserve, fast.takeIf { ok })
    }

    /**
     * The reserve step of [site] (DESIGN-D.md 6.2) with its reserved val [local]. It translates the val's declaration
     * and, for a helper call, the helper (W14); its increment gets an ASSUMPTION (W13).
     */
    private fun reserve(
        site: ReserveSite,
        local: Local,
    ): Reserve {
        val nodes = ctx.index.subtree(site.decl) + site.helper?.let { ctx.index.subtree(it) }.orEmpty()
        val pos = ctx.posOf(site.increment)
        return Reserve(local, site.counter, pos, site.template?.let(ctx::posOf), ctx.assumption(site.increment), nodes.toSet(), sourceText(site.increment))
    }

    // ---- G3: the fast path (DESIGN-v0.md 2.15) ----

    /** The value of each FIR element that the fast path lowered first: its one field read. [expr] returns it. */
    private val preset = IdentityHashMap<FirElement, Expr>()

    /**
     * The fast path of a `fun` operation of an object module, found in [scope]; null without the `use` line, without an
     * early return, or after a report (the action is then unsupported).
     */
    private fun fastSite(scope: FirFunction?): FastFound? {
        if (TrustedModels.LINEARIZABLE_GET !in ctx.uses || scope == null) return null
        return when (val f = findFastPath(ctx, scope, call, map)) {
            is FastRejected -> f.also { unsupported("fast path", it.reason, it.at, inAction = false) }
            else -> f
        }
    }

    /**
     * The KVIR of [site]: the get of the read key, then `if (v != null) { let x := v.f; if (c) return L }`. The early
     * return gives the literal as a value of the result type [resultType]. The key argument stays in the ledger, as
     * the action's does; every other node of the fast path is translated. The shape rule is checked on the result
     * ([fastPathViolations]). Null after a report.
     */
    private fun lowerFast(
        site: FastSite,
        resultType: KType?,
    ): Fast? {
        val keyArg = site.get.arguments.single()
        val pos = ctx.posOf(site.statements.last())
        val readKey = if (sameKey(keyArg)) null else temp("key", map.key, ctx.posOf(keyArg))
        mark(site.get)
        val get = collect { racyGet(site.get, map, Var(readKey ?: key.local, ctx.posOf(keyArg))) }.singleOrNull() as? RacyGet ?: return null
        locals[site.binder] = get.v
        val test = site.nullTest?.let { expr(it) ?: return null } ?: Cmp(CmpOp.NE, Var(get.v, pos), NullLit(get.v.type, pos), pos)
        val value =
            when {
                op?.result == null -> null
                resultType == null -> return null
                else -> ctx.literal(site.lit, resultType, ctx.posOf(site.lit)) ?: return unsupported("fast path", "the early return gives ${sourceText(site.lit)}, which is not a $resultType (item 4)", site.lit, inAction = false)
            }
        var ok = true
        val then =
            collect {
                site.fieldRead?.let { r ->
                    val read = read(r) as? FieldRead ?: return@collect run { ok = false }
                    val x = temp(read.field.name, read.field.type, read.pos)
                    out += Let(x, read, false, read.pos)
                    preset[r] = Var(x, read.pos)
                }
                // Without a condition, the leaf tests `true`: the null test alone takes the early return.
                val c = site.cond?.let { expr(it) ?: return@collect run { ok = false } } ?: BoolLit(true, ctx.posOf(site.ret))
                out += If(c, listOf(Return(value, ctx.posOf(site.ret))), emptyList(), c.pos)
            }
        if (!ok) return null
        val keyNodes = ctx.index.subtree(keyArg).toSet()
        site.statements.forEach { translated += ctx.index.subtree(it) - keyNodes }
        return Fast(get, listOf(If(test, then, emptyList(), pos)), readKey, pos)
    }

    /**
     * The read key rule (DESIGN-v0.md 2.15): the get reads the action key k if [e] reads the same immutable local or
     * parameter as the action's key argument, or calls the key function of the key clause with the same atoms.
     */
    private fun sameKey(e: FirExpression): Boolean {
        fun immutable(x: FirExpression?) = (unwrap(x) as? FirPropertyAccessExpression)?.let { ctx.calleeOf(it) }?.takeIf { s -> s is FirValueParameterSymbol || s is FirPropertySymbol && s.isLocal && s.isVal }
        val local = immutable(found.key)
        if (local != null && local == immutable(e)) return true
        val fn = (op?.key?.source as? KeySource.Call)?.let { ctx.resolver.trusted[it.fn.text] } ?: return false
        val reads = ctx.resolver.keyReads[fn] ?: return false
        val own = found.inClass?.symbol
        // The resolver checked that the action key has the atoms of the clause, so they are not null.
        return keyAtoms(e, fn, reads, own) == keyAtoms(found.key, fn, reads, own)
    }

    /**
     * The free value of the reserved val of [site] (DESIGN-D.md 6.2), made on first read [e]: `<name>__<line>`, of the
     * type the step gives it. A template token must have that type wherever the code uses it (DESIGN-v0.md 2.13).
     * Null after a report.
     */
    private fun reservedValue(
        site: ReserveSite,
        e: FirElement,
        inAction: Boolean,
    ): Local? {
        val sym = site.decl.symbol
        free[sym]?.let { return it.local }
        if (site.templateType != null && abstraction(sym, false, e, inAction) == null) return null
        val pos = ctx.posOf(site.decl)
        val name = site.decl.name.asString()
        val local = Local(fresh("${name}__${pos.line}"), site.type, pos)
        free[sym] = FreeValue(local, Reservation(ctx.posOf(site.increment)), null, name)
        freeSources += sym
        return local
    }

    /**
     * The inputs of the action, each with the FIR element its value comes from: the key argument, each free value
     * (its declaration, or the expression an unmodeled value comes from), each cell, and the operation result (the
     * returns of the operation function or of its Mono.fromCallable lambda).
     */
    private fun inputs(): List<Pair<String, FirElement>> =
        buildList {
            call.arguments.firstOrNull()?.let { add("key ${key.kotlin}" to it) }
            for ((source, fv) in free) {
                val origin = (source as? FirBasedSymbol<*>)?.let { ctx.declarationOf(it) } ?: source as? FirExpression ?: continue
                add(fv.kotlin to origin)
            }
            cells.keys.forEach { sym -> ctx.declarationOf(sym)?.let { add(nameOf(sym) to it) } }
            val fn = found.inFunction
            if (op?.result != null && fn != null) {
                ctx.index.subtree(fn).map { ctx.index.nodes[it] }.filterIsInstance<FirReturnExpression>().filter { it.target.labeledElement in found.scopes }.forEach {
                    add("result ${sourceText(it.result)}" to it)
                }
            }
        }

    /**
     * The action body (DESIGN-v0.md 2.4, DESIGN-B.md 5.3 rule 3): compute's and computeIfAbsent's lambda in result
     * position; nothing for the other kinds, whose effect the kind and value give.
     */
    private fun actionBody(): List<Stmt> {
        if (kind != ActionKind.COMPUTE && kind != ActionKind.COMPUTE_IF_ABSENT) return emptyList()
        if (lambda == null) {
            unsupported("remapping function", "${found.kind.method}'s second argument is not a lambda literal; the action is read from a lambda (DESIGN-v0.md 2.2)", call.arguments[1])
            return emptyList()
        }
        mark(call.arguments[1])
        mark(lambda)
        ctx.index.parent(lambda)?.let(::mark)
        mark(lambda.body)
        val keyParam = lambda.valueParameters.first()
        mark(keyParam)
        locals[keyParam.symbol] = key.local
        if (kind == ActionKind.COMPUTE) {
            val entryParam = lambda.valueParameters[1]
            mark(entryParam)
            entry = declare(entryParam.symbol, entryParam.name.asString().takeUnless { it.startsWith("<") } ?: "entry", KType.RefT(map.valueClass, true), ctx.posOf(entryParam))
        }
        val saved = section
        section = false
        return seq(lambda.body?.statements.orEmpty(), resultLast = true).also { section = saved }
    }

    /**
     * The value of a putIfAbsent or put outside an operation section (object modules, stray actions): computed
     * before the action, so a free value (DESIGN-v0.md 2.12) of a class with no modeled field (DESIGN-B.md 7.2, M5).
     */
    private fun actionValueOutside(): Expr? {
        if (kind != ActionKind.PUT && kind != ActionKind.PUT_IF_ABSENT) return null
        val arg = call.arguments.getOrNull(1) ?: return unsupported("${found.kind.method} value", "the call has no value argument", call)
        val read = unwrap(arg) as? FirPropertyAccessExpression
        val sym = read?.let { ctx.calleeOf(it) }
        if (read != null && sym != null && (sym is FirValueParameterSymbol || sym is FirPropertySymbol && (sym.isLocal || instanceVal(read, sym)))) {
            markAll(arg)
            return read(read)
        }
        val type = ktype(arg.resolvedType, null, arg) ?: return null
        if (!opaque(type)) return unsupported("${found.kind.method} value", "a value of a class with modeled fields that the action does not create", arg)
        // The model does not translate the computation, so its nodes stay in the ledger: the audit sees its state accesses.
        return computed(arg, type)
    }

    /** A value an unmodeled computation makes outside every action (DESIGN-B.md 2.6 rule 5): an unnamed free value. */
    private fun computed(
        e: FirExpression,
        type: KType,
    ): Expr {
        val pos = ctx.posOf(e)
        val name = (unwrap(e) as? FirQualifiedAccessExpression)?.let { ctx.calleeOf(it) }?.callableId?.callableName?.asString()?.takeUnless { it.startsWith("<") } ?: "value"
        val fv = free.getOrPut(e) { FreeValue(Local(fresh("${name}__${pos.line}_${pos.col}"), type, pos), Computed(pos), null, sourceText(e)) }
        return Var(fv.local, pos)
    }

    /** True for a class type whose class has no modeled field: nothing can reach into its objects (DESIGN-B.md 7.2, M5). */
    private fun opaque(t: KType): Boolean = t is KType.RefT && ctx.classes.find { it.name == t.cls }?.fields?.isEmpty() == true

    /** compute's key argument: the free value `k` (DESIGN-v0.md 2.12, ActionKey). */
    private fun keyValue(keyArg: FirExpression): FreeValue {
        val read = unwrap(keyArg) as? FirPropertyAccessExpression
        val sym = read?.let { ctx.calleeOf(it) }
        val decl = sym?.let { ctx.declarationOf(it) }
        val immutable = sym is FirValueParameterSymbol || sym is FirPropertySymbol && sym.isLocal && (decl as? FirProperty)?.isVal == true
        val pos = if (immutable && decl != null) ctx.posOf(decl) else ctx.posOf(keyArg)
        // The key argument is computed outside the action: the ledger holds its nodes, so they are not marked here.
        abstraction(ctx.slotOf(keyArg), false, keyArg, inAction = false)
        val local = Local("k", map.key, pos)
        if (immutable) {
            locals[sym] = local
            freeSources += sym
        }
        return FreeValue(local, ActionKey(ctx.posOf(keyArg)), null, sourceText(keyArg))
    }

    // ---- statements ----

    /**
     * Lowers a statement list. If [resultLast], the last statement is the lambda's result (DESIGN-v0.md 2.4 rule 2).
     * Early exit normalization (2.4 rule 4): after an `if` whose one branch always exits, the rest of the list moves
     * into the other branch, so every Exit ends its block (W3).
     */
    private fun seq(
        stmts: List<FirStatement>,
        resultLast: Boolean,
    ): List<Stmt> {
        val done = mutableListOf<Stmt>()
        for ((i, s) in stmts.withIndex()) {
            aliasWhen(s)?.let { w -> return done + aliasSplit(s as FirProperty, w, stmts.subList(i + 1, stmts.size), resultLast) }
            val last = i == stmts.lastIndex
            val lowered = collect { if (last && resultLast) result(s) else statement(s) }
            if (last) {
                done += lowered
                break
            }
            when (exits(lowered)) {
                Exits.NONE -> done += lowered
                Exits.SPLIT -> {
                    val rest = seq(stmts.subList(i + 1, stmts.size), resultLast)
                    val branch = lowered.last() as If
                    done += lowered.dropLast(1) + if (exits(branch.then) == Exits.NONE) branch.copy(then = branch.then + rest) else branch.copy(els = branch.els + rest)
                    return done
                }
                Exits.ALL -> {
                    stmts.drop(i + 1).forEach { unsupported("unreachable code", "statements after an exit are never run", it) }
                    return done + lowered
                }
                Exits.MIXED -> {
                    unsupported("partial exit", "only some paths of this statement leave the lambda; v0 normalizes only an if whose one branch exits (DESIGN-v0.md 2.4 rule 5)", s)
                    // The rest is lowered only to report what else it holds.
                    seq(stmts.subList(i + 1, stmts.size), resultLast)
                    return done
                }
            }
        }
        return done
    }

    private fun exits(stmts: List<Stmt>): Exits {
        if (stmts.isEmpty()) return Exits.NONE
        if (stmts.dropLast(1).any(::hasExit)) return Exits.MIXED
        return when (val last = stmts.last()) {
            is Exit -> Exits.ALL
            is If -> {
                val t = exits(last.then)
                val e = exits(last.els)
                when {
                    t == e && (t == Exits.NONE || t == Exits.ALL) -> t
                    t == Exits.ALL && e == Exits.NONE || t == Exits.NONE && e == Exits.ALL -> Exits.SPLIT
                    else -> Exits.MIXED
                }
            }
            else -> Exits.NONE
        }
    }

    private fun hasExit(s: Stmt): Boolean = s is Exit || s is If && (s.then.any(::hasExit) || s.els.any(::hasExit))

    // ---- A3: a local alias of the entry or of a new object (AI-CODE.md 14.1) ----

    /** The object [v] names if it is the entry or an object this action created; null otherwise. */
    private fun aliasTarget(v: Expr): Local? = (v as? Var)?.local?.takeIf { it == entry || it in owned }

    /** The if or when of `val e = if (...) X else Y` for an object type, if [s] is one with an else branch. */
    private fun aliasWhen(s: FirStatement): FirWhenExpression? {
        val p = s as? FirProperty ?: return null
        if (!p.isVal || p.delegate != null || ctx.classOfType(ctx.typeOf(p)) == null) return null
        val w = unwrap(p.initializer) as? FirWhenExpression ?: return null
        return w.takeIf { it.subjectVariable == null && it.branches.any { b -> b.condition is FirElseIfTrueCondition } }
    }

    /**
     * `val e = if (c) X else Y` where each branch value is the entry or an object this action created (A3). The
     * statements after it in its block ([rest]) are lowered once per branch, with e bound to that branch's object, so
     * that each access through e goes to the object itself (W6). A branch that exits ends there. [resultLast] as in [seq].
     */
    private fun aliasSplit(
        p: FirProperty,
        w: FirWhenExpression,
        rest: List<FirStatement>,
        resultLast: Boolean,
    ): List<Stmt> {
        mark(p)
        mark(w)
        val type = ktype(ctx.typeOf(p), p.symbol, p) ?: return emptyList()
        return chain(w, 0) { block ->
            collect {
                locals.remove(p.symbol)
                out += seq(block.statements.dropLast(1), resultLast = false)
                val last = block.statements.lastOrNull()
                if (last !is FirExpression || last is FirReturnExpression || last is FirThrowExpression) {
                    last?.let(::statement)
                    return@collect
                }
                val v = expr(last, type)
                val target = v?.let(::aliasTarget)
                if (target != null) locals[p.symbol] = target else if (v != null) unsupported("local alias ${p.name}", ALIAS_REASON, last)
                // After an unsupported value the rest is lowered only to report what else it holds (1.5).
                out += seq(rest, resultLast)
            }
        }
    }

    private fun statement(s: FirStatement) {
        if (section) return sectionStatement(s)
        when (s) {
            is FirProperty -> localVal(s)
            is FirVariableAssignment -> assignment(s)
            is FirReturnExpression -> returnFrom(s)
            is FirWhenExpression -> whenChain(s) { seq(it.statements, resultLast = false) }
            is FirBlock -> {
                mark(s)
                out += seq(s.statements, resultLast = false)
            }
            is FirWhileLoop, is FirDoWhileLoop -> unsupported("loop", "loops inside an action are not modeled in v0", s)
            is FirTryExpression -> unsupported("try expression", "exception paths inside an action are not modeled in v0", s)
            is FirThrowExpression -> unsupported("throw", "exception paths inside an action are not modeled in v0", s)
            is FirFunctionCall -> call(s, valueUsed = false)
            is FirSafeCallExpression -> safeCall(s, valueUsed = false)
            is FirExpression -> expr(s)
            else -> unsupported(s::class.simpleName ?: "statement", "this FIR node is not translated in v0", s)
        }
    }

    /**
     * The lambda's result at [s] (DESIGN-v0.md 2.4): each branch of a `when` and the last statement of a block.
     * [exitAt] places the Exit of a plain value: an explicit `return@compute` there, else the value itself.
     */
    private fun result(
        s: FirStatement,
        exitAt: Pos? = null,
    ) {
        when {
            s is FirReturnExpression -> returnFrom(s)
            s is FirWhenExpression -> whenChain(s) { seq(it.statements, resultLast = true) }
            s is FirBlock -> {
                mark(s)
                out += seq(s.statements, resultLast = true)
            }
            // DESIGN-B.md 7.2 R1: `a ?: b` as the lambda's result: a if it is not null, else b.
            s is FirElvisExpression -> {
                mark(s)
                val pos = exitAt ?: ctx.posOf(s)
                val a = expr(s.lhs)
                // After an unsupported left side the right side is lowered only to report what else it holds (1.5).
                if (a == null) {
                    collect { result(s.rhs, exitAt) }
                    return
                }
                val then = collect { exit(s.lhs, pos, a, nonNull = true) }
                val els = collect { result(s.rhs, exitAt) }
                out += If(Cmp(CmpOp.NE, a, NullLit(nullable(a.type) ?: a.type, a.pos), ctx.posOf(s)), then, els, ctx.posOf(s))
            }
            // A4: `a?.s` as the lambda's result: s in result position if a is not null, else null.
            s is FirSafeCallExpression -> {
                mark(s)
                val pos = ctx.posOf(s)
                val a = expr(s.receiver)
                subjects[s.checkedSubjectRef.value] = a
                val then = collect { result(s.selector, exitAt ?: pos) }
                if (a == null) return
                if (!canBeNull(a)) return run { out += then }
                val els = collect { exitNull(exitAt ?: pos) }
                out += If(notNull(a, pos), then, els, pos)
            }
            s is FirFunctionCall && scopeName(s) in TAKE_IF -> takeIf(s, exitAt)
            s is FirExpression -> exit(s, exitAt ?: ctx.posOf(s))
            else -> statement(s)
        }
    }

    private fun returnFrom(r: FirReturnExpression) {
        mark(r)
        when (val target = r.target.labeledElement) {
            // The compiler wraps the last statement in a fake return; a written `return@compute` places the exit.
            lambda -> result(r.result, ctx.posOf(r).takeIf { r.source?.kind !is KtFakeSourceElementKind })
            is FirNamedFunction ->
                if (target.symbol in inlining) {
                    unsupported("early return in helper ${target.name}", "an inlined helper may return only at its end", r)
                } else {
                    unsupported("return from ${target.name}", "a return out of the action", r)
                }
            else -> unsupported("return", "a return out of the action", r)
        }
    }

    /**
     * `Exit` for the value [e] (DESIGN-v0.md 2.4 rule 1): null removes, the value parameter keeps, an object puts.
     * In computeIfAbsent (DESIGN-B.md 5.3 rule 3) null keeps the key unmapped and the function's value must not be
     * null. [lowered] is [e]'s value if it is already lowered; [nonNull] says a branch condition shows it is not null.
     */
    private fun exit(
        e: FirExpression,
        pos: Pos,
        lowered: Expr? = null,
        nonNull: Boolean = false,
    ) {
        val value = stripSmartCasts(e) ?: return
        val entryParam = lambda?.valueParameters?.getOrNull(1)?.symbol?.takeIf { kind == ActionKind.COMPUTE }
        when {
            value is FirLiteralExpression && value.kind == ConstantValueKind.Null -> {
                mark(value)
                exitNull(pos)
            }
            value is FirPropertyAccessExpression && ctx.calleeOf(value) == entryParam -> {
                mark(value)
                out += Exit(ExitResult.Keep, pos)
            }
            else -> {
                val v = lowered ?: expr(e, KType.RefT(map.valueClass, true)) ?: return
                // The entry under another name (A3, A4) keeps it, as the value parameter does.
                if (kind == ActionKind.COMPUTE && v is Var && v.local == entry) return run { out += Exit(ExitResult.Keep, pos) }
                if (kind == ActionKind.COMPUTE_IF_ABSENT && !nonNull && (v.type as? KType.RefT)?.nullable != false) {
                    unsupported("nullable result of computeIfAbsent's function", "computeIfAbsent maps only a non-null result; a value that may be null is not modeled (DESIGN-B.md 2.3)", e)
                    return
                }
                out += Exit(ExitResult.Put(v), pos)
            }
        }
    }

    /** The Exit of a null result: compute removes the key; computeIfAbsent leaves it unmapped (DESIGN-B.md 5.3 rule 3). */
    private fun exitNull(pos: Pos) {
        out += Exit(if (kind == ActionKind.COMPUTE_IF_ABSENT) ExitResult.Keep else ExitResult.Remove, pos)
    }

    // ---- A4: safe calls and takeIf (AI-CODE.md 14.1) ----

    /** The value each safe-call subject stands for: the lowered receiver, or null after an unsupported one. */
    private val subjects = IdentityHashMap<FirCheckedSafeCallSubject, Expr?>()

    /** True if [a] has a type with null: an object or an abstract String type marked nullable. */
    private fun canBeNull(a: Expr): Boolean = (a.type as? KType.RefT)?.nullable ?: (a.type as? KType.Abs)?.nullable ?: false

    /**
     * `a?.s` outside result position: s with a as its receiver if a is not null. As a statement it is `if (a != null)
     * s`. As a value of a nullable Token or Key type it is a local that is null unless s gives it a value. An object
     * value is translated only as the lambda result ([result]).
     */
    private fun safeCall(
        e: FirSafeCallExpression,
        valueUsed: Boolean,
    ): Expr? {
        mark(e)
        val pos = ctx.posOf(e)
        val type = if (valueUsed) ktype(e.resolvedType, ctx.slotOf(e), e) ?: return null else null
        if (type != null && type !is KType.Abs) {
            unsupported("safe call ?. with a value of type $type", "a safe call is translated as a statement, as a Token? or Key? value, or as the lambda result (AI-CODE.md 14.1 A4)", e)
            return null
        }
        val a = expr(e.receiver)
        subjects[e.checkedSubjectRef.value] = a
        var v: Expr? = null
        // After an unsupported receiver the selector is lowered only to report what else it holds (1.5).
        val then = collect { if (type != null) v = expr(e.selector as FirExpression, type) else statement(e.selector) }
        if (a == null) return null
        if (type == null) {
            out += if (canBeNull(a)) listOf(If(notNull(a, pos), then, emptyList(), pos)) else then
            return null
        }
        val value = v ?: return null
        val t = temp("value", type, pos)
        out += Let(t, NullLit(type, pos), true, pos)
        val assigned = then + Assign(t, value, pos)
        out += if (canBeNull(a)) listOf(If(notNull(a, pos), assigned, emptyList(), pos)) else assigned
        return Var(t, pos)
    }

    private fun notNull(
        a: Expr,
        pos: Pos,
    ): Expr = Cmp(CmpOp.NE, a, NullLit(nullable(a.type)!!, pos), pos)

    /** The name of a call of a stdlib scope function (`let`, `takeIf`, ...); null for any other call. */
    private fun scopeName(c: FirFunctionCall): String? = ctx.calleeOf(c)?.callableId?.takeIf { it.classId == null && it.packageName.asString() == "kotlin" }?.callableName?.asString()

    /**
     * `x.takeIf { p }` as the lambda's result: x if p holds, else null; `takeUnless` negates p. The lambda runs
     * exactly once, with `it` bound to x.
     */
    private fun takeIf(
        c: FirFunctionCall,
        exitAt: Pos?,
    ) {
        mark(c)
        val name = scopeName(c)!!
        val pos = exitAt ?: ctx.posOf(c)
        val arg = c.arguments.singleOrNull() as? FirAnonymousFunctionExpression
        val lam = arg?.anonymousFunction?.takeIf { it.invocationKind == EventOccurrencesRange.EXACTLY_ONCE }
            ?: return run { unsupported("$name argument", "v0 translates $name with a lambda literal that runs exactly once", c) }
        mark(arg)
        mark(lam)
        mark(lam.body)
        val receiver = c.extensionReceiver ?: return run { unsupported("$name receiver", "the call has no receiver", c) }
        val x = expr(receiver)
        // `it` is the receiver: an object keeps its local, another value gets one.
        val it = lam.valueParameters.firstOrNull()
        it?.let(::mark)
        if (x != null && it != null) locals[it.symbol] = (x as? Var)?.local ?: temp("it", x.type, pos).also { t -> out += Let(t, x, false, pos) }
        val p = lambdaValue(lam) ?: return
        if (x == null) return
        if (p.type != KType.BoolT) return run { unsupported("$name predicate", "the predicate is not a Boolean", lam) }
        val keep = collect { exit(receiver, pos, x, nonNull = true) }
        val drop = collect { exitNull(pos) }
        out += If(if (name == "takeIf") p else Not(p, p.pos), keep, drop, ctx.posOf(c))
    }

    /** [e] without its smart casts, each marked; null if one is unstable. */
    private fun stripSmartCasts(e: FirExpression): FirExpression? {
        var x = e
        while (x is FirSmartCastExpression) {
            if (!x.isStable) return unsupported("unstable smart cast", "the compiler does not prove this smart cast stable (DESIGN-v0.md 2.3)", x)
            mark(x)
            x = x.originalExpression
        }
        return x
    }

    /** An `if` chain from a `when` without subject (DESIGN-v0.md 2.3). [branch] lowers a branch body. */
    private fun whenChain(
        w: FirWhenExpression,
        branch: (FirBlock) -> List<Stmt>,
    ) {
        mark(w)
        if (w.subjectVariable != null) {
            unsupported("when with subject", "v0 translates `if` and `when` without subject", w)
            // The branch bodies are lowered only to report what else they hold (1.5).
            w.branches.forEach { branch(it.result) }
            return
        }
        out += chain(w, 0, branch)
    }

    private fun chain(
        w: FirWhenExpression,
        i: Int,
        branch: (FirBlock) -> List<Stmt>,
    ): List<Stmt> =
        collect {
            val b = w.branches.getOrNull(i) ?: return@collect
            mark(b.result)
            if (b.condition is FirElseIfTrueCondition) {
                mark(b.condition)
                out += branch(b.result)
                return@collect
            }
            if (b.hasGuard) {
                unsupported("when guard", "guards are not translated in v0", b.condition)
                return@collect
            }
            val c = expr(b.condition)
            // After an unsupported condition the branches are lowered only to report what else they hold (1.5).
            val then = branch(b.result)
            val els = chain(w, i + 1, branch)
            if (c != null) out += If(c, then, els, if (i == 0) ctx.posOf(w) else ctx.posOf(b.condition))
        }

    /**
     * An if or when used as a value (AI-CODE.md 14.1 A2): a mutable local that each branch assigns after its
     * statements. The value is a Long, Int or Boolean, or a nullable Token or Key; the local starts as 0, false or
     * null, and every branch overwrites it, since a value if or when has an else branch. An object value is a local
     * alias (A3) or the lambda result.
     */
    private fun whenValue(w: FirWhenExpression): Expr? {
        mark(w)
        val pos = ctx.posOf(w)
        val type = ktype(w.resolvedType, ctx.slotOf(w), w)
        val initial =
            when (type) {
                KType.IntT -> IntLit(0, pos)
                KType.BoolT -> BoolLit(false, pos)
                is KType.Abs -> NullLit(type, pos).takeIf { type.nullable }
                else -> null
            }
        val problem =
            when {
                type == null -> null
                type is KType.RefT -> "an object-valued if or when is translated as the value of a local val (AI-CODE.md 14.1 A3) or as the lambda result"
                initial == null -> "a non-null ${(type as KType.Abs).name} value has no initial value for the branches to overwrite"
                w.subjectVariable != null -> "v0 translates `if` and `when` without subject"
                w.branches.none { it.condition is FirElseIfTrueCondition } -> "the if or when has no else branch"
                else -> null
            }
        if (type == null || initial == null || problem != null) {
            problem?.let { unsupported("if/when used as a value", it, w) }
            // The branches are lowered only to report what else they hold (1.5).
            w.branches.forEach { b ->
                if (w.subjectVariable == null && b.condition !is FirElseIfTrueCondition) expr(b.condition)
                collect { seq(b.result.statements, resultLast = false) }
            }
            return null
        }
        val t = temp("value", type, pos)
        out += Let(t, initial, true, pos)
        out +=
            chain(w, 0) { block ->
                collect {
                    out += seq(block.statements.dropLast(1), resultLast = false)
                    when (val last = block.statements.lastOrNull()) {
                        null -> unsupported("if/when used as a value", "a branch has no value", block)
                        is FirReturnExpression, is FirThrowExpression -> statement(last)
                        is FirExpression -> expr(last, type)?.let { out += Assign(t, it, ctx.posOf(last)) }
                        else -> statement(last)
                    }
                }
            }
        return Var(t, pos)
    }

    private fun localVal(p: FirProperty) {
        mark(p)
        val init = p.initializer
        if (init == null || p.delegate != null) {
            unsupported("local ${p.name} without initializer", "v0 translates a local declared with its value", p)
            return
        }
        val pos = ctx.posOf(p)
        val cls = (init as? FirFunctionCall)?.let { ctx.constructedClass(ctx.calleeOf(it)) }
        if (cls != null && p.isVal) {
            newObject(init, cls) { type -> declare(p.symbol, p.name.asString(), type, pos) }
            return
        }
        ctx.madeLocal(p.symbol)?.let { (field, made) -> return madeLocalVal(p, field, made) }
        val type = ktype(ctx.typeOf(p), p.symbol, p)
        if (type is KType.RefT && p.isVal && !isNullLiteral(init)) {
            // A3: a val of the entry or of an object this action created is that object; [seq] splits an if or when.
            val v = expr(init, type) ?: return
            aliasTarget(v)?.let { locals[p.symbol] = it } ?: unsupported("local alias ${p.name}", ALIAS_REASON, p)
            return
        }
        if (type == null || type is KType.RefT) {
            if (type != null) unsupported("local alias ${p.name}", ALIAS_REASON, p)
            // The value is lowered only to report what else it holds (1.5).
            if (!isNullLiteral(init)) expr(init, type)
            return
        }
        val v = expr(init, type) ?: return
        out += Let(declare(p.symbol, p.name.asString(), type, pos), v, p.isVar, pos)
    }

    private fun assignment(a: FirVariableAssignment) {
        mark(a)
        val lhs = a.lValue as? FirQualifiedAccessExpression ?: return run { unsupported("assignment", "the target is not a variable or property", a) }
        mark(lhs)
        val sym = ctx.calleeOf(lhs)
        val local = sym?.let { locals[it] }
        val field = ctx.fieldOf(sym)
        when {
            local != null && sym == lambda?.valueParameters?.getOrNull(1)?.symbol -> unsupported("assignment to the entry", "the lambda parameter is not a variable", a)
            local != null -> expr(a.rValue, local.type)?.let { out += Assign(local, it, ctx.posOf(a)) }
            sym is FirValueParameterSymbol || sym is FirPropertySymbol && sym.isLocal ->
                unsupported("assignment to captured var ${nameOf(sym)}", "the lambda assigns a local declared outside it; v0 supports only cells (DESIGN-v0.md 2.5 rule 6)", a)
            field != null && field.model == null -> {
                val obj = obj(lhs.dispatchReceiver)
                val v = expr(a.rValue, field.type)
                if (obj == null || v == null) return
                out += FieldWrite(obj, field, v, ctx.posOf(a))
            }
            else -> unsupported("write of ${describe(sym)}", "a write of state outside the model (DESIGN-v0.md 2.11 rule 4)", a)
        }
    }

    // ---- expressions ----

    /** The pure value of [e]; effects go to [out] first. [expected] types a `null` literal. Null if unsupported. */
    private fun expr(
        e: FirExpression,
        expected: KType? = null,
    ): Expr? {
        preset[e]?.let { return it }
        val pos = ctx.posOf(e)
        return when (e) {
            is FirSmartCastExpression -> stripSmartCasts(e)?.let { expr(it, expected) }
            is FirLiteralExpression -> {
                mark(e)
                literal(e, expected)
            }
            is FirFunctionCall -> if (section) sectionCall(e, valueUsed = true) else call(e, valueUsed = true)
            is FirPropertyAccessExpression -> read(e)
            is FirComparisonExpression -> {
                mark(e)
                mark(e.compareToCall)
                val c = e.compareToCall
                val a = expr(c.explicitReceiver ?: c.dispatchReceiver ?: return unsupported("comparison", "no left operand", e))
                val b = expr(c.arguments.single())
                if (a == null || b == null) return null
                val op = COMPARISONS[e.operation] ?: return unsupported("comparison ${e.operation.operator}", "not translated in v0", e)
                if (a.type != KType.IntT || b.type != KType.IntT) return unsupported("comparison of ${a.type} and ${b.type}", "v0 compares only Long and Int values", e)
                Cmp(op, a, b, pos)
            }
            is FirEqualityOperatorCall -> equality(e)
            is FirBooleanOperatorExpression -> logic(e)
            is FirStringConcatenationCall -> template(e)
            is FirSafeCallExpression -> if (section) unsupported("safe call ?.", "not translated inside an action in v0", e) else safeCall(e, valueUsed = true)
            is FirCheckedSafeCallSubject -> {
                mark(e)
                // Null after an unsupported receiver, which is reported already.
                if (e in subjects) subjects[e] else unsupported("safe call subject", "the safe call of this subject was not translated", e)
            }
            is FirElvisExpression -> if (section) sectionElvis(e) else unsupported("elvis ?:", "not translated inside an action in v0", e)
            is FirCheckNotNullCall -> if (section) sectionNotNull(e) else unsupported("!!", "not translated inside an action in v0", e)
            is FirThisReceiverExpression -> thisValue(e)
            is FirTypeOperatorCall -> unsupported("${e.operation.operator} check", "is/as are not translated inside an action in v0", e)
            is FirAnonymousFunctionExpression -> unsupported("nested lambda", "lambdas inside an action are not translated in v0", e)
            is FirWhenExpression -> if (section) unsupported("if/when used as a value", "v0 translates an if or when as a statement or as the lambda result", e) else whenValue(e)
            is FirTryExpression -> unsupported("try expression", "exception paths inside an action are not modeled in v0", e)
            is FirThrowExpression -> unsupported("throw", "exceptions are modeled for throws calls and !! only (DESIGN-B.md 2.7)", e)
            else -> unsupported(e::class.simpleName ?: "expression", "this FIR node is not translated in v0", e)
        }
    }

    private fun literal(
        e: FirLiteralExpression,
        expected: KType?,
    ): Expr? {
        val pos = ctx.posOf(e)
        return when (e.kind) {
            ConstantValueKind.Null ->
                if (expected != null) ctx.literal(e, expected, pos) ?: unsupported("null", "null where a $expected is expected", e) else unsupported("null", "null with no Token? or object type here", e)
            ConstantValueKind.Boolean -> ctx.literal(e, KType.BoolT, pos)
            ConstantValueKind.String -> unsupported("string literal", "a String constant is neither a Key nor a template Token", e)
            else -> ctx.literal(e, KType.IntT, pos) ?: unsupported("literal ${e.kind}", "not translated in v0", e)
        }
    }

    /** A read of a variable or property (DESIGN-v0.md 2.3, 2.11, 2.12). */
    private fun read(e: FirPropertyAccessExpression): Expr? {
        mark(e)
        val pos = ctx.posOf(e)
        val sym = ctx.calleeOf(e)
        locals[sym]?.let { return Var(it, pos) }
        // A local of the action whose declaration was unsupported: that is reported already.
        if (sym != null && ctx.declarationOf(sym)?.let(::insideAction) == true) return null
        if (section && sym is FirPropertySymbol && sym.isLocal) {
            // A local of the operation function that the section did not lower (DESIGN-B.md 2.6).
            return unsupported("read of ${sym.name}", "the operation section did not translate the declaration of ${sym.name}", e)
        }
        // A model property inside an action: `lockMap.size` is an arbitrary value, as `mappingCount()` is; kotlinx
        // `semaphore.availablePermits` is an operation on a flattened field.
        if (!section) {
            val entries = ctx.entriesOf(e)
            entries.firstOrNull { it.role == Role.NONDET }?.let { return nondet(e, it) }
            if (entries.any { it.role == Role.OP }) return operation(e, entries)
        }
        // A bound of Int or Long: its exact value (Long is a mathematical integer, DESIGN-v0.md 2.8).
        LIBRARY_CONSTANTS[sym?.callableId?.toString()]?.let { v ->
            markAll(e)
            return IntLit(v, pos)
        }
        // A const of a Boolean or integer literal: its value, as in a client module (DESIGN-v0.md 2.12 rule 7).
        if (sym is FirPropertySymbol && sym.resolvedStatus.isConst) {
            constLiteral(sym, pos)?.let {
                markAll(e)
                return it
            }
        }
        val field = ctx.fieldOf(sym)
        return when {
            sym is FirValueParameterSymbol || sym is FirPropertySymbol && sym.isLocal -> captured(sym, e)
            field != null && field.model != null -> unsupported("read of flattened field ${field.kotlin}", "only model operations on it are modeled (W7)", e)
            field != null -> obj(e.dispatchReceiver)?.let { FieldRead(it, field, pos) }
            ctx.stateOf(sym) != null -> unsupported("module state ${ctx.stateOf(sym)!!.kotlin}", "inside an action the map is used only by its compute and the counter only by its operations", e)
            sym is FirPropertySymbol && instanceVal(e, sym) -> {
                markAll(e.dispatchReceiver)
                freeValue(sym, e) { local -> InstanceVal(sym.name.asString(), local.pos) }
            }
            sym is FirPropertySymbol && outsideScalar(e, sym) -> outsideRead(sym, e)
            else -> unsupported("read of ${describe(sym)}", "a property outside the model; only immutable properties of the receiver instance, and Int, Long or Boolean properties of other objects, are free values (DESIGN-v0.md 2.12)", e)
        }
    }

    /** True if [e] reads an [outsideProperty] without a receiver object: through a class name or none. */
    private fun outsideScalar(
        e: FirPropertyAccessExpression,
        sym: FirPropertySymbol,
    ): Boolean = e.dispatchReceiver.let { it == null || it is FirResolvedQualifier } && outsideProperty(sym, ctx.moduleClass.symbol.classId)

    /**
     * Each read of an outside property is a new free value: another thread may write the property between reads.
     * A `free NAME = read` item names the one read of the operation; a second read is unsupported (DESIGN-v0.md
     * 2.12 rule 8).
     */
    private fun outsideRead(
        sym: FirPropertySymbol,
        e: FirPropertyAccessExpression,
    ): Expr? {
        markAll(e)
        val type = ktype(sym.resolvedReturnType, sym, e) ?: return null
        val pos = ctx.posOf(e)
        val name = named.find { (item, target) -> item.source is FreeSource.Read && target == sym }?.first?.names?.single()?.text
        if (name != null && sym in free) return unsupported("second read of ${describe(sym)}", "free $name names one read, and each read is its own value (DESIGN-v0.md 2.12 rules 6, 8)", e)
        val local = Local(name?.also { names += it } ?: fresh("${sym.name.asString()}__${pos.line}"), type, pos)
        // The named read is keyed by its property, so that a second read finds it. A helper inlined twice reads e
        // twice; its second read is keyed by its own local.
        free[if (name != null) sym else if (e in free) local else e] = FreeValue(local, OutsideRead(describe(sym), pos), name, sourceText(e))
        return Var(local, pos)
    }

    /** True if [decl] is in the lambda or in a helper being inlined. */
    private fun insideAction(decl: FirElement): Boolean {
        var x: FirElement? = decl
        while (x != null) {
            if (x === lambda || x is FirNamedFunction && x.symbol in inlining) return true
            x = ctx.index.parent(x)
        }
        return false
    }

    /**
     * True if [e] reads a property of the instance whose method holds the action, through `this`: an immutable one
     * of an object module's outer class, or any one of an instance module's class (DESIGN-B.md 2.1 rule 4).
     */
    private fun instanceVal(
        e: FirPropertyAccessExpression,
        sym: FirPropertySymbol,
    ): Boolean {
        val receiver = e.dispatchReceiver as? FirThisReceiverExpression ?: return false
        val bound = receiver.calleeReference.boundSymbol as? FirClassSymbol<*> ?: return false
        if (ctx.kind == ModuleKind.INSTANCE) return bound == ctx.moduleClass.symbol && ctx.stateOf(sym) == null
        return sym.isVal && bound.classKind == ClassKind.CLASS && bound != ctx.moduleClass.symbol
    }

    /**
     * A local or parameter declared outside the lambda: a free value (a cell is read only through set and get). The
     * reserved val of the reserve step is its exact value (DESIGN-D.md 6.2).
     */
    private fun captured(
        sym: FirBasedSymbol<*>,
        e: FirPropertyAccessExpression,
    ): Expr? {
        reserveSite?.takeIf { it.decl.symbol == sym }?.let { site -> return reservedValue(site, e, inAction = true)?.let { Var(it, ctx.posOf(e)) } }
        return freeValue(sym, e) { local ->
            val decl = ctx.declarationOf(sym)
            val init = (decl as? FirProperty)?.initializer?.let { unwrap(it) } as? FirQualifiedAccessExpression
            val racy = init?.takeIf { ctx.stateRead(it.dispatchReceiver ?: it.extensionReceiver) != null && ctx.entriesOf(it).any { m -> m.role == Role.RACY_READ || m.role == Role.NONDET } }
            if (racy != null) RacyRead(ctx.posOf(racy)) else Captured(local.pos)
        }
    }

    /** The free value of [sym], made on first read: the sidecar name if the operation names it (W9), else `<name>__<line>`. */
    private fun freeValue(
        sym: FirBasedSymbol<*>,
        e: FirQualifiedAccessExpression,
        origin: (Local) -> kv.kvir.Origin,
    ): Expr? {
        free[sym]?.let { return Var(it.local, ctx.posOf(e)) }
        val type = ktype((sym as FirCallableSymbol<*>).resolvedReturnType, sym, e) ?: return null
        // DESIGN-B.md 7.2 (M5): an object of a class with no modeled field is a free value; nothing reaches into it.
        if (type is KType.RefT && !opaque(type)) return unsupported("module object from outside the action", "the action reads a ${type.cls} it did not get from compute or create (DESIGN-v0.md 2.12 rule 5)", e)
        val name = nameOf(sym)
        val member = sym is FirPropertySymbol && !sym.isLocal
        // A local or parameter is placed at its declaration; a property of the instance at its first read.
        val pos = ctx.declarationOf(sym)?.takeUnless { member }?.let { ctx.posOf(it) } ?: ctx.posOf(e)
        val sidecarName = named.find { (item, target) -> target == sym && item.source !is FreeSource.Call }?.first?.names?.single()?.text
        val local = Local(sidecarName?.also { names += it } ?: fresh("${name}__${pos.line}"), type, pos)
        free[sym] = FreeValue(local, origin(local), sidecarName, if (member) "this.$name" else name)
        freeSources += sym
        return Var(local, ctx.posOf(e))
    }

    /** An object-valued operand of a field access: the entry or an object the action created (W6). */
    private fun obj(e: FirExpression?): Expr? {
        e ?: return null
        val v = expr(e) ?: return null
        if (v !is Var || v.type !is KType.RefT) return unsupported("access through ${sourceText(e)}", "only the entry and objects the action creates are accessed (W6)", e)
        return v
    }

    private fun equality(e: FirEqualityOperatorCall): Expr? {
        mark(e)
        val (left, right) = e.arguments
        val op =
            when (e.operation) {
                FirOperation.EQ, FirOperation.IDENTITY -> CmpOp.EQ
                FirOperation.NOT_EQ, FirOperation.NOT_IDENTITY -> CmpOp.NE
                else -> return unsupported("equality ${e.operation.operator}", "not translated in v0", e)
            }
        val b0 = if (isNullLiteral(left)) expr(right) ?: return null else null
        val a = expr(left, b0?.type?.let(::nullable))
        // After an unsupported left side the right side is lowered only to report what else it holds (1.5); a bare
        // null there has no type to report against.
        if (a == null) {
            if (b0 == null && !isNullLiteral(right)) expr(right)
            return null
        }
        val b = b0 ?: expr(right, nullable(a.type)) ?: return null
        val sameType =
            when (val t = a.type) {
                is KType.Abs -> b.type is KType.Abs && (b.type as KType.Abs).name == t.name
                is KType.RefT -> b.type is KType.RefT && (b.type as KType.RefT).cls == t.cls
                else -> a.type == b.type
            }
        if (!sameType) return unsupported("== between ${a.type} and ${b.type}", "the operands have different abstract types", e)
        val cls = (a.type as? KType.RefT)?.cls
        if (cls != null && e.operation in setOf(FirOperation.EQ, FirOperation.NOT_EQ) && hasEquals(cls)) {
            return unsupported("== on $cls", "$cls declares equals; v0 compares objects by identity only (DESIGN-v0.md 2.3)", e)
        }
        return Cmp(op, a, b, ctx.posOf(e))
    }

    private fun isNullLiteral(e: FirExpression): Boolean = unwrap(e).let { it is FirLiteralExpression && it.kind == ConstantValueKind.Null }

    private fun nullable(t: KType): KType? =
        when (t) {
            is KType.Abs -> t.copy(nullable = true)
            is KType.RefT -> t.copy(nullable = true)
            else -> null
        }

    /** True if sidecar class [cls] declares or generates `equals`. */
    private fun hasEquals(cls: String): Boolean {
        val decl = ctx.index.nodes.filterIsInstance<FirRegularClass>().find { c -> ctx.classOf(c.symbol)?.name == cls } ?: return false
        return decl.status.isData || ctx.index.nodes.filterIsInstance<FirNamedFunction>().any { it.name.asString() == "equals" && ctx.index.parent(it) === decl }
    }

    /** `&&` and `||`: a pure right side stays an And/Or; one with effects is computed first (DESIGN-v0.md 2.6). */
    private fun logic(e: FirBooleanOperatorExpression): Expr? {
        mark(e)
        val pos = ctx.posOf(e)
        val a = expr(e.leftOperand)
        var b: Expr? = null
        val effects = collect { b = expr(e.rightOperand) }
        val right = b
        if (a == null || right == null) return null
        val and = e.kind == LogicOperationKind.AND
        if (effects.isEmpty()) return if (and) And(a, right, pos) else Or(a, right, pos)
        val cond = temp("cond", KType.BoolT, pos)
        out += Let(cond, BoolLit(!and, pos), true, pos)
        out += If(if (and) a else Not(a, pos), assignInto(cond, effects, right), emptyList(), pos)
        return Var(cond, pos)
    }

    /** [stmts] then `target := value`; a model operation that computes [value] writes [target] directly. */
    private fun assignInto(
        target: Local,
        stmts: List<Stmt>,
        value: Expr,
    ): List<Stmt> {
        val last = stmts.lastOrNull()
        if (last is ModelOp && value is Var && last.out == value.local) {
            names -= value.local.name
            return stmts.dropLast(1) + last.copy(out = target)
        }
        return stmts + Assign(target, value, value.pos)
    }

    /** A string template: `TokenOf(n)` if it matches a sidecar template type (DESIGN-v0.md 2.9). */
    private fun template(e: FirStringConcatenationCall): Expr? {
        mark(e)
        val match = ctx.templateOf(e)
        if (match == null) {
            val shape = e.arguments.joinToString(" + ") { (it as? FirLiteralExpression)?.let { lit -> "\"${lit.value}\"" } ?: "<${it.resolvedType.lowerBoundIfFlexible().classId?.shortClassName}>" }
            val wanted = ctx.templates.joinToString { "\"${it.prefix}\${Long}${it.suffix}\"" }.ifEmpty { "none declared" }
            return unsupported("string template", "parts $shape match no sidecar template type ($wanted)", e)
        }
        val (template, long) = match
        e.arguments.forEach { if (it !== long) mark(it) }
        val n = expr(long) ?: return null
        return TokenOf(n, KType.Abs(template.type, false), ctx.posOf(e))
    }

    // ---- calls ----

    /** A call (DESIGN-v0.md 2.3): Kotlin operator, constructor, trusted model, trusted function or module helper. */
    private fun call(
        c: FirFunctionCall,
        valueUsed: Boolean,
    ): Expr? {
        mark(c)
        val pos = ctx.posOf(c)
        val sym = ctx.calleeOf(c) ?: return unsupported("unresolved call", "the call does not resolve", c)
        val id = sym.callableId
        val owner = id?.classId?.asString()
        val name = id?.callableName?.asString()
        val entries = ctx.entriesOf(sym)
        if (owner in setOf("kotlin/Long", "kotlin/Int") && entries.isEmpty()) return arithmetic(c, owner!!.removePrefix("kotlin/"), name!!)
        if (owner == "kotlin/Boolean" && name == "not") return expr(c.dispatchReceiver ?: c.explicitReceiver!!)?.let { Not(it, pos) }
        ctx.constructedClass(sym)?.let { cls -> return newObject(c, cls) { type -> temp("new", type, pos) } }
        if (entries.isNotEmpty()) return modelCall(c, entries, valueUsed)
        (sym as? FirNamedFunctionSymbol)?.let { f -> ctx.trusted[f]?.let { return trustedCall(c, it, valueUsed) } }
        (sym as? FirNamedFunctionSymbol)?.let { f -> ctx.index.functions[f]?.let { return inline(c, it, valueUsed) } }
        return unsupported("unknown call ${describe(sym)}", "neither a trusted model, a trusted function nor a helper of the module file (DESIGN-v0.md 2.3)", c)
    }

    private fun arithmetic(
        c: FirFunctionCall,
        type: String,
        name: String,
    ): Expr? {
        val op =
            when (name) {
                "plus" -> ArithOp.PLUS
                "minus" -> ArithOp.MINUS
                else -> return unsupported("$type ${OPERATOR_SYMBOLS[name] ?: name}", "v0 models only + and - on $type (DESIGN-v0.md 2.3)", c)
            }
        val a = expr(c.dispatchReceiver ?: c.explicitReceiver ?: return null)
        val b = expr(c.arguments.single())
        if (a == null || b == null) return null
        return Arith(op, a, b, ctx.assumption(c), ctx.posOf(c))
    }

    /** `New` for a sidecar class constructor (DESIGN-v0.md 2.11 rule 6); [local] declares the object's local. */
    private fun newObject(
        c: FirFunctionCall,
        cls: ObjClass,
        local: (KType) -> Local,
    ): Expr? {
        mark(c)
        // DESIGN-B.md 3.3 rule 4: objects of a class a fresh function makes come only from that function.
        if (cls.name in ctx.freshFunctions.values) {
            return unsupported("${cls.name} constructor", "${cls.name} objects come only from a `returns fresh ${cls.name}` trusted function, so that P_once counts each one (DESIGN-B.md 3.3 rule 4)", c)
        }
        val values = linkedMapOf<String, Expr>()
        // The fields the call gives an argument, also an unsupported one: those take no default.
        val given = mutableSetOf<String>()
        // The model operations that prepare a passed object (A1), by field, in source order.
        val prepared = mutableListOf<Pair<kv.kvir.ObjField, FirFunctionCall>>()
        var ok = true
        // Arguments in source order: Kotlin evaluates them so. An argument for no sidecar field is evaluated for its effects.
        for ((arg, param) in c.resolvedArgumentMapping.orEmpty()) {
            val field = cls.fields.find { it.kotlin == param.name.asString() }
            field?.let { given += it.name }
            val v =
                when {
                    field == null -> expr(arg)
                    field.model != null -> flattenedInit(arg, c, field, prepared)
                    else -> expr(arg, field.type)
                }
            if (v == null) ok = false else if (field != null) values[field.name] = v
        }
        for (f in cls.fields.filter { it.name !in given }) {
            val default = cls.defaults[f.name]
            val problem = flattenReason(f)
            if (default != null && problem == null) {
                values[f.name] = default
                continue
            }
            ok = false
            if (default == null) {
                unsupported("constructor default of ${f.kotlin}", "${cls.name}(...) gives ${f.kotlin} no argument and its default is not a constant", c)
            } else {
                unsupported("flattened field ${f.kotlin}", problem!!, c)
            }
        }
        if (!ok) return null
        val v = local(KType.RefT(cls.name, false))
        out += New(v, cls, values, ctx.posOf(c))
        owned += v
        // A1: nothing else reaches a prepared object, so its operations may run after the construction.
        for ((field, op) in prepared) {
            val entry = ctx.entriesOf(op).first { it.model == field.model && it.role == Role.OP }
            if (useCheck(entry, op)) modelOp(entry, FieldTarget(Var(v, ctx.posOf(c)), field), emptyList(), op)
        }
        return Var(v, ctx.posOf(c))
    }

    /** Every reason why [field] is not flattened (ModuleContext.flattenProblems), with its position; null for a valid field. */
    private fun flattenReason(field: kv.kvir.ObjField): String? = ctx.flattenProblems(field).takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.reason} at ${where(it.pos)}" }

    /**
     * The initial value of flattened [field], which construction [c] gives [arg]: the argument of a new model
     * object, e.g. `Semaphore(1)` is 1. The model operations that prepare the object before the pass (AI-CODE.md
     * 14.1 A1, ModuleContext.madeObject) go to [prepared].
     */
    private fun flattenedInit(
        arg: FirExpression,
        c: FirFunctionCall,
        field: kv.kvir.ObjField,
        prepared: MutableList<Pair<kv.kvir.ObjField, FirFunctionCall>>,
    ): Expr? {
        flattenReason(field)?.let { return unsupported("flattened field ${field.kotlin}", it, arg) }
        // The flattening check found no problem, so every construction passes a new object.
        val made = ctx.madeObject(arg, c, field) as Made.New
        made.ops.forEach { prepared += field to it }
        val local = made.local ?: run {
            // The apply or also call with its lambda; its operations run after the construction (newObject).
            if (made.ops.isNotEmpty()) markAll(arg)
            return initialCount(made.ctor, field)
        }
        mark(arg)
        // Null if the declaration was not lowered; that is reported there.
        return madeCounts[local.symbol]
    }

    /** The available permits that model constructor [ctor] of [field] gives, e.g. `Semaphore(1)` is 1. */
    private fun initialCount(
        ctor: FirFunctionCall,
        field: kv.kvir.ObjField,
    ): Expr? {
        mark(ctor)
        if (field.model == TrustedModels.KOTLINX_SEMAPHORE_MODEL) {
            // Literal arguments, checked with the field's other constructions (ModuleContext.semaphoreMaximum).
            val (count, _) = ctx.kotlinxPermits(ctor) ?: return unsupported("flattened field ${field.kotlin}", "kotlinx Semaphore(...) needs Int literals with 1 <= permits and 0 <= acquiredPermits <= permits", ctor)
            markAll(ctor)
            return IntLit(count, ctx.posOf(ctor))
        }
        return expr(ctor.arguments.single(), field.type)
    }

    /**
     * A1: a local `val s = Semaphore(...)` that a construction passes ([ModuleContext.madeLocal]). It gets no
     * statement: its operations run on the new entry's field (newObject). An initial count that is not a literal is
     * kept in a local here, so that the construction reads the value of this point.
     */
    private fun madeLocalVal(
        p: FirProperty,
        field: kv.kvir.ObjField,
        made: Made.New,
    ) {
        markAll(p)
        val init = initialCount(made.ctor, field) ?: return
        if (init is IntLit) {
            madeCounts[p.symbol] = init
            return
        }
        val pos = ctx.posOf(p)
        val t = temp("permits", KType.IntT, pos)
        out += Let(t, init, false, pos)
        madeCounts[p.symbol] = Var(t, pos)
    }

    /** The initial count of each local that holds a new model object (A1), by symbol. */
    private val madeCounts = IdentityHashMap<FirBasedSymbol<*>, Expr>()

    /** The objects this action created: New and Fresh locals. With the entry, the targets of a local alias (A3). */
    private val owned = mutableSetOf<Local>()

    private fun useCheck(
        entry: Entry,
        c: FirElement,
        inAction: Boolean = true,
    ): Boolean {
        if (entry.model in ctx.uses) return true
        unsupported("trusted model ${entry.model}", "the call needs model ${entry.model}, which the sidecar does not `use`", c, inAction)
        return false
    }

    /** A call of a built-in model (DESIGN-v0.md 4.3). */
    private fun modelCall(
        c: FirFunctionCall,
        entries: List<Entry>,
        valueUsed: Boolean,
    ): Expr? {
        val first = entries.first()
        return when (first.role) {
            Role.ACTION -> unsupported("nested compute", "an action does not access its map except through its entry (DESIGN-v0.md 4.3)", c)
            Role.RACY_READ -> unsupported("map read ${first.name} inside an action", "inside an action the map is read only through compute's entry (DESIGN-v0.md 4.3)", c)
            Role.CTOR -> {
                val cls = if (first.name == "<init>") first.owner.substringAfterLast('/') else first.name
                unsupported("new $cls", "a ${first.model} object is modeled only as a flattened field of a new object or as a cell", c)
            }
            Role.NONDET, Role.CLOCK -> nondet(c, first)
            Role.OPERATION_BODY -> unsupported("${first.model} inside an action", "a Mono.fromCallable lambda is the body of an operation function, not a value inside an action (DESIGN-v0.md 8.3)", c)
            Role.CONVERSION -> expr(c.dispatchReceiver ?: c.explicitReceiver ?: return null)
            Role.NO_EFFECT -> {
                if (!useCheck(first, c)) return null
                markAll(c.dispatchReceiver)
                c.arguments.forEach(::pureArgument)
                if (valueUsed) unsupported("value of ${first.name}", "a ${first.model} call has no modeled value", c) else null
            }
            Role.OP -> operation(c, entries)
        }
    }

    /** A model value with no contract: a clock read, or a NONDET call or property of the module map, e.g. `lockMap.size`. */
    private fun nondet(
        e: FirQualifiedAccessExpression,
        entry: Entry,
    ): Expr? {
        if (!useCheck(entry, e)) return null
        if (entry.role == Role.NONDET && ctx.stateRead(e.dispatchReceiver) == null) return unsupported("${entry.name} on ${sourceText(e)}", "not the module map", e)
        markAll(e.dispatchReceiver)
        val pos = ctx.posOf(e)
        val n = temp("n", KType.IntT, pos)
        out += Nondet(listOf(n), entry.model, pos)
        return Var(n, pos)
    }

    /** An argument of a call with no effect: it must be pure; its value is not translated (DESIGN-v0.md 2.3, 2.13 rule 3). */
    private fun pureArgument(e: FirExpression) {
        markAll(e)
        var effect: FirElement? = null
        e.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    // Pure: reads, literals, templates, Kotlin Long/Int/Boolean operators, model reads (`get`, mappingCount).
                    val pure =
                        when (element) {
                            is FirFunctionCall -> {
                                val sym = ctx.calleeOf(element)
                                sym?.callableId?.classId?.asString() in setOf("kotlin/Long", "kotlin/Int", "kotlin/Boolean") ||
                                    sym?.let { ctx.entriesOf(it) }.orEmpty().any { it.name == "get" || it.role == Role.NONDET }
                            }
                            is FirAnonymousFunctionExpression, is FirVariableAssignment -> false
                            else -> true
                        }
                    if (!pure && effect == null) effect = element
                    element.acceptChildren(this)
                }
            },
        )
        effect?.let { unsupported("call in a log argument", "an argument of a call with no effect must be pure", it) }
    }

    /** A model operation on a flattened field, the module counter or a cell: a call, or a property such as `availablePermits`. */
    private fun operation(
        c: FirQualifiedAccessExpression,
        entries: List<Entry>,
    ): Expr? {
        val pos = ctx.posOf(c)
        val receiver = c.dispatchReceiver?.let { stripSmartCasts(it) } ?: return null
        val read = receiver as? FirPropertyAccessExpression ?: return unsupported("${entries.first().name} on ${sourceText(receiver)}", "the receiver is not a flattened field, the module counter or a cell", c)
        val sym = ctx.calleeOf(read)?.let { cellParams[it] ?: it }
        if (sym != null && sym in madeCounts) {
            // AI-CODE.md 14.1 A1: the operation runs on the new entry's field right after the construction (newObject).
            markAll(c)
            return null
        }
        val field = ctx.fieldOf(sym)
        val state = ctx.stateOf(sym)
        val isLocal = sym is FirPropertySymbol && sym.isLocal && sym !in locals
        val entry =
            entries.find {
                when {
                    field?.model != null -> it.model == field.model
                    state != null -> it.model == TrustedModels.COUNTER
                    isLocal -> it.model == TrustedModels.CELL
                    else -> false
                }
            } ?: return unsupported("${entries.first().name} on ${sourceText(receiver)}", "the receiver is not a flattened field, the module counter or a cell", c)
        if (!useCheck(entry, c)) return null
        // The cell model has only the calls set and get.
        if (isLocal) return cellOperation(c as FirFunctionCall, read, sym, entry)
        mark(read)
        val target =
            if (field != null) {
                flattenReason(field)?.let { return unsupported("flattened field ${field.kotlin}", it, c) }
                FieldTarget(obj(read.dispatchReceiver) ?: return null, field)
            } else {
                markAll(read.dispatchReceiver)
                StateTarget(state!!)
            }
        val args = (c as? FirFunctionCall)?.arguments.orEmpty().map { expr(it) ?: return null }.toMutableList()
        // kotlinx release: its proof obligation `count < maximum` reads the field's maximum (TrustedModels).
        if (entry.model == TrustedModels.KOTLINX_SEMAPHORE_MODEL && entry.name == "release") args += IntLit(ctx.semaphoreMax(field!!)!!, pos)
        return modelOp(entry, target, args, c)
    }

    /** The ModelOp of [entry] at call [c]; its value is a new local for a Bool or Long result. */
    private fun modelOp(
        entry: Entry,
        target: kv.kvir.Target,
        args: List<Expr>,
        c: FirQualifiedAccessExpression,
    ): Expr? {
        val pos = ctx.posOf(c)
        val result =
            when (entry.returns) {
                Returns.BOOL -> temp("cond", KType.BoolT, pos)
                Returns.LONG -> temp("n", KType.IntT, pos)
                else -> null
            }
        // An unbounded operation (incrementAndGet) is a call.
        out += ModelOp(result, entry.op, target, args, if (entry.unbounded) ctx.assumption(c as FirFunctionCall) else null, pos)
        return result?.let { Var(it, pos) }
    }

    /** A cell `set` or `get` (DESIGN-v0.md 2.5): an Assign to the cell's local, or a read of it. */
    private fun cellOperation(
        c: FirFunctionCall,
        read: FirPropertyAccessExpression,
        sym: FirBasedSymbol<*>,
        entry: Entry,
    ): Expr? {
        mark(read)
        val cell = cell(sym, read) ?: return null
        val pos = ctx.posOf(c)
        return when (entry.name) {
            "set" -> {
                val v = expr(c.arguments.single(), cell.local.type) ?: return null
                out += Assign(cell.local, v, pos)
                null
            }
            else -> Var(cell.local, pos)
        }
    }

    /** The cell for local [sym], checked on first use (DESIGN-v0.md 2.5). */
    private fun cell(
        sym: FirBasedSymbol<*>,
        use: FirElement,
        inAction: Boolean = true,
    ): Cell? {
        cells[sym]?.let { return it }
        if (op == null) return unsupported("cell in a stray action", "cells belong to an operation; no sidecar operation names this action", use, inAction)
        ctx.cellProblem(sym, found)?.let { return unsupported("cell escapes", "${it.reason} at ${where(it.pos)}", use, inAction) }
        val decl = ctx.declarationOf(sym) as FirProperty
        val init = decl.initializer as FirFunctionCall
        val elementType = ctx.typeOf(decl).lowerBoundIfFlexible().typeArguments.firstOrNull()?.type
        // AtomicReference<T> holds a T; AtomicBoolean holds a Boolean.
        val type = if (elementType != null) ktype(elementType, sym, use, inAction) ?: return null else KType.BoolT
        val lit = init.arguments.single() as FirLiteralExpression
        val initValue = ctx.literal(lit, type, ctx.posOf(lit)) ?: return unsupported("cell initial value", "the initial value does not fit the cell type $type", use, inAction)
        val pos = ctx.posOf(decl)
        val local = declare(sym, decl.name.asString(), type, pos, variable = false)
        return Cell(local, initValue, pos).also { cells[sym] = it }
    }

    /** A trusted project function (DESIGN-v0.md 4.2): a clock read or a non-deterministic call bound by its contract. */
    private fun trustedCall(
        c: FirFunctionCall,
        t: TrustedDecl,
        valueUsed: Boolean,
    ): Expr? {
        val pos = ctx.posOf(c)
        val model = describe(ctx.calleeOf(c))
        markAll(c.dispatchReceiver)
        if (t.fresh != null || t.throws) return freshOrThrowing(c, t, valueUsed)
        // G1: only an action can mark a generated value; outside one, it would need a reservation (DESIGN-D.md gPend).
        // G1: only an object module has the ghost record that marks a generated value; an instance module has none.
        if (t.unique != null && ctx.kind == ModuleKind.INSTANCE) return unsupported("call to generator $model", "the tool translates a call of a '= unique' generator only inside an action of an object module, whose ghost record marks the value", c)
        if (c.arguments.map { expr(it) }.any { it == null }) return null
        t.unique?.let { type ->
            val v = temp(t.shortName, KType.Abs(type.text, false), pos)
            out += Generate(v, KType.Abs(type.text, false), model, pos)
            return Var(v, pos)
        }
        if (t.clock) {
            val n = temp(t.shortName, KType.IntT, pos)
            out += Nondet(listOf(n), model, pos)
            return Var(n, pos)
        }
        if (!t.effectsNone) return unsupported("call to $model", "a trusted function without 'effects none' may change state the model does not see", c)
        // Named by a sidecar `free a, b = call f`: the values are free values (method parameters); else fresh locals.
        val bound = named.find { (item, target) -> item.source is FreeSource.Call && target === c }?.first?.names?.map { it.text }
        val outs =
            (t.returns + t.ghosts).mapIndexed { i, v ->
                val type =
                    when (val n = v.type.text) {
                        "Bool" -> KType.BoolT
                        "Int" -> KType.IntT
                        else -> KType.Abs(n, false)
                    }
                if (bound == null) return@mapIndexed temp(v.name.text, type, pos)
                names += bound[i]
                Local(bound[i], type, pos).also { free[bound[i]] = FreeValue(it, NondetCall(model, pos), bound[i], "$model(...)") }
            }
        out += Nondet(outs, model, pos)
        if (t.returns.isEmpty()) return if (valueUsed) unsupported("value of $model", "the trusted function declares no result", c) else null
        return Var(outs.first(), pos)
    }

    /**
     * A call of a trusted `returns fresh` or `throws` function (DESIGN-B.md 3.2, 2.7), in an action or in the
     * operation section. Its values (named results, ghost values, then the throw flag) are a Nondet: the names a
     * sidecar `free ... = call` binds to the operation's first call, or new locals. A throw flag raises: `if (flag)
     * raise`, and the statements after it move into the else branch. A fresh function then yields a new object.
     * An argument of a model type is lowered; any other one must be pure, since the function's effects are reviewed.
     */
    private fun freshOrThrowing(
        c: FirFunctionCall,
        t: TrustedDecl,
        valueUsed: Boolean,
    ): Expr? {
        val pos = ctx.posOf(c)
        val model = describe(ctx.calleeOf(c))
        if (!t.effectsNone) return unsupported("call to $model", "a trusted function without 'effects none' may change state the model does not see", c)
        var lowered = true
        for (arg in c.arguments) {
            if (isModelType(arg.resolvedType)) lowered = expr(arg) != null && lowered else pureArgument(arg)
        }
        if (!lowered) return null
        val bound = named.find { (item, target) -> item.source is FreeSource.Call && target === c }?.first?.names?.map { it.text }
        val types = (t.returns + t.ghosts).map { v -> v.name.text to sidecarType(v.type.text) } + listOfNotNull(("cond" to KType.BoolT).takeIf { t.throws })
        val outs =
            types.mapIndexed { i, (name, type) ->
                if (bound == null) return@mapIndexed temp(name, type, pos)
                names += bound[i]
                Local(bound[i], type, pos).also { free[bound[i]] = FreeValue(it, NondetCall(model, pos), bound[i], "$model(...)") }
            }
        if (outs.isNotEmpty()) out += Nondet(outs, model, pos)
        if (t.throws) out += If(Var(outs.last(), pos), listOf(Raise(pos)), emptyList(), pos)
        val cls = t.fresh?.let { f -> ctx.classes.find { it.name == f.text } }
        if (cls != null) {
            val r = temp("r", KType.RefT(cls.name, false), pos)
            out += Fresh(r, cls, t.shortName, pos)
            owned += r
            if (section) freshSeen = true
            return Var(r, pos)
        }
        if (t.returns.isEmpty()) return if (valueUsed) unsupported("value of $model", "the trusted function declares no result", c) else null
        return Var(outs.first(), pos)
    }

    /** The KVIR type of a sidecar type name in a trusted function's results. */
    private fun sidecarType(n: String): KType =
        when (n) {
            "Bool" -> KType.BoolT
            "Int" -> KType.IntT
            else -> KType.Abs(n, false)
        }

    /** True if values of Kotlin type [t] are in the model: Long, Int, Boolean, String, a key class or a sidecar class. */
    private fun isModelType(t: ConeKotlinType): Boolean {
        val low = t.lowerBoundIfFlexible()
        return low.classId?.asString() in setOf("kotlin/Long", "kotlin/Int", "kotlin/Boolean", "kotlin/String") || ctx.absOfType(low) != null || ctx.classOfType(low) != null
    }

    /**
     * Inlines a helper of the module file (DESIGN-v0.md 2.3): its parameters become locals, except that an object
     * parameter is the object it gets; its result is the value.
     */
    private fun inline(
        c: FirFunctionCall,
        fn: FirNamedFunction,
        valueUsed: Boolean,
    ): Expr? {
        val pos = ctx.posOf(c)
        if (fn.symbol in inlining) return unsupported("recursive helper ${fn.name}", "a helper that calls itself, directly or not, cannot be inlined (DESIGN-v0.md 2.3)", c)
        if (fn.visibility == Visibilities.Local) return unsupported("call to local function ${fn.name}", "v0 inlines only member and top-level helpers", c)
        val receiver = c.dispatchReceiver
        if (receiver != null && receiver !is FirThisReceiverExpression && receiver !is FirResolvedQualifier) {
            val owner = (ctx.index.parent(fn) as? FirRegularClass)?.takeIf { ctx.classOf(it.symbol) != null }
                ?: return unsupported("helper call on ${sourceText(receiver)}", "v0 inlines helpers of this object or class, and pure member functions of a module class (AI-CODE.md 14.1 A5)", c)
            return memberHelper(c, fn, owner, receiver, valueUsed)
        }
        markAll(receiver)
        return inlineBody(c, fn, valueUsed)
    }

    /**
     * A member function of a sidecar class, called on the entry or on an object this action created (AI-CODE.md
     * 14.1 A5): inlined with `this` bound to that object. It must be final, so the call runs this body, and pure:
     * the inlined statements only declare locals and compute values; no field write, model operation, new object
     * or non-deterministic call.
     */
    private fun memberHelper(
        c: FirFunctionCall,
        fn: FirNamedFunction,
        owner: FirRegularClass,
        receiver: FirExpression,
        valueUsed: Boolean,
    ): Expr? {
        if (fn.status.modality != Modality.FINAL) return unsupported("open member helper ${fn.name}", "an override of ${fn.name} may run instead of this body", c)
        val r = expr(receiver) ?: return null
        val target = aliasTarget(r) ?: return unsupported("helper call on ${sourceText(receiver)}", "the receiver is neither the entry nor an object the action created (W6)", c)
        val saved = thisBindings.put(owner.symbol, target)
        var v: Expr? = null
        val body =
            try {
                collect { v = inlineBody(c, fn, valueUsed) }
            } finally {
                if (saved == null) thisBindings.remove(owner.symbol) else thisBindings[owner.symbol] = saved
            }
        if (!pure(body, mutableSetOf())) return unsupported("member helper ${fn.name} with effects", "v0 inlines a member function of a module class only if it is pure: it reads fields and computes a value (AI-CODE.md 14.1 A5)", c)
        out += body
        return v
    }

    /** True if [stmts] only compute values: lets, ifs, and assignments of locals they declare ([declared]). */
    private fun pure(
        stmts: List<Stmt>,
        declared: MutableSet<Local>,
    ): Boolean =
        stmts.all { s ->
            when (s) {
                is Let -> {
                    declared += s.v
                    true
                }
                is Assign -> s.v in declared
                is If -> pure(s.then, declared) && pure(s.els, declared)
                else -> false
            }
        }

    /** The body of helper [fn] at call [c], inlined: its parameters become locals, except that an object parameter is the object it gets. */
    private fun inlineBody(
        c: FirFunctionCall,
        fn: FirNamedFunction,
        valueUsed: Boolean,
    ): Expr? {
        helpers += fn
        mark(fn)
        val mapping = c.resolvedArgumentMapping.orEmpty()
        // After an unsupported argument the other ones and the body are lowered only to report what else they hold (1.5).
        var failed = false
        for (param in fn.valueParameters) {
            mark(param)
            val arg = mapping.entries.find { it.value === param }?.key ?: param.defaultValue
            if (arg == null) unsupported("argument ${param.name}", "no argument and no default", c)
            // A cell argument: the parameter is a second name for the cell, so the helper's set and get are the cell's
            // (DESIGN-v0.md 2.5 rule 7); cellProblem checks that the helper uses it for nothing else.
            val read = arg?.let(::unwrap) as? FirPropertyAccessExpression
            val cellSym = (read?.let(ctx::calleeOf) as? FirPropertySymbol)?.takeIf { it.isLocal && ctx.isCellCandidate(it) }
            if (cellSym != null) {
                mark(read)
                cellParams[param.symbol] = cellSym
                if (cell(cellSym, read!!) == null) failed = true
                continue
            }
            val type = ktype(ctx.typeOf(param), param.symbol, param)
            val v = if (arg != null && type != null) expr(arg, type) else null
            if (type == null || v == null) {
                failed = true
                continue
            }
            // An object argument (the entry or an object the action created) binds the parameter itself: a Let would
            // be a second name for the object (W6), with the parameter's non-null type, which the entry lacks (W5).
            if (v is Var && v.type is KType.RefT) {
                locals[param.symbol] = v.local
                continue
            }
            val p = ctx.posOf(param)
            out += Let(declare(param.symbol, param.name.asString(), type, p), v, false, p)
        }
        val body = fn.body ?: return unsupported("helper ${fn.name} without body", "nothing to inline", c)
        mark(body)
        inlining.addLast(fn.symbol)
        try {
            body.statements.dropLast(1).forEach(::statement)
            val last = body.statements.lastOrNull()
            if (last is FirReturnExpression && last.target.labeledElement === fn) {
                mark(last)
                val type = ktype(fn.returnTypeRef.coneType, fn.symbol, fn)
                val value = if (type != null || !isNullLiteral(last.result)) expr(last.result, type) else null
                return value.takeIf { type != null && !failed }
            }
            last?.let(::statement)
            return if (valueUsed) unsupported("value of helper ${fn.name}", "the helper returns no value at its end", c) else null
        } finally {
            inlining.removeLast()
        }
    }

    // ---- the operation ----

    /**
     * Where a `fun` operation holds its action (DESIGN-v0.md 8.3, model reactor.Mono.fromCallable): the function, if
     * the compute call is directly in it; or the lambda of `Mono.fromCallable`, if that call is the whole function
     * body (an expression body or a single return) and its lambda holds the compute call directly. Every other shape
     * is UNSUPPORTED: any other lambda around the compute call, a second or nested fromCallable, a fromCallable
     * without the compute call, and a chained call on the Mono. Null for an operation selected by `compute in`, for
     * a stray action, and after a report.
     */
    private fun operationScope(): FirFunction? {
        val fn = found.inFunction
        if (op?.selector !is Selector.Fun || fn == null) return null

        // The shape is outside the action: its nodes stay in the ledger.
        fun fail(
            what: String,
            reason: String,
            e: FirElement,
        ): FirFunction? = unsupported(what, reason, e, inAction = false)

        val shape = "v0 reads a fun operation from its body, or from the lambda of the one Mono.fromCallable that is its whole body (DESIGN-v0.md 8.3)"
        // fromCallable calls inside the action are reported by the action lowering.
        val action = ctx.index.subtree(call).toSet()
        val bodies =
            ctx.index.subtree(fn).filter { it !in action }.map { ctx.index.nodes[it] }.filterIsInstance<FirFunctionCall>()
                .filter { c -> ctx.entriesOf(c).any { it.role == Role.OPERATION_BODY } }
        val lambdas = found.scopes.drop(found.scopes.indexOf(fn) + 1)
        if (lambdas.isEmpty()) {
            val other = bodies.firstOrNull() ?: return fn
            return fail("Mono.fromCallable without the action", "its lambda holds no compute call; the action of ${fn.name} is outside it (DESIGN-v0.md 8.3)", other)
        }
        for ((i, lambda) in lambdas.withIndex()) {
            val holder = callOf(lambda)
            val isBody = holder != null && bodies.any { it === holder }
            if (i == 0 && isBody) continue
            val what =
                when {
                    isBody -> "nested Mono.fromCallable"
                    holder != null -> "compute inside the lambda of ${describe(ctx.calleeOf(holder))}"
                    else -> "compute inside a lambda"
                }
            return fail(what, shape, holder ?: lambda)
        }
        val fc = callOf(lambdas.first())!!
        bodies.firstOrNull { it !== fc }?.let { return fail("second Mono.fromCallable", "an operation function holds one Mono.fromCallable, whose lambda is the operation body (DESIGN-v0.md 8.3)", it) }
        val whole = (fn.body?.statements?.singleOrNull() as? FirReturnExpression)?.takeIf { it.target.labeledElement === fn }?.result?.let(::unwrap)
        if (whole !== fc) {
            val chained = ctx.index.subtree(fn).map { ctx.index.nodes[it] }.filterIsInstance<FirQualifiedAccessExpression>().firstOrNull { unwrap(it.explicitReceiver) === fc }
            if (chained != null) {
                return fail(
                    "chained call ${ctx.calleeOf(chained)?.name ?: sourceText(chained)} on Mono.fromCallable",
                    "the model covers a Mono.fromCallable that is the whole body of ${fn.name}; an operator on the Mono changes when and how often the lambda runs (DESIGN-v0.md 8.3)",
                    chained.calleeReference,
                )
            }
            return fail("Mono.fromCallable that is not the whole body", "v0 accepts Mono.fromCallable only as the whole body of ${fn.name}: an expression body or a single return (DESIGN-v0.md 8.3)", fc)
        }
        if (!useCheck(ctx.entriesOf(fc).first { it.role == Role.OPERATION_BODY }, fc, inAction = false)) return null
        return lambdas.first()
    }

    /** The call that takes [lambda] as an argument, or null. */
    private fun callOf(lambda: FirFunction): FirFunctionCall? {
        var x = ctx.index.parent(lambda)
        while (x != null && x !is FirFunctionCall && x !is FirFunction) x = ctx.index.parent(x)
        return x as? FirFunctionCall
    }

    /**
     * The operation result (W10): the one final `return` in [scope], which is the operation function or its
     * Mono.fromCallable lambda (whose last expression is a return; DESIGN-v0.md 8.3). Its value reads cells, constants
     * and the reserved val ([resultValue]). The early return of the fast path [fastReturn] (G3) does not count.
     */
    private fun operationResult(
        scope: FirFunction?,
        fastReturn: FirReturnExpression?,
    ): Pair<Local, Expr>? {
        val item = op?.result ?: return null
        val fn = found.inFunction

        // The result is computed outside the action: its nodes stay in the ledger.
        fun fail(
            reason: String,
            e: FirElement,
        ): Nothing? = unsupported("operation result", reason, e, inAction = false)

        if (op.selector !is Selector.Fun || fn == null) return fail("an operation selected by 'compute in' has no function result", call)
        // An operation shape v0 does not read is reported by operationScope.
        scope ?: return null
        val name = if (scope === fn) fn.name.asString() else "the Mono.fromCallable lambda of ${fn.name}"
        val returns = mutableListOf<FirReturnExpression>()
        scope.body?.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (element is FirReturnExpression && element.target.labeledElement === scope && element !== fastReturn) returns += element
                    element.acceptChildren(this)
                }
            },
        )
        val r = returns.singleOrNull() ?: return fail("v0 reads the result from exactly one return; $name has ${returns.size}", scope)
        if (scope.body?.statements?.lastOrNull() !== r) return fail("the return is not the last statement of $name", r)
        val e = unwrap(r.result)!!
        val v = resultValue(e) ?: return null
        return Local(item.name.text, v.type, ctx.posOf(e)) to v
    }

    /**
     * A part of the operation result (W10, DESIGN-D.md 6.5 and 7): a cell `get`, a constant, the reserved val, or an
     * if-else, `&&`, `||` or `!` of such parts. Every part is thread-local or fixed after the action, so the value
     * at the commit point is the value the function returns. Its nodes stay in the ledger. Null after a report.
     */
    private fun resultValue(e: FirExpression): Expr? {
        fun fail(
            reason: String,
            at: FirElement,
        ): Nothing? = unsupported("operation result", reason, at, inAction = false)
        val x = unwrap(e)!!
        val pos = ctx.posOf(x)
        val callee = (x as? FirFunctionCall)?.let { ctx.calleeOf(it) }?.callableId
        return when {
            x is FirFunctionCall && ctx.entriesOf(x).any { it.model == TrustedModels.CELL && it.name == "get" } -> {
                val read = unwrap(x.dispatchReceiver) as? FirPropertyAccessExpression ?: return fail("not a cell", x)
                val sym = ctx.calleeOf(read) ?: return fail("not a cell", x)
                Var((cells[sym] ?: cell(sym, read, inAction = false) ?: return null).local, pos)
            }
            x is FirLiteralExpression -> ctx.literal(x, ktype(x.resolvedType, null, x, inAction = false) ?: return null, pos) ?: fail("constant ${x.value}", x)
            x is FirPropertyAccessExpression && reserveSite != null && ctx.calleeOf(x) == reserveSite.decl.symbol ->
                reservedValue(reserveSite, x, inAction = false)?.let { Var(it, pos) }
            x is FirFunctionCall && callee?.classId?.asString() == "kotlin/Boolean" && callee.callableName.asString() == "not" ->
                resultValue(x.dispatchReceiver ?: x.explicitReceiver!!)?.let { a -> if (a.type == KType.BoolT) Not(a, pos) else fail("! of a ${a.type}", x) }
            x is FirBooleanOperatorExpression -> {
                val a = resultValue(x.leftOperand)
                val b = resultValue(x.rightOperand)
                if (a == null || b == null) return null
                if (a.type != KType.BoolT || b.type != KType.BoolT) return fail("${x.kind} of ${a.type} and ${b.type}", x)
                if (x.kind == LogicOperationKind.AND) And(a, b, pos) else Or(a, b, pos)
            }
            x is FirWhenExpression -> resultIf(x)
            else -> fail("the result reads only cells, constants and the reserved val, also inside an if-else, &&, || or ! (W10, DESIGN-D.md 7); ${sourceText(x)} is none of them", x)
        }
    }

    /** `if (c) a else b` as a result part ([resultValue]): a branch that is the null literal takes the other one's type. */
    private fun resultIf(w: FirWhenExpression): Expr? {
        fun fail(reason: String): Nothing? = unsupported("operation result", reason, w, inAction = false)
        val values = w.branches.map { it.result.statements.singleOrNull() as? FirExpression }
        if (w.subjectVariable != null || w.branches.size != 2 || w.branches[1].condition !is FirElseIfTrueCondition || values.any { it == null }) {
            return fail("an if or when as the result is translated only as `if (c) a else b` with one value per branch (W10, DESIGN-D.md 7)")
        }
        val c = resultValue(w.branches[0].condition) ?: return null
        if (c.type != KType.BoolT) return fail("the condition is a ${c.type}")
        val lowered = values.map { v -> if (isNullLiteral(v!!)) null else resultValue(v) ?: return null }
        val known = lowered.filterNotNull()
        val t = known.firstOrNull()?.type ?: return fail("both branches are null")
        val canBeNull = lowered.any { it == null } || known.any { k -> canBeNull(k) }
        val type = if (canBeNull) nullable(t) ?: return fail("null where a $t is expected") else t
        if (known.any { (nullable(it.type) ?: it.type) != (nullable(type) ?: type) }) return fail("the branches have the types ${known.map { it.type }}")
        val (a, b) = lowered.zip(values).map { (l, v) -> l ?: NullLit(type, ctx.posOf(v!!)) }
        return Ite(c, a, b, type, ctx.posOf(w))
    }

    /**
     * Named free values the action does not read are parameters too (DESIGN-v0.md 2.12 rule 3). So are the names of
     * a `free ... = call F` item when the operation makes no call to F, and the name of a `free ... = read P` item
     * when the operation makes no read of P: an INFO says that the code does not use them (DESIGN-B.md 5.3 rule 6,
     * DESIGN-v0.md 2.12 rule 8), so that a mutant that drops the call or the read is FAILED, not ERROR.
     */
    private fun namedFreeValues() {
        for (item in op?.free.orEmpty()) {
            val src = item.source as? FreeSource.Call ?: continue
            if (named.any { it.first === item }) continue
            val t = ctx.trusted.values.find { it.shortName == src.name.text } ?: continue
            val pos = ctx.trusted.entries.find { it.value === t }?.key?.let { ctx.declarationOf(it) }?.let { ctx.posOf(it) } ?: at
            val types = (t.returns + t.ghosts).map { sidecarType(it.type.text) } + listOfNotNull(KType.BoolT.takeIf { t.throws })
            item.names.zip(types).forEach { (n, type) ->
                names += n.text
                free[n.text] = FreeValue(Local(n.text, type, pos), NondetCall(t.fn.text, pos), n.text, "${t.fn.text}(...)")
            }
            ctx.diagnostics += Diagnostic("I${at.line}_${at.col}", DiagnosticKind.INFO, "free ${item.names.joinToString { it.text }} = call ${t.shortName}: operation ${op!!.name.text} makes no call to ${t.shortName}, so the code does not use these parameters (DESIGN-B.md 5.3 rule 6)", at)
        }
        for ((item, target) in named) {
            val sym = target as? FirBasedSymbol<*> ?: continue
            if (sym in free || sym in locals) continue
            if (item.source is FreeSource.Read) {
                val name = item.names.single().text
                names += name
                val type = if ((sym as FirPropertySymbol).resolvedReturnType.classId?.asString() == "kotlin/Boolean") KType.BoolT else KType.IntT
                free[sym] = FreeValue(Local(name, type, at), OutsideRead(describe(sym), at), name, item.source.name.text)
                ctx.diagnostics += Diagnostic("I${at.line}_${at.col}", DiagnosticKind.INFO, "free $name = read ${item.source.name.text}: operation ${op!!.name.text} makes no read of it, so the code does not use this parameter (DESIGN-v0.md 2.12 rule 8)", at)
                continue
            }
            val decl = ctx.declarationOf(sym) ?: continue
            // The declaration is outside the action and its nodes are in the ledger: a type problem is reported
            // at it without marking it translated (W14).
            val type = ktype((sym as FirCallableSymbol<*>).resolvedReturnType, sym, decl, inAction = false) ?: continue
            val name = item.names.single().text
            names += name
            val local = Local(name, type, ctx.posOf(decl))
            val origin = if (item.source is FreeSource.This) InstanceVal(sym.callableId?.callableName?.asString() ?: name, local.pos) else Captured(local.pos)
            free[sym] = FreeValue(local, origin, name, if (item.source is FreeSource.This) "this.${item.source.name.text}" else item.source.name.text)
            freeSources += sym
        }
    }

    // ---- the operation section (DESIGN-B.md 2.6) ----

    /** The sidecar result of an instance module's operation: its name, and the function's return type made nullable. */
    private fun sectionResult(fn: FirNamedFunction): Local? {
        val item = op?.result ?: return null
        val t = ktype(fn.returnTypeRef.coneType, fn.symbol, fn, inAction = false) ?: return null
        return Local(item.name.text, nullable(t) ?: t, ctx.posOf(fn))
    }

    /**
     * The section of [fn]: its [relevance] statements in source order, with the action lowered at its call. A fresh
     * or throwing call the lowering did not reach (in a lambda the section does not inline, or in the receiver of an
     * unknown call) is unsupported: P_once would not count it (DESIGN-B.md 4.2).
     */
    private fun section(fn: FirNamedFunction): List<Stmt> {
        relevant = relevance(fn)
        section = true
        ran = false
        var body: List<Stmt> = collect { fn.body?.statements.orEmpty().forEach(::sectionStatement) }
        section = false
        // A Unit function may end without a return: that path returns no value.
        if (!ends(normalize(body))) body = body + Return(null, ctx.posOf(fn.body ?: fn))
        // W10: a result reads no field. This code is outside the subset, so it is unsupported and not a tool defect.
        body.walk().filterIsInstance<Return>().firstNotNullOfOrNull { r -> r.e?.walk()?.firstOrNull { it is FieldRead } }?.let {
            problems += Unsupported("operation result", "the result of an instance module reads no field of a map value (W10)", it.pos)
        }
        seeds.filter { it is FirFunctionCall && it !== call && ctx.index.id(it) !in translated }.forEach {
            unsupported("call ${sourceText(it)}", "a fresh or throwing call where the operation section does not translate it (DESIGN-B.md 2.6 rule 4)", it, inAction = false)
        }
        return body
    }

    /** The returns, the action call and the fresh or throwing calls of the operation function; see [relevance]. */
    private val seeds: MutableSet<FirElement> = Collections.newSetFromMap(IdentityHashMap())

    /**
     * DESIGN-B.md 2.6: the statements of [fn] the section translates. A statement counts if it holds a return of
     * [fn], the action call or a call of a `returns fresh` or `throws` trusted function (not counting the action's
     * own lambda), or if it declares or assigns a local that a counted statement reads (the action's lambda and key
     * argument read free values, DESIGN-v0.md 2.12, so their reads do not count). Everything else stays in the ledger.
     */
    private fun relevance(fn: FirNamedFunction): Set<FirElement> {
        val skip = setOfNotNull(lambda.takeIf { kind == ActionKind.COMPUTE || kind == ActionKind.COMPUTE_IF_ABSENT }, call.arguments.firstOrNull())
        val statements = mutableListOf<FirStatement>()
        fn.body?.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (element in skip) return
                    if (element is FirBlock) statements += element.statements
                    val seed =
                        element === call ||
                            element is FirReturnExpression && element.target.labeledElement === fn ||
                            element is FirFunctionCall && (ctx.calleeOf(element) as? FirNamedFunctionSymbol)?.let { ctx.trusted[it] }?.let { it.fresh != null || it.throws } == true
                    if (seed) seeds += element
                    element.acceptChildren(this)
                }
            },
        )
        fun holds(
            s: FirElement,
            hit: (FirElement) -> Boolean,
        ): Boolean {
            var found = false
            s.accept(
                object : FirVisitorVoid() {
                    override fun visitElement(element: FirElement) {
                        if (found || element in skip) return
                        if (hit(element)) found = true else element.acceptChildren(this)
                    }
                },
            )
            return found
        }
        val holding = statements.filter { s -> holds(s) { it in seeds } }.toSet()
        val needed = mutableSetOf<FirBasedSymbol<*>>()
        val relevant = Collections.newSetFromMap(IdentityHashMap<FirElement, Boolean>()).apply { addAll(holding) }
        while (true) {
            val before = relevant.size
            for (s in statements.filter { it in relevant }) {
                s.accept(
                    object : FirVisitorVoid() {
                        override fun visitElement(element: FirElement) {
                            if (element in skip) return
                            // A nested statement counts on its own.
                            if (element !== s && element in statements && element !in relevant) return
                            if (element is FirPropertyAccessExpression) ctx.calleeOf(element)?.takeIf { (it as? FirPropertySymbol)?.isLocal == true }?.let { needed += it }
                            element.acceptChildren(this)
                        }
                    },
                )
            }
            statements.filter { it is FirProperty && it.symbol in needed }.forEach { relevant += it }
            // A statement that assigns a needed local counts too: a counted read may see the assigned value.
            statements.filter { s -> holds(s) { it is FirVariableAssignment && (it.lValue as? FirQualifiedAccessExpression)?.let(ctx::calleeOf)?.let { sym -> sym in needed } == true } }.forEach { relevant += it }
            if (relevant.size == before) return relevant
        }
    }

    /** A statement of the section: one that [relevant] does not hold stays in the ledger. */
    private fun sectionStatement(s: FirStatement) {
        if (s !in relevant) {
            // The statement stays in the ledger, but it runs: a call in it may throw (DESIGN-B.md 9.4 question 5).
            mayThrowIn(s)?.let { mayRaise(it) }
            return
        }
        when (s) {
            is FirProperty -> sectionVal(s)
            is FirReturnExpression -> sectionReturn(s)
            is FirWhenExpression -> sectionWhen(s, null)
            is FirBlock -> {
                mark(s)
                s.statements.forEach(::sectionStatement)
            }
            is FirVariableAssignment -> sectionAssign(s)
            is FirWhileLoop, is FirDoWhileLoop -> unsupported("loop", "a loop that reaches the result or the action is not modeled (DESIGN-B.md 2.6 rule 4)", s)
            is FirTryExpression -> unsupported("try expression", "a try that reaches the result or the action is not modeled (DESIGN-B.md 2.6 rule 4)", s)
            is FirThrowExpression -> unsupported("throw", "the section models exceptions of throws calls and !! only (DESIGN-B.md 2.7)", s)
            is FirFunctionCall -> sectionCall(s, valueUsed = false)
            is FirExpression -> expr(s)
            else -> unsupported(s::class.simpleName ?: "statement", "this FIR node is not translated in an operation section", s)
        }
    }

    /** A local `val` or `var` of the section. An object value keeps its local: the val is a second name for it. */
    private fun sectionVal(p: FirProperty) {
        // The action key's local stays a free source (DESIGN-v0.md 2.12): reads of it are the key k.
        if (locals[p.symbol] === key.local) return
        mark(p)
        val init = p.initializer ?: return run { unsupported("local ${p.name} without initializer", "the section translates a local declared with its value", p) }
        val type = ktype(ctx.typeOf(p), p.symbol, p) ?: return
        val v = expr(init, type) ?: return
        if (!p.isVar && v is Var && v.type is KType.RefT) {
            locals[p.symbol] = v.local
            return
        }
        val pos = ctx.posOf(p)
        out += Let(declare(p.symbol, p.name.asString(), type, pos), v, p.isVar, pos)
    }

    private fun sectionAssign(a: FirVariableAssignment) {
        mark(a)
        val lhs = a.lValue as? FirQualifiedAccessExpression
        lhs?.let(::mark)
        val local = lhs?.let { ctx.calleeOf(it) }?.let { locals[it] } ?: return run { unsupported("assignment", "the section assigns only its own local vars", a) }
        expr(a.rValue, local.type)?.let { out += Assign(local, it, ctx.posOf(a)) }
    }

    /**
     * `return e` of the operation function: [e] in result position (DESIGN-B.md 2.6 rule 1). Without a sidecar
     * result, the value is lowered only for the action or fresh and throwing calls it holds.
     */
    private fun sectionReturn(r: FirReturnExpression) {
        mark(r)
        if (r.target.labeledElement !== found.inFunction) return run { unsupported("return", "a return out of a lambda of the operation section", r) }
        if (op?.result == null && !holdsEffect(r.result)) {
            out += Return(null, ctx.posOf(r))
            return
        }
        resultPos(r.result, ctx.posOf(r))
    }

    /** The section's Return of [v]; an operation without a sidecar result returns no value. */
    private fun ret(
        v: Expr,
        pos: Pos,
    ): Stmt = Return(v.takeIf { op?.result != null }, pos)

    /** The type a returned value has: the sidecar result's. */
    private val resultType: KType? get() = found.inFunction?.let { ktype(it.returnTypeRef.coneType, it.symbol, it, inAction = false) }?.let { nullable(it) ?: it }

    /**
     * [e0] as the operation's result. `a ?: b` returns a if it is not null, else b; it stays one `?:` value if b has no
     * effect. `e!!` raises on null. getOrPut returns its read value or the putIfAbsent result. An if or when returns in
     * each branch. Other values are lowered, then returned.
     */
    private fun resultPos(
        e0: FirExpression,
        retPos: Pos,
    ) {
        val e = stripSmartCasts(e0) ?: return
        val pos = ctx.posOf(e)
        when {
            e is FirElvisExpression -> {
                mark(e)
                val a = expr(e.lhs) ?: return
                val before = ran
                val els = collect { resultPos(e.rhs, retPos) }
                val pure = (els.singleOrNull() as? Return)?.e
                if (pure != null) {
                    out += ret(Elvis(a, pure, pos), retPos)
                } else {
                    out += If(Cmp(CmpOp.NE, a, NullLit(nullable(a.type) ?: a.type, pos), pos), listOf(ret(a, retPos)), els, pos)
                }
                ran = ran || before
            }
            e is FirCheckNotNullCall -> {
                mark(e)
                val a = expr(e.arguments.single()) ?: return
                out += If(Cmp(CmpOp.EQ, a, NullLit(nullable(a.type) ?: a.type, pos), pos), listOf(Raise(pos)), listOf(ret(a, retPos)), pos)
            }
            e === call && found.kind == MapCall.GET_OR_PUT -> {
                mark(e)
                getOrPut { v -> ret(v, retPos) }
            }
            e is FirWhenExpression -> sectionWhen(e, retPos)
            else -> {
                val v = expr(e, resultType) ?: return
                out += ret(v, retPos)
            }
        }
    }

    /** An if or when of the section; with [retPos], each branch returns its value. */
    private fun sectionWhen(
        w: FirWhenExpression,
        retPos: Pos?,
    ) {
        mark(w)
        if (w.subjectVariable != null) return run { unsupported("when with subject", "the section translates `if` and `when` without subject", w) }
        out += sectionChain(w, 0, retPos)
    }

    private fun sectionChain(
        w: FirWhenExpression,
        i: Int,
        retPos: Pos?,
    ): List<Stmt> =
        collect {
            val b = w.branches.getOrNull(i) ?: return@collect
            mark(b.result)
            fun branch(): List<Stmt> {
                val before = ran
                val body =
                    collect {
                        val stmts = b.result.statements
                        if (retPos == null) {
                            stmts.forEach(::sectionStatement)
                        } else {
                            stmts.dropLast(1).forEach(::sectionStatement)
                            stmts.lastOrNull()?.let { last -> if (last is FirExpression) resultPos(last, retPos) else sectionStatement(last) }
                        }
                    }
                return body.also { ran = before }
            }
            if (b.condition is FirElseIfTrueCondition) {
                mark(b.condition)
                val before = ran
                out += branch()
                ran = ran || before
                return@collect
            }
            if (b.hasGuard) return@collect run { unsupported("when guard", "guards are not translated", b.condition) }
            val c = expr(b.condition) ?: return@collect
            val before = ran
            val then = branch()
            val ranThen = ran
            ran = before
            val els = sectionChain(w, i + 1, retPos)
            ran = ran || ranThen
            out += If(c, then, els, if (i == 0) ctx.posOf(w) else ctx.posOf(b.condition))
        }

    /**
     * A call of the section (DESIGN-B.md 2.6): the action, a racy read of a state map (2.4), let/also/run/apply with
     * an exactly-once lambda, a trusted function, a Kotlin operator. Any other call's value is a free value (rule 5).
     */
    private fun sectionCall(
        c: FirFunctionCall,
        valueUsed: Boolean,
    ): Expr? {
        mark(c)
        if (c === call) return runAction(valueUsed)
        val sym = ctx.calleeOf(c) ?: return unsupported("unresolved call", "the call does not resolve", c)
        (ctx.stateRead(c.dispatchReceiver) as? MapVar)?.let { return racyGet(c, it) }
        val id = sym.callableId
        if (id?.classId == null && id?.packageName?.asString() == "kotlin" && id.callableName.asString() in SCOPE_FUNCTIONS && c.extensionReceiver != null) {
            return scopeCall(c, id.callableName.asString(), valueUsed)
        }
        (sym as? FirNamedFunctionSymbol)?.let { f -> ctx.trusted[f]?.let { return trustedCall(c, it, valueUsed) } }
        val owner = id?.classId?.asString()
        if (owner in setOf("kotlin/Long", "kotlin/Int", "kotlin/Boolean")) return call(c, valueUsed)
        ctx.constructedClass(sym)?.let { return unsupported("${it.name} constructor", "the operation section does not construct module objects; ${it.name} objects come from actions or fresh functions", c) }
        // Rule 5: an unmodeled call's value is a free value; an argument that runs a fresh, throwing or action call is lowered for that.
        for (arg in c.arguments) if (holdsEffect(arg)) expr(arg)
        if (!modeledCall(c)) mayRaise(c)
        if (!valueUsed) return null
        val type = ktype(c.resolvedType, ctx.slotOf(c), c) ?: return null
        if (type is KType.RefT && !opaque(type)) return unsupported("module object from an unknown call", "a ${type.cls} that neither an action nor a fresh function made", c)
        return computed(c, type)
    }

    /** True if [e] holds the action call or a call of a `returns fresh` or `throws` trusted function. */
    private fun holdsEffect(e: FirElement): Boolean {
        var found = false
        e.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (found) return
                    found = element === call || element is FirFunctionCall && (ctx.calleeOf(element) as? FirNamedFunctionSymbol)?.let { ctx.trusted[it] }?.let { it.fresh != null || it.throws } == true
                    element.acceptChildren(this)
                }
            },
        )
        return found
    }

    /**
     * The action at its call (DESIGN-B.md 5.2 RunAction). Kotlin evaluates the arguments first, so the value of
     * putIfAbsent, put and `m[k] = v` is section code. The out local holds the call's result if it is used.
     */
    private fun runAction(valueUsed: Boolean): Expr? {
        if (found.kind == MapCall.GET_OR_PUT) {
            val tmp = temp("value", KType.RefT(map.valueClass, true), at)
            out += Let(tmp, NullLit(tmp.type, at), true, at)
            getOrPut { v -> Assign(tmp, v, v.pos) }
            return Var(tmp, at)
        }
        // Kotlin evaluates the key argument first: a call in it runs before the value and the action.
        keyMayRaise()
        if (kind == ActionKind.PUT || kind == ActionKind.PUT_IF_ABSENT) {
            val arg = call.arguments.getOrNull(1) ?: return unsupported("${found.kind.method} value", "the call has no value argument", call)
            actionValue = expr(arg, KType.RefT(map.valueClass, true)) ?: return null
        }
        actionBody = actionBody()
        actionOut =
            when {
                !valueUsed || found.kind == MapCall.SET -> null
                kind == ActionKind.COMPUTE || kind == ActionKind.COMPUTE_IF_ABSENT -> temp("out", KType.RefT(map.valueClass, true), at)
                else -> entry
            }
        out += RunAction(at)
        ran = true
        return actionOut?.let { Var(it, at) }
    }

    /**
     * getOrPut on a ConcurrentMap (DESIGN-B.md 2.5): a racy read v; if v is not null, the value is v; else the default
     * function runs in the section, and the putIfAbsent action maps its value d; the value is `cur ?: d`. [sink] makes
     * the statement that receives the value in each branch.
     */
    private fun getOrPut(sink: (Expr) -> Stmt) {
        keyMayRaise()
        val v = temp("v", KType.RefT(map.valueClass, true), at)
        out += RacyGet(v, map, Var(key.local, at), contains = false, contract = map.setOnce != null && !ran, pos = at)
        val before = ran
        val els =
            collect {
                val lam = lambda ?: return@collect run { unsupported("getOrPut default", "the default value is not a lambda literal", call.arguments[1]) }
                mark(call.arguments[1])
                mark(lam)
                mark(lam.body)
                val d = lambdaValue(lam) ?: return@collect
                actionValue = d
                actionBody = emptyList()
                actionOut = entry
                out += RunAction(at)
                ran = true
                out += sink(Elvis(Var(entry, at), d, at))
            }
        out += If(Cmp(CmpOp.NE, Var(v, at), NullLit(v.type, at), at), listOf(sink(Var(v, at))), els, at)
        ran = ran || before
    }

    /** The value of an inline lambda (of the section, or of takeIf in an action): its statements, then its last expression. */
    private fun lambdaValue(lam: FirAnonymousFunction): Expr? {
        val stmts = lam.body?.statements.orEmpty()
        stmts.dropLast(1).forEach(::statement)
        val last = stmts.lastOrNull() ?: return unsupported("empty lambda", "the lambda has no value", lam)
        val value = if (last is FirReturnExpression && last.target.labeledElement === lam) last.also(::mark).result else last as? FirExpression
        return value?.let { expr(it) } ?: unsupported("lambda value", "the lambda does not end with a value", last)
    }

    /**
     * A read of a state map in the section (DESIGN-B.md 2.4): get or containsKey, with the set-once contract before the
     * action. A fast path (G3) gives the [key] it reads; else the key argument is lowered.
     */
    private fun racyGet(
        c: FirFunctionCall,
        m: MapVar,
        key: Expr? = null,
    ): Expr? {
        markAll(c.dispatchReceiver)
        val pos = ctx.posOf(c)
        val entry = ctx.entriesOf(c).firstOrNull { it.role == Role.RACY_READ && (it.name == "get" || it.name == "containsKey") }
            ?: return unsupported("${m.kotlin}.${ctx.calleeOf(c)?.callableId?.callableName}", "the operation section reads a state map only with get and containsKey (DESIGN-B.md 2.4)", c)
        if (!useCheck(entry, c)) return null
        val keyArg = c.arguments.singleOrNull() ?: return unsupported("racy read", "the read takes one key", c)
        val k = key ?: expr(keyArg, m.key) ?: return null
        val contains = entry.name == "containsKey"
        val v = temp("v", if (contains) KType.BoolT else KType.RefT(m.valueClass, true), pos)
        out += RacyGet(v, m, k, contains, contract = m.setOnce != null && !ran, pos = pos)
        return Var(v, pos)
    }

    /** `x.let { }`, `x.also { }`, `x.run { }`, `x.apply { }` with an exactly-once lambda: inlined (DESIGN-B.md 2.6 rule 2). */
    private fun scopeCall(
        c: FirFunctionCall,
        name: String,
        valueUsed: Boolean,
    ): Expr? {
        val arg = c.arguments.singleOrNull() as? FirAnonymousFunctionExpression ?: return unsupported("$name with a function value", "the section inlines a lambda literal only", c)
        val lam = arg.anonymousFunction
        if (lam.invocationKind != EventOccurrencesRange.EXACTLY_ONCE) return unsupported("$name lambda", "the compiler does not prove that the lambda runs exactly once", lam)
        mark(arg)
        mark(lam)
        mark(lam.body)
        val pos = ctx.posOf(c)
        val rv = expr(c.extensionReceiver!!) ?: return null
        val bound = (rv as? Var)?.local ?: temp("it", rv.type, pos).also { out += Let(it, rv, false, pos) }
        if (name == "let" || name == "also") {
            lam.valueParameters.firstOrNull()?.let {
                mark(it)
                locals[it.symbol] = bound
            }
        } else {
            // `this` in the lambda is bound to its receiver parameter (or, in older FIR, to the lambda itself).
            thisBindings[lam.symbol] = bound
            lam.receiverParameter?.symbol?.let { thisBindings[it] = bound }
        }
        if ((name == "let" || name == "run") && valueUsed) return lambdaValue(lam)
        lam.body?.statements.orEmpty().forEach(::sectionStatement)
        return if (name == "also" || name == "apply") Var(bound, pos) else null
    }

    /** `this` of a run or apply lambda of the section: the receiver it binds. */
    private val thisBindings = IdentityHashMap<FirBasedSymbol<*>, Local>()

    private fun thisValue(e: FirThisReceiverExpression): Expr? {
        mark(e)
        val bound = thisBindings[e.calleeReference.boundSymbol] ?: return unsupported(e::class.simpleName ?: "expression", "this FIR node is not translated in v0", e)
        return Var(bound, ctx.posOf(e))
    }

    /** `a ?: b` outside result position: `?:` if b has no effect, else a mutable local set in both branches. */
    private fun sectionElvis(e: FirElvisExpression): Expr? {
        mark(e)
        val pos = ctx.posOf(e)
        val a = expr(e.lhs) ?: return null
        val before = ran
        var b: Expr? = null
        val effects = collect { b = expr(e.rhs) }
        val rhs = b ?: return null
        if (effects.isEmpty()) return Elvis(a, rhs, pos)
        val t = temp("value", nullable(rhs.type) ?: rhs.type, pos)
        out += Let(t, NullLit(t.type, pos), true, pos)
        out += If(Cmp(CmpOp.NE, a, NullLit(nullable(a.type) ?: a.type, pos), pos), listOf(Assign(t, a, pos)), effects + Assign(t, rhs, pos), pos)
        ran = ran || before
        return Var(t, pos)
    }

    /** `e!!` outside result position: raises on null; the statements after it move into the else branch. */
    private fun sectionNotNull(e: FirCheckNotNullCall): Expr? {
        mark(e)
        val pos = ctx.posOf(e)
        val a = expr(e.arguments.single()) ?: return null
        out += If(Cmp(CmpOp.EQ, a, NullLit(nullable(a.type) ?: a.type, pos), pos), listOf(Raise(pos)), emptyList(), pos)
        return a
    }

    // ---- DESIGN-B.md 9.4 question 5: a call that may throw between a fresh call and the action ----

    /** True once the section has lowered a Fresh: only then can a later call orphan a created object. */
    private var freshSeen = false

    /** Each flag statement of [mayRaise], with the `if (flag) raise` after it. [keepRaises] drops the ones no Fresh precedes. */
    private val mayThrow = IdentityHashMap<Nondet, If>()

    /**
     * A call at [e] that the model gives no meaning to, or a `!!` the section does not translate: it may throw. After
     * a fresh call and before the action, that throw drops the created object, so the section raises here on a
     * non-deterministic flag. [keepRaises] keeps the raise only on paths where a Fresh ran and the action did not.
     */
    private fun mayRaise(e: FirElement) {
        if (!freshSeen) return
        val pos = ctx.posOf(e)
        val flag = temp("cond", KType.BoolT, pos)
        val what = if (e is FirFunctionCall) "call ${describe(ctx.calleeOf(e))}" else "!!"
        val n = Nondet(listOf(flag), "$what may throw", pos)
        val raise = If(Var(flag, pos), listOf(Raise(pos)), emptyList(), pos)
        mayThrow[n] = raise
        out += n
        out += raise
    }

    /** The action's key argument runs before the action: a call in it may throw. */
    private fun keyMayRaise() {
        call.arguments.firstOrNull()?.let(::mayThrowIn)?.let(::mayRaise)
    }

    /** The first call that may throw (not [modeledCall]) or `!!` in [e], in source order; null if none. */
    private fun mayThrowIn(e: FirElement): FirElement? {
        var found: FirElement? = null
        e.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (found != null) return
                    if (element is FirCheckNotNullCall || element is FirFunctionCall && !modeledCall(element)) {
                        found = element
                        return
                    }
                    element.acceptChildren(this)
                }
            },
        )
        return found
    }

    /**
     * True for a call the model gives a meaning to (9.4 question 5: it is not "unmodeled"): the action, a scope
     * function, a trusted function (a `throws` one has its own flag), a Long, Int or Boolean operator other than
     * division and remainder, and a built-in model the sidecar uses (the slf4j no-effect model, racy reads).
     */
    private fun modeledCall(c: FirFunctionCall): Boolean {
        if (c === call) return true
        val sym = ctx.calleeOf(c) ?: return false
        val id = sym.callableId
        if (id?.classId == null && id?.packageName?.asString() == "kotlin" && id.callableName.asString() in SCOPE_FUNCTIONS) return true
        if ((sym as? FirNamedFunctionSymbol)?.let { ctx.trusted[it] } != null) return true
        if (id?.classId?.asString() in setOf("kotlin/Long", "kotlin/Int", "kotlin/Boolean")) return id?.callableName?.asString() !in DIVISIONS
        return ctx.entriesOf(sym).any { it.model in ctx.uses }
    }

    /**
     * Keeps a raise of [mayRaise] only where a Fresh ran on the path and the action did not run after it; drops the
     * others with their flags. [pending] says that holds at the start of [stmts]. Returns the statements and whether
     * it holds at their end, on a path that does not end in them.
     */
    private fun keepRaises(
        stmts: List<Stmt>,
        pending: Boolean,
    ): Pair<List<Stmt>, Boolean> {
        var p = pending
        val kept = mutableListOf<Stmt>()
        var dropped: Stmt? = null
        for (s in stmts) {
            if (s === dropped) continue
            when {
                s is Nondet && s in mayThrow -> if (p) kept += s else dropped = mayThrow[s]
                s is If -> {
                    val (then, pThen) = keepRaises(s.then, p)
                    val (els, pEls) = keepRaises(s.els, p)
                    kept += s.copy(then = then, els = els)
                    p = pThen && !ends(then) || pEls && !ends(els)
                }
                else -> {
                    if (s is Fresh) p = true
                    if (s is RunAction) p = false
                    kept += s
                }
            }
        }
        return kept to p
    }

    /**
     * Moves the statements after an `if` whose one branch ends (Exit, Return or Raise on every path) into its other
     * branch (DESIGN-B.md 2.7 rule 2, the normalization of DESIGN-v0.md 2.4 rule 4), so that each path ends once.
     */
    private fun normalize(stmts: List<Stmt>): List<Stmt> {
        for ((i, s) in stmts.withIndex()) {
            if (s !is If) continue
            val inner = s.copy(then = normalize(s.then), els = normalize(s.els))
            val rest = stmts.subList(i + 1, stmts.size)
            val t = ends(inner.then)
            val e = ends(inner.els)
            if (rest.isEmpty() || t == e) return stmts.subList(0, i) + inner + normalize(rest)
            val moved = if (t) inner.copy(els = normalize(inner.els + rest)) else inner.copy(then = normalize(inner.then + rest))
            return stmts.subList(0, i) + moved
        }
        return stmts
    }

    private fun ends(block: List<Stmt>): Boolean =
        when (val last = block.lastOrNull()) {
            is Exit, is Return, is Raise -> true
            is If -> ends(last.then) && ends(last.els)
            else -> false
        }

    private fun nameOf(sym: FirBasedSymbol<*>): String = (sym as? FirCallableSymbol<*>)?.name?.asString() ?: "value"

    private fun describe(sym: FirCallableSymbol<*>?): String {
        val id = sym?.callableId ?: return "?"
        return listOfNotNull(id.className?.shortName()?.asString(), id.callableName.asString()).joinToString(".")
    }

    private companion object {
        val COMPARISONS = mapOf(FirOperation.LT to CmpOp.LT, FirOperation.LT_EQ to CmpOp.LE, FirOperation.GT to CmpOp.GT, FirOperation.GT_EQ to CmpOp.GE)

        /** The stdlib scope functions the section inlines (DESIGN-B.md 2.6 rule 2). */
        val SCOPE_FUNCTIONS = setOf("let", "also", "run", "apply")

        /** Why a local alias of a module object is unsupported (AI-CODE.md 14.1 A3). */
        const val ALIAS_REASON = "a second name for a module object is modeled only as a val whose every value is the entry or an object this action created (AI-CODE.md 14.1 A3)"

        /** The stdlib bounds of Int and Long, by callable id: exact values, so they need no ASSUMPTION. */
        val LIBRARY_CONSTANTS =
            mapOf(
                "kotlin/Int.Companion.MIN_VALUE" to Int.MIN_VALUE.toLong(),
                "kotlin/Int.Companion.MAX_VALUE" to Int.MAX_VALUE.toLong(),
                "kotlin/Long.Companion.MIN_VALUE" to Long.MIN_VALUE,
                "kotlin/Long.Companion.MAX_VALUE" to Long.MAX_VALUE,
            )

        /** The stdlib calls that keep or drop their receiver by a predicate lambda (AI-CODE.md 14.1 A4). */
        val TAKE_IF = setOf("takeIf", "takeUnless")

        /** Long and Int operators that throw on a zero divisor. */
        val DIVISIONS = setOf("div", "rem", "mod", "floorDiv")
    }
}
