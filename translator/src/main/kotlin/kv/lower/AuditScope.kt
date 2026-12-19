package kv.lower

import kv.frontend.SidecarResolver
import kv.kvir.AuditScope
import kv.kvir.Diagnostic
import kv.kvir.DiagnosticKind
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.declarations.FirFile
import java.io.File

/** The sidecar names of the internal state fields: code of the whole Gradle module can write them. */
internal fun internalStates(resolver: SidecarResolver): List<String> =
    resolver.states.filterValues { it.resolvedStatus.visibility == Visibilities.Internal }.keys.toList()

private val FirFile.path: File get() = File(sourceFile?.path ?: name).canonicalFile

/**
 * The directory that holds the source set of [file], a Kotlin file of package [pkg]. In the Gradle and Maven layout it
 * is `src/<set>`, the parent of the nearest `kotlin` or `java` directory, so that it covers both languages. In any
 * other layout it is the directory of [file] without the path segments that end the package name.
 */
internal fun sourceSetOf(
    file: File,
    pkg: String,
): File {
    generateSequence(file.parentFile) { it.parentFile }
        .firstOrNull { it.name in setOf("kotlin", "java") && it.parentFile?.parentFile?.name == "src" }
        ?.let { return it.parentFile }
    var dir = file.parentFile
    for (segment in pkg.split('.').reversed()) {
        if (dir.name != segment) break
        dir = dir.parentFile
    }
    return dir
}

/** The source sets of the audited files of [index]: the directories that may hold another writer of an internal field. */
private fun sourceSets(index: FirIndex): List<File> = index.all.map { sourceSetOf(it.path, it.packageDirective.packageFqName.asString()) }.distinct()

/** The one .java file that can declare no class. A package-info.java can: javac compiles a class declared in it. */
private const val MODULE_INFO = "module-info.java"

/** What the module audit read: the files of [index], named relative to the source set of the module file. */
internal fun auditScope(
    index: FirIndex,
    internal: List<String>,
): AuditScope {
    val sets = sourceSets(index)
    val searched = if (internal.isEmpty()) emptyList() else sets.map { it.path }
    return AuditScope(index.all.map { it.path.relativeTo(sets.first()).invariantSeparatorsPath }, searched)
}

/**
 * DESIGN-B.md 2.1 rule 6: an internal state field needs an audit of every main source file of its Gradle module. This
 * is the diagnostic that names the .kt and .java files of the audited files' source sets that the audit did not read,
 * or null if it read them all. The tool cannot read a .java file.
 */
internal fun unaudited(
    ctx: ModuleContext,
    internal: List<String>,
): Diagnostic? {
    val state = ctx.state.firstOrNull { it.name in internal } ?: return null
    val audited = ctx.index.all.map { it.path }.toSet()
    val missing =
        sourceSets(ctx.index).flatMap { set ->
            set.walk().filter { it.isFile && it.extension in setOf("kt", "java") && it.name != MODULE_INFO && it.canonicalFile !in audited }
                .map { it.relativeTo(set).invariantSeparatorsPath }
        }.distinct().sorted()
    if (missing.isEmpty()) return null
    return Diagnostic(
        "U${state.pos.line}_${state.pos.col}",
        DiagnosticKind.UNSUPPORTED,
        "state ${state.name} is internal, so every file of its module can write it, but these files are not audited: ${missing.joinToString()} " +
            "(name the .kt files in `source`, the tool cannot read .java files)",
        state.pos,
    )
}
