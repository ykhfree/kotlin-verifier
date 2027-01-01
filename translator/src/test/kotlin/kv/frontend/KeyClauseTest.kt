package kv.frontend

import kv.Harness
import kv.ReqShield
import kv.cli.runCli
import kv.sidecar.SidecarError
import kv.sidecar.SidecarLoader
import kv.sidecar.checkSidecar
import kv.sidecar.parseSidecar
import kv.sidecar.reviewFingerprint
import kv.sidecar.stripComments
import kv.verify.Silicon
import kv.verify.keyAssumptions
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The key clause `key k = ...` (DESIGN-v0.md 4.2 "key"): the resolver compares the key argument of the action with the
 * clause, by symbol. The fixture is a String-keyed cache; each test changes its operation or its sidecar.
 */
class KeyClauseTest {
    @TempDir
    lateinit var dir: File

    private val keyOf = "fun keyOf(user: String, kind: String): String = user + \"/\" + kind"

    /** A class `fixture.Cache` with [op] as its operation and [members] next to it. */
    private fun kotlin(
        op: String,
        members: String = "",
        keyFunction: String = keyOf,
    ) = """
        |package fixture
        |
        |import java.util.concurrent.ConcurrentHashMap
        |
        |class Item(val name: String)
        |
        |class Cache() {
        |    private val items = ConcurrentHashMap<String, Item>()
        |
        |    $keyFunction
        |
        |    private fun create(user: String): Item {
        |        require(user.isNotEmpty())
        |        return Item(user)
        |    }
        |
        |    $op
        |    $members
        |}
        |
        """.trimMargin()

    /** The sidecar of `fixture.Cache` with the key clause [key] (empty for none); [extra] holds more declarations. */
    private fun sidecar(
        key: String,
        extra: String = "",
        selector: String = "fun Cache.get",
        keyDecl: String = "trusted fun Cache.keyOf(kotlin.String, kotlin.String) = key\n  reviewed \"t\" sha256 \"${reviewFingerprint(keyOf)}\"",
        operation: String = "free thrown = call create\n  result res\n  ensures P_same: !exc ==> res != null && has(S, k) && S.m[k] == res",
        top: String = "",
    ) = """
        |module fixture.Cache
        |source "Cache.kt"
        |$top
        |type Key = opaque
        |state m: Map<Key, Item> = items
        |class Item = Item { }
        |use jdk.ConcurrentHashMap.computeIfAbsent
        |use jdk.ConcurrentHashMap.compute
        |$keyDecl
        |trusted fun Cache.create(kotlin.String)
        |  returns fresh Item
        |  throws
        |  effects none
        |  reviewed "t" sha256 "${reviewFingerprint("private fun create(user: String): Item {\n        require(user.isNotEmpty())\n        return Item(user)\n    }")}"
        |$extra
        |operation get = $selector {
        |  $key
        |  $operation
        |}
        |hole MI_INV ${"\"\"\""} true ${"\"\"\""}
        |
        """.trimMargin()

    /** The frontend result for [kotlin] and [sidecar], which must pass its own checks. */
    private fun frontend(
        kotlin: String,
        sidecar: String,
    ): FrontendResult {
        val parsed = parseSidecar("Cache.kv", sidecar)
        assertEquals(emptyList(), checkSidecar(parsed), "the sidecar checks")
        val result = Frontend.run(listOf(File(dir, "Cache.kt").apply { writeText(kotlin) }), listOf(Harness.stdlib), emptyList(), parsed)
        assertTrue(result.compiled, result.messages + kotlin)
        return result
    }

    /** The resolver's errors for [kotlin] and [sidecar], which must pass its own checks. */
    private fun resolve(
        kotlin: String,
        sidecar: String,
    ): List<SidecarError> = frontend(kotlin, sidecar).sidecarErrors

    private fun check(sidecar: String) = checkSidecar(parseSidecar("Cache.kv", sidecar)).map { it.code }

    private fun assertMismatch(
        errors: List<SidecarError>,
        code: String,
    ) {
        val e = errors.singleOrNull() ?: error("expected one error, got $errors")
        assertEquals("key-mismatch", e.code, e.toString())
        assertTrue("uses the key `$code`" in e.message, e.message)
    }

    private fun get(body: String) = "fun get(user: String, kind: String): Item {\n        $body\n    }"

    private val viaParam = "return items.computeIfAbsent(%s) { create(user) }"

    @Test
    fun `param names the parameter itself, through local vals and smart casts`() {
        for (op in listOf(
            get(viaParam.format("user")),
            get("val a = user\n        val b = a\n        " + viaParam.format("b")),
            "fun get(user: Any): Item {\n        require(user is String)\n        return items.computeIfAbsent(user) { create(user) }\n    }",
        )) {
            assertEquals(emptyList(), resolve(kotlin(op), sidecar("key k = param user")), op)
        }
    }

    @Test
    fun `another key than the parameter is an error that shows the code's key`() {
        val cases =
            mapOf(
                "user.take(1)" to "user.take(1)",
                "kind" to "kind",
                "\"all\"" to "\"all\"",
                "user.let { user -> user.take(1) }" to "user.let { user -> user.take(1) }",
            )
        for ((arg, shown) in cases) assertMismatch(resolve(kotlin(get(viaParam.format(arg))), sidecar("key k = param user")), shown)
        assertMismatch(resolve(kotlin(get("val short = user.take(1)\n        " + viaParam.format("short"))), sidecar("key k = param user")), "user.take(1)")
        assertMismatch(resolve(kotlin(get("var id = user\n        id = kind\n        " + viaParam.format("id"))), sidecar("key k = param user")), "id")
    }

    @Test
    fun `a lambda parameter with the name of the function parameter is not that parameter`() {
        val op = get("return kind.let { user -> items.computeIfAbsent(user) { create(user) } }")
        assertMismatch(resolve(kotlin(op), sidecar("key k = param user")), "user")
    }

    @Test
    fun `a parameter the function does not have is unresolved`() {
        for (key in listOf("param name", "call keyOf(user, name)")) {
            assertEquals(listOf("unresolved"), resolve(kotlin(get(viaParam.format("user"))), sidecar("key k = $key")).map { it.code }, key)
        }
    }

    @Test
    fun `call accepts the key function with its parameters in order, named or not`() {
        for (arg in listOf("keyOf(user, kind)", "this.keyOf(user, kind)", "keyOf(kind = kind, user = user)")) {
            assertEquals(emptyList(), resolve(kotlin(get(viaParam.format(arg))), sidecar("key k = call keyOf(user, kind)")), arg)
        }
        assertEquals(emptyList(), resolve(kotlin(get("val u = user\n        val id = keyOf(u, kind)\n        " + viaParam.format("id"))), sidecar("key k = call keyOf(user, kind)")))
    }

    @Test
    fun `call refuses other arguments, another function and another receiver`() {
        val other = "fun other(user: String, kind: String): String = kind"
        val cases =
            listOf(
                "keyOf(kind, user)", "keyOf(kind = user, user = kind)", "keyOf(user, \"x\")", "keyOf(user, kind.trim())", "other(user, kind)",
                "Cache().keyOf(user, kind)", "with(Cache()) { keyOf(user, kind) }", "keyOf(user, kind).take(1)", "user",
            )
        for (arg in cases) {
            assertMismatch(resolve(kotlin(get(viaParam.format(arg)), other), sidecar("key k = call keyOf(user, kind)")), arg)
        }
    }

    @Test
    fun `call refuses the receiver of a lambda around the action, and a default argument`() {
        val inWith = get("return with(Cache()) { items.computeIfAbsent(keyOf(user, kind)) { create(user) } }")
        assertMismatch(resolve(kotlin(inWith), sidecar("key k = call keyOf(user, kind)")), "keyOf(user, kind)")
        val withDefault = "fun keyOf(user: String, kind: String = \"x\"): String = user + \"/\" + kind"
        val decl = "trusted fun Cache.keyOf(kotlin.String, kotlin.String) = key\n  reviewed \"t\" sha256 \"${reviewFingerprint(withDefault)}\""
        assertMismatch(resolve(kotlin(get(viaParam.format("keyOf(user)")), keyFunction = withDefault), sidecar("key k = call keyOf(user, kind)", keyDecl = decl)), "keyOf(user)")
    }

    @Test
    fun `a key function may have another name in the sidecar`() {
        val decl = "trusted fun Cache.keyOf(kotlin.String, kotlin.String) = key itemKey\n  reviewed \"t\" sha256 \"${reviewFingerprint(keyOf)}\""
        assertEquals(emptyList(), resolve(kotlin(get(viaParam.format("keyOf(user, kind)"))), sidecar("key k = call itemKey(user, kind)", keyDecl = decl)))
        assertEquals(listOf("unknown-name"), check(sidecar("key k = call keyOf(user, kind)", keyDecl = decl)))
    }

    @Test
    fun `a changed key function is stale-review`() {
        val changed = "fun keyOf(user: String, kind: String): String = user"
        val errors = resolve(kotlin(get(viaParam.format("keyOf(user, kind)")), keyFunction = changed), sidecar("key k = call keyOf(user, kind)"))
        assertEquals(listOf("stale-review"), errors.map { it.code }, errors.toString())
    }

    @Test
    fun `local is a lambda parameter or a loop variable, in a compute-in operation`() {
        fun errors(body: String) =
            resolve(kotlin("fun sweep(user: String) {\n        $body\n    }"), sidecar("key k = local", selector = "compute in Cache", operation = "ensures E: true"))
        val drop = "items.compute(%s) { _, e -> e }"
        for (body in listOf(
            "for (id in items.keys) " + drop.format("id"),
            "items.keys.forEach { id -> ${drop.format("id")} }",
            "items.keys.forEach { ${drop.format("it")} }",
            "for ((id, _) in items) " + drop.format("id"),
            "items.forEach { (id, _) -> ${drop.format("id")} }",
            "for (id in items.keys) { val copy = id; ${drop.format("copy")} }",
        )) {
            assertEquals(emptyList(), errors(body), body)
        }
        assertMismatch(errors(drop.format("user")), "user")
        assertMismatch(errors("for (id in items.keys) " + drop.format("id.take(1)")), "id.take(1)")
        assertMismatch(errors("val id = items.keys.first(); " + drop.format("id")), "items.keys.first()")
        assertMismatch(errors("val id = items.keys.iterator().next(); " + drop.format("id")), "items.keys.iterator().next()")
    }

    @Test
    fun `the sidecar checks name each wrong key clause`() {
        assertEquals(emptyList(), check(sidecar("key k = param user")))
        assertEquals(listOf("duplicate-decl"), check(sidecar("key k = param user\n  key k = param kind")))
        assertEquals(listOf("unknown-name"), check(sidecar("key k = call nothing(user)")))
        assertEquals(listOf("key-function"), check(sidecar("key k = call create(user)")))
        assertEquals(listOf("key-function"), check(sidecar("key k = param user", operation = "free id = call keyOf\n  ensures E: true")))
        assertEquals(listOf("duplicate-decl"), check(sidecar("key k = param user", extra = "trusted fun Cache.other(kotlin.String) = key create\n  reviewed \"t\" sha256 \"0000000000000000\"", operation = "ensures E: true")))
        for (key in listOf("param user", "call keyOf(user, kind)")) {
            assertEquals(listOf("key-source"), check(sidecar("key k = $key", selector = "compute in Cache", operation = "ensures E: true")), key)
        }
    }

    // ---- review ----

    private val sources = "\n    source none \"t\""

    /** [unit] as the note of a key clause signs it. */
    private fun signed(
        key: String,
        unit: String,
    ) = "$key$sources\n  reviewed \"t\" sha256 \"${reviewFingerprint("$unit\nsource none \"t\"")}\""

    @Test
    fun `the note covers the operation and its selector, so a moved or retargeted clause is stale`() {
        val line = signed("key k = param user", "operation get = fun Cache.get\nkey k = param user")
        val base = sidecar(line)
        assertEquals(emptyList(), check(base))
        assertEquals(listOf("stale-review"), check(base.replace("operation get =", "operation other =")))
        assertEquals(listOf("stale-review"), check(base.replace("= fun Cache.get {", "= fun Cache.peek {")))
        assertEquals(listOf("stale-review"), check(base.replace("key k = param user", "key k = param kind")))
        assertEquals(listOf("stale-review"), check(base.replace("source none \"t\"", "source none \"u\"")))
    }

    @Test
    fun `under review intent each operation needs a signed key clause, and a draft does not`() {
        fun errors(
            key: String,
            draft: Boolean,
        ) = checkSidecar(parseSidecar("Cache.kv", sidecar(key, top = "review intent", operation = "result res")), draft = draft).filter { it.code != "missing-fingerprint" && "vocabulary" !in it.message }.map { it.code }
        assertEquals(listOf("missing-key"), errors("", draft = false))
        assertEquals(emptyList(), errors("", draft = true))
        assertEquals(listOf("unreviewed", "unsourced"), errors("key k = param user", draft = false))
        assertEquals(listOf("unsourced"), errors("key k = param user", draft = true))
        assertEquals(emptyList(), errors(signed("key k = param user", "operation get = fun Cache.get\nkey k = param user"), draft = false))
    }

    // ---- the report ----

    @Test
    fun `the report names what the key clause does not check`() {
        fun lines(sidecar: String) = keyAssumptions(parseSidecar("Cache.kv", sidecar)).map { it.substringBefore(":") }
        assertEquals(listOf("Key function keyOf (Cache.keyOf)"), lines(sidecar("key k = call keyOf(user, kind)")))
        assertEquals(listOf("Key of get"), lines(sidecar("key k = local", selector = "compute in Cache", keyDecl = "")))
        assertEquals(listOf("Key not specified"), lines(sidecar("", keyDecl = "")))
        assertEquals(emptyList(), lines(sidecar("key k = param user", keyDecl = "")))
    }

    // ---- kv verify ----

    private fun verify(
        kotlin: String,
        sidecar: String,
        vararg options: String,
    ): Pair<Int, String> {
        File(dir, "Cache.kt").writeText(kotlin)
        File(dir, "Cache.kv").writeText(sidecar)
        val text = ByteArrayOutputStream()
        val exit = PrintStream(text).let { runCli(listOf("verify", "--root", dir.path, "--classpath", Harness.stdlib.path, "--out", File(dir, "Cache.vpr").path) + options + File(dir, "Cache.kv").path, it, it) }
        return exit to text.toString()
    }

    @Test
    fun `kv verify proves a wrong key without the clause, says so, and refuses it with the clause`() {
        Silicon.check(Silicon.defaultHome())
        // The factory takes the key itself: the tool cannot name another String that the action passes on.
        fun withKey(key: String) = kotlin(get("val id = $key\n        return items.computeIfAbsent(id) { create(id) }"))
        val wrong = withKey("user.take(1)")
        val (open, openText) = verify(wrong, sidecar(""))
        assertEquals(0, open, openText)
        assertTrue("  Key not specified: get (" in openText, openText)
        val (refused, refusedText) = verify(wrong, sidecar("key k = param user"))
        assertEquals(4, refused, refusedText)
        assertTrue("error[key-mismatch]" in refusedText, refusedText)
        val (right, rightText) = verify(withKey("keyOf(user, kind)"), sidecar("key k = call keyOf(user, kind)"))
        assertEquals(0, right, rightText)
        assertTrue("  Key function keyOf (Cache.keyOf): a person read" in rightText && "Key not specified" !in rightText, rightText)
        assertTrue("trusted keyOf: key function" in rightText, rightText)
    }

    /** A limit of the String model (README, known limits), not of the key clause. */
    @Test
    fun `a composed String key with a factory that takes another String is INCOMPLETE`() {
        Silicon.check(Silicon.defaultHome())
        val (exit, text) = verify(kotlin(get(viaParam.format("keyOf(user, kind)"))), sidecar("key k = call keyOf(user, kind)"))
        assertEquals(3, exit, text)
        assertTrue("String value with unknown abstraction" in text, text)
    }

    @Test
    fun `a draft under review intent proves without a key clause, with exit 5 and the report line`() {
        Silicon.check(Silicon.defaultHome())
        // Under review intent a trusted note covers the contract too; take the fingerprints that the tool asks for.
        val source = kotlin(get(viaParam.format("user")))
        var text = sidecar("", top = "review intent", operation = "free thrown = call create\n  result res").replace(Regex(" sha256 \"[0-9a-f]{16}\""), "")
        val asked = verify(source, text, "--draft").second
        val stamps = Regex("""trusted fun (\w+) has no fingerprint: write (sha256 "[0-9a-f]+")""").findAll(asked).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(setOf("keyOf", "create"), stamps.keys, asked)
        text = text.replaceFirst("reviewed \"t\"", "reviewed \"t\" ${stamps["keyOf"]}").let { it.replaceRange(it.lastIndexOf("reviewed \"t\""), it.lastIndexOf("reviewed \"t\"") + 12, "reviewed \"t\" ${stamps["create"]}") }
        val (exit, report) = verify(source, text, "--draft")
        assertEquals(5, exit, report)
        assertTrue("  Key not specified: get (" in report, report)
        val (unsigned, errors) = verify(source, text)
        assertEquals(4, unsigned, errors)
        assertTrue("error[missing-key]: operation get has no key clause" in errors, errors)
    }

    // ---- key parts (DESIGN-v0.md 4.2 "key part") ----

    private val scopeField = "private var scope: String = \"\""
    private val scopeConstructor = "internal constructor(scope: String) : this() {\n        this.scope = scope\n    }"
    private val scoped = "$scopeField\n\n    $scopeConstructor"

    /** The key function of the core form: it reads the key part itself. */
    private val scopedKeyOf = "fun keyOf(user: String, kind: String): String = \"${'$'}scope${'$'}user/${'$'}kind\""

    private fun keyDecl(
        function: String,
        reads: String = "",
    ) = "trusted fun Cache.keyOf(kotlin.String, kotlin.String)$reads = key\n  reviewed \"t\" sha256 \"${reviewFingerprint(function)}\""

    private val keyPart = "key part this.scope prefix-free"
    private val scopedClause = "key k = call keyOf(this.scope, user, kind)"

    /** The core form: keyOf reads this.scope, and the operation calls keyOf(user, kind). */
    private fun core(
        key: String = "keyOf(user, kind)",
        members: String = scoped,
        function: String = scopedKeyOf,
        reads: String = " reads this.scope",
        clause: String = scopedClause,
        extra: String = keyPart,
    ) = frontend(kotlin(get(viaParam.format(key)), members, function), sidecar(clause, extra = extra, keyDecl = keyDecl(function, reads)))

    /** The coroutine form: keyOf takes the scope with the key, as keyOf(scope + user, kind). */
    private fun coroutine(
        key: String,
        members: String = scoped,
        clause: String = scopedClause,
        op: String = get(viaParam.format(key)),
        selector: String = "fun Cache.get",
    ) = frontend(kotlin(op, members), sidecar(clause, extra = keyPart, keyDecl = keyDecl(keyOf), selector = selector))

    private fun codes(r: FrontendResult) = r.sidecarErrors.map { it.code }

    @Test
    fun `the core, coroutine and template forms give the atoms this-scope, user, kind`() {
        assertEquals(emptyList(), codes(core()))
        for (key in listOf("keyOf(scope + user, kind)", "keyOf(this.scope + user, kind)", "keyOf(\"${'$'}scope${'$'}user\", kind)", "keyOf(\"${'$'}{this.scope}${'$'}user\", kind)")) {
            assertEquals(emptyList(), codes(coroutine(key)), key)
        }
        // A local val that holds the scope is followed to its initializer.
        val viaLocal = get("val s = scope\n        " + viaParam.format("keyOf(s + user, kind)"))
        assertEquals(emptyList(), codes(coroutine("", op = viaLocal)))
    }

    @Test
    fun `a key without the scope, or with the scope elsewhere, is key-mismatch`() {
        // KS1, coroutine form: the code drops the scope.
        assertMismatch(coroutine("keyOf(user, kind)").sidecarErrors, "keyOf(user, kind)")
        // KS2: the concatenation starts with the parameter.
        assertMismatch(coroutine("keyOf(user + scope, kind)").sidecarErrors, "keyOf(user + scope, kind)")
        assertMismatch(coroutine("keyOf(\"${'$'}user${'$'}scope\", kind)").sidecarErrors, "keyOf(\"${'$'}user${'$'}scope\", kind)")
        // Literal text in the template, a second parameter, or the scope alone.
        for (key in listOf("keyOf(\"${'$'}scope:${'$'}user\", kind)", "keyOf(scope + kind, kind)", "keyOf(scope, kind)", "keyOf(user, scope + kind)")) {
            assertMismatch(coroutine(key).sidecarErrors, key)
        }
        // A concatenation whose tail is no parameter gives no atoms, even if the clause leaves the parameter out.
        assertMismatch(coroutine("keyOf(scope + \"x\", kind)", clause = "key k = call keyOf(this.scope, kind)").sidecarErrors, "keyOf(scope + \"x\", kind)")
        // The clause without the scope refuses a key with it.
        assertMismatch(coroutine("keyOf(scope + user, kind)", clause = "key k = call keyOf(user, kind)").sidecarErrors, "keyOf(scope + user, kind)")
        // The core form: the clause must name the key part that keyOf reads.
        assertMismatch(core(clause = "key k = call keyOf(user, kind)").sidecarErrors, "keyOf(user, kind)")
    }

    @Test
    fun `the scope of another object is not this scope`() {
        val other = "$scoped\n    private val other: Cache? = null"
        assertMismatch(coroutine("keyOf(other!!.scope + user, kind)", members = other).sidecarErrors, "keyOf(other!!.scope + user, kind)")
        assertMismatch(coroutine("keyOf(Cache().scope + user, kind)").sidecarErrors, "keyOf(Cache().scope + user, kind)")
        // A property that is not a key part is no atom.
        val plain = "$scoped\n    private val prefix: String = \"p:\""
        assertMismatch(coroutine("keyOf(prefix + user, kind)", members = plain).sidecarErrors, "keyOf(prefix + user, kind)")
    }

    @Test
    fun `an operation of an inner class does not have the outer object as its own this`() {
        fun inner(body: String) = "inner class View {\n        fun get(user: String, kind: String): Item {\n            $body\n        }\n    }"
        val coroutineForm = inner("return items.computeIfAbsent(keyOf(this@Cache.scope + user, kind)) { create(user) }")
        assertMismatch(coroutine("", op = coroutineForm, selector = "fun Cache.View.get").sidecarErrors, "keyOf(this@Cache.scope + user, kind)")
        val coreForm = inner("return items.computeIfAbsent(keyOf(user, kind)) { create(user) }")
        val errors = frontend(kotlin(coreForm, scoped, scopedKeyOf), sidecar(scopedClause, extra = keyPart, keyDecl = keyDecl(scopedKeyOf, " reads this.scope"), selector = "fun Cache.View.get")).sidecarErrors
        assertMismatch(errors, "keyOf(user, kind)")
    }

    @Test
    fun `a key function that reads a key part needs the operation's own object as receiver`() {
        val other = "$scoped\n    private val other = Cache()"
        assertMismatch(core(key = "other.keyOf(user, kind)", members = other).sidecarErrors, "other.keyOf(user, kind)")
        assertMismatch(core(key = "with(Cache()) { keyOf(user, kind) }").sidecarErrors, "with(Cache()) { keyOf(user, kind) }")
        assertEquals(emptyList(), codes(core(key = "this.keyOf(user, kind)")))
    }

    @Test
    fun `the reads of a template or concatenation body must be the declared reads`() {
        fun reads(r: FrontendResult) = r.sidecarErrors.single { it.code == "key-reads" }.message
        // KS1, core form: the body drops the scope; the review is stale too.
        val dropped = "fun keyOf(user: String, kind: String): String = \"${'$'}user/${'$'}kind\""
        assertEquals(listOf("key-reads"), codes(core(function = dropped)))
        assertTrue("reads [] in its body, but its 'reads' names [this.scope]" in reads(core(function = dropped)))
        // The body reads the scope, but keyOf declares no reads.
        assertEquals(listOf("key-reads"), codes(core(reads = "", clause = "key k = call keyOf(user, kind)", extra = keyPart)))
        // The body reads a receiver property that 'reads' does not name.
        val members = "$scoped\n    private val tag: String = \"t\""
        val tagged = "fun keyOf(user: String, kind: String): String = scope + tag + user + kind"
        assertTrue("reads [this.scope, this.tag] in its body" in reads(core(members = members, function = tagged)))
        // Parameters, the name of an enum parameter, consts and literals are no reads, and the tool checks such a body.
        val enumMembers = "$scoped\n    enum class Kind { A, B }\n    companion object { const val PREFIX = \"p:\" }"
        val op = "fun get(user: String, kind: Kind): Item {\n        return items.computeIfAbsent(keyOf(user, kind)) { create(user) }\n    }"

        fun enumForm(body: String): FrontendResult {
            val function = "fun keyOf(user: String, kind: Kind): String = \"$body\""
            val decl = "trusted fun Cache.keyOf(kotlin.String, fixture.Cache.Kind) reads this.scope = key\n  reviewed \"t\" sha256 \"${reviewFingerprint(function)}\""
            return frontend(kotlin(op, enumMembers, function), sidecar(scopedClause, extra = keyPart, keyDecl = decl))
        }
        assertEquals(emptyList(), codes(enumForm("${'$'}PREFIX${'$'}scope${'$'}{user}_${'$'}{kind.name}")))
        assertEquals(listOf("key-reads"), codes(enumForm("${'$'}PREFIX${'$'}{user}_${'$'}{kind.name}")))
        assertEquals(listOf("key-reads"), codes(enumForm("${'$'}{kind.name}${'$'}user")))
        assertEquals(listOf("key-reads"), codes(enumForm("${'$'}PREFIX${'$'}user")))
        // A body of another form is not checked: the signature covers it.
        val call = "fun keyOf(user: String, kind: String): String = listOf(user, kind).joinToString()"
        assertEquals(emptyList(), codes(core(function = call)))
    }

    @Test
    fun `only constructors and init blocks of the class write a key part, on this`() {
        fun keyPartErrors(members: String) = core(members = members).sidecarErrors.map { it.code }
        assertEquals(emptyList(), keyPartErrors("$scopeField\n    init {\n        scope = \"a:\"\n    }"))
        assertEquals(emptyList(), keyPartErrors("private var scope: String\n    init {\n        this.scope = \"a:\"\n    }"))
        for (writer in listOf(
            // KS3: a setter.
            "fun rename(s: String) {\n        scope = s\n    }",
            // Another object, in a constructor.
            "internal constructor(scope: String, other: Cache) : this() {\n        other.scope = scope\n    }",
            // A lambda in a constructor can run later.
            "internal constructor(scope: String, n: Int) : this() {\n        Runnable { this.scope = scope }.run()\n    }",
            // A nested class, and an inner class on the outer object.
            "class Nested(val c: Cache) {\n        init {\n            c.scope = \"x\"\n        }\n    }",
            "inner class Inner {\n        init {\n            this@Cache.scope = \"x\"\n        }\n    }",
            // A property reference can write it.
            "fun ref() = this::scope",
        )) {
            assertEquals(listOf("key-part"), keyPartErrors("$scoped\n    $writer"), writer)
        }
        assertEquals(listOf("key-part"), keyPartErrors("val scope: String = \"\""))
        assertEquals(listOf("key-part"), keyPartErrors("private val scope: String get() = \"x\""))
        assertEquals(listOf("key-part"), keyPartErrors("private val scope: String by lazy { \"x\" }"))
        // A backing field with a custom getter: the getter can return another value at each call.
        assertEquals(listOf("key-part"), keyPartErrors("private var scope: String = \"\"\n        get() = field + System.nanoTime()"))
    }

    @Test
    fun `an empty initializer that a constructor replaces is a warning`() {
        fun warnings(members: String) = core(members = members).let { r -> assertEquals(emptyList(), codes(r)); r.resolution!!.warnings }
        val w = warnings(scoped).single()
        assertEquals("key-part-empty", w.code)
        assertEquals(
            "key part this.scope: its initializer is \"\", and a constructor writes another value at Cache.kt:23. If an object keeps \"\", the values are not prefix-free, because \"\" is a prefix of every value",
            w.message,
        )
        assertEquals(emptyList(), warnings("private var scope: String = \"a:\"\n\n    $scopeConstructor"))
        assertEquals(emptyList(), warnings(scopeField))
        assertEquals(emptyList(), warnings("$scopeField\n\n    internal constructor(n: Int) : this() {\n        scope = \"\"\n    }"))
        // An init block is no constructor.
        assertEquals(emptyList(), warnings("$scopeField\n    init {\n        scope = \"a:\"\n    }"))
    }

    @Test
    fun `the sidecar checks a key part, its atoms and reads`() {
        val declared = keyDecl(scopedKeyOf, " reads this.scope")
        assertEquals(emptyList(), check(sidecar(scopedClause, extra = keyPart, keyDecl = declared)))
        // `this.scope` or a `reads` entry without a key part.
        assertEquals(listOf("key-part"), check(sidecar(scopedClause, keyDecl = keyDecl(keyOf))))
        assertEquals(listOf("key-part"), check(sidecar("key k = param user", keyDecl = declared)))
        // Only a key function reads key parts.
        val notKey = "trusted fun Cache.other(kotlin.String) reads this.scope\n  reviewed \"t\" sha256 \"0000000000000000\""
        assertEquals(listOf("key-function"), check(sidecar("key k = param user", extra = "$keyPart\n$notKey")))
        assertEquals(listOf("duplicate-decl"), check(sidecar("key k = param user", extra = "$keyPart\n$keyPart")))
        assertEquals(listOf("syntax"), runCatching { parseSidecar("Cache.kv", sidecar("key k = param user", extra = "key part this.scope unique")) }.exceptionOrNull().let { (it as kv.sidecar.SidecarException).errors.map { e -> e.code } })
    }

    @Test
    fun `under review intent a key part needs a note, also in a draft`() {
        fun errors(
            extra: String,
            draft: Boolean,
        ) = checkSidecar(parseSidecar("Cache.kv", sidecar("", top = "review intent", operation = "result res", extra = extra)), draft = draft)
            .filter { it.code != "missing-fingerprint" && it.code != "missing-key" && "vocabulary" !in it.message }.map { it.code to it.message.substringBefore(":") }
        assertEquals(listOf("unreviewed" to "key part this.scope needs a 'reviewed' note"), errors(keyPart, draft = false))
        assertEquals(listOf("unreviewed" to "key part this.scope needs a 'reviewed' note"), errors(keyPart, draft = true))
        assertEquals(emptyList(), errors("$keyPart\n  reviewed \"t\"", draft = false))
        // Without review intent a key part needs no note.
        assertEquals(emptyList(), check(sidecar("key k = param user", extra = keyPart)))
    }

    @Test
    fun `the note of a key part covers the property and the constructors and init blocks that write it`() {
        val unit = "private var scope: String = \"\"\n" + scopeConstructor
        val signed = "$keyPart\n  reviewed \"t\" sha256 \"${reviewFingerprint(unit)}\""
        assertEquals(emptyList(), codes(core(extra = signed)))
        val init = "init {\n        require(scope.length < 9)\n    }"
        // A constructor or init block that does not write the key part is outside the unit.
        assertEquals(emptyList(), codes(core(extra = signed, members = "$scoped\n    $init")))
        val changed = scoped.replace("this.scope = scope", "this.scope = scope + \":\"")
        assertEquals(listOf("stale-review"), codes(core(extra = signed, members = changed)))
        assertEquals(listOf("stale-review"), codes(core(extra = signed, members = scoped.replace("= \"\"", "= \"a:\""))))
        val missing = core(extra = "$keyPart\n  reviewed \"t\"").sidecarErrors.single()
        assertEquals("missing-fingerprint", missing.code)
        assertTrue("the reviewed note of key part this.scope has no fingerprint: write sha256 \"${reviewFingerprint(unit)}\"" in missing.message, missing.message)
    }

    @Test
    fun `the report names what a key part and reads leave to the reviewer`() {
        val lines = keyAssumptions(parseSidecar("Cache.kv", sidecar(scopedClause, extra = keyPart, keyDecl = keyDecl(scopedKeyOf, " reads this.scope"))))
        assertTrue(lines[0].startsWith("Key function keyOf (Cache.keyOf): a person read that its result depends only on its arguments and this.scope, and that two inputs share a key only where the spec wants one entry, when each key part takes values from its prefix-free set;"), lines[0])
        assertTrue(lines[1].startsWith("Key part this.scope: a person read that over all objects that share the module state, its values form a prefix-free set;"), lines[1])
        assertTrue("not the code that calls the constructors" in lines[1], lines[1])
    }

    // ---- the signed req-shield specs (2e792d2) ----

    /** The new syntax changes no contract text and no key clause unit, so no signed fingerprint goes stale. */
    @Test
    fun `the signed key clauses and key functions of the req-shield specs keep their fingerprints`() {
        val specs = File(System.getProperty("kv.specDir"), "reqshield")
        val coroutine = SidecarLoader.load(File(specs, "keylocallock.coroutine.kv"))
        val lockKeyOf = coroutine.trusted.single { it.key }
        val body = "internal fun lockKeyOf(\n    key: String,\n    lockType: LockType,\n): String = \"${'$'}LOCK_KEY_PREFIX${'$'}{key}_${'$'}{lockType.name}\""
        assertEquals(emptyList(), lockKeyOf.reads)
        assertEquals("f21be2b6a4871400", reviewFingerprint(stripComments(lockKeyOf.contract) + "\n" + body))
        for (variant in listOf("core", "coroutine", "reactor")) {
            val sidecar = SidecarLoader.load(File(specs, "keylocallock.$variant.kv"))
            assertEquals(emptyList(), checkSidecar(sidecar), variant)
            assertEquals(listOf("652e62390042f0d1", "fb3d3be275e0c627", "478435d31093f3ba"), sidecar.operations.map { it.key!!.sha256 }, variant)
        }
        val outcome = Frontend.resolve(File(specs, "keylocallock.core.kv"), ReqShield.dir, ReqShield.classpath, ReqShield.kotlincArgs)
        assertEquals(emptyList(), outcome.errors)
    }

    /** A place that waits for a signature is `unreviewed`. Any other code is a defect, such as an edit of a signed clause. */
    @Test
    fun `the req-shield specs for 9364fcd have no error but missing signatures`() {
        val specs = File(System.getProperty("kv.specDir"), "reqshield-latest")
        for (variant in listOf("core", "coroutine", "reactor")) {
            val sidecar = SidecarLoader.load(File(specs, "keylocallock.$variant.kv"))
            assertEquals(listOf("keyScope"), sidecar.keyParts.map { it.property.text }, variant)
            assertEquals(emptyList(), checkSidecar(sidecar).filter { it.code != "unreviewed" }, variant)
        }
    }
}
