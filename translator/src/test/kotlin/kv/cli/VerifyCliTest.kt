package kv.cli

import kv.ReqShield
import kv.emit.Workspace
import kv.verify.Silicon
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `kv verify` exit codes (DESIGN-v0.md 8.3, Q7): 0 PROVEN, 1 FAILED, 2 usage error, 3 INCOMPLETE, 4 ERROR, 5 PROVEN with --draft.
 * The cases that run Silicon fail, not skip, without it.
 */
class VerifyCliTest {
    @TempDir
    lateinit var dir: File

    private lateinit var ws: Workspace

    @BeforeEach
    fun setUp() {
        ws = Workspace(dir)
    }

    private fun kv(args: List<String>): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = runCli(args, PrintStream(out), PrintStream(err))
        return Triple(exit, out.toString(), err.toString())
    }

    /** `kv verify` on the workspace's [variant], with [options] before the sidecar. */
    private fun verify(
        variant: String,
        vararg options: String,
    ) = kv(
        listOf(
            "verify", "--root", ws.root.path,
            "--classpath", ReqShield.classpath.joinToString(File.pathSeparator),
            "--kotlinc", ReqShield.kotlincArgs.joinToString(" "),
            "--out", File(dir, "$variant.vpr").path,
        ) + options + File(ws.specs, "keylocallock.$variant.kv").path,
    )

    @Test
    fun `exit 0 for a PROVEN module`() {
        Silicon.check(Silicon.defaultHome())
        val (exit, out, err) = verify("core")
        assertEquals(0, exit, out + err)
        assertTrue("module: PROVEN" in out.lines().first(), out)
        // The assumptions of DESIGN-v0.md appendix B that the report did not name before 2026-12-19, and the versions.
        for (part in listOf("Keys: each action is proven for one key", "Token template: Token \"local-\${Long}\"", "Errors: an Error", "Versions: the trusted models describe JDK 21")) {
            assertTrue(out.lines().any { it.startsWith("  $part") }, "$part\n$out")
        }
        // lockMap is private: code outside the module file cannot reach it.
        assertTrue("Code outside the audit" !in out, out)
        val tools = out.lines().single { it.startsWith("Tools: ") }
        assertTrue(Regex("""Tools: kv .+, Kotlin compiler \d+\.\d+\.\d+, Silicon \d\S* \(.+\), Z3 version \d+\.\d+\S* .*, JDK \d+.*""").matches(tools), tools)
        assertEquals("Compile classpath: ${ReqShield.classpath.joinToString { it.name }}", out.lines().single { it.startsWith("Compile classpath: ") })
    }

    @Test
    fun `exit 1 for a FAILED module`() {
        Silicon.check(Silicon.defaultHome())
        ws.editKotlin("coroutine", "existing.token == token && ", "")
        val (exit, out, err) = verify("coroutine")
        assertEquals(1, exit, out + err)
        assertTrue("module: FAILED" in out.lines().first(), out)
    }

    @Test
    fun `exit 3 for an INCOMPLETE module`() {
        Silicon.check(Silicon.defaultHome())
        ws.editKotlin("coroutine", "            if (existing == null) return@compute null\n", "            if (existing == null) return@compute null\n            val seen = key\n")
        val (exit, out, err) = verify("coroutine")
        assertEquals(3, exit, out + err)
        assertTrue("module: INCOMPLETE" in out.lines().first(), out)
    }

    @Test
    fun `exit 4 for a sidecar error, without a Silicon run`() {
        ws.editSpec("keylocallock.common.kv", "free t: Token = param token", "free t = param token")
        val (exit, _, err) = verify("coroutine")
        assertEquals(4, exit, err)
        assertTrue("error[free-type]" in err, err)
    }

    @Test
    fun `exit 4 for a compile error, without a Silicon run`() {
        ws.editKotlin("coroutine", "    fun cancel() {", "    fun cancel() {\n        undefinedCall()")
        val (exit, _, err) = verify("coroutine")
        assertEquals(4, exit, err)
        assertTrue("compilation failed" in err, err)
    }

    @Test
    fun `exit 4 for a missing Silicon and for a run killed at the wall clock limit`() {
        val (missing, _, missingErr) = verify("core", "--viper-home", File(dir, "no-viper").path)
        assertEquals(4, missing, missingErr)
        assertTrue("Silicon is not installed" in missingErr, missingErr)

        Silicon.check(Silicon.defaultHome())
        val (killed, out, err) = verify("core", "--wall-seconds", "1")
        assertEquals(4, killed, out + err)
        assertTrue("module: ERROR" in out.lines().first(), out)
    }

    /**
     * DESIGN-C.md C5: `spec.py outcomes` and `align --check` run drafts on code. Without --draft an unsigned allowance
     * clause is a sidecar error (U7); with it the module is verified and the report says first that it is a draft.
     */
    @Test
    fun `--draft accepts an unsigned intent clause and marks the report`() {
        Silicon.check(Silicon.defaultHome())
        ws.editSpec("keylocallock.common.kv", "  reviewed \"ykhfree 2026-10-23: README: only the holder that acquired the lock can release it\" sha256 \"3d4d5f9434a6cee5\"\n", "")
        val (signed, _, signedErr) = verify("core")
        assertEquals(4, signed, signedErr)
        assertTrue("error[unreviewed]" in signedErr, signedErr)
        val (exit, out, err) = verify("core", "--draft")
        // Not 0: CI must not take an unsigned spec for a proof.
        assertEquals(5, exit, out + err)
        assertEquals("DRAFT: not signed; the verdict counts for nothing", out.lines()[0], out)
        assertTrue("module: PROVEN" in out.lines()[1], out)
        assertTrue(out.lines().any { it.startsWith("Unsigned clauses (") && it.endsWith("): ends_only_if P3a of unLock") }, out)
        // --draft belongs to verify, resolve, lower and emit (DESIGN-E E3: a client sidecar is a draft until signed).
        val cp = listOf("--classpath", ReqShield.classpath.joinToString(File.pathSeparator), "--kotlinc", ReqShield.kotlincArgs.joinToString(" "))
        assertEquals(0, kv(listOf("emit", "--draft", "--root", ws.root.path) + cp + listOf("--out", File(dir, "draft.vpr").path, File(ws.specs, "keylocallock.core.kv").path)).first)
        assertEquals(2, kv(listOf("mutation-sites", "--draft", "--root", ws.root.path, File(ws.specs, "keylocallock.core.kv").path)).first)
    }

    @Test
    fun `--draft changes the exit code of PROVEN only - a FAILED draft is exit 1`() {
        Silicon.check(Silicon.defaultHome())
        ws.editKotlin("coroutine", "existing.token == token && ", "")
        val (exit, out, err) = verify("coroutine", "--draft")
        assertEquals(1, exit, out + err)
        assertTrue("module: FAILED" in out.lines()[1], out)
        // Every clause of the signed sidecar has its note.
        assertTrue("Unsigned clauses" !in out, out)
    }

    @Test
    fun `exit 2 for a usage error`() {
        assertEquals(2, kv(listOf("verify", File(ws.specs, "keylocallock.core.kv").path)).first)
        assertEquals(2, kv(listOf("verify", "--root", ws.root.path, "--wall-seconds", "soon", File(ws.specs, "keylocallock.core.kv").path)).first)
    }
}
