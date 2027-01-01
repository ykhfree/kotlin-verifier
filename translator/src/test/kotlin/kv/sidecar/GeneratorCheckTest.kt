package kv.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** G1: the grammar and the sidecar checks of a `= unique` generator, on a small object-module sidecar. */
class GeneratorCheckTest {
    private val generator = "trusted fun a.gen() = unique Token\n  reviewed \"r\" sha256 \"0000000000000000\"\n"

    /** A sidecar with [types], [trusted] and a ghost record over [index]; the witness field holds a Token?. */
    private fun sidecar(
        types: String = "type Key = opaque\ntype Token = opaque\n",
        trusted: String = generator,
        index: String = "Token",
    ) = "module a.C.Companion\nsource \"C.kt\"\n$types" +
        "state m: Map<Key, Info> = lockMap\nclass Info = C.Info {\n  token: Token? = token\n}\n$trusted" +
        "ghost record tok($index) {\n  gIssued: Bool set-once\n  gHeld: Bool ends\n}\nwitness Info.token\nhole MI_INV \"\"\" true \"\"\"\n"

    private fun errors(text: String) = checkSidecar(parseSidecar("g.kv", text))

    @Test
    fun `a generator of an opaque type, with the ghost record and the witness over it, passes`() {
        val s = parseSidecar("g.kv", sidecar())
        assertEquals(emptyList(), checkSidecar(s))
        val t = s.trusted.single()
        assertEquals("Token", t.unique?.text)
        assertEquals(9 to 30, t.unique!!.pos.line to t.unique!!.pos.col)
        assertEquals(setOf("Token"), s.generated)
        assertTrue(!t.key && !t.clock)
    }

    @Test
    fun `a generator takes a type name and no clause but reviewed`() {
        val noType = assertFailsParse(sidecar(trusted = "trusted fun a.gen() = unique\n  reviewed \"r\"\n"))
        assertTrue("expected a type name after 'unique', on the same line" in noType.message, noType.message)
        val clause = assertFailsParse(sidecar(trusted = "trusted fun a.gen() = unique Token\n  effects none\n"))
        assertTrue("a unique function takes only 'reviewed'" in clause.message, clause.message)
        val role = assertFailsParse(sidecar(trusted = "trusted fun a.gen() = fresh Token\n"))
        assertTrue("expected 'clock', 'key' or 'unique', found 'fresh'" in role.message, role.message)
    }

    private fun assertFailsParse(text: String): SidecarError =
        try {
            parseSidecar("g.kv", text)
            error("the sidecar parsed:\n$text")
        } catch (e: SidecarException) {
            e.errors.single()
        }

    @Test
    fun `a generator needs a declared opaque String type, so a template type has no generator`() {
        val template = errors(sidecar(types = "type Key = opaque\ntype Token = template \"local-\${Long}\"\n"))
        assertEquals(listOf("unique-type"), template.map { it.code }, template.joinToString("\n"))
        assertTrue("'type Token = opaque'" in template.single().message && "counter" in template.single().message, template.single().message)
        assertEquals(9 to 30, template.single().pos.line to template.single().pos.col)
        // An opaque type bound to a Kotlin class is no String type.
        val keyClass = errors(sidecar(types = "type Key = opaque\ntype Token = opaque java.lang.reflect.Method\n"))
        assertEquals(listOf("unique-type"), keyClass.map { it.code }, keyClass.joinToString("\n"))
        // An undeclared type: Token then has no generator either.
        val unknown = errors(sidecar(trusted = generator.replace("unique Token", "unique Tok")))
        assertEquals(listOf("witness-type", "unknown-name", "ghost-index"), unknown.map { it.code }, unknown.joinToString("\n"))
        assertTrue("'Tok' is not a sidecar type" in unknown[1].message, unknown[1].message)
    }

    @Test
    fun `a type has at most one generator`() {
        val second = "trusted fun a.gen2() = unique Token\n  reviewed \"r\" sha256 \"0000000000000000\"\n"
        val errors = errors(sidecar(trusted = generator + second))
        assertEquals(listOf("duplicate-generator"), errors.map { it.code }, errors.joinToString("\n"))
        assertTrue("trusted fun gen at g.kv:9:1" in errors.single().message, errors.single().message)
        assertEquals(11 to 31, errors.single().pos.line to errors.single().pos.col)
        // Two generators of two types are no clash.
        val two = sidecar(types = "type Key = opaque\ntype Token = opaque\ntype Other = opaque\n", trusted = generator + second.replace("unique Token", "unique Other"))
        assertEquals(emptyList(), errors(two))
    }

    @Test
    fun `a ghost record over an opaque type needs a generator of that type`() {
        val none = errors(sidecar(trusted = ""))
        assertEquals(listOf("witness-type", "ghost-index"), none.map { it.code }, none.joinToString("\n"))
        assertTrue("ghost record tok is over opaque type Token, which no '= unique' generator makes" in none[1].message, none[1].message)
        assertEquals(9 to 18, none[1].pos.line to none[1].pos.col)
        // A generator of another type does not count.
        val other = errors(sidecar(types = "type Key = opaque\ntype Token = opaque\ntype Other = opaque\n", trusted = generator.replace("unique Token", "unique Other")))
        assertEquals(listOf("witness-type", "ghost-index"), other.map { it.code }, other.joinToString("\n"))
        // A ghost record over a template type needs none.
        assertEquals(emptyList(), errors(sidecar(types = "type Key = opaque\ntype Token = template \"local-\${Long}\"\n", trusted = "")))
    }

    @Test
    fun `the witness field holds a template type or a generated type`() {
        val errors = errors(sidecar(trusted = "").replace("ghost record tok(Token)", "ghost record tok(Ticket)").replace("type Token = opaque\n", "type Token = opaque\ntype Ticket = template \"t-\${Long}\"\n"))
        assertEquals(listOf("witness-type"), errors.map { it.code }, errors.joinToString("\n"))
        assertTrue("or an opaque type with a '= unique' generator" in errors.single().message, errors.single().message)
    }
}
