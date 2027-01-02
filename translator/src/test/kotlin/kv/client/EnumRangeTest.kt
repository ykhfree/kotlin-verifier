package kv.client

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * An enum is an Int of the Viper program, so the program must say which Ints a value that the code does not compute
 * itself can be (DESIGN-E 15). Without that, correct code fails; without null among the values of a nullable enum,
 * wrong code is proven. Each proof has a wrong version of the code next to it that must fail.
 */
class EnumRangeTest {
    @TempDir
    lateinit var dir: File

    private val sender by lazy { SenderFixture(dir) }

    @Test
    fun `an enum result of a trusted call is one of its entries`() {
        val body = "val r = gateway.send(text, level)\nif (r == Receipt.REFUSED) gateway.alarm()\nif (r == Receipt.UNKNOWN) gateway.alarm()"
        val spec = sender.sidecar("sent == OK && sent.val != ACCEPTED ==> alarms == 1")
        sender.assertProven(sender.code(body), spec)
        sender.assertFails(listOf("SAFE"), sender.code(body.lines().dropLast(1).joinToString("\n")), spec)
    }

    @Test
    fun `a nullable enum result may be null`() {
        val body = "val f = gateway.find(text)\nif (f != Receipt.ACCEPTED) gateway.alarm()"
        val spec = sender.sidecar("found == MISS || found == HIT && found.val != ACCEPTED ==> alarms == 1")
        sender.assertProven(sender.code(body), spec)
        // The three entries only: null is a fourth value, and no alarm follows it.
        val entries = "val f = gateway.find(text)\nif (f == Receipt.REFUSED) gateway.alarm()\nif (f == Receipt.UNKNOWN) gateway.alarm()"
        sender.assertFails(listOf("SAFE"), sender.code(entries), spec)
        sender.assertProven(sender.code(entries), sender.sidecar("found == HIT && found.val != ACCEPTED ==> alarms == 1"))
    }

    @Test
    fun `a hit field of a nullable enum result tells a value from null`() {
        val body = "val f = gateway.find(text)\nif (f != null) gateway.alarm()"
        val spec = sender.sidecar("exc == NONE ==> (known.hit ==> alarms == 1) && (!known.hit ==> alarms == 0)")
        sender.assertProven(sender.code(body), spec)
        sender.assertFails(listOf("SAFE"), sender.code(body.replace("!=", "==")), spec)
    }

    @Test
    fun `a nullable enum parameter may be null`() {
        val body = "if (spare == Level.LOW) gateway.alarm()\nif (spare == Level.HIGH) gateway.alarm()"
        val items = "free other = param spare"
        sender.assertFails(listOf("SAFE"), sender.code(body), sender.sidecar("alarms == 1", items = items))
        sender.assertProven(sender.code("$body\nif (spare == null) gateway.alarm()"), sender.sidecar("alarms == 1", items = items))
    }

    @Test
    fun `a nullable enum that a task takes may be null`() {
        val body = "CompletableFuture.runAsync({\n    if (spare != Level.LOW) gateway.alarm()\n}, executor)"
        fun items(expr: String) = "free other = param spare\n  guard KNOWN: Gateway.alarm requires $expr"
        sender.assertFails(listOf("KNOWN"), sender.code(body), sender.sidecar("sent == 0", items = items("other == HIGH")))
        sender.assertProven(sender.code(body), sender.sidecar("sent == 0", items = items("other != LOW")))
    }

    @Test
    fun `an enum that a task takes is one of its entries`() {
        val body = "CompletableFuture.runAsync({\n    if (level != Level.LOW) gateway.alarm()\n}, executor)"
        fun items(expr: String) = "free urgency = param level\n  guard KNOWN: Gateway.alarm requires $expr"
        sender.assertProven(sender.code(body), sender.sidecar("sent == 0", items = items("urgency == HIGH")))
        sender.assertFails(listOf("KNOWN"), sender.code(body), sender.sidecar("sent == 0", items = items("urgency == LOW")))
    }

    // The holes of the next tests say nothing about the enum, so its range comes from the tool's loop frame only.

    /** One alarm for each entry of [name]: exactly one alarm if the value is one of them. */
    private fun alarmPerEntry(name: String) = listOf("ACCEPTED", "REFUSED", "UNKNOWN").map { "if ($name == Receipt.$it) gateway.alarm()" }

    private val once = "exc == NONE ==> alarms == 1"

    private fun hole(function: String) = "hole loop Sender.$function \"\"\"\n  0 <= i\n\"\"\"\n"

    @Test
    fun `an enum a loop assigns keeps its range after the loop`() {
        val loop = listOf("var receipt = Receipt.UNKNOWN", "var i = 0", "while (i < 3) {", "    receipt = gateway.send(text, level)", "    i++", "}")
        val body = (loop + alarmPerEntry("receipt")).joinToString("\n")
        val spec = sender.sidecar(once, extra = hole("deliver"))
        sender.assertProven(sender.code(body), spec)
        sender.assertFails(listOf("SAFE"), sender.code(body.substringBeforeLast("\n")), spec)
    }

    private val returning =
        """
        var i = 0
        while (i < 3) {
            val r = gateway.send(text, level)
            if (i == 1) return r
            i++
        }
        return Receipt.UNKNOWN
        """.trimIndent()

    @Test
    fun `an enum that a helper returns from its loop keeps its range`() {
        val helper = "private fun attempt(text: String, level: Level): Receipt {\n${returning.prependIndent("    ")}\n}"
        val body = (listOf("val r = attempt(text, level)") + alarmPerEntry("r")).joinToString("\n")
        val spec = sender.sidecar(once, extra = hole("attempt"))
        sender.assertProven(sender.code(body, helper), spec)
        sender.assertFails(listOf("SAFE"), sender.code(body.substringBeforeLast("\n"), helper), spec)
    }

    @Test
    fun `an enum that the entry returns from its loop keeps its range`() {
        val code = sender.code(returning, result = "Receipt")
        fun spec(ensures: String) = sender.sidecar("exc == NONE ==> $ensures", extra = hole("deliver"), items = "result res")
        sender.assertProven(code, spec("res == ACCEPTED || res == REFUSED || res == UNKNOWN"))
        sender.assertFails(listOf("SAFE"), code, spec("res == ACCEPTED || res == UNKNOWN"))
    }

    @Test
    fun `a recorded enum result keeps its range after a loop`() {
        val body = "var i = 0\nwhile (i < 3) {\n    gateway.send(text, level)\n    i++\n}"
        val hole = "hole loop Sender.deliver \"\"\"\n  0 <= i\n\"\"\"\n"
        sender.assertProven(sender.code(body), sender.sidecar("sent.val == ACCEPTED || sent.val == REFUSED || sent.val == UNKNOWN", extra = hole))
        sender.assertFails(listOf("SAFE"), sender.code(body), sender.sidecar("sent.val == ACCEPTED || sent.val == REFUSED", extra = hole))
    }

    @Test
    fun `a racy enum property is one of its entries`() {
        val members = "var current: Level = Level.LOW"
        val body = "val c = current\nif (c == Level.LOW) gateway.alarm()\nif (c == Level.HIGH) gateway.alarm()"
        sender.assertProven(sender.code(body, members), sender.sidecar("alarms == 1"))
        sender.assertFails(listOf("SAFE"), sender.code(body.lines().dropLast(1).joinToString("\n"), members), sender.sidecar("alarms == 1"))
    }

    @Test
    fun `an enum property whose type comes from Java may be null, so the code must write its type`() {
        val java = "java.util.concurrent.atomic.AtomicReference<Level>().get()"
        val body = "if (current == null) return\ngateway.alarm()"
        for (keyword in listOf("var", "val")) {
            val reasons = sender.unsupported(sender.code(body, "$keyword current = $java"))
            assertTrue(reasons.any { "comes from Java, so it may be null" in it }, "$keyword: $reasons")
            // With the type written, null is one of the values: an alarm does not always follow.
            sender.assertFails(listOf("SAFE"), sender.code(body, "$keyword current: Level? = $java"), sender.sidecar("alarms == 1"))
        }
    }
}
