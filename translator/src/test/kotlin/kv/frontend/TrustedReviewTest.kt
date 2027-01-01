package kv.frontend

import kv.Aspects
import kv.ReqShield
import kv.cli.runCli
import kv.emit.SUPPORT
import kv.emit.Workspace
import kv.lower.GenFixture
import kv.sidecar.SidecarError
import kv.sidecar.reviewFingerprint
import kv.sidecar.sha16
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B6 (DESIGN-v0.md 8.3 "reviewed 지문"): the `reviewed` note of a trusted fun is bound to the Kotlin declaration from
 * its first modifier keyword (else `fun`) to its end, in the module's sources or, for a library function, in the req-shield support sources. A
 * mismatch is the sidecar error stale-review, which `kv verify` reports as ERROR (exit 4). Copies of the specs and
 * sources only; no Silicon run.
 */
class TrustedReviewTest {
    @TempDir
    lateinit var dir: File

    private val specDir = File(System.getProperty("kv.specDir"), "reqshield")
    private val aspectFile = Aspects.aspectFile("core-spring")

    /** A copy of the specs, and of core-spring's main sources with [old] replaced (once) by [new] in its aspect file. */
    private fun aspectRoot(
        old: String,
        new: String,
    ): File {
        copySpecs()
        val root = File(dir, "root")
        val src = Aspects.roots.getValue("core-spring")
        File(ReqShield.dir, src).copyRecursively(File(root, src))
        val f = File(root, aspectFile)
        val text = f.readText()
        check(text.split(old).size == 2) { "'$old' occurs ${text.split(old).size - 1} times in $aspectFile" }
        f.writeText(text.replace(old, new))
        return root
    }

    private fun copySpecs() = specDir.listFiles()!!.forEach { it.copyTo(File(dir, "specs/${it.name}"), overwrite = true) }

    private fun resolveAspect(root: File) = Frontend.resolve(File(dir, "specs/aspect.core-spring.kv"), root, Aspects.classpath, ReqShield.kotlincArgs)

    /**
     * The fingerprint of createReqShield in the edited copy, computed here. The sidecar is under `review intent`, so the
     * unit is the contract without comments and its note, then the Kotlin text from [modifier] to the closing brace
     * (DESIGN-E 12.4, T-A).
     */
    private fun createReqShieldSha(
        root: File,
        modifier: String = "private",
    ): String {
        val text = File(root, aspectFile).readText()
        val start = text.indexOf("$modifier fun createReqShield(")
        val end = text.indexOf("\n    }\n", start) + "\n    }".length
        val contract = "trusted fun ReqShieldAspect.createReqShield(org.aspectj.lang.ProceedingJoinPoint) returns fresh Shield throws effects none"
        return sha16("$contract ${text.substring(start, end)}".replace(Regex("""\s+"""), " ").trim())
    }

    private fun single(
        outcome: ResolveOutcome,
        code: String,
    ): SidecarError {
        assertNull(outcome.compileMessages)
        val e = outcome.errors.singleOrNull() ?: error("expected one error, got:\n${outcome.errors.joinToString("\n")}")
        assertEquals(code, e.code, e.toString())
        return e
    }

    @Test
    fun `a changed createReqShield body is stale-review at the reviewed note, with the new fingerprint`() {
        val root = aspectRoot("        return ReqShield(reqShieldConfiguration)\n", "        return ReqShield(reqShieldConfiguration.copy())\n")
        val e = single(resolveAspect(root), "stale-review")
        assertTrue(e.pos.file.endsWith("aspect.core-spring.kv") && e.pos.line == 13 && e.pos.col == 3, e.toString())
        assertTrue("sha256 \"7a7291901e9799d2\"" in e.message && "sha256 \"${createReqShieldSha(root)}\"" in e.message && "ReqShieldAspect.kt:116" in e.message, e.message)
    }

    @Test
    fun `the signature is part of the reviewed text`() {
        // The same parameter type, written another way: the declaration text changed, so the review is stale.
        val root = aspectRoot("fun createReqShield(joinPoint: ProceedingJoinPoint)", "fun createReqShield(joinPoint: org.aspectj.lang.ProceedingJoinPoint)")
        assertEquals("stale-review", single(resolveAspect(root), "stale-review").code)
    }

    @Test
    fun `a whitespace-only change, or a comment before fun, keeps the review`() {
        val root =
            aspectRoot(
                "    private fun createReqShield(joinPoint: ProceedingJoinPoint): ReqShield<T> {\n        val method = getTargetMethod(joinPoint)\n",
                "    /** A comment a person did not review. */\n    private fun createReqShield(joinPoint: ProceedingJoinPoint): ReqShield<T> {\n\n\t        val method =   getTargetMethod(joinPoint)\n",
            )
        val outcome = resolveAspect(root)
        assertNull(outcome.compileMessages)
        assertEquals(emptyList(), outcome.errors)
    }

    @Test
    fun `a changed modifier is stale-review, because the reviewed text starts at the first modifier`() {
        val root = aspectRoot("    private fun createReqShield(", "    internal fun createReqShield(")
        val e = single(resolveAspect(root), "stale-review")
        assertTrue("sha256 \"7a7291901e9799d2\"" in e.message && "sha256 \"${createReqShieldSha(root, "internal")}\"" in e.message, e.message)
    }

    @Test
    fun `an annotation before the first modifier is outside the reviewed text`() {
        val root = aspectRoot("    private fun createReqShield(", "    @Suppress(\"UNCHECKED_CAST\")\n    private fun createReqShield(")
        assertEquals(emptyList(), resolveAspect(root).errors)
    }

    @Test
    fun `a trusted fun note without a fingerprint is an error that names the fingerprint to record`() {
        copySpecs()
        val spec = File(dir, "specs/aspect.core-spring.kv")
        spec.writeText(spec.readText().replace(" sha256 \"7a7291901e9799d2\"", ""))
        val e = single(resolveAspect(ReqShield.dir), "missing-fingerprint")
        assertTrue("sha256 \"7a7291901e9799d2\"" in e.message, e.message)
    }

    @Test
    fun `a library trusted fun is read from the support sources under the root`() {
        val ws = Workspace(dir)
        ws.editSource("coroutine", "$SUPPORT/com/linecorp/cse/reqshield/support/config/LocalLockLimit.kt", "currentSize < limit) return false", "currentSize <= limit) return false")
        val e = single(ws.resolve("coroutine"), "stale-review")
        assertTrue("trusted fun rejectsNewEntry" in e.message && "sha256 \"d00c8149a8a320cb\"" in e.message && "LocalLockLimit.kt:86" in e.message, e.message)
        // Without the support sources the review cannot be checked.
        File(ws.root, SUPPORT).deleteRecursively()
        val missing = ws.resolve("coroutine")
        assertEquals(listOf("review-source", "review-source"), missing.errors.map { it.code }, missing.errors.joinToString("\n"))
    }

    @Test
    fun `the root itself may have a name that the search skips below it`() {
        copySpecs()
        val hidden = File(dir, ".work/build").also { ReqShield.dir.copyRecursively(it) }
        for (root in listOf(File(ReqShield.dir, "."), File(ReqShield.dir, "core/.."), hidden)) {
            val outcome = Frontend.resolve(File(dir, "specs/keylocallock.core.kv"), root, ReqShield.classpath, ReqShield.kotlincArgs)
            assertNull(outcome.compileMessages)
            assertEquals(emptyList(), outcome.errors, root.path)
        }
    }

    // ---- G1: the reviewed unit of a `= unique` generator holds the private top-level declarations it names ----

    private var n = 0

    private fun genErrors(f: kv.lower.LockFixture) = GenFixture.resolveErrors(f, File(dir, "g${n++}"))

    @Test
    fun `a generator's unit is its declaration, then the private top-level declarations it names, transitively`() {
        // GenFixture.SHA covers nextToken, stripes and perThread, not unrelated and not the KDoc of perThread.
        assertEquals(emptyList(), genErrors(GenFixture.lock()))
    }

    @Test
    fun `an edit of a private declaration that the generator names through another one makes the review stale`() {
        val stripes = GenFixture.PER_THREAD.replace("stripes.incrementAndGet()", "stripes.get()")
        val e = genErrors(GenFixture.lock(gen = GenFixture.file(perThread = stripes))).single()
        assertEquals("stale-review", e.code, e.toString())
        val now = reviewFingerprint(listOf(GenFixture.FUN, GenFixture.STRIPES, stripes).joinToString("\n"))
        assertTrue("sha256 \"${GenFixture.SHA}\"" in e.message && "now has sha256 \"$now\"" in e.message && "(stripes, perThread)" in e.message, e.message)
        // stripes is named only by perThread: its own initializer counts too.
        val init = genErrors(GenFixture.lock(gen = GenFixture.file(stripes = "private val stripes = AtomicLong(1)"))).single()
        assertEquals("stale-review", init.code, init.toString())
    }

    @Test
    fun `an edit of a private declaration that the generator does not name keeps the review`() {
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = GenFixture.file(unrelated = "private val unrelated = AtomicLong(8)"))))
    }

    @Test
    fun `a trusted fun without the unique role keeps its declaration as its unit`() {
        val plain = "trusted fun fixture.nextToken()\n  returns t: Token\n  effects none\n  reviewed \"r\" sha256 \"${reviewFingerprint(GenFixture.FUN)}\""
        assertEquals(emptyList(), genErrors(GenFixture.lock(body = "e", declaration = plain)))
        // So the stripes edit does not make its review stale.
        val edited = GenFixture.file(perThread = GenFixture.PER_THREAD.replace("incrementAndGet", "get"))
        assertEquals(emptyList(), genErrors(GenFixture.lock(body = "e", gen = edited, declaration = plain)))
    }

    @Test
    fun `a generator that names a top-level var that is not private is unique-closure`() {
        val open = genErrors(GenFixture.lock(gen = GenFixture.file(stripes = "var stripes = AtomicLong(0)"))).single()
        assertEquals("unique-closure", open.code, open.toString())
        assertTrue("name stripes, which can hold state and is not private" in open.message && "Gen.kt:" in open.message, open.message)
        // A public val can point to a mutable object that code outside the review changes, for example stripes.set(0).
        val publicVal = genErrors(GenFixture.lock(gen = GenFixture.file(stripes = "val stripes = AtomicLong(0)"))).single()
        assertEquals("unique-closure", publicVal.code, publicVal.toString())
        // A public const holds no state: no error, and it is outside the unit.
        val withConst = GenFixture.FUN.replace("\${++t[1]}", "\${++t[1] + BASE}")
        val constSha = reviewFingerprint(listOf(withConst, GenFixture.STRIPES, GenFixture.PER_THREAD).joinToString("\n"))
        val constFile = GenFixture.file(unrelated = "const val BASE = 1L", function = withConst)
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = constFile, declaration = GenFixture.trusted(constSha))))
        // A private var is part of the unit.
        val own = "private var stripes = AtomicLong(0)"
        val sha = reviewFingerprint(listOf(GenFixture.FUN, own, GenFixture.PER_THREAD).joinToString("\n"))
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = GenFixture.file(stripes = own), declaration = GenFixture.trusted(sha))))
    }

    @Test
    fun `a function that is not private is outside the unit, with the declarations that only it names`() {
        val fn = "fun nextToken(): String {\n    val t = perThread.get()\n    return helper(t)\n}"
        val helper = "fun helper(t: LongArray): String = \"local-\${t[0]}-\${++t[1]}\" + hidden"
        val sha = reviewFingerprint(listOf(fn, GenFixture.STRIPES, GenFixture.PER_THREAD).joinToString("\n"))
        fun lock(hidden: String) = GenFixture.lock(gen = GenFixture.file(unrelated = "$helper\n\n$hidden", function = fn), declaration = GenFixture.trusted(sha))
        assertEquals(emptyList(), genErrors(lock("private val hidden = \"\"")))
        // The review does not cover helper, so an edit of what helper names keeps it (README: known limits).
        assertEquals(emptyList(), genErrors(lock("private val hidden = \"x\"")))
    }

    /** The single error of a [GenFixture] lock with the generator file [gen], whose note covers [reviewed]. */
    private fun genError(
        gen: String,
        vararg reviewed: String,
    ) = genErrors(GenFixture.lock(gen = gen, declaration = GenFixture.trusted(reviewFingerprint(reviewed.joinToString("\n"))))).single()

    @Test
    fun `a generator that names an object or class that is not private is unique-closure`() {
        val fn = "fun nextToken(): String = \"local-\${++Counter.n}\""
        for (counter in listOf("object Counter { var n = 0L }", "class Counter { companion object { var n = 0L } }")) {
            val e = genError(GenFixture.file(unrelated = counter, function = fn), fn)
            assertEquals("unique-closure", e.code, e.toString())
            assertTrue("name Counter, which can hold state and is not private" in e.message, e.message)
        }
        // A private object is part of the unit.
        val own = "private object Counter { var n = 0L }"
        val sha = reviewFingerprint(listOf(fn, own).joinToString("\n"))
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = GenFixture.file(unrelated = own, function = fn), declaration = GenFixture.trusted(sha))))
    }

    @Test
    fun `a name in backticks or through an import alias is the declaration it stands for`() {
        val tick = GenFixture.PER_THREAD.replace("stripes", "`stripes`")
        val e = genError(GenFixture.file(stripes = "private val stripes = AtomicLong(1)", perThread = tick), GenFixture.FUN, GenFixture.STRIPES, tick)
        assertEquals("stale-review", e.code, e.toString())
        assertTrue("(stripes, perThread)" in e.message, e.message)
        val aliased = GenFixture.PER_THREAD.replace("stripes", "s")
        val file = GenFixture.file(stripes = "private val stripes = AtomicLong(1)", perThread = aliased).replace("import java", "import fixture.stripes as s\nimport java")
        val viaAlias = genError(file, GenFixture.FUN, GenFixture.STRIPES, aliased)
        assertEquals("stale-review", viaAlias.code, viaAlias.toString())
        // An import of a declaration of the file counts as a use of it by every declaration.
        assertTrue("(stripes, perThread, unrelated)" in viaAlias.message, viaAlias.message)
    }

    @Test
    fun `a private operator or infix function that the generator calls is part of the unit`() {
        for ((modifier, call) in listOf("operator" to "t % 1", "infix" to "t rem 1")) {
            val fn = "fun nextToken(): String {\n    val t = perThread.get()\n    return \"local-\" + ($call)\n}"
            val format = "private $modifier fun LongArray.rem(i: Int): String = \"\${this[0]}-\${++this[1]}\""
            val constant = "private $modifier fun LongArray.rem(i: Int): String = \"same\""
            val e = genError(GenFixture.file(unrelated = constant, function = fn), fn, GenFixture.STRIPES, GenFixture.PER_THREAD, format)
            assertEquals("stale-review", e.code, e.toString())
            assertTrue("(stripes, perThread, rem)" in e.message, e.message)
        }
    }

    @Test
    fun `a declaration that uses the private state of the generator is part of the unit`() {
        val reset = "fun reset() { stripes.set(START) }\n\nprivate const val START = 0L"
        val e = genError(GenFixture.file(unrelated = reset), GenFixture.FUN, GenFixture.STRIPES, GenFixture.PER_THREAD)
        assertEquals("stale-review", e.code, e.toString())
        assertTrue("(stripes, perThread, reset, START)" in e.message, e.message)
        // A function that shares only a private function with the generator cannot change the state: it is outside the unit.
        val fn = "fun nextToken(): String {\n    val t = perThread.get()\n    return format(t)\n}"
        val format = "private fun format(t: LongArray): String = \"local-\${t[0]}-\${++t[1]}\""
        val sha = reviewFingerprint(listOf(fn, GenFixture.STRIPES, GenFixture.PER_THREAD, format).joinToString("\n"))
        val shared = GenFixture.file(unrelated = "$format\n\nfun other() = format(longArrayOf(0, 0))", function = fn)
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = shared, declaration = GenFixture.trusted(sha))))
        // It must not depend on state outside the review either.
        val open = genError(GenFixture.file(unrelated = "fun reset() { stripes.set(start) }\n\nvar start = 0L"), GenFixture.FUN)
        assertEquals("unique-closure", open.code, open.toString())
        assertTrue("name start," in open.message, open.message)
    }

    @Test
    fun `a function that reaches the private state through private functions is part of the unit`() {
        val clear = "private fun clear() { stripes.set(0) }"
        val twice = "private fun twice() { clear() }"
        // The review covers the two private functions, but not a caller of them that is added later.
        val e = genError(GenFixture.file(unrelated = "$clear\n\n$twice\n\nfun reset() { twice() }"), GenFixture.FUN, GenFixture.STRIPES, GenFixture.PER_THREAD, clear, twice)
        assertEquals("stale-review", e.code, e.toString())
        assertTrue("(stripes, perThread, clear, twice, reset)" in e.message, e.message)
    }

    @Test
    fun `an import alias with the name of a declaration does not hide the declaration`() {
        val file = GenFixture.file(stripes = "private val stripes = AtomicLong(1)").replace("import java", "import java.util.concurrent.atomic.AtomicInteger as stripes\nimport java")
        val e = genError(file, GenFixture.FUN, GenFixture.STRIPES, GenFixture.PER_THREAD)
        assertEquals("stale-review", e.code, e.toString())
        assertTrue("(stripes, perThread)" in e.message, e.message)
    }

    @Test
    fun `an imported member stands for the declaration that holds it`() {
        val fn = "fun nextToken(): String = \"local-\${++n}\""
        for ((import, counter) in listOf(
            "import fixture.Counter.n" to "object Counter { var n = 0L }",
            "import fixture.Counter.n as n" to "object Counter { var n = 0L }",
        )) {
            val e = genError(GenFixture.file(unrelated = counter, function = fn).replace("import java", "$import\nimport java"), fn)
            assertEquals("unique-closure", e.code, e.toString())
            assertTrue("name Counter," in e.message, e.message)
        }
        // A star import gives names that the file does not show.
        val nested = "fun nextToken(): String = \"local-\${++Counter.n}\""
        val star = GenFixture.file(unrelated = "class Outer { object Counter { var n = 0L } }", function = nested).replace("import java", "import fixture.Outer.*\nimport java")
        val e = genError(star, nested)
        assertEquals("unique-closure", e.code, e.toString())
        assertTrue("name Outer," in e.message, e.message)
    }

    @Test
    fun `a function that reaches the private state through a private operator is part of the unit`() {
        // `+""` does not show the name unaryPlus.
        val reset = "private operator fun String.unaryPlus() { stripes.set(0) }"
        val e = genError(GenFixture.file(unrelated = "$reset\n\nfun reset() { +\"\" }"), GenFixture.FUN, GenFixture.STRIPES, GenFixture.PER_THREAD, reset)
        assertEquals("stale-review", e.code, e.toString())
        assertTrue("(stripes, perThread, unaryPlus, reset)" in e.message, e.message)
    }

    @Test
    fun `a private function that the generator does not name stays outside the unit`() {
        assertEquals(emptyList(), genErrors(GenFixture.lock(gen = GenFixture.file(unrelated = "private fun other(): Int = 1"))))
    }

    @Test
    fun `an imported operator stands for the declaration that holds it`() {
        for ((operator, call) in listOf(
            "unaryPlus(): Long = ++n" to "+1",
            "invoke(): Long = ++n" to "1()",
            "getValue(o: Any?, p: Any?): Long = ++n" to "run { val x by 1; x }",
        )) {
            val name = operator.substringBefore("(")
            val fn = "fun nextToken(): String = \"local-\" + $call"
            val file = GenFixture.file(unrelated = "object Counter {\n    private var n = 0L\n    operator fun Int.$operator\n}", function = fn)
            val e = genError(file.replace("import java", "import fixture.Counter.$name\nimport java"), fn)
            assertEquals("unique-closure", e.code, "$name: $e")
            assertTrue("name Counter," in e.message, "$name: ${e.message}")
        }
    }

    @Test
    fun `a generator that is a member of an object is unique-closure`() {
        val member = "fun nextToken(): String = \"local-\${n.incrementAndGet()}\""
        val gen = "package fixture\n\nimport java.util.concurrent.atomic.AtomicLong\n\nobject Gen {\n    private val n = AtomicLong(0)\n    $member\n}\n"
        val declaration = GenFixture.trusted(reviewFingerprint(member)).replace("fixture.nextToken", "fixture.Gen.nextToken")
        val e = genErrors(GenFixture.lock(body = "result.set(Gen.nextToken())\ne", gen = gen, declaration = declaration)).single()
        assertEquals("unique-closure", e.code, e.toString())
        assertTrue("is a member of Gen" in e.message, e.message)
    }

    private fun kv(args: List<String>): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = runCli(args, PrintStream(out), PrintStream(err))
        return Triple(exit, out.toString(), err.toString())
    }

    @Test
    fun `kv verify reports a stale createReqShield review as ERROR, exit 4`() {
        val root = aspectRoot("        return ReqShield(reqShieldConfiguration)\n", "        return ReqShield(reqShieldConfiguration.copy())\n")
        val (exit, out, err) =
            kv(
                listOf(
                    "verify", "--root", root.path, "--classpath", Aspects.classpath.joinToString(File.pathSeparator),
                    "--kotlinc", ReqShield.kotlincArgs.joinToString(" "), "--out", File(dir, "a.vpr").path, File(dir, "specs/aspect.core-spring.kv").path,
                ),
            )
        assertEquals(4, exit, out + err)
        assertTrue("error[stale-review]: trusted fun createReqShield changed after its review" in err, err)
    }

    @Test
    fun `kv verify reports a stale allowance clause review as ERROR, exit 4`() {
        val ws = Workspace(dir)
        ws.editSpec("keylocallock.common.kv", "unbacked_only_if P3b: !old(has(S, k)) && rej && limit != 0", "unbacked_only_if P3b: rej && limit != 0")
        val (exit, out, err) =
            kv(
                listOf(
                    "verify", "--root", ws.root.path, "--classpath", ReqShield.classpath.joinToString(File.pathSeparator),
                    "--kotlinc", ReqShield.kotlincArgs.joinToString(" "), "--out", File(dir, "c.vpr").path, File(ws.specs, "keylocallock.core.kv").path,
                ),
            )
        assertEquals(4, exit, out + err)
        assertTrue("error[stale-review]: unbacked_only_if P3b of tryLock changed after its review" in err, err)
    }
}
