package kv.verify

import kv.emit.Source
import kv.emit.Workspace
import kv.verify.GeneratorVerifyTest.Companion.GENERATOR
import kv.verify.GeneratorVerifyTest.Companion.GENERATOR_FILE
import kv.verify.GeneratorVerifyTest.Companion.TRUSTED
import kv.verify.NamedReadVerifyTest.Companion.GUARDED
import kv.verify.NamedReadVerifyTest.Companion.specA
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The four features that req-shield 9364fcd needs, together on a temp copy of the core KeyLocalLock: a key part
 * (DESIGN-v0.md 4.2), the `= unique` generator (2.9a), the named read `free cap` (2.12 rule 8) and the fast path
 * (2.15). The whole is proven; one mutant per feature gives that feature's verdict. These tests fail, not skip,
 * without Silicon.
 */
class LatestFeaturesVerifyTest {
    @TempDir
    lateinit var dir: File

    private lateinit var ws: Workspace

    @BeforeEach
    fun setUp() {
        Silicon.check(Silicon.defaultHome())
        ws = Workspace(dir)
        keyPart()
        generator()
        ws.editKotlin("core", "if (LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())) {", "if ($GUARDED) {")
        specA(ws)
        ws.editKotlin("core", "        val acquiredToken = AtomicReference<String?>(null)\n", "        val acquiredToken = AtomicReference<String?>(null)\n        $FAST\n")
        ws.editSpec("keylocallock.common.kv", "use jdk.ConcurrentHashMap.racyRead\n", "use jdk.ConcurrentHashMap.racyRead\nuse jdk.ConcurrentHashMap.linearizableGet\n")
        ws.rereview("keylocallock.common.kv")
        stamp()
    }

    /** The scope of 9364fcd: buildLockKey reads `keyScope`, which only the constructors write. */
    private fun keyPart() {
        ws.editKotlin(
            "core",
            "class KeyLocalLock(private val lockTimeoutMillis: Long) : KeyLock {\n",
            "class KeyLocalLock(private val lockTimeoutMillis: Long) : KeyLock {\n    private var keyScope: String = \"\"\n\n" +
                "    internal constructor(lockTimeoutMillis: Long, keyScope: String) : this(lockTimeoutMillis) {\n        this.keyScope = keyScope\n    }\n\n",
        )
        ws.editKotlin("core", "\"\$LOCK_KEY_PREFIX\${key}_\${lockType.name}\"", "\"\$LOCK_KEY_PREFIX\$keyScope\${key}_\${lockType.name}\"")
        ws.editSpec("keylocallock.core.kv", "com.linecorp.cse.reqshield.LockType) = key lockKey", "com.linecorp.cse.reqshield.LockType) reads this.keyScope = key lockKey")
        ws.editSpec("keylocallock.common.kv", "use slf4j.Logger\n", "use slf4j.Logger\nkey part this.keyScope prefix-free\n  reviewed \"r: only the constructors write keyScope\"\n")
        for (op in listOf("tryLock", "unLock")) {
            ws.editSpec("keylocallock.common.kv", "operation $op = fun KeyLocalLock.$op {\n  key k = call lockKey(key, lockType)", "operation $op = fun KeyLocalLock.$op {\n  key k = call lockKey(this.keyScope, key, lockType)")
        }
    }

    /** The tokens of 9364fcd: nextToken() calls the generator nextLocalLockToken(); the counter leaves the spec. */
    private fun generator() {
        ws.editKotlin("core", "private fun nextToken(): String = \"local-\${tokenCounter.incrementAndGet()}\"", "private fun nextToken(): String = nextLocalLockToken()")
        ws.editKotlin("core", "import com.linecorp.cse.reqshield.support.utils.nowToEpochTime\n", "import com.linecorp.cse.reqshield.support.utils.nextLocalLockToken\nimport com.linecorp.cse.reqshield.support.utils.nowToEpochTime\n")
        File(ws.root, GENERATOR_FILE).writeText(GENERATOR)
        ws.editSpec("keylocallock.core.kv", "state seq: Counter            = tokenCounter\n", "source \"$GENERATOR_FILE\"\n")
        ws.editSpec("keylocallock.common.kv", "type Token = template \"local-\${Long}\"", "type Token = opaque")
        ws.editSpec("keylocallock.common.kv", "trusted fun com.linecorp.cse.reqshield.support.config.LocalLockLimit", "$TRUSTED\ntrusted fun com.linecorp.cse.reqshield.support.config.LocalLockLimit")
        ws.editSpec("keylocallock.common.kv", "  0 <= S.seq &&\n  (forall qt: Int :: { tok(qt).gIssued } tok(qt).gIssued ==> 0 <= qt && qt <= S.seq) &&\n", "")
    }

    /**
     * Writes the fingerprints that the resolver asks for: the generator's and the key part's notes, and buildLockKey's
     * after the scope. A note that the re-review stamped with a text fingerprint gets its unit's.
     */
    private fun stamp() {
        for (e in ws.resolve("core").errors) {
            val shas = Regex("sha256 \"([0-9a-f]+)\"").findAll(e.message).map { it.groupValues[1] }.toList()
            when (e.code) {
                "missing-fingerprint" -> {
                    val file = File(e.pos.file)
                    val lines = file.readLines().toMutableList()
                    lines[e.pos.line - 1] = lines[e.pos.line - 1].replace(Regex(""" sha256 "[0-9a-f]+"$"""), "") + " sha256 \"${shas.single()}\""
                    file.writeText(lines.joinToString("\n", postfix = "\n"))
                }
                "stale-review" -> {
                    val file = ws.specs.listFiles()!!.single { "sha256 \"${shas[0]}\"" in it.readText() }
                    ws.editSpec(file.name, "sha256 \"${shas[0]}\"", "sha256 \"${shas[1]}\"")
                }
                else -> error("unexpected resolve error $e")
            }
        }
        assertEquals(emptyList(), ws.resolve("core").errors)
    }

    private fun Report.failing(label: String) = row(label).findings.map { (it.source as? Source.Sidecar)?.id ?: "${it.source}" }.toSet()

    private fun assertOnlyFails(
        r: Report,
        label: String,
        ids: Set<String>,
    ) {
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        assertEquals(ids, r.failing(label), text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.filter { it.label != label }.map { it.verdict }.distinct(), text)
    }

    @Test
    fun `the key part, the generator, the named read and the fast path together are proven`() {
        val r = ws.verify("core")
        val text = r.render()
        assertEquals(ModuleVerdict.PROVEN, r.verdict, text)
        assertEquals(listOf(Verdict.PROVEN), r.rows.map { it.verdict }.distinct(), text)
        assertEquals(Verdict.PROVEN, r.row("tryLock (fast path)").verdict, text)
        assertTrue(text.lines().any { it.trimStart().startsWith("Generator nextLocalLockToken") }, text)
        assertTrue(text.lines().any { it.trimStart().startsWith("Key part this.keyScope") }, text)
    }

    @Test
    fun `key part - a setter that writes the scope is a key-part error`() {
        ws.editKotlin("core", "    private fun buildLockKey(", "    fun rescope(scope: String) {\n        keyScope = scope\n    }\n\n    private fun buildLockKey(")
        val errors = ws.resolve("core").errors
        assertEquals(listOf("key-part"), errors.map { it.code }, errors.toString())
    }

    @Test
    fun `generator - a takeover that reuses the previous token fails set-once gIssued`() {
        ws.editKotlin("core", "        lockMap.compute(completeKey) { _, existing ->\n            if (existing != null) {\n", "        lockMap.compute(completeKey) { _, existing ->\n            if (existing != null) {\n                val prev = existing.token\n")
        ws.editKotlin("core", "val token = nextToken()\n                    existing.isHeld.set(true)", "var token: String? = nextToken()\n                    if (prev != null) token = prev\n                    existing.isHeld.set(true)")
        val r = ws.verify("core")
        val text = r.render()
        assertEquals(ModuleVerdict.FAILED, r.verdict, text)
        assertTrue("issue tryLock: set-once gIssued" in r.failing("tryLock"), text)
    }

    @Test
    fun `named read - a guard that refuses only without a cap fails cap_unbacked`() {
        ws.editKotlin("core", "if ($GUARDED) {", "if (LocalLockLimit.maxEntries == 0L && LocalLockLimit.rejectsNewEntry(lockMap.mappingCount())) {")
        assertOnlyFails(ws.verify("core"), "tryLock", setOf("cap_unbacked"))
    }

    @Test
    fun `fast path - an early return for any mapped entry fails expired_takeover in the fast path`() {
        ws.editKotlin("core", FAST, "lockMap[completeKey]?.let { return null }")
        assertOnlyFails(ws.verify("core"), "tryLock (fast path)", setOf("expired_takeover"))
    }

    private companion object {
        const val FAST = "lockMap[completeKey]?.let { if (now <= it.expiresAt) return null }"
    }
}
