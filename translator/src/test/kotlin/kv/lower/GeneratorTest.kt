package kv.lower

import kv.emit.emitViper
import kv.kvir.DispositionKind
import kv.kvir.Generate
import kv.kvir.KType
import kv.kvir.walk
import kv.sidecar.SidecarException
import kv.sidecar.parseSidecar
import kv.sidecar.reviewFingerprint
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** G1: a call of a `= unique` generator is a Generate inside an action, and UNSUPPORTED outside one. */
class GeneratorTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a call inside the action is a Generate whose value has the generated type`() {
        val f = GenFixture.lock()
        val m = f.lower(dir)
        val text = assertSupported(m)
        val g = m.run.body.walk().filterIsInstance<Generate>().single()
        val at = f.at("nextToken()", after = "lockMap.compute")
        assertEquals(at, g.pos.line to g.pos.col, text)
        assertEquals(KType.Abs("Token", false), g.type)
        assertEquals(g.type, g.v.type)
        assertEquals(listOf("generate nextToken_${at.first}_${at.second}: Token := nextToken", "result__${f.at("val result").first} := nextToken_${at.first}_${at.second}", "exit keep"), shape(text), text)
        // The cell that holds the value is a Token too.
        assertEquals(KType.Abs("Token", true), m.operations.single().cells.single().local.type)
    }

    @Test
    fun `a call through a helper of the module inside the action is a Generate`() {
        val f = GenFixture.lock(body = "result.set(token())\ne").copy(companion = "        private fun token(): String = nextToken()")
        val m = f.lower(dir)
        assertSupported(m)
        assertEquals(1, m.run.body.walk().filterIsInstance<Generate>().count(), m.runText)
    }

    @Test
    fun `a call in the operation section of an instance module is unsupported`() {
        val gen = "fun nextToken(): String = \"t\""
        // The action reads t, and the sidecar names it a Token; the if reads it too, so the section translates its val.
        val op = "    fun getOrCreate(jp: Any): Shield {\n        val t = nextToken()\n        if (t.isEmpty()) return shared\n        return shieldMap.computeIfAbsent(target(jp)) { create(t) }\n    }"
        val declaration = "type Token = opaque\ntrusted fun fixture.nextToken() = unique Token\n  reviewed \"r\" sha256 \"${reviewFingerprint(gen)}\""
        val operation = AspectFixture.DEFAULT_OPERATION.replace("  result res\n", "  free t: Token = local t\n  result res\n")
        val f = AspectFixture(op = op, topLevel = gen, sidecarExtra = declaration, operations = operation)
        val m = f.lower(dir)
        assertUnsupportedOp(m, "call to generator", f.at("nextToken()", after = "fun getOrCreate"))
        assertTrue((m.getOrCreate.body.walk() + m.getOrCreate.action.body.walk()).none { it is Generate }, m.getOrCreateText)
    }

    @Test
    fun `a call in the action of an instance module is unsupported, as it has no ghost record`() {
        val gen = "fun nextToken(): String = \"t\""
        val op = "    fun getOrCreate(jp: Any): Shield =\n        shieldMap.computeIfAbsent(target(jp)) {\n            nextToken()\n            create(jp)\n        }"
        val declaration = "type Token = opaque\ntrusted fun fixture.nextToken() = unique Token\n  reviewed \"r\" sha256 \"${reviewFingerprint(gen)}\""
        val f = AspectFixture(op = op, topLevel = gen, sidecarExtra = declaration)
        val m = f.lower(dir)
        assertUnsupportedOp(m, "call to generator", f.at("nextToken()", after = "fun getOrCreate"))
        assertTrue(m.getOrCreate.action.body.walk().none { it is Generate }, m.getOrCreateText)
    }

    @Test
    fun `the emitter refuses a generator whose type is not the index of the ghost record`() {
        // The ghost record is over the template type Token; the generator makes the opaque type Tok.
        val declaration = "type Tok = opaque\n" + GenFixture.trusted().replace("= unique Token", "= unique Tok")
        val operations = LockFixture.DEFAULT_OPERATION + "\n" + declaration + "\n" + LockFixture.MINIMAL_GHOST
        val f = LockFixture("nextToken()\ne", operations = operations, otherFiles = mapOf("Gen.kt" to GenFixture.file()))
        val m = f.lower(dir)
        assertSupported(m)
        assertEquals(KType.Abs("Tok", false), m.run.body.walk().filterIsInstance<Generate>().single().type)
        val s = parseSidecar(File(dir, "Lock.kv").path, f.sidecar)
        val e = assertFailsWith<SidecarException> { emitViper(bindGhosts(m, s), s) }
        assertTrue("makes Tok, but the ghost record tok is over Token: a generated type must be the index of the ghost record" in e.message!!, e.message)
    }

    @Test
    fun `a call before the action, outside every action, is unsupported`() {
        val f = GenFixture.lock(body = "e", before = "        nextToken()")
        val m = f.lower(dir)
        val u = m.ledger.filter { it.kind == DispositionKind.UNSUPPORTED }
        assertEquals(1, u.size, m.ledger.filter { it.kind != DispositionKind.NOT_MODELED }.toString())
        assertTrue("a call of the '= unique' generator nextToken outside an action" in u.single().what, u.single().what)
        assertEquals(f.at("nextToken()"), u.single().pos.line to u.single().pos.col)
        assertTrue(m.run.body.walk().none { it is Generate })
    }
}
