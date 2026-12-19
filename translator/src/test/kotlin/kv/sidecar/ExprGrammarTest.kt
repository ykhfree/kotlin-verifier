package kv.sidecar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The grammar of a sidecar expression (DESIGN-v0.md 4.2, VEXPR): what it accepts, and where it rejects a text. The
 * rejected texts are Viper forms that mean one thing when assumed and another when checked, other forms no spec needs,
 * and text that leaves the expression it stands in.
 */
class ExprGrammarTest {
    private val ghosts = parseSidecar("g.kv", "ghost record tok(Token) {\n  gHeld: Bool ends\n}\n").ghosts

    private fun error(
        text: String,
        ghosts: List<GhostRecordDecl> = this.ghosts,
    ) = grammarError(Vexpr(text, SPos("t.kv", 10, 5)), ghosts)

    @Test
    fun `the forms the specs use parse`() {
        val accepted =
            listOf(
                "true",
                "!(a || -b < 3) ==> a <==> x % 2 == 1",
                "a ? b : c ? d : e",
                "S.m[k].token == old(S.m[k].token)",
                "S.m[S.m[k].next][j + 1].f",
                "old(S.m)[k] == r && (x)[0] == 1",
                "has(S, k) && carried(S, k, t) && k in domain(S.m) && !tok(t).gHeld",
                "forall qr: Ref :: { qr in S.created } qr in S.created ==> 0 <= qr.permits",
                "forall a: Ref, b: Ref :: { a in S.created, b in S.created } { a.gFor, b.gFor } a == b",
                "x && forall q: Int :: q > 0 ==> exists r: Int :: r > q",
                "a // [false, true] in a comment\n  && b",
            )
        for (text in accepted) assertNull(error(text), text)
    }

    @Test
    fun `an inhale-exhale expression, and every other Viper form outside the grammar, is rejected at its position`() {
        // The text, and the offset of the token the error names.
        val rejected =
            mapOf(
                "[false, true]" to 0,
                "a && [false, true]" to 5,
                "(a ==> [false, true])" to 7,
                "has(S, [false, true])" to 7,
                "forall q: Int :: [false, true]" to 17,
                "forall q: Int :: { [q, q] } true" to 19,
                "S.m[k] [false, true]" to 13,
                "inhaling (false) in true" to 0,
                "asserting (false) in true" to 0,
                "a && unfolding P(x) in a" to 15,
                "let x == (false) in x" to 4,
                "perm(S.m) == none" to 0,
                "true && GHOST_PERMS" to 8,
                "HIST" to 0,
                "MI_PERMS(S)" to 0,
                "forperm x: Ref [x.f] :: false" to 8,
            )
        for ((text, offset) in rejected) {
            val e = assertNotNull(error(text), text)
            assertEquals("expression", e.code, text)
            assertEquals(SPos("t.kv", 10, 5 + offset), e.pos, "$text: ${e.message}")
        }
    }

    @Test
    fun `text that leaves the surrounding declaration, or is cut short, is rejected`() {
        for (text in listOf("true)\ndomain D { axiom { false } }\ndefine J(S) (true", "true) || (true", "(a", "a &&", "a b", "a ? b", "", "has()", "S.m[]", "S.", "/* a", "forall q :: q", "in", "a \\ b", "\"x\"")) {
            assertNotNull(error(text), "'$text' must not parse")
        }
    }

    @Test
    fun `an error on a later line is reported there`() {
        // Columns of a continuation line count from the start of that line.
        assertEquals(SPos("t.kv", 11, 5), error("a &&\n  b & c")?.pos)
        assertEquals(SPos("t.kv", 12, 4), error("a && // note\n  b &&\n   [a, b]")?.pos)
    }

    @Test
    fun `only the ghost records of the sidecar may be called`() {
        assertNull(error("tok(t).gHeld"))
        val e = assertNotNull(error("tok(t).gHeld", emptyList()))
        assertTrue("'tok' is no function" in e.message && "carried, domain, has, old" in e.message, e.message)
    }
}
