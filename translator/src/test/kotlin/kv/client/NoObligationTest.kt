package kv.client

import kv.emit.emitClient
import kv.verify.render
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A client module without an `obligation` (DESIGN-E 15): sequential code that takes no lock. The fixture is a sender of
 * messages over a gateway that may refuse a message or not answer. Each proof has a wrong version of the code next to it
 * that must fail, so no PROVEN here is vacuous.
 */
class NoObligationTest {
    @TempDir
    lateinit var dir: File

    private val sender by lazy { SenderFixture(dir) }

    // ---- no obligation ----

    private val reported = "sent == THREW || sent == OK && sent.val != ACCEPTED ==> alarms > 0"

    private val careful =
        """
        val receipt = try {
            gateway.send(text, level)
        } catch (e: RuntimeException) {
            Receipt.UNKNOWN
        }
        if (receipt != Receipt.ACCEPTED) gateway.alarm()
        """

    @Test
    fun `code without a lock is proven, and a missing branch fails`() {
        sender.assertProven(sender.code(careful), sender.sidecar(reported))
        sender.assertFails(listOf("SAFE"), sender.code(careful.replace("!= Receipt.ACCEPTED", "== Receipt.REFUSED")), sender.sidecar(reported))
    }

    @Test
    fun `the report and the program name no lock fact and no lock assumption`() {
        val r = sender.verify(sender.code(careful), sender.sidecar(reported))
        assertEquals(listOf("LD_transfer", "TERM", "SAFE"), r.properties!!.map { it.id })
        val text = r.render()
        assertTrue("Tool facts: LD_transfer, TERM (from the spawns and the loops)" in text, text)
        assertEquals(listOf("A1", "A3"), Regex("""^  (A\d) """, RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList(), text)
        val program = File(dir, "sender.vpr").readText()
        for (word in listOf("predicate", "forperm", "LD_noleak", "THROWING_", "LOCK_CALLS_THROW")) assertFalse(word in program, program)
    }

    @Test
    fun `a failing run isolates the clauses of the sidecar only`() {
        val r = sender.verify(sender.code(careful.replace("!= Receipt.ACCEPTED", "== Receipt.REFUSED")), sender.sidecar(reported))
        // SAFE alone, and none.
        assertEquals(2, r.isolationRuns)
    }

    @Test
    fun `holds needs an obligation`() {
        val e = sender.resolve(sender.code(careful), sender.sidecar("holds(Lease(_)) ==> false")).errors.single()
        assertEquals("unknown-obligation", e.code, e.toString())
    }

    @Test
    fun `a task of a module without an obligation takes its precondition`() {
        val body = "CompletableFuture.runAsync({\n    if (level == Level.HIGH) gateway.alarm()\n}, executor)"
        val guard = "guard URGENT: Gateway.alarm requires urgency == HIGH"
        val items = "free urgency = param level\n  $guard"
        sender.assertProven(sender.code(body), sender.sidecar("sent == 0", items = items))
        sender.assertFails(listOf("URGENT"), sender.code(body.replace("Level.HIGH", "Level.LOW")), sender.sidecar("sent == 0", items = items))
    }

    // ---- a String parameter ----

    @Test
    fun `a String parameter that no trusted call types is unsupported where the code reads it`() {
        assertEquals(emptyList(), sender.resolve(sender.code("gateway.alarm()"), sender.sidecar("alarms == 1")).module!!.entries.single().params)
        val reasons = sender.unsupported(sender.code("if (text == text) gateway.alarm()"))
        assertTrue(reasons.any { "no trusted call fixes its sidecar type" in it }, reasons.toString())
    }

    // ---- order comparisons ----

    @Test
    fun `an order comparison of values that are no Int is unsupported, not a tool defect`() {
        val decimal = sender.unsupported(sender.code("val p = gateway.price(text)\nval q = gateway.price(text)\nif (p <= q) gateway.alarm()"))
        assertTrue(decimal.single().contains("comparison of Price values"), decimal.toString())
        val enum = sender.unsupported(sender.code("if (level < Level.HIGH) gateway.alarm()"))
        assertTrue(enum.single().contains("comparison of Level values"), enum.toString())
    }

    @Test
    fun `an order comparison of Int values is still translated`() {
        val params = "text: String, tries: Int"
        val body = "if (tries > 3) gateway.alarm()"
        val spec = sender.sidecar("n > 3 ==> alarms == 1", items = "free n = param tries")
        sender.assertProven(sender.code(body, params = params), spec)
        sender.assertFails(listOf("SAFE"), sender.code(body.replace("> 3", "> 4"), params = params), spec)
    }

    // ---- with an obligation: unchanged ----

    @Test
    fun `a module with an obligation keeps its lock facts`() {
        val o = ClientFixture.resolve(dir, ClientFixture.client("return Data(value = callable.call(), ttl = 0L)"))
        assertEquals(emptyList(), o.errors)
        val program = emitClient(o.module!!, o.sidecar!!).text
        for (word in listOf("predicate Lease(", "define NO_LEASES", "LOCK_CALLS_THROW", "THROWING_UNLOCK_RELEASES", "THROWING_TRYLOCK_TAKES_NOTHING")) assertTrue(word in program, program)
    }
}
