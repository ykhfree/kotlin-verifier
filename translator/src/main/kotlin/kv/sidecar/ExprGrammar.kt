package kv.sidecar

import kv.kvir.Reserved

// The grammar of a sidecar expression of an object or instance module (DESIGN-v0.md 4.2, VEXPR). The emitter writes such
// an expression into the Viper program as text, so the grammar lists what is allowed. Viper has expressions that mean
// one thing when assumed and another when checked: `[false, true]` is `false` in a requires and `true` in an ensures, so
// a hole with it would prove every action. Such a form, and text that ends the surrounding declaration, do not parse.

/** The functions and macros an expression may call, besides the ghost records of the sidecar. */
private val CALLS = setOf("old", "has", "carried", "domain")

private val QUANTIFIERS = setOf("forall", "exists")

private val BINARY = setOf("<==>", "==>", "||", "&&", "==", "!=", "<", "<=", ">", ">=", "+", "-", "*", "/", "%", "in")

private val TOKEN = Regex("""<==>|==>|==|!=|<=|>=|&&|\|\||::|[A-Za-z_][A-Za-z0-9_]*|\d+|[-+*/%!<>?:(),.{}\[\]]""")

/** The first place where [e] leaves the grammar, or null if it parses. [ghosts] are the ghost records it may call. */
internal fun grammarError(
    e: Vexpr,
    ghosts: List<GhostRecordDecl>,
): SidecarError? =
    try {
        ExprGrammar(e, CALLS + ghosts.map { it.name.text }).check()
        null
    } catch (x: SidecarException) {
        x.errors.single()
    }

/**
 * A recognizer: it builds no tree. Operator precedence does not change which texts parse, so an expression is a list of
 * operands with binary operators between them.
 */
private class ExprGrammar(
    private val e: Vexpr,
    private val calls: Set<String>,
) {
    /** Each token with its offset in the text. */
    private val tokens = mutableListOf<Pair<String, Int>>()
    private var i = 0

    init {
        var j = 0
        while (j < e.text.length) {
            when {
                e.text[j].isWhitespace() -> j++
                e.text.startsWith("//", j) -> while (j < e.text.length && e.text[j] != '\n') j++
                else -> {
                    val m = TOKEN.matchAt(e.text, j) ?: fail(j, "unexpected character '${e.text[j]}'")
                    tokens += m.value to j
                    j = m.range.last + 1
                }
            }
        }
    }

    private fun fail(
        offset: Int,
        message: String,
    ): Nothing = throw SidecarException(listOf(SidecarError(e.posAt(offset), "expression", "$message; see VEXPR in DESIGN-v0.md 4.2 for what a sidecar expression may hold")))

    private fun peek(): String? = tokens.getOrNull(i)?.first

    private fun next(): Pair<String, Int> = tokens.getOrNull(i++) ?: fail(e.text.length, "the expression ends too early")

    /** Consumes the next token if it is [token]. */
    private fun take(token: String): Boolean = (peek() == token).also { if (it) i++ }

    private fun expect(token: String) {
        val (t, at) = next()
        if (t != token) fail(at, "expected '$token', found '$t'")
    }

    private fun name(what: String) {
        val (t, at) = next()
        if (!isName(t)) fail(at, "expected $what, found '$t'")
    }

    private fun isName(t: String) = (t[0].isLetter() || t[0] == '_') && t !in BINARY && t !in QUANTIFIERS

    fun check() {
        expression()
        tokens.getOrNull(i)?.let { (t, at) -> fail(at, "unexpected '$t'") }
    }

    private fun expression() {
        do operand() while (peek() in BINARY && next().let { true })
        if (take("?")) {
            expression()
            expect(":")
            expression()
        }
    }

    private fun expressions() {
        do expression() while (take(","))
    }

    private fun operand() {
        while (peek() == "!" || peek() == "-") i++
        val (t, at) = next()
        when {
            t == "(" -> {
                expression()
                expect(")")
            }
            t in QUANTIFIERS -> return quantifier()
            t[0].isDigit() -> return
            !isName(t) -> fail(at, "unexpected '$t'")
            peek() == "(" -> {
                if (t !in calls) fail(at, "'$t' is no function a sidecar expression may call; it may call ${calls.sorted().joinToString()}")
                i++
                expressions()
                expect(")")
            }
            // Macros such as GHOST_PERMS and HIST hold permissions or two-state facts; no expression needs them.
            t in Reserved.tool -> fail(at, "'$t' is a name the tool generates")
        }
        // `[` is allowed only here, right after an operand, with one index.
        while (true) {
            when {
                take(".") -> name("a field name after '.'")
                take("[") -> {
                    expression()
                    expect("]")
                }
                else -> return
            }
        }
    }

    /** The rest of `forall x: T, y: T :: { trigger, trigger } { trigger } body`, after its first word. */
    private fun quantifier() {
        do {
            name("a bound name")
            expect(":")
            name("a type")
        } while (take(","))
        expect("::")
        while (take("{")) {
            expressions()
            expect("}")
        }
        expression()
    }
}
