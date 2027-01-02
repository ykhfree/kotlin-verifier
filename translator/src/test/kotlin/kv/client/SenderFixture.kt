package kv.client

import kv.Harness
import kv.frontend.Frontend
import kv.frontend.ResolveOutcome
import kv.kvir.Status
import kv.kvir.checkWellFormed
import kv.kvir.incomplete
import kv.kvir.printModule
import kv.verify.ClientReport
import kv.verify.ModuleVerdict
import kv.verify.render
import kv.verify.verifyClient
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A client module without an `obligation` (DESIGN-E 15), in [dir]: a sender of messages over a gateway that may refuse a
 * message or not answer. Its code is sequential and takes no lock.
 */
class SenderFixture(
    private val dir: File,
) {
    /** The library of the sender, and the sender: a class with [members] and the entry `deliver` with [body]. */
    fun code(
        body: String,
        members: String = "",
        params: String = "text: String, level: Level, spare: Level?",
        result: String = "Unit",
    ) = """
        |package fx
        |
        |import java.math.BigDecimal
        |import java.util.concurrent.CompletableFuture
        |import java.util.concurrent.Executor
        |
        |enum class Receipt { ACCEPTED, REFUSED, UNKNOWN }
        |
        |enum class Level { LOW, HIGH }
        |
        |data class Parcel(val weight: Int)
        |
        |interface Gateway {
        |    fun send(text: String, level: Level): Receipt
        |
        |    fun find(text: String): Receipt?
        |
        |    fun price(text: String): BigDecimal
        |
        |    fun alarm()
        |}
        |
        |class Sender(
        |    private val gateway: Gateway,
        |    private val executor: Executor,
        |) {
        |${members.trimIndent().prependIndent("    ")}
        |
        |    fun deliver($params): $result {
        |${body.trimIndent().prependIndent("        ")}
        |    }
        |}
        |
        """.trimMargin()

    private val head =
        """
        module fx.Sender client
        source "src"
        enum Receipt = Receipt
        enum Level = Level
        class Price = BigDecimal { }
        class Parcel = Parcel { weight: Int = weight }
        """.trimIndent() + "\n"

    private val models =
        """
        trace {
          sent = last Gateway.send
          found = last Gateway.find
          known = hit Gateway.find
          alarms = count Gateway.alarm
        }
        trusted fun Gateway.send(kotlin.String, level: Level) returns r: Receipt throws RTE
        trusted fun Gateway.find(kotlin.String) returns f: Receipt? throws RTE
        trusted fun Gateway.price(kotlin.String) returns p: Price
        trusted fun Gateway.alarm()
        use jdk.CompletableFuture.runAsync
        assume A1: errors-are-fatal
        """.trimIndent() + "\n"

    fun sidecar(
        ensures: String,
        extra: String = "",
        items: String = "",
    ) = head + models + "operation deliver = fun Sender.deliver {\n  $items\n  ensures SAFE: $ensures\n}\n" + extra

    fun resolve(
        code: String,
        sidecar: String,
    ): ResolveOutcome {
        File(dir, "src").mkdirs()
        File(dir, "src/Sender.kt").writeText(code)
        val kv = File(dir, "sender.kv").apply { writeText(sidecar) }
        return Frontend.resolve(kv, dir, listOf(Harness.stdlib), draft = true).also { assertNull(it.compileMessages, it.compileMessages) }
    }

    fun verify(
        code: String,
        sidecar: String,
    ): ClientReport {
        val o = resolve(code, sidecar)
        assertEquals(emptyList(), o.errors)
        assertFalse(o.module!!.incomplete, printModule(o.module))
        return verifyClient(o.module, o.sidecar!!, File(dir, "sender.vpr"))
    }

    fun assertProven(
        code: String,
        sidecar: String,
    ) = verify(code, sidecar).let { assertEquals(ModuleVerdict.PROVEN, it.verdict, it.render()) }

    /** FAILED at exactly [ids]. */
    fun assertFails(
        ids: List<String>,
        code: String,
        sidecar: String,
    ) = verify(code, sidecar).let { r ->
        assertEquals(ModuleVerdict.FAILED, r.verdict, r.render())
        assertEquals(ids, r.properties!!.filter { it.failed }.map { it.id }, r.render())
    }

    /** The reasons [code] is UNSUPPORTED; the module is well formed, so the report is INCOMPLETE and not ERROR. */
    fun unsupported(code: String): List<String> {
        val o = resolve(code, sidecar("exc == NONE"))
        assertEquals(emptyList(), o.errors)
        val m = o.module!!
        assertEquals(emptyList(), checkWellFormed(m), printModule(m))
        assertEquals(ModuleVerdict.INCOMPLETE, verifyClient(m, o.sidecar!!, File(dir, "sender.vpr")).verdict)
        return m.entries.map { it.status }.filterIsInstance<Status.Unsupported>().flatMap { it.diagnostics }.map { it.message }
    }
}
