package kv.frontend

import kv.Harness
import kv.cli.runCli
import kv.sidecar.SidecarError
import kv.sidecar.checkSidecar
import kv.sidecar.parseSidecar
import kv.sidecar.reviewFingerprint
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
        |class Cache {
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

    /** The resolver's errors for [kotlin] and [sidecar], which must pass its own checks. */
    private fun resolve(
        kotlin: String,
        sidecar: String,
    ): List<SidecarError> {
        val parsed = parseSidecar("Cache.kv", sidecar)
        assertEquals(emptyList(), checkSidecar(parsed), "the sidecar checks")
        val result = Frontend.run(listOf(File(dir, "Cache.kt").apply { writeText(kotlin) }), listOf(Harness.stdlib), emptyList(), parsed)
        assertTrue(result.compiled, result.messages + kotlin)
        return result.sidecarErrors
    }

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
}
