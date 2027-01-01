package kv.cli

import kv.frontend.ActionSite
import kv.frontend.ClientSite
import kv.frontend.Frontend
import kv.emit.AssumedFact
import kv.emit.Emitted
import kv.emit.emitClient
import kv.emit.emitViper
import kv.frontend.LoweredFir
import kv.frontend.ResolveOutcome
import kv.kvir.checkWellFormed
import kv.kvir.ModuleKind
import kv.kvir.incomplete
import kv.kvir.printModule
import kv.lower.bindGhosts
import kv.mutation.LibraryTrusted
import kv.mutation.SiteList
import kv.mutation.librarySites
import kv.mutation.moduleSites
import kv.mutation.properties
import kv.mutation.sitesJson
import kv.sidecar.SidecarException
import kv.sidecar.SidecarLoader
import kv.sidecar.checkHoleEdit
import kv.sidecar.holeSkeleton
import kv.sidecar.restamped
import kv.spec.DRAFT_LINE
import kv.spec.SOURCES_JSON
import kv.spec.SnapshotException
import kv.spec.SnapshotInput
import kv.spec.SpecCheckOptions
import kv.spec.generateCells
import kv.spec.readSnapshot
import kv.spec.render
import kv.spec.specCheck
import kv.spec.staleCheck
import kv.spec.writeSnapshot
import kv.verify.ModuleVerdict
import kv.verify.Silicon
import kv.verify.SiliconBudget
import kv.verify.SiliconMissing
import kv.verify.render
import kv.verify.verify
import kv.verify.verifyClient
import java.io.File
import java.io.PrintStream
import kotlin.system.exitProcess

private const val USAGE = """usage:
  kv discover [--classpath CP] [--kotlinc "ARGS"] [--client] FILE.kt|DIR...
      Compiles the files (a directory means every .kt file under it) and lists every ConcurrentHashMap call that
      can be an action: compute, computeIfAbsent, putIfAbsent, put, remove, m[k] = v and getOrPut. With --client
      (DESIGN-E 6.10 E0), it lists the client module candidates instead: each class with a CompletableFuture.runAsync
      or kotlinx.coroutines launch call (a spawn), its public functions (entries) with the private helpers they
      reach, and its tasks (the lambda literals that reach a spawn, with the helpers they pass through).
  kv resolve --root DIR [--classpath CP] [--kotlinc "ARGS"] [--draft] SIDECAR.kv
      Checks the sidecar, compiles its source files (relative to DIR) and binds its Kotlin names to FIR symbols.
      With --draft (DESIGN-C.md 7.1), an intent clause without a 'reviewed' note is no error; in a client sidecar
      (DESIGN-E 2.5) neither is a trusted declaration without one.
  kv lower --root DIR [--classpath CP] [--kotlinc "ARGS"] [--draft] SIDECAR.kv
      As resolve, then prints the module in KVIR and checks W1-W16 (a client module: W1-W22, DESIGN-E 6.3). Exit 1
      if a rule is broken.
  kv emit --root DIR [--classpath CP] [--kotlinc "ARGS"] [--out FILE.vpr] [--draft] SIDECAR.kv
      As lower, then writes the Viper program (to stdout without --out). With --out, also writes the position
      table to FILE.vpr.positions. A client module (DESIGN-E 6.6) gets its own emitter; --draft reads its sidecar as
      not signed yet. Exit 1 if a rule is broken or the sidecar cannot be emitted.
  kv verify --root DIR [--classpath CP] [--kotlinc "ARGS"] [--out FILE.vpr] [--viper-home DIR]
            [--assert-timeout MS] [--wall-seconds N] [--draft] SIDECAR.kv
      As emit, then runs Silicon once and prints the report (DESIGN-v0.md 5.8). If a FAILED action fails only at
      hole conjuncts (MI_INV_i), a second Silicon run checks its other ensures without them (the property check):
      the action is FAILED (property) or FAILED (invariant only). With --draft (a DESIGN-C.md draft), an intent
      clause without a 'reviewed' note is no error, the report starts with DRAFT, and PROVEN is exit 5, not 0: no
      person signed the spec. VIPER_HOME or --viper-home
      names a Viper release's tools directory. Budget: --assert-timeout (assert and check timeout, default 20000 ms) and
      --wall-seconds (default 300). Exit 0 PROVEN, 1 FAILED, 2 usage error, 3 INCOMPLETE (an unsupported
      construct, or no answer on whether the preconditions contradict each other), 4 ERROR (a compile
      error, a sidecar error, a W1-W16 violation, a missing Silicon, an abnormal Silicon run, or an action whose
      preconditions contradict each other), 5 PROVEN with --draft.
      A client module (DESIGN-E 6.7) gets the client report: a row per entry, task and loop, and per property ID
      PROVEN or FAILED; if the first run fails, one more run per property gives the full failing set (DESIGN-E 5.2).
  kv mutation-sites --root DIR [--classpath CP] [--kotlinc "ARGS"] SIDECAR.kv
      As lower, then prints as JSON every mutation site of MUTATION.md 2 and 3 (the module's operations, their
      action lambdas, the helpers they call, the reviewed trusted fun bodies): the operator, the source range, the
      exact edits, the ledger kind of the mutated node, and the sidecar properties. Exit 1 on an error.
  kv hole skeleton SIDECAR.kv OUT.kv
      Writes a copy of SIDECAR.kv (the file that holds `hole MI_INV`) whose hole is `true` (M7).
  kv hole check BEFORE.kv AFTER.kv
      Accepts AFTER only if it equals BEFORE outside the hole text, its hole has no forbidden word (assume,
      inhale, exhale, refute, method, function, predicate, axiom, domain, field, import), and its hole parses as a
      sidecar expression (DESIGN-v0.md 4.2). kv verify makes the last check too. Exit 0 accepted, 1 rejected (each
      reason with its AFTER.kv line and column).
  kv spec snapshot --out DIR NAME=FILE...
      Splits each FILE into blocks with anchors and fingerprints (DESIGN-C.md 5.2): a .kt file gives its KDoc, a
      .xhtml file is a Confluence storage value (C6, 10.8; NAME conf:<page id>), a .jira.json file is a Jira issue
      from scripts/jira_fetch.py (DESIGN-J.md; NAME jira:<issue id>), any other file is Markdown. Writes
      DIR/sources.json and DIR/SOURCES.md. NAME is the anchor's source name. A block that holds a secret shape (a
      key, a token, a password) is replaced by a redaction note, an email or a mobile number becomes a constant, and a
      warning names the block's anchor (DESIGN-C.md 6.3, DESIGN-J.md 6.1).
  kv spec stale --snapshot DIR SIDECAR.kv
      Checks every `source "<anchor>" quote "<quote>"` line of the sidecar (includes too) against the snapshot in DIR
      (DESIGN-C.md 5.3): warning source-context-changed (the block changed, the quote is still in it), warning
      source-moved (the quote is only in another block), error stale-source (the quote is in no block). With a
      `scope` (C7, 10.10): error uncovered-block (a block in scope that no quote cites and no `exclude` names), error
      empty-scope; with an `exclude`: error stale-exclude and three warnings. Exit 0 if no error, 2 usage error, 4 if
      a check reports an error or the sidecar has a syntax error.
  kv spec restamp SIDECAR.kv...
      Brings the `reviewed` notes of each file in line with their text (intent clauses, the vocabulary, scope and
      exclude; trusted declarations keep theirs) and prints each note it changed. If the text changed after its note
      was stamped, the note is cleared: no person read the new text. Where a note is required (every intent clause under
      `review intent`, else issue rules and allowance clauses), kv verify then needs --draft until a person writes one;
      elsewhere the report lists the clause as unsigned. A note without a fingerprint gets one, so a person reads the
      clause, writes the note, and runs this again. Exit 0, 2 usage error, 4 if a file has a syntax error (no file is
      written then).
  kv spec check [--root DIR [--classpath CP] [--kotlinc "ARGS"]] --snapshot DIR [--cells FILE] [--draft]
                [--out DIR] [--viper-home DIR] [--assert-timeout MS] [--wall-seconds N] [--assume-fact F] SIDECAR.kv
      Checks a sidecar before a person sees it (DESIGN-C.md 7.1, 4.1): the sidecar checks (with --draft, an
      unsigned intent clause is no error, and the report starts with DRAFT); the source lines (kv spec stale);
      field fixing (warning: an ensures premise reads an entry field that no intent clause ties to a ghost or issue
      value); the contract-only model (no method bodies), which Silicon type-checks; with --cells, the determinacy of
      each scenario cell on it: DETERMINED(outcome), OPEN or INFEASIBLE, in mode a (with the hole) and mode b (the
      hole is true). Without --root only mode b runs: no code proves the hole. With --root, clause isolation: one
      Silicon run per clause index, each action keeping one sidecar clause, so that every failing clause shows, and
      one run of the whole program for the rows of init, the lemmas and the probes. The
      Viper files and check.json go to --out (default: a temp directory). --assume-fact field-frame|frame-domain|init-unissued
      adds a fact to the contract-only model for a measurement (DESIGN-C.md 10.2 O2, 10.3); it is assumed, not proven. Exit 0 if no
      error (OPEN cells and failing clauses are findings), 2 usage error, 4 error (sidecar, cell file, stale-source,
      or a Silicon run that counts for nothing).
  kv spec cells [--out FILE] SIDECAR.kv
      Writes the scenario cells of the sidecar (DESIGN-C.md 3.2) in the cell file grammar of kv spec check --cells, to
      stdout or FILE. The rule reads the sidecar alone: the state map, the ghost record, the operations, their free
      values and types, the trusted contracts and the issue rule. Exit 0, 2 usage error, 4 if the sidecar has an error
      or a shape the rule does not read.
  CP must hold a Kotlin stdlib. ARGS are extra kotlinc flags, separated by spaces."""

fun main(args: Array<String>) {
    exitProcess(runCli(args.toList(), System.out, System.err))
}

/**
 * Runs one `kv` command. Returns the exit code: 0 success, 1 failure, 2 usage error. `kv verify` returns the
 * module verdict instead (DESIGN-v0.md 8.3, Q7): see [verdictExit].
 */
fun runCli(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
): Int {
    val command = args.firstOrNull()
    if (command == "hole") return hole(args.drop(1), out, err)
    if (command == "spec") return spec(args.drop(1), out, err)
    // `kv verify --draft` (DESIGN-C.md 9.2 JC6): the sidecar is checked as not signed yet; also resolve and lower,
    // which read the draft client sidecar of DESIGN-E 6.10 E1.
    val draft = command in setOf("verify", "resolve", "lower", "emit") && "--draft" in args
    // `kv discover --client` (DESIGN-E 6.10 E0): client module candidates instead of map action calls.
    val client = command == "discover" && "--client" in args
    val options =
        try {
            Options.parse(args.drop(1).filterNot { draft && it == "--draft" || client && it == "--client" })
        } catch (e: UsageError) {
            err.println("kv: ${e.message}")
            err.println(USAGE)
            return 2
        }
    return when (command) {
        "discover" -> discover(options, out, err, client)
        "resolve" -> resolve(options, out, err, draft)
        "lower" -> lower(options, out, err, draft)
        "emit" -> emit(options, out, err, draft)
        "verify" -> verify(options, out, err, draft)
        "mutation-sites" -> mutationSites(options, out, err)
        else -> {
            err.println(USAGE)
            2
        }
    }
}

private fun discover(
    options: Options,
    out: PrintStream,
    err: PrintStream,
    client: Boolean,
): Int {
    if (options.files.isEmpty()) {
        err.println("kv: discover needs at least one .kt file")
        return 2
    }
    val result = Frontend.run(options.files.flatMap { if (it.isDirectory) Frontend.kotlinFiles(it) else listOf(it) }, options.classpath, options.kotlincArgs, clients = client)
    if (!result.compiled) {
        err.print(result.messages)
        err.println("kv: compilation failed")
        return 1
    }
    if (client) result.clients.forEach { formatClient(it).forEach(out::println) } else result.sites.forEach { out.println(format(it)) }
    return 0
}

/** The lines of one client module candidate: the class, its entries, its tasks and the spawns discovery cannot follow. */
private fun formatClient(c: ClientSite): List<String> {
    fun at(p: kv.kvir.Pos) = "${p.line}:${p.col}"
    return listOf("${c.pos} client ${c.fqn} entries=${c.entries.size} tasks=${c.tasks.size}") +
        c.entries.map { "${it.pos} entry ${it.name} helpers=${it.helpers.joinToString(",").ifEmpty { "-" }}" } +
        c.tasks.map { "${it.lambda} task fun=${it.inFunction} via=${it.via.joinToString(",").ifEmpty { "-" }} spawn=${at(it.spawn)}" } +
        c.opaque.map { "${it.spawn} spawn unresolved: ${it.reason}" }
}

/**
 * Runs [Frontend.resolve] for the commands that take a sidecar; null after reporting a usage error, a compile error or
 * sidecar errors. It reports the resolver's warnings first, with or without errors. [onLowered] reads the FIR after the
 * lowering.
 */
private fun resolved(
    command: String,
    options: Options,
    err: PrintStream,
    draft: Boolean = false,
    onLowered: ((LoweredFir) -> Unit)? = null,
): Pair<ResolveOutcome?, Int> {
    val root = options.root
    if (root == null || options.files.size != 1) {
        err.println("kv: $command needs --root DIR and one sidecar file")
        return null to 2
    }
    val outcome = Frontend.resolve(options.files.single(), root, options.classpath, options.kotlincArgs, draft = draft, onLowered = onLowered)
    outcome.compileMessages?.let {
        err.print(it)
        err.println("kv: compilation failed")
        return null to 1
    }
    outcome.warnings.forEach { err.println("${it.pos}: warning[${it.code}]: ${it.message}") }
    if (outcome.errors.isNotEmpty()) {
        outcome.errors.forEach { err.println(it) }
        return null to 1
    }
    return outcome to 0
}

private fun resolve(
    options: Options,
    out: PrintStream,
    err: PrintStream,
    draft: Boolean,
): Int {
    val (outcome, code) = resolved("resolve", options, err, draft)
    outcome ?: return code
    val resolution = outcome.resolution!!
    resolution.bindings.forEach { b ->
        val where = b.kotlinPos?.let { "@${it.file.substringAfterLast('/')}:${it.line}:${it.col}" } ?: "(library)"
        out.println("${b.sidecar} -> ${b.kotlin} $where")
    }
    resolution.unsupported.forEach { out.println("unsupported operation ${it.operation} (${it.at}): ${it.reason}") }
    return 0
}

private fun lower(
    options: Options,
    out: PrintStream,
    err: PrintStream,
    draft: Boolean,
): Int {
    val (outcome, code) = resolved("lower", options, err, draft)
    val module = outcome?.module ?: return code
    out.print(printModule(module))
    val violations = checkWellFormed(module)
    violations.forEach { err.println("kv: $it") }
    // DESIGN-E 6.3: a client module has the rules W1-W22 (ClientWellFormed).
    val rules = if (module.kind == ModuleKind.CLIENT) "W1-W22" else "W1-W16"
    out.println("module ${if (module.incomplete) "INCOMPLETE (unsupported parts above)" else "complete"}; $rules: ${violations.size} violation(s)")
    return if (violations.isEmpty()) 0 else 1
}

/** Lowers, binds the ghost rules, checks W1-W16 and emits Viper; null after reporting an error, with the exit code. */
private fun emitted(
    command: String,
    options: Options,
    err: PrintStream,
    draft: Boolean,
): Pair<Emitted?, Int> {
    val (outcome, code) = resolved(command, options, err, draft)
    val module = outcome?.module ?: return null to code
    val sidecar = outcome.sidecar!!
    if (sidecar.client) {
        // DESIGN-E 6.6: a client module has its own emitter; W1-W22 hold before it runs.
        val violations = checkWellFormed(module)
        if (violations.isNotEmpty()) {
            violations.forEach { err.println("kv: $it") }
            return null to 1
        }
        return try {
            emitClient(module, sidecar) to 0
        } catch (e: SidecarException) {
            e.errors.forEach { err.println(it) }
            null to 1
        }
    }
    return try {
        val bound = bindGhosts(module, sidecar)
        val violations = checkWellFormed(bound)
        if (violations.isNotEmpty()) {
            violations.forEach { err.println("kv: $it") }
            return null to 1
        }
        emitViper(bound, sidecar) to 0
    } catch (e: SidecarException) {
        e.errors.forEach { err.println(it) }
        null to 1
    }
}

private fun emit(
    options: Options,
    out: PrintStream,
    err: PrintStream,
    draft: Boolean,
): Int {
    val (emitted, code) = emitted("emit", options, err, draft)
    emitted ?: return code
    val file = options.out
    if (file == null) {
        out.print(emitted.text)
    } else {
        file.absoluteFile.parentFile.mkdirs()
        file.writeText(emitted.text)
        File(file.path + ".positions").writeText(emitted.positionTable())
        out.println("kv: wrote ${file.path} (${emitted.methods.size} methods) and ${file.path}.positions")
    }
    emitted.warnings.forEach { err.println("kv: warning: $it") }
    return 0
}

/**
 * `kv verify` exit codes (DESIGN-v0.md 8.3, Q7), so that CI and the M8 script need not read the report. The PROVEN of a
 * [draft] is not success: no person signed the spec.
 */
private fun verdictExit(
    verdict: ModuleVerdict,
    draft: Boolean = false,
): Int =
    when (verdict) {
        ModuleVerdict.PROVEN -> if (draft) 5 else 0
        ModuleVerdict.FAILED -> 1
        ModuleVerdict.INCOMPLETE -> 3
        ModuleVerdict.ERROR -> 4
    }

/** The jars and class directories the sources were compiled against: the file names show the library versions. */
private fun classpathLine(options: Options): String = "Compile classpath: " + options.classpath.joinToString { it.name }.ifEmpty { "none" }

private fun verify(
    options: Options,
    out: PrintStream,
    err: PrintStream,
    draft: Boolean,
): Int {
    val (outcome, code) = resolved("verify", options, err, draft = draft)
    // A compile error or a sidecar error is ERROR; only a usage error keeps its own code.
    val module = outcome?.module ?: return if (code == 2) 2 else verdictExit(ModuleVerdict.ERROR)
    val vpr = options.out ?: File.createTempFile("kv-", ".vpr")
    val budget = SiliconBudget(options.assertTimeoutMs ?: 20_000, options.assertTimeoutMs ?: 20_000, options.wallSeconds ?: 300)
    if (outcome.sidecar?.client == true) {
        // DESIGN-E 6.7: a client module's report, with the full failing set when the first run fails.
        val report =
            try {
                verifyClient(module, outcome.sidecar, vpr, options.viperHome ?: Silicon.defaultHome(), budget)
            } catch (e: SiliconMissing) {
                err.println("kv: ${e.message}")
                return verdictExit(ModuleVerdict.ERROR)
            }
        if (draft) out.println(DRAFT_LINE)
        out.print(report.render())
        out.println(classpathLine(options))
        out.println("Viper program: ${vpr.path}")
        return verdictExit(report.verdict, draft)
    }
    val report =
        try {
            verify(module, outcome.sidecar!!, vpr, options.viperHome ?: Silicon.defaultHome(), budget)
        } catch (e: SiliconMissing) {
            err.println("kv: ${e.message}")
            return verdictExit(ModuleVerdict.ERROR)
        }
    if (draft) out.println(DRAFT_LINE)
    out.print(report.render())
    out.println(classpathLine(options))
    out.println("Viper program: ${vpr.path}")
    return verdictExit(report.verdict, draft)
}

/** `kv mutation-sites`: the sites of the module file, then those of each library trusted fun, compiled on its own. */
private fun mutationSites(
    options: Options,
    out: PrintStream,
    err: PrintStream,
): Int {
    var found: Pair<SiteList, List<LibraryTrusted>>? = null
    val (outcome, code) = resolved("mutation-sites", options, err) { if (!it.sidecar.client) found = moduleSites(it, options.root!!) }
    outcome ?: return code
    if (outcome.sidecar?.client == true) {
        err.println("kv: ${options.files.single().path} is a client module; its mutation sites come with DESIGN-E E4")
        return 1
    }
    val (module, library) = found ?: run {
        err.println("kv: the module was not lowered")
        return 1
    }
    val uses = outcome.sidecar!!.uses.map { it.model.text }.toSet()
    val lists = listOf(module) + library.map { librarySites(it, uses, options.classpath, options.kotlincArgs) }
    val problems = lists.flatMap { it.problems }
    if (problems.isNotEmpty()) {
        problems.forEach { err.println("kv: mutation site: $it") }
        return 1
    }
    out.print(sitesJson(outcome.module!!.id, options.files.single(), options.root!!, lists.flatMap { it.sites }, properties(outcome.sidecar)))
    return 0
}

/** `kv hole skeleton SIDECAR.kv OUT.kv` and `kv hole check BEFORE.kv AFTER.kv` (DESIGN-v0.md 7 M7, 8.3). */
private fun hole(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
): Int {
    val sub = args.firstOrNull()
    val files = args.drop(1).map(::File)
    if (sub !in setOf("skeleton", "check") || files.size != 2) {
        err.println("kv: hole needs 'skeleton SIDECAR.kv OUT.kv' or 'check BEFORE.kv AFTER.kv'")
        err.println(USAGE)
        return 2
    }
    val (a, b) = files
    val inputs = if (sub == "skeleton") listOf(a) else files
    inputs.firstOrNull { !it.isFile }?.let {
        err.println("kv: no file ${it.path}")
        return 2
    }
    return try {
        if (sub == "skeleton") {
            b.absoluteFile.parentFile.mkdirs()
            b.writeText(holeSkeleton(a.path, a.readText()))
            out.println("kv: wrote ${b.path}: ${a.path} with hole MI_INV = true")
            0
        } else {
            val errors = checkHoleEdit(a.path, a.readText(), b.path, b.readText())
            errors.forEach { err.println(it) }
            if (errors.isEmpty()) out.println("kv: hole check OK: ${b.path} changes only the hole MI_INV of ${a.path}") else err.println("kv: hole check REJECTED: ${b.path}")
            if (errors.isEmpty()) 0 else 1
        }
    } catch (e: SidecarException) {
        e.errors.forEach { err.println(it) }
        1
    }
}

/** `kv spec snapshot`, `kv spec stale`, `kv spec restamp`, `kv spec check` and `kv spec cells` (DESIGN-C.md 7.1). */
private fun spec(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
): Int {
    fun usage(message: String): Int {
        err.println("kv: $message")
        err.println(USAGE)
        return 2
    }
    val sub = args.firstOrNull()
    val rest = args.drop(1)
    return when (sub) {
        "snapshot" -> {
            if (rest.size < 3 || rest[0] != "--out") return usage("spec snapshot needs --out DIR and at least one NAME=FILE")
            val inputs = rest.drop(2).map { a -> if ('=' in a) SnapshotInput(a.substringBefore('='), a.substringAfter('=')) else return usage("'$a' is not NAME=FILE") }
            inputs.firstOrNull { !File(it.path).isFile }?.let { return usage("no file ${it.path}") }
            val dir = File(rest[1])
            val blocks =
                try {
                    writeSnapshot(dir, inputs) { err.println("kv: warning: $it") }
                } catch (e: SnapshotException) {
                    return usage(e.message!!)
                }
            out.println("kv: wrote ${File(dir, SOURCES_JSON).path} and ${File(dir, "SOURCES.md").path}: ${blocks.size} blocks")
            0
        }
        "stale" -> {
            if (rest.size != 3 || rest[0] != "--snapshot") return usage("spec stale needs --snapshot DIR and one sidecar file")
            val file = File(rest[2])
            if (!file.isFile) return usage("no file ${file.path}")
            val blocks =
                try {
                    readSnapshot(File(rest[1]))
                } catch (e: SnapshotException) {
                    return usage(e.message!!)
                }
            val sidecar =
                try {
                    SidecarLoader.load(file)
                } catch (e: SidecarException) {
                    e.errors.forEach { err.println(it) }
                    return 4
                }
            val report = staleCheck(sidecar, blocks)
            report.findings.forEach { out.println(it) }
            val counts = report.findings.groupingBy { it.code }.eachCount()
            out.println(
                "kv spec stale: ${report.quotes} quoted source line(s), ${report.withoutBlockFingerprint} without a block fingerprint, ${report.none} 'source none': " +
                    listOf("stale-source", "source-moved", "source-context-changed").joinToString { "${counts[it] ?: 0} $it" },
            )
            // DESIGN-C.md 10.10 (C7): a second summary line only for a sidecar with a scope or an exclude.
            if (sidecar.scopes.isNotEmpty() || sidecar.excludes.isNotEmpty()) {
                out.println(
                    "kv spec stale: ${sidecar.scopes.size} scope(s), ${sidecar.excludes.size} exclude(s): " +
                        listOf("uncovered-block", "empty-scope", "stale-exclude", "exclude-context-changed", "exclude-out-of-scope", "exclude-cited").joinToString { "${counts[it] ?: 0} $it" },
                )
            }
            if (report.errors > 0) 4 else 0
        }
        "check" -> specCheckCommand(rest, out, err)
        "restamp" -> {
            if (rest.isEmpty()) return usage("spec restamp needs at least one sidecar file")
            val files = rest.map(::File)
            files.firstOrNull { !it.isFile }?.let { return usage("no file ${it.path}") }
            val results =
                try {
                    files.map { it to restamped(it.path, it.readText()) }
                } catch (e: SidecarException) {
                    e.errors.forEach { err.println(it) }
                    return 4
                }
            for ((file, result) in results) {
                val (text, changed) = result
                if (changed.isNotEmpty()) file.writeText(text)
                changed.forEach {
                    val did = if (it.cleared) "cleared the note of ${it.what}: its text changed after the review, sha256 \"${it.old}\" -> \"${it.new}\"" else "stamped the note of ${it.what}: sha256 \"${it.new}\""
                    out.println("${file.path}:${it.line}: $did")
                }
                val (cleared, stamped) = changed.partition { it.cleared }
                out.println("kv spec restamp: ${file.path}: ${cleared.size} note(s) cleared, ${stamped.size} note(s) stamped")
            }
            0
        }
        "cells" -> {
            val target = if (rest.firstOrNull() == "--out") rest.getOrNull(1)?.let(::File) ?: return usage("--out needs a value") else null
            val files = if (target != null) rest.drop(2) else rest
            val file = files.singleOrNull()?.let(::File) ?: return usage("spec cells needs one sidecar file")
            if (!file.isFile) return usage("no file ${file.path}")
            val generated =
                try {
                    generateCells(SidecarLoader.load(file))
                } catch (e: SidecarException) {
                    e.errors.forEach { err.println(it) }
                    return 4
                }
            if (target == null) {
                out.print(generated.text)
            } else {
                target.writeText(generated.text)
                out.println("kv: wrote ${target.path}: ${generated.cells.size} cells, ${generated.cells.count { it.boundary }} boundary")
            }
            0
        }
        else -> usage("spec needs 'snapshot', 'stale', 'check' or 'cells'")
    }
}

/** `kv spec check` (DESIGN-C.md 7.1): its own options, then the shared ones ([Options]). */
private fun specCheckCommand(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
): Int {
    fun usage(message: String): Int {
        err.println("kv: $message")
        err.println(USAGE)
        return 2
    }
    var snapshot: File? = null
    var cells: File? = null
    var draft = false
    val assumed = mutableSetOf<AssumedFact>()
    val shared = mutableListOf<String>()
    val it = args.iterator()
    while (it.hasNext()) {
        when (val arg = it.next()) {
            "--snapshot" -> snapshot = File(if (it.hasNext()) it.next() else return usage("--snapshot needs a value"))
            "--cells" -> cells = File(if (it.hasNext()) it.next() else return usage("--cells needs a value"))
            "--draft" -> draft = true
            "--assume-fact" -> {
                val v = if (it.hasNext()) it.next() else return usage("--assume-fact needs a value")
                assumed += AssumedFact.entries.find { f -> f.option == v } ?: return usage("--assume-fact takes ${AssumedFact.entries.joinToString(" or ") { f -> f.option }}, not '$v'")
            }
            else -> shared += arg
        }
    }
    val options =
        try {
            Options.parse(shared)
        } catch (e: UsageError) {
            return usage(e.message!!)
        }
    if (snapshot == null) return usage("spec check needs --snapshot DIR")
    val sidecar = options.files.singleOrNull() ?: return usage("spec check needs one sidecar file")
    if (!sidecar.isFile) return usage("no file ${sidecar.path}")
    cells?.let { if (!it.isFile) return usage("no file ${it.path}") }
    options.root?.let { if (!it.isDirectory) return usage("no directory ${it.path}") }
    val home = options.viperHome ?: Silicon.defaultHome()
    try {
        Silicon.check(home)
    } catch (e: SiliconMissing) {
        err.println("kv: ${e.message}")
        return 4
    }
    val budget = SiliconBudget(options.assertTimeoutMs ?: 20_000, options.assertTimeoutMs ?: 20_000, options.wallSeconds ?: 300)
    val dir = options.out ?: kotlin.io.path.createTempDirectory("kv-spec-check-").toFile()
    val report = specCheck(SpecCheckOptions(sidecar, snapshot, cells, options.root, options.classpath, options.kotlincArgs, draft, dir, home, budget, assumed))
    out.print(report.render())
    out.println("Viper files and check.json: ${dir.path}")
    return if (report.errorCount > 0) 4 else 0
}

private fun format(site: ActionSite): String {
    val lambda = site.lambda?.let { "${it.line}:${it.col}" } ?: "none"
    return "${site.pos} ${site.receiver ?: "?"}.${site.kind.method} class=${site.inClass ?: "-"} fun=${site.inFunction ?: "-"} lambda=$lambda"
}

private class UsageError(
    message: String,
) : Exception(message)

private class Options(
    val root: File?,
    val classpath: List<File>,
    val kotlincArgs: List<String>,
    val files: List<File>,
    val out: File?,
    val viperHome: File?,
    val assertTimeoutMs: Int?,
    val wallSeconds: Long?,
) {
    companion object {
        fun parse(args: List<String>): Options {
            var root: File? = null
            var classpath = emptyList<File>()
            val kotlincArgs = mutableListOf<String>()
            val files = mutableListOf<File>()
            var out: File? = null
            var viperHome: File? = null
            var assertTimeoutMs: Int? = null
            var wallSeconds: Long? = null
            val it = args.iterator()
            while (it.hasNext()) {
                when (val arg = it.next()) {
                    "--root" -> root = File(value(it, arg))
                    "--classpath" -> classpath = value(it, arg).split(File.pathSeparator).filter { p -> p.isNotEmpty() }.map(::File)
                    "--kotlinc" -> kotlincArgs += value(it, arg).split(Regex("\\s+")).filter { a -> a.isNotEmpty() }
                    "--out" -> out = File(value(it, arg))
                    "--viper-home" -> viperHome = File(value(it, arg))
                    "--assert-timeout" -> assertTimeoutMs = value(it, arg).toIntOrNull() ?: throw UsageError("--assert-timeout needs a number of milliseconds")
                    "--wall-seconds" -> wallSeconds = value(it, arg).toLongOrNull() ?: throw UsageError("--wall-seconds needs a number of seconds")
                    else -> if (arg.startsWith("--")) throw UsageError("unknown option $arg") else files += File(arg)
                }
            }
            return Options(root, classpath, kotlincArgs, files, out, viperHome, assertTimeoutMs, wallSeconds)
        }

        private fun value(
            it: Iterator<String>,
            option: String,
        ): String = if (it.hasNext()) it.next() else throw UsageError("$option needs a value")
    }
}
