package kv.client

import kv.kvir.Status
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `==` and `===` in a client module (DESIGN-E 15.4). The model knows if two objects are the same object, and not if
 * `equals` holds for them. It knows if two other values are equal, and not if they are the same object. Before, both
 * operators became the comparison the model has, so `Parcel(1) == Parcel(1)` was false and wrong code was proven.
 */
class EqualityTest {
    @TempDir
    lateinit var dir: File

    private val sender by lazy { SenderFixture(dir) }

    private fun assertUnsupported(
        what: String,
        body: String,
        params: String = "text: String",
    ) {
        val reasons = sender.unsupported(sender.code(body, params = params))
        assertTrue(reasons.any { what in it }, "$body: $reasons")
    }

    @Test
    fun `an equality of two objects is unsupported`() {
        assertUnsupported("== of Parcel objects", "if (Parcel(1) == Parcel(1)) return\ngateway.alarm()")
        // The class of a library: its source does not show that it declares equals.
        val prices = "val p = gateway.price(text)\nval q = gateway.price(text)\n"
        assertUnsupported("== of Price objects", prices + "if (p == q) gateway.alarm()")
        assertUnsupported("!= of Price objects", prices + "if (p != q) gateway.alarm()")
    }

    @Test
    fun `an identity of two objects is translated`() {
        val body = "val a = Parcel(1)\nval b = Parcel(1)\nif (a === b) return\nif (a !== a) return\ngateway.alarm()"
        sender.assertProven(sender.code(body), sender.sidecar("alarms == 1"))
        sender.assertFails(listOf("SAFE"), sender.code(body.replace("a === b", "a !== b")), sender.sidecar("alarms == 1"))
    }

    @Test
    fun `a null test of an object is translated`() {
        val member = "var last: Parcel? = null"
        for (test in listOf("p == null", "p === null")) {
            val body = "val p = last\nif ($test) gateway.alarm()\nif (p != null) gateway.alarm()"
            sender.assertProven(sender.code(body, member), sender.sidecar("alarms == 1"))
        }
        sender.assertFails(listOf("SAFE"), sender.code("val p = last\nif (p == null) gateway.alarm()", member), sender.sidecar("alarms == 1"))
    }

    @Test
    fun `an identity of values that are no objects of the model is unsupported`() {
        assertUnsupported("=== of Int values", "if (tries === other) gateway.alarm()", "tries: Int, other: Int")
        val body = "val a = config.lock.tryLock(key, Kind.CREATE)\nval b = config.lock.tryLock(key, Kind.CREATE)\nif (a !== b) log.info(\"two\")\nreturn Data(value = callable.call(), ttl = 0L)"
        val o = ClientFixture.resolve(dir, ClientFixture.client(body))
        assertEquals(emptyList(), o.errors)
        val reasons = (o.module!!.entries.single().status as Status.Unsupported).diagnostics.map { it.message }
        assertTrue(reasons.any { "!== of Token values" in it }, reasons.toString())
    }

    @Test
    fun `an equality of values and an identity of enum entries are translated`() {
        val params = "level: Level, tries: Int, other: Int"
        val body = "if (tries == other && level === Level.HIGH) gateway.alarm()"
        val items = "free n = param tries\n  free m = param other\n  free l = param level"
        sender.assertProven(sender.code(body, params = params), sender.sidecar("n == m && l == HIGH ==> alarms == 1", items = items))
        sender.assertFails(listOf("SAFE"), sender.code(body, params = params), sender.sidecar("l == HIGH ==> alarms == 1", items = items))
    }
}
