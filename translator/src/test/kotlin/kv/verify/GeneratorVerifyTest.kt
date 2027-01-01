package kv.verify

import kv.emit.ContractOnly
import kv.emit.SUPPORT
import kv.emit.Source
import kv.emit.Workspace
import kv.emit.emitViper
import kv.lower.bindGhosts
import kv.spec.sidecarModule
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * G1 with Silicon, on a temp copy of the coroutine KeyLocalLock: its tokens come from the `= unique` generator
 * nextLocalLockToken() of req-shield's LocalLockTokenUtils.kt, not from the counter tokenSequence. The spec drops
 * `state seq` and the counter lines of MI_INV, so only MI_GEN keeps the issued tokens apart.
 */
class GeneratorVerifyTest {
    @TempDir
    lateinit var dir: File

    private lateinit var ws: Workspace

    @BeforeEach
    fun setUp() {
        ws = Workspace(dir)
        ws.editKotlin("coroutine", "\"local-\${tokenSequence.incrementAndGet()}\"", "nextLocalLockToken()")
        ws.editKotlin("coroutine", "import com.linecorp.cse.reqshield.support.utils.nowToEpochTime\n", "import com.linecorp.cse.reqshield.support.utils.nextLocalLockToken\nimport com.linecorp.cse.reqshield.support.utils.nowToEpochTime\n")
        File(ws.root, GENERATOR_FILE).writeText(GENERATOR)
        ws.editSpec("keylocallock.coroutine.kv", "state seq: Counter            = tokenSequence\n", "source \"$GENERATOR_FILE\"\n")
        ws.editSpec("keylocallock.common.kv", "type Token = template \"local-\${Long}\"", "type Token = opaque")
        ws.editSpec("keylocallock.common.kv", "trusted fun com.linecorp.cse.reqshield.support.config.LocalLockLimit", "$TRUSTED\ntrusted fun com.linecorp.cse.reqshield.support.config.LocalLockLimit")
        ws.editSpec("keylocallock.common.kv", "  0 <= S.seq &&\n  (forall qt: Int :: { tok(qt).gIssued } tok(qt).gIssued ==> 0 <= qt && qt <= S.seq) &&\n", "")
        ws.rereview("keylocallock.common.kv")
        // The generator's note records the fingerprint that the resolver asks for (its unit is tested in TrustedReviewTest).
        val missing = ws.resolve("coroutine").errors.single { it.code == "missing-fingerprint" }
        val sha = Regex("sha256 \"([0-9a-f]+)\"").find(missing.message)!!.groupValues[1]
        assertTrue("nextLocalLockToken" in missing.message && "(tokenStripes, threadTokens)" in missing.message, missing.message)
        ws.editSpec("keylocallock.common.kv", "$TRUSTED\n", "$TRUSTED sha256 \"$sha\"\n")
    }

    @Test
    fun `a module whose tokens come from the generator is proven without the counter`() {
        Silicon.check(Silicon.defaultHome())
        val r = ws.verify("coroutine")
        val text = r.render()
        assertEquals(ModuleVerdict.PROVEN, r.verdict, text)
        assertTrue(text.lines().any { it.trimStart().startsWith("Generator nextLocalLockToken (com.linecorp.cse.reqshield.support.utils.nextLocalLockToken) = unique Token") }, text)
        assertTrue("  Init: the ghost records are allocated by an inhale with no record issued or generated (trusted)" in text.lines(), text)
    }

    @Test
    fun `the Viper marks each generated token, and every action keeps MI_GEN`() {
        val lines = ws.emit("coroutine").text.lines()
        val text = lines.joinToString("\n")
        assertTrue("define NULL (-1)  // null of a generated type such as Token? (G1)" in lines, text)
        assertTrue(lines.any { it.startsWith("field gGen: Bool") }, text)
        assertTrue(lines.any { it.trimStart().startsWith("acc(tok(qt).gIssued)") && it.trimEnd().endsWith("&& acc(tok(qt).gGen)") }, text)
        assertTrue("  !tok(NULL).gGen && forall qt: Int :: { tok(qt).gIssued } tok(qt).gIssued ==> tok(qt).gGen" in lines, text)
        // init: no value is marked, and MI_GEN holds.
        assertTrue("  inhale GHOST_PERMS && (forall qt: Int :: { tok(qt) } !tok(qt).gIssued && !tok(qt).gGen)" in lines, text)
        assertTrue("  ensures MI_GEN  // tool fact MI_GEN: the generator returned nothing yet" in lines, text)
        // Each method that needs the witness fact (each action) also needs and keeps MI_GEN.
        val actions = lines.count { it == "  requires MI_WITNESS(S)  // tool fact WITNESS" }
        assertEquals(3, actions, text)
        assertEquals(actions, lines.count { it == "  requires MI_GEN  // tool fact MI_GEN" }, text)
        assertEquals(actions, lines.count { it == "  ensures MI_GEN  // tool fact MI_GEN" }, text)
        // Each of the three calls in tryLock assumes a value that no earlier call returned, then marks it.
        val sites = lines.withIndex().filter { "// trusted (G1): no earlier call of nextLocalLockToken returned it" in it.value }
        assertEquals(3, sites.size, text)
        for ((i, line) in sites) {
            val v = Regex("inhale (\\w+) != NULL && !tok\\(\\1\\)\\.gGen ").find(line)?.groupValues?.get(1) ?: error("no inhale in '$line'")
            assertEquals("tok($v).gGen := true", lines[i + 1].trim(), text)
        }
    }

    @Test
    fun `from the sidecar alone, the contract-only model has the code's MI_GEN and gGen`() {
        val (m, s) = ws.lower("coroutine")
        val fromCode = emitViper(bindGhosts(m, s), s, contract = ContractOnly(emptyList(), holeTrue = true, fromCode = true)).text
        val alone = emitViper(sidecarModule(s).module, s, contract = ContractOnly(emptyList(), holeTrue = true, fromCode = false)).text

        // Everything before the action methods, without the comments.
        fun prelude(t: String) = t.lines().filter { !it.startsWith("//") }.joinToString("\n") { it.substringBefore("  //") }.substringBefore("method tryLock(")
        assertTrue("field gGen: Bool" in prelude(alone) && "define MI_GEN (" in prelude(alone), alone)
        assertEquals(prelude(fromCode), prelude(alone))
        assertEquals(fromCode.lines().count { it.startsWith("  requires MI_GEN") }, alone.lines().count { it.startsWith("  requires MI_GEN") }, alone)
    }

    @Test
    fun `a takeover that hands out the previous holder's token fails the set-once check`() {
        Silicon.check(Silicon.defaultHome())
        ws.editKotlin("coroutine", "            if (existing != null) {\n", "            if (existing != null) {\n                val prev = existing.token\n")
        ws.editKotlin("coroutine", "val token = nextToken()\n                    existing.isHeld.set(true)", "var token: String? = nextToken()\n                    if (prev != null) token = prev\n                    existing.isHeld.set(true)")
        val r = ws.verify("coroutine")
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        val tryLock = r.row("tryLock")
        assertEquals(Verdict.FAILED, tryLock.verdict, text)
        assertTrue(tryLock.findings.any { (it.source as? Source.Sidecar)?.id == "issue tryLock: set-once gIssued" }, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.filter { it !== tryLock }.map { it.verdict }.distinct(), text)
    }

    internal companion object {
        const val GENERATOR_FILE = "$SUPPORT/com/linecorp/cse/reqshield/support/utils/LocalLockTokenUtils.kt"
        const val TRUSTED = "trusted fun com.linecorp.cse.reqshield.support.utils.nextLocalLockToken() = unique Token\n  reviewed \"r: LocalLockTokenUtils.kt\""

        /** req-shield's LocalLockTokenUtils.kt without its license header. */
        val GENERATOR =
            """
            package com.linecorp.cse.reqshield.support.utils

            import java.util.concurrent.atomic.AtomicLong

            private val tokenStripes = AtomicLong(0)

            /** The stripe of this thread and the count of its tokens. */
            private val threadTokens = ThreadLocal.withInitial { longArrayOf(tokenStripes.incrementAndGet(), 0) }

            fun nextLocalLockToken(): String {
                val tokens = threadTokens.get()
                return "local-${'$'}{tokens[0]}-${'$'}{++tokens[1]}"
            }
            """.trimIndent() + "\n"
    }
}
