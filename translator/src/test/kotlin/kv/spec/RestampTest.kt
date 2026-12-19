package kv.spec

import kv.cli.runCli
import kv.sidecar.Sidecar
import kv.sidecar.SidecarLoader
import kv.sidecar.checkSidecar
import kv.sidecar.restamped
import kv.verify.unsignedClauses
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `kv spec restamp` (DESIGN-C.md 10.15, 10.20): clears each note whose text changed after its review, and stamps a note
 * that a person wrote without a fingerprint. It names each note it changed and leaves trusted declarations alone.
 */
class RestampTest {
    @TempDir
    lateinit var dir: File

    private val specDir = File(System.getProperty("kv.specDir"), "reqshield")

    private fun kv(vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = runCli(args.toList(), PrintStream(out), PrintStream(err))
        return Triple(exit, out.toString(), err.toString())
    }

    /** A copy of the signed specs in [dir], with [old] replaced once by [new] in keylocallock.common.kv. */
    private fun copy(
        old: String,
        new: String,
    ): File {
        specDir.listFiles()!!.forEach { it.copyTo(File(dir, it.name)) }
        val common = File(dir, "keylocallock.common.kv")
        val text = common.readText()
        require(text.split(old).size == 2) { "'$old' must occur once" }
        common.writeText(text.replace(old, new))
        return common
    }

    private fun codes(
        file: File,
        draft: Boolean = false,
    ) = checkSidecar(SidecarLoader.load(file), draft).map { it.code }

    @Test
    fun `an edit of the vocabulary clears its note only, and the copy then passes as a draft only`() {
        val common = copy("class LockInfo = KeyLocalLock.LockInfo", "class LockInfo = LockInfo")
        val coroutine = File(dir, "keylocallock.coroutine.kv")
        assertEquals(listOf("stale-review"), codes(coroutine))
        assertEquals(listOf("stale-review"), codes(coroutine, draft = true))
        val aspect = File(dir, "aspect.common.kv")
        val (before, aspectBefore) = common.readLines() to aspect.readText()
        val (exit, out, err) = kv("spec", "restamp", common.path, aspect.path)
        assertEquals(0, exit, err)
        val line = before.indexOfFirst { it.startsWith("review vocabulary") } + 2
        val lines = out.lines().filter { it.isNotEmpty() }
        assertTrue(lines[0].startsWith("${common.path}:$line: cleared the note of the vocabulary: its text changed after the review, sha256 \"291a2e826122f824\" -> \""), out)
        assertEquals(listOf("kv spec restamp: ${common.path}: 1 note(s) cleared, 0 note(s) stamped", "kv spec restamp: ${aspect.path}: 0 note(s) cleared, 0 note(s) stamped"), lines.drop(1))
        // The line stays, without the note: the reviewer did not read this text.
        assertEquals(before.mapIndexed { i, l -> if (i == line - 1) "" else l }, common.readLines().map { if (it.isBlank()) "" else it })
        assertEquals(aspectBefore, aspect.readText())
        assertEquals(listOf("unreviewed"), codes(coroutine))
        assertEquals(emptyList(), codes(coroutine, draft = true))
        // A second run changes nothing.
        val cleared = common.readText()
        assertEquals("kv spec restamp: ${common.path}: 0 note(s) cleared, 0 note(s) stamped\n", kv("spec", "restamp", common.path).second)
        assertEquals(cleared, common.readText())
    }

    @Test
    fun `a clause weakened to true loses its review, and counts again only after a person writes a new note`() {
        val common = copy("invariant P2: forall qr: Ref :: { qr in S.created } qr in S.created ==> 0 <= qr.permits && qr.permits <= 1", "invariant P2: true")
        val coroutine = File(dir, "keylocallock.coroutine.kv")
        assertEquals(0, kv("spec", "restamp", common.path).first)
        assertTrue("holds 0 or 1 permits" !in common.readText(), "the old review is gone")
        assertEquals(listOf("unreviewed"), codes(coroutine))
        // The person reads the new text and writes a note without a fingerprint; restamp adds it.
        val at = common.readLines().indexOfFirst { it.startsWith("invariant P2") }
        val blank = (at until common.readLines().size).first { common.readLines()[it].isBlank() }
        common.writeText(common.readLines().mapIndexed { i, l -> if (i == blank) "  reviewed \"someone 2026-12-20: P2 says nothing now\"" else l }.joinToString("\n", postfix = "\n"))
        assertEquals(listOf("missing-fingerprint"), codes(coroutine))
        val (exit, out, _) = kv("spec", "restamp", common.path)
        assertTrue(exit == 0 && "stamped the note of invariant P2: sha256 \"" in out && "0 note(s) cleared, 1 note(s) stamped" in out, out)
        assertEquals(emptyList(), codes(coroutine))
    }

    @Test
    fun `without review intent a cleared note is no error, and the report line lists the clause as unsigned`() {
        val signed = File(specDir, "aspect.common.kv").readText()
        fun load(common: String): Sidecar {
            File(dir, "aspect.common.kv").writeText(common.replace("review intent\n", ""))
            return SidecarLoader.load(File(specDir, "aspect.core-spring.kv").copyTo(File(dir, "aspect.core-spring.kv"), overwrite = true))
        }
        val before = load(signed)
        assertTrue(!before.reviewIntent)
        assertEquals(null, unsignedClauses(before))
        val clause = Regex("""invariant P_once:(?s:.*?)(?=\n +source |\nreviewed )""")
        val weakened = clause.replace(signed, "invariant P_once: true")
        assertTrue(weakened != signed)
        assertEquals(listOf("stale-review"), checkSidecar(load(weakened)).map { it.code })
        val after = load(restamped("aspect.common.kv", weakened).first)
        assertEquals(emptyList(), checkSidecar(after).map { it.code })
        assertTrue(unsignedClauses(after)!!.endsWith(": invariant P_once"), unsignedClauses(after))
    }

    @Test
    fun `CRLF line ends - the note is cleared at its place`() {
        val text = "invariant I: true\r\ninvariant J: true\r\n  reviewed \"a person\" sha256 \"0123456789abcdef\"\r\n"
        val (cleared, changed) = restamped("f.kv", text)
        assertEquals(listOf("invariant J" to 3), changed.map { it.what to it.line })
        assertEquals("invariant I: true\r\ninvariant J: true\r\n  \r\n", cleared)
    }

    @Test
    fun `a fingerprint on the line after its note is cleared with the note`() {
        val text = "invariant I: true\n  reviewed \"a person\"\n  sha256 \"0123456789abcdef\"\ninvariant J: true\n"
        val (cleared, changed) = restamped("f.kv", text)
        assertEquals(listOf("invariant I" to 2), changed.map { it.what to it.line })
        assertEquals(text.lines().size, cleared.lines().size)
        assertEquals(listOf("invariant I: true", "invariant J: true"), cleared.lines().filter { it.isNotBlank() })
    }

    @Test
    fun `a note without a fingerprint gets one, and a trusted note is left alone`() {
        val common =
            copy(
                "reviewed \"ykhfree 2026-10-28: an entry's semaphore holds 0 or 1 permits\" sha256 \"e253d83565837981\"",
                "reviewed \"ykhfree 2026-10-28: an entry's semaphore holds 0 or 1 permits\"",
            )
        // The trusted contract of rejectsNewEntry is part of its fingerprint under review intent (T-A), but only
        // kv resolve can compute it, so restamp must not touch that note.
        val trusted = common.readText().replace("  ensures rej ==> limit != 0", "  ensures rej ==> limit != 1")
        common.writeText(trusted)
        val (exit, out, _) = kv("spec", "restamp", common.path)
        assertEquals(0, exit, out)
        assertTrue(out.lines().single { ": stamped the note of " in it }.endsWith("stamped the note of invariant P2: sha256 \"e253d83565837981\""), out)
        assertEquals(trusted.replace("0 or 1 permits\"\n", "0 or 1 permits\" sha256 \"e253d83565837981\"\n"), common.readText())
    }

    @Test
    fun `a syntax error writes no file, exit 4, and a usage error is exit 2`() {
        val common = copy("class LockInfo = KeyLocalLock.LockInfo", "class LockInfo = LockInfo")
        val before = common.readText()
        val bad = File(dir, "bad.kv").apply { writeText("invariant I: true\n  source none reason\n") }
        assertEquals(4, kv("spec", "restamp", common.path, bad.path).first)
        assertEquals(before, common.readText())
        assertEquals(2, kv("spec", "restamp").first)
        assertEquals(2, kv("spec", "restamp", File(dir, "missing.kv").path).first)
    }
}
