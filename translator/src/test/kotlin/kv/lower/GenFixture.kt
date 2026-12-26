package kv.lower

import kv.Harness
import kv.ReqShield
import kv.frontend.Frontend
import kv.sidecar.SidecarError
import kv.sidecar.checkSidecar
import kv.sidecar.parseSidecar
import kv.sidecar.reviewFingerprint
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G1: a generator file `Gen.kt` of package `fixture`, shaped like req-shield's LocalLockTokenUtils.kt: the public
 * generator [FUN] keeps its state in the private top-level properties [STRIPES] and [PER_THREAD]. [UNRELATED] is a
 * private property that the generator does not name.
 */
object GenFixture {
    const val STRIPES = "private val stripes = AtomicLong(0)"
    const val PER_THREAD = "private val perThread = ThreadLocal.withInitial { longArrayOf(stripes.incrementAndGet(), 0) }"
    const val UNRELATED = "private val unrelated = AtomicLong(7)"
    const val FUN = "fun nextToken(): String {\n    val t = perThread.get()\n    return \"local-\${t[0]}-\${++t[1]}\"\n}"

    /** The fingerprint of the generator's reviewed unit as G1 defines it: [FUN], then [STRIPES] and [PER_THREAD]. */
    val SHA: String = reviewFingerprint(listOf(FUN, STRIPES, PER_THREAD).joinToString("\n"))

    /** The text of `Gen.kt` with the given declarations. */
    fun file(
        stripes: String = STRIPES,
        perThread: String = PER_THREAD,
        unrelated: String = UNRELATED,
        function: String = FUN,
    ) = "package fixture\n\nimport java.util.concurrent.atomic.AtomicLong\n\n$stripes\n\n/** The stripe of this thread and its count. */\n$perThread\n\n$unrelated\n\n$function\n"

    /** The sidecar declaration of the generator, with [sha] in its note. */
    fun trusted(sha: String = SHA) = "trusted fun fixture.nextToken() = unique Token\n  reviewed \"r\" sha256 \"$sha\""

    /**
     * A [LockFixture] whose opaque Token comes from the generator: [body] is the compute lambda, [before] the code
     * before it, [gen] the text of `Gen.kt` and [declaration] the sidecar declaration of the generator.
     */
    fun lock(
        body: String = "result.set(nextToken())\ne",
        before: String = "",
        gen: String = file(),
        declaration: String = trusted(),
    ) = LockFixture(body, before = before, operations = LockFixture.RESULT_OPERATION + "\n" + declaration, otherFiles = mapOf("Gen.kt" to gen), tokenType = "opaque")

    /** Compiles [f] under [dir] and returns the resolver's sidecar errors; the sidecar must pass its checks. */
    fun resolveErrors(
        f: LockFixture,
        dir: File,
    ): List<SidecarError> {
        dir.mkdirs()
        val parsed = parseSidecar(File(dir, "Lock.kv").path, f.sidecar)
        assertEquals(emptyList(), checkSidecar(parsed), "fixture sidecar")
        val sources = (mapOf("Lock.kt" to f.kotlin) + f.otherFiles).map { (name, text) -> File(dir, name).apply { writeText(text) } }
        val result = Frontend.run(sources, listOf(Harness.stdlib) + ReqShield.classpath, emptyList(), parsed, ReqShield.dir)
        assertTrue(result.compiled, result.messages)
        return result.sidecarErrors
    }
}
