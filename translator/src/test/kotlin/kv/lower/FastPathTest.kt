package kv.lower

import kv.emit.Workspace
import kv.kvir.Cmp
import kv.kvir.CmpOp
import kv.kvir.FieldRead
import kv.kvir.If
import kv.kvir.Let
import kv.kvir.Module
import kv.kvir.NullLit
import kv.kvir.Operation
import kv.kvir.Return
import kv.kvir.Status
import kv.kvir.Var
import kv.kvir.checkWellFormed
import kv.kvir.exprs
import kv.kvir.walk
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DESIGN-v0.md 2.15 (G3): the fast path before the action. The accepted shapes lower to [kv.kvir.Fast] with the read
 * key rule; a shape break or a W25 "racy field" break makes the operation unsupported with the reason; without the
 * `use` line nothing changes.
 */
class FastPathTest {
    @TempDir
    lateinit var dir: File

    private companion object {
        const val USE = "use jdk.ConcurrentHashMap.linearizableGet\n"
        const val FAST = "        lockMap[key]?.let { if (now <= it.expiresAt) return null }"

        /** A takeover body: keep a live entry, else put a new one with a new token. */
        const val TAKEOVER =
            """            if (e != null && now <= e.expiresAt) {
                e
            } else {
                val t = "local-${'$'}{counter.incrementAndGet()}"
                result.set(t)
                Info(Semaphore(1), now + timeout, token = t)
            }"""

        /** The else branch of a body: a new entry with a new token. */
        const val NEW_ENTRY =
            """            } else {
                val t = "local-${'$'}{counter.incrementAndGet()}"
                result.set(t)
                Info(Semaphore(1), now + timeout, token = t)
            }"""

        /** `fun run` with [fast] before the compute call whose lambda is [body]; [after] follows the compute call. */
        fun run(
            fast: String = FAST,
            body: String = TAKEOVER,
            after: String = "",
            head: String = "fun run(key: String, now: Long): String?",
        ) = """
            |    $head {
            |        val result = AtomicReference<String?>(null)
            |$fast
            |        lockMap.compute(key) { _, e ->
            |$body
            |        }
            |$after
            |        return result.get()
            |    }
            """.trimMargin()

        fun fixture(
            run: String = run(),
            use: String = USE,
            info: String = LockFixture.DEFAULT_INFO,
            companion: String = "",
            stray: String = "",
        ) = LockFixture("", run = run, operations = use + LockFixture.RESULT_OPERATION, info = info, companion = companion, members = stray)
    }

    private val Module.op: Operation get() = operations.single { it.name == "run" }

    /** The fast path lines of the printed operation, without positions. */
    private fun fastLines(m: Module): List<String> =
        m.runText.lines().dropWhile { !it.trim().startsWith("fast path") }.drop(1).takeWhile { it.startsWith("    ") }.map { it.replace(Regex("""\s+@\d+:\d+.*$"""), "").trim() }

    private fun assertFast(m: Module) {
        assertSupported(m)
        val f = assertNotNull(m.op.fast, m.runText)
        assertNull(f.readKey, m.runText)
        assertEquals(Var(m.run.key.local, f.get.key.pos), f.get.key, m.runText)
        val test = assertIs<If>(f.body.single())
        assertEquals(CmpOp.NE, (test.cond as Cmp).op)
        assertIs<NullLit>((test.cond as Cmp).b)
        val read = assertIs<Let>(test.then[0])
        assertEquals("expiresAt", (read.e as FieldRead).field.name)
        val leaf = assertIs<If>(test.then[1])
        assertIs<NullLit>(assertIs<Return>(leaf.then.single()).e)
    }

    // ---- accepted shapes ----

    @Test
    fun `F1 - the original shape lowers to one get, one volatile read and one early return`() {
        val m = fixture().lower(dir)
        assertFast(m)
        val v = m.op.fast!!.get.v.name
        val x = (m.op.fast!!.body.walk().filterIsInstance<Let>().single()).v.name
        assertEquals(listOf("racy $v: Info? := lockMap.get(k)", "if $v != null", "let $x: Int := $v.expiresAt", "if now <= $x", "return null"), fastLines(m))
        // The operation keeps the v0 shape and the cell result.
        assertEquals(2, m.op.body.size, m.runText)
        assertNotNull(m.op.result)
    }

    @Test
    fun `F2 - the val form if (e != null && c) is a fast path`() {
        val m = fixture(run(fast = "        val seen = lockMap[key]\n        if (seen != null && now <= seen.expiresAt) return null")).lower(dir)
        assertFast(m)
    }

    @Test
    fun `F3 - the reactor labeled return in Mono_fromCallable is a fast path`() {
        val mono = "reactor.core.publisher.Mono"
        val run =
            """
            |    fun run(key: String, now: Long) =
            |        $mono.fromCallable {
            |            val result = AtomicReference<String?>(null)
            |            lockMap[key]?.let { if (now <= it.expiresAt) return@fromCallable null }
            |            lockMap.compute(key) { _, e ->
            |$TAKEOVER
            |            }
            |            result.get()
            |        }
            """.trimMargin()
        val m = LockFixture("", run = run, operations = USE + "use reactor.Mono.fromCallable\n" + LockFixture.RESULT_OPERATION).lower(dir)
        assertFast(m)
    }

    @Test
    fun `F4 - a suspend fun has a fast path`() {
        val m = fixture(run(head = "suspend fun run(key: String, now: Long): String?")).lower(dir)
        assertFast(m)
    }

    @Test
    fun `F6 - a let without a condition returns for every mapped entry`() {
        val m = fixture(run(fast = "        lockMap[key]?.let { return null }")).lower(dir)
        assertSupported(m)
        val test = m.op.fast!!.body.single() as If
        assertEquals(1, test.then.size, m.runText)
        assertEquals(kv.kvir.BoolLit(true, test.then.single().pos), (test.then.single() as If).cond)
    }

    @Test
    fun `F7 - the val form without a condition returns for every mapped entry`() {
        val m = fixture(run(fast = "        val seen = lockMap[key]\n        if (seen != null) return null")).lower(dir)
        assertSupported(m)
        assertEquals(listOf("if true", "return null"), fastLines(m).drop(2))
    }

    // ---- read key ----

    private fun core(fastKey: String): Module {
        val ws = Workspace(dir)
        ws.editKotlin("core", "        val acquiredToken = AtomicReference<String?>(null)\n", "        val acquiredToken = AtomicReference<String?>(null)\n        lockMap[$fastKey]?.let { if (now <= it.expiresAt) return null }\n")
        ws.editSpec("keylocallock.common.kv", "use jdk.ConcurrentHashMap.racyRead\n", "use jdk.ConcurrentHashMap.racyRead\n$USE")
        return ws.lower("core").first
    }

    private val Module.tryLock: Operation get() = operations.single { it.name == "tryLock" }

    @Test
    fun `K1 - the same local as the action key reads k`() {
        val op = core("completeKey").tryLock
        assertEquals(Status.Supported, op.action.status)
        assertNull(op.fast!!.readKey)
        assertEquals(op.action.key.local, (op.fast!!.get.key as Var).local)
    }

    @Test
    fun `K2 - a recomputed call of the key function with the same atoms reads k`() {
        val op = core("buildLockKey(key, lockType)").tryLock
        assertEquals(Status.Supported, op.action.status)
        assertNull(op.fast!!.readKey)
        assertEquals(op.action.key.local, (op.fast!!.get.key as Var).local)
    }

    @Test
    fun `K3 - a key function call with other atoms reads a new arbitrary key`() {
        val op = core("buildLockKey(key, LockType.CREATE)").tryLock
        assertEquals(Status.Supported, op.action.status)
        val kr = assertNotNull(op.fast!!.readKey)
        assertEquals(kr, (op.fast!!.get.key as Var).local)
        assertEquals(op.action.map.key, kr.type)
    }

    @Test
    fun `K4 - a parameter that is not the action key reads a new arbitrary key`() {
        val m = fixture(run(fast = "        lockMap[other]?.let { if (now <= it.expiresAt) return null }", head = "fun run(key: String, now: Long, other: String): String?")).lower(dir)
        assertSupported(m)
        assertNotNull(m.op.fast!!.readKey, m.runText)
    }

    // ---- shape breaks: UNSUPPORTED fast path with the reason ----

    private fun assertRejected(
        f: LockFixture,
        at: Pair<Int, Int>,
        reason: String,
    ) {
        val m = f.lower(dir)
        val u = assertUnsupported(m, "fast path", at)
        assertTrue(reason in u.reason, u.reason)
        assertNull(m.op.fast)
        assertNull(m.op.result)
    }

    @Test
    fun `R1 - a field that is not volatile and that an action writes`() {
        val info = LockFixture.DEFAULT_INFO.replace("@Volatile var expiresAt", "var expiresAt")
        val body = "            if (e != null) {\n                e.expiresAt = now + timeout\n                e\n$NEW_ENTRY"
        val f = fixture(run(body = body), info = info)
        assertRejected(f, f.at("e.expiresAt = now"), "not @Volatile")
    }

    @Test
    fun `R2 - two reads of the field`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (now <= it.expiresAt && it.expiresAt > 0L) return null }"))
        assertRejected(f, f.at("it.expiresAt > 0L"), "reads at most one field")
    }

    @Test
    fun `R3 - a read of a field of a field`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (it.isHeld.get()) return null }"))
        assertRejected(f, f.at("it.isHeld"), "not a plain field")
    }

    @Test
    fun `R4 - the early return gives a field, not a literal`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (now <= it.expiresAt) return it.token }"))
        assertRejected(f, f.at("return it.token"), "not a literal")
    }

    @Test
    fun `R5 - an effect in the taken branch`() {
        val f = fixture(run(fast = "        lockMap[key]?.let {\n            if (now <= it.expiresAt) {\n                println(now)\n                return null\n            }\n        }"))
        assertRejected(f, f.at("return null"), "only statement of the taken branch")
    }

    @Test
    fun `R6 - an effect in the condition`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (now <= it.expiresAt && counter.incrementAndGet() > 0L) return null }"))
        val m = f.lower(dir)
        assertEquals(Status.Unsupported::class, m.run.status::class, m.runText)
        assertNull(m.op.fast)
    }

    @Test
    fun `R7 - an early return after the action`() {
        val f = fixture(run(fast = "", after = FAST))
        assertRejected(f, f.at("return null"), "not before the action call")
    }

    @Test
    fun `R8 - a fast path with a reserve step`() {
        val run =
            """
            |    fun run(key: String, now: Long): String? {
            |        val token = "local-${'$'}{counter.incrementAndGet()}"
            |        val result = AtomicReference<String?>(null)
            |$FAST
            |        lockMap.compute(key) { _, e ->
            |            if (e != null) return@compute e
            |            result.set(token)
            |            Info(Semaphore(0), now, AtomicBoolean(true), token)
            |        }
            |        return result.get()
            |    }
            """.trimMargin()
        val f = fixture(run)
        assertRejected(f, f.at("lockMap[key]?.let"), "reserve step (item 5)")
    }

    @Test
    fun `R9 - two early returns`() {
        val f = fixture(run(fast = "$FAST\n        if (now < 0L) return null"))
        assertRejected(f, f.at("return null", after = "now < 0L"), "returns early at 2 places")
    }

    @Test
    fun `R10 - a val in the let lambda`() {
        val f = fixture(run(fast = "        lockMap[key]?.let {\n            val lease = it.expiresAt\n            if (now <= lease) return null\n        }"))
        assertRejected(f, f.at("lockMap[key]?.let"), "holds more than")
    }

    @Test
    fun `R11 - a second call on the map`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (now <= it.expiresAt && lockMap.size > 0) return null }"))
        assertRejected(f, f.at("lockMap.size"), "more than once (item 1)")
    }

    @Test
    fun `R14 - a second map call in the condition`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (now <= it.expiresAt && lockMap.containsKey(key)) return null }"))
        assertRejected(f, f.at("lockMap.containsKey"), "more than once (item 1)")
    }

    @Test
    fun `R13 - a condition that reads the value itself`() {
        val f = fixture(run(fast = "        lockMap[key]?.let { if (it != null && now <= it.expiresAt) return null }"))
        assertRejected(f, f.at("it != null"), "neither the field value nor a free value of the action (item 3)")
    }

    @Test
    fun `F5 - the condition may read a local computed before the fast path, as a free value`() {
        val m = fixture(run(fast = "        val limit = now - 1\n        lockMap[key]?.let { if (limit <= it.expiresAt) return null }")).lower(dir)
        assertSupported(m)
        val limit = m.run.free.single { it.local.name.startsWith("limit") }
        assertTrue(m.op.fast!!.body.walk().flatMap { it.exprs() }.flatMap { it.walk() }.any { it is Var && it.local == limit.local }, m.runText)
    }

    @Test
    fun `R12 - a get of a map that is no state of the module`() {
        val f = fixture(run(fast = "        cache[key]?.let { if (now <= it.expiresAt) return null }"), companion = "        private val cache = ConcurrentHashMap<String, Info>()")
        assertRejected(f, f.at("cache[key]"), "does not read lockMap with get (item 1)")
    }

    // ---- W25 "racy field" ----

    @Test
    fun `W1 - the field written twice on one path`() {
        val body = "            if (e != null) {\n                e.expiresAt = now\n                e.expiresAt = now + timeout\n                e\n$NEW_ENTRY"
        val f = fixture(run(body = body))
        assertRejected(f, f.at("e.expiresAt = now\n".trim()), "2 times on one path")
    }

    @Test
    fun `W2 - the field written on a remove path`() {
        val body = "            if (e != null) {\n                e.expiresAt = now\n                null\n$NEW_ENTRY"
        val f = fixture(run(body = body))
        assertRejected(f, f.at("e.expiresAt = now"), "does not keep the entry")
    }

    @Test
    fun `W3 - the old entry's field written, then a new object put`() {
        val body = "            if (e != null) {\n                e.expiresAt = now\n                Info(Semaphore(1), now + timeout, token = e.token)\n$NEW_ENTRY"
        val f = fixture(run(body = body))
        assertRejected(f, f.at("e.expiresAt = now"), "does not keep the entry")
    }

    @Test
    fun `W4 - a write to a created object and one write on a keep path are allowed`() {
        val body = "            if (e != null) {\n                e.expiresAt = now + timeout\n                e\n            } else {\n                val t = \"local-\${counter.incrementAndGet()}\"\n                result.set(t)\n                val n = Info(Semaphore(1), now, token = t)\n                n.expiresAt = now + timeout\n                n\n            }"
        assertFast(fixture(run(body = body)).lower(dir))
    }

    @Test
    fun `W5 - a stray action that breaks the rule makes the fast path unsupported`() {
        val stray = "    fun touch(key: String, now: Long) {\n        lockMap.compute(key) { _, e ->\n            e?.expiresAt = now\n            null\n        }\n    }"
        val f = fixture(stray = stray)
        assertRejected(f, f.at("e?.expiresAt = now"), "does not keep the entry")
    }

    // ---- W25 in the well-formedness check: a lowering defect ----

    /** The W25 messages of [m] with its operation `run`'s fast path changed by [change]. */
    private fun w24(
        m: Module,
        change: (Operation) -> Operation,
    ): List<String> {
        val bad = m.copy(operations = m.operations.map { if (it.name == "run") change(it) else it })
        return checkWellFormed(bad).filter { it.rule == "W25" }.map { it.message }
    }

    @Test
    fun `WF1 - W25 rejects a fast path whose early return gives no literal`() {
        val m = fixture().lower(dir)
        val messages =
            w24(m) { op ->
                val f = op.fast!!
                val test = f.body.single() as If
                val leaf = test.then[1] as If
                val ret = leaf.then.single() as Return
                op.copy(fast = f.copy(body = listOf(test.copy(then = listOf(test.then[0], leaf.copy(then = listOf(ret.copy(e = Var(op.action.key.local, ret.pos)))))))))
            }
        assertEquals(1, messages.size, messages.toString())
        assertTrue(messages.single().startsWith("fast path of run: the taken branch returns Var"), messages.toString())
    }

    @Test
    fun `WF2 - W25 rejects a fast path on an unsupported action and in an instance module`() {
        val m = fixture().lower(dir)
        assertTrue(w24(m) { it.copy(action = it.action.copy(status = Status.Unsupported(emptyList()))) }.any { "only a supported operation of an object module" in it })
        val instance = m.copy(kind = kv.kvir.ModuleKind.INSTANCE)
        assertTrue(checkWellFormed(instance).any { it.rule == "W25" && "only a supported operation of an object module" in it.message })
    }

    @Test
    fun `WF3 - W25 rejects a get of another key than k without an arbitrary read key`() {
        val m = fixture().lower(dir)
        val other = m.run.free.first { it.local.name == "now" }.local
        val messages = w24(m) { op -> op.copy(fast = op.fast!!.copy(get = op.fast!!.get.copy(key = Var(other, op.fast!!.pos)))) }
        assertTrue(messages.any { "reads neither the action key" in it }, messages.toString())
    }

    @Test
    fun `WF4 - W25 rejects a second statement after the leaf`() {
        val m = fixture().lower(dir)
        val messages =
            w24(m) { op ->
                val test = op.fast!!.body.single() as If
                op.copy(fast = op.fast!!.copy(body = listOf(test.copy(then = test.then + test.then[1]))))
            }
        assertTrue(messages.any { "not only `if (c) return L`" in it }, messages.toString())
    }

    @Test
    fun `WF5 - W25 rejects a leaf with an else branch`() {
        val m = fixture().lower(dir)
        val messages =
            w24(m) { op ->
                val test = op.fast!!.body.single() as If
                val leaf = test.then[1] as If
                op.copy(fast = op.fast!!.copy(body = listOf(test.copy(then = listOf(test.then[0], leaf.copy(els = leaf.then))))))
            }
        assertTrue(messages.any { "not only `if (c) return L`" in it }, messages.toString())
    }

    // ---- the use line ----

    @Test
    fun `U1 - without the use line the early return stays unsupported as today`() {
        val f = fixture(use = "")
        val m = f.lower(dir)
        assertEquals(Status.Unsupported::class, m.run.status::class, m.runText)
        assertNull(m.op.fast)
        assertTrue(m.run.body.walk().filterIsInstance<kv.kvir.Unsupported>().any { "exactly one return" in it.reason }, m.runText)
        assertTrue(m.run.body.walk().filterIsInstance<kv.kvir.Unsupported>().none { "fast path" in it.what }, m.runText)
    }

    @Test
    fun `U2 - the use line changes nothing for an operation without an early return`() {
        val plain = run(fast = "")
        val with = fixture(plain).lower(File(dir, "a").apply { mkdirs() })
        val without = fixture(plain, use = "").lower(File(dir, "b").apply { mkdirs() })
        assertNull(with.op.fast)
        assertEquals(without.runText, with.runText)
    }
}
