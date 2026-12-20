"""M8 (DESIGN-v0.md section 6, 7) and B4 (DESIGN-B.md 7, 8): apply Kotlin mutants to copies of req-shield sources, run
`kv verify`, check verdicts.

Usage:
  python3 -I mutants.py [--suite keylocallock|aspect|client|coroutine] --kv KV --req-shield DIR --classpath CP
                        --kotlinc ARGS --specs DIR --expected FILE --out DIR [--jobs N] [--only NAME[,NAME...]]
                        [--fixed-patch PATCH]
  python3 -I mutants.py --suite SUITE --req-shield DIR --out DIR --roots-only [--only NAME[,NAME...]]

Suites: `keylocallock` (default) has the three KeyLocalLock variants and the mutants of DESIGN-v0.md 6; `aspect` has
the three Spring aspect modules and the mutants of DESIGN-B.md 7.2 (spike/aspect/mutants.py, in Kotlin); `client` has
the client module ReqShield (DESIGN-E E4) on two bases, the code as it is (`original`) and a copy with --fixed-patch
applied (`fixed`), and the mutants, controls and assumption toggles of spike/protocol2/mutants.py, in Kotlin and in the
sidecar. `coroutine` (DESIGN-E5 S9) is the same for req-shield's core-kotlin-coroutine ReqShield, with the mutants of
spike/protocol2c/tools/mutants_c.py (its fixed base: spike/protocol2c/fixed-coroutine.patch). A client run reads the
report's `Properties:` rows (the full failing set) and checks the module verdict and the failing property IDs.
For each unit (variant or module) and mutant (the unmutated original included), the script:
  1. copies the unit's sources into OUT/roots/<unit>-<mutant>/<same relative path>: KeyLock.kt and KeyLocalLock.kt of
     a variant with the support module's main sources (the library trusted funs, B6), or the whole main source
     directory of an aspect module (its sidecar `source` is that directory),
  2. applies the mutant's exact string edits to the unit's edited file; each edit must match exactly once (rule 1),
  3. runs `KV verify --root <copy> ... <specs>/<sidecar of the unit>` (rule 2: req-shield is not touched),
  4. compares the module verdict (from the exit code, DESIGN-v0.md 8.3 Q7) and, for FAILED, the FAILED action and
     the set of failing obligation IDs (the sidecar IDs `kv verify` prints) with the EXPECTED table. These are the
     pass-1 errors; the sub-status of a FAILED action and its property check (pass 2) errors are printed, not compared.
With --roots-only it stops after step 2 and prints `<unit> <mutant> <root>` per copy (the B3 gate reads them).

Exit code: 0 every row matches; 1 a row does not match; 2 a script error (bad usage, an edit that does not match
exactly once, a mutant that does not compile: rule 3, never counted as a verdict).
UNSUPPORTED or ERROR always fails the script if the row does not expect it (rule 4). Two kinds of row may: a client suite row
may expect INCOMPLETE, for a mutant whose construct the tool does not translate by design (coroutine K5); and a row may
expect ERROR with the sidecar error codes in the obligations column, for a mutant that the resolver refuses (KEY).
"""
import argparse
import concurrent.futures
import os
import re
import shutil
import subprocess
import sys
import time

VARIANT_DIRS = {
    "coroutine": "core-kotlin-coroutine/src/main/kotlin/com/linecorp/cse/reqshield/kotlin/coroutine",
    "core": "core/src/main/kotlin/com/linecorp/cse/reqshield",
    "reactor": "core-reactor/src/main/kotlin/com/linecorp/cse/reqshield/reactor",
}

# Kotlin edits, as written for the coroutine variant (DESIGN-v0.md 6). The other variants use the same strings,
# except where VARIANT_EDITS overrides a mutant. A mutant with no edits is the original.
EDITS = {
    "original": [],
    # 213:17: unLock no longer checks the token.
    "SB1": [("existing.token == token && ", "")],
    # unLock checks the token outside compute (a racy read) and trusts that answer inside.
    "SB2": [
        ("        val released = AtomicBoolean(false)\n",
         "        val released = AtomicBoolean(false)\n        val sawMatch = lockMap[completeKey]?.token == token\n"),
        ("if (existing.token == token && existing.isHeld", "if (sawMatch && existing.isHeld"),
    ],
    # 172: a reacquired entry keeps its old expiry.
    "SB3": [("                    existing.expiresAt = now + lockTimeoutMillis\n", "")],
    # 80: the token counter is read, not incremented.
    "SB4": [("tokenSequence.incrementAndGet()", "tokenSequence.get()")],
    # 168: acquire without taking the permit.
    "SB6": [("if (existing.semaphore.tryAcquire()) {", "if (true) {")],
    # tryLock checks for an entry outside compute (a racy read) and trusts that answer inside.
    "E4": [
        ("        val acquiredToken = AtomicReference<String?>(null)\n",
         "        val acquiredToken = AtomicReference<String?>(null)\n        val sawEntry = lockMap.containsKey(completeKey)\n"),
        ("            if (existing != null) {\n", "            if (sawEntry && existing != null) {\n"),
    ],
    # Control 161: no CAS before the expired takeover (equivalent: every entry is held).
    "SB5": [("if (now > existing.expiresAt && existing.isHeld.compareAndSet(true, false)) {", "if (now > existing.expiresAt) {")],
    # Control 104: no CAS in the sweep (equivalent for the same reason).
    "SB5b": [("if (lockInfo.isHeld.compareAndSet(true, false)) {", "if (true) {")],
    # tryLock uses one key for both lock types. Only the key clause names this defect: the proof takes the key as given.
    "KEY": [("        val completeKey = lockKeyOf(key, lockType)\n        val now = nowToEpochTime()\n",
             "        val completeKey = lockKeyOf(key, LockType.CREATE)\n        val now = nowToEpochTime()\n")],
    # Refactoring control R1: unLock clears the token right before it removes the entry.
    "R1": [
        ("                return@compute null\n            }\n            existing\n",
         "                existing.token = null\n                return@compute null\n            }\n            existing\n"),
    ],
    # Refactoring control R2: an expired takeover returns a fresh LockInfo from the compute lambda.
    "R2": [
        ("                    existing.semaphore.release()\n                }\n\n                // Existing entry: try to acquire semaphore\n",
         "                    existing.semaphore.release()\n"
         "                    val freshToken = nextToken()\n"
         "                    val fresh = LockInfo(Semaphore(1), now + lockTimeoutMillis)\n"
         "                    fresh.semaphore.tryAcquire()\n"
         "                    fresh.isHeld.set(true)\n"
         "                    fresh.token = freshToken\n"
         "                    acquiredToken.set(freshToken)\n"
         "                    return@compute fresh\n"
         "                }\n\n                // Existing entry: try to acquire semaphore\n"),
    ],
}
# The variants' own strings, where their text differs from the coroutine text. The reactor bodies of tryLock and
# unLock run inside `Mono.fromCallable { ... }`, so they are indented 4 more spaces; its tryLock releases the
# semaphore before it clears the token, and its unLock logs between the release block and `existing`.
VARIANT_EDITS = {
    "core": {
        "SB4": [("tokenCounter.incrementAndGet()", "tokenCounter.get()")],
        "KEY": [("        val completeKey = buildLockKey(key, lockType)\n        val now = nowToEpochTime()\n",
                 "        val completeKey = buildLockKey(key, LockType.CREATE)\n        val now = nowToEpochTime()\n")],
    },
    "reactor": {
        "KEY": [("            val completeKey = completeKey(key, lockType)\n            val now = nowToEpochTime()\n",
                 "            val completeKey = completeKey(key, LockType.CREATE)\n            val now = nowToEpochTime()\n")],
        "SB2": [
            ("            val released = AtomicBoolean(false)\n",
             "            val released = AtomicBoolean(false)\n            val sawMatch = lockMap[completeKey]?.token == token\n"),
            ("if (existing.token == token && existing.isHeld", "if (sawMatch && existing.isHeld"),
        ],
        "SB3": [("                        existing.expiresAt = now + lockTimeoutMillis\n", "")],
        "E4": [
            ("            val acquiredToken = AtomicReference<String?>(null)\n",
             "            val acquiredToken = AtomicReference<String?>(null)\n            val sawEntry = lockMap.containsKey(completeKey)\n"),
            ("                if (existing != null) {\n", "                if (sawEntry && existing != null) {\n"),
        ],
        "R1": [
            ("                    return@compute null\n                }\n\n                log.debug(",
             "                    existing.token = null\n                    return@compute null\n                }\n\n                log.debug("),
        ],
        "R2": [
            ("                        existing.token = null\n                    }\n\n                    // Existing entry: try to acquire semaphore\n",
             "                        existing.token = null\n"
             "                        val freshToken = nextToken()\n"
             "                        val fresh = LockInfo(Semaphore(1), now + lockTimeoutMillis)\n"
             "                        fresh.semaphore.tryAcquire()\n"
             "                        fresh.isHeld.set(true)\n"
             "                        fresh.token = freshToken\n"
             "                        acquiredToken.set(freshToken)\n"
             "                        return@compute fresh\n"
             "                    }\n\n                    // Existing entry: try to acquire semaphore\n"),
        ],
    },
}

# The main sources of req-shield's support module: nowToEpochTime and rejectsNewEntry, the trusted funs of the
# KeyLocalLock specs (B6: `kv` reads them to check the reviewed fingerprints).
SUPPORT_DIR = "support/src/main/kotlin"

# The Spring aspect modules (DESIGN-B.md 6.2): the main source directory, which the sidecar's `source` names, and the
# aspect file in it.
ASPECT_DIRS = {
    "core-spring": "core-spring/src/main/kotlin",
    "webflux": "core-spring-webflux/src/main/kotlin",
    "coroutine": "core-spring-webflux-kotlin-coroutine/src/main/kotlin",
}
ASPECT_FILES = {
    "core-spring": "com/linecorp/cse/reqshield/spring/aspect/ReqShieldAspect.kt",
    "webflux": "com/linecorp/cse/reqshield/spring/webflux/aspect/ReqShieldAspect.kt",
    "coroutine": "com/linecorp/cse/reqshield/spring/webflux/kotlin/coroutine/aspect/ReqShieldAspect.kt",
}

# getOrCreateReqShield is the same text in the three aspect files (core-spring 111, webflux 124, coroutine 231).
GET_OR_CREATE = ("    private fun getOrCreateReqShield(joinPoint: ProceedingJoinPoint): ReqShield<T> =\n"
                 "        reqShieldMap.computeIfAbsent(getTargetMethod(joinPoint)) {\n"
                 "            createReqShield(joinPoint)\n"
                 "        }\n")
EXPR_HEAD = "    private fun getOrCreateReqShield(joinPoint: ProceedingJoinPoint): ReqShield<T> =\n"
BLOCK_HEAD = "    private fun getOrCreateReqShield(joinPoint: ProceedingJoinPoint): ReqShield<T> {\n"


def get_or_create(body, block=True):
    """The edit that replaces getOrCreateReqShield with a new body (a block body, or an expression body)."""
    return (GET_OR_CREATE, (BLOCK_HEAD + body + "    }\n") if block else (EXPR_HEAD + body))


# Kotlin edits of DESIGN-B.md 7.2, the Kotlin side of spike/aspect/mutants.py (its comments give the same code). With
# the edit, the positions of the core-spring file are the ones mutants.py names (getOrCreateReqShield starts at 111).
ASPECT_EDITS = {
    "original": [],
    # R1: compute with an elvis in its lambda, and !! on its value.
    "R1": [get_or_create("        reqShieldMap.compute(getTargetMethod(joinPoint)) { _, old -> old ?: createReqShield(joinPoint) }!!\n", block=False)],
    # R2: a racy fast path before computeIfAbsent.
    "R2": [get_or_create("        val method = getTargetMethod(joinPoint)\n"
                         "        return reqShieldMap[method] ?: reqShieldMap.computeIfAbsent(method) { createReqShield(joinPoint) }\n")],
    # M1: get, then put.
    "M1": [get_or_create("        val method = getTargetMethod(joinPoint)\n"
                         "        return reqShieldMap[method] ?: createReqShield(joinPoint).also { reqShieldMap[method] = it }\n")],
    # M2: create, then an unconditional put.
    "M2": [get_or_create("        val created = createReqShield(joinPoint)\n"
                         "        reqShieldMap[getTargetMethod(joinPoint)] = created\n"
                         "        return created\n")],
    # M3: getOrPut.
    "M3": [get_or_create("        reqShieldMap.getOrPut(getTargetMethod(joinPoint)) { createReqShield(joinPoint) }\n", block=False)],
    # M4: create first, then putIfAbsent.
    "M4": [get_or_create("        val created = createReqShield(joinPoint)\n"
                         "        return reqShieldMap.putIfAbsent(getTargetMethod(joinPoint), created) ?: created\n")],
    # M5: one shared ReqShield field for every method. TODO() keeps the constructor arguments short; the field is a
    # free value of the action, and its ReqShield constructor makes the module INCOMPLETE (DESIGN-B.md 3.3 rule 4).
    "M5": [
        get_or_create("        reqShieldMap.computeIfAbsent(getTargetMethod(joinPoint)) {\n            sharedReqShield\n        }\n", block=False),
        ("    internal val reqShieldMap = ConcurrentHashMap<Method, ReqShield<T>>()\n",
         "    internal val reqShieldMap = ConcurrentHashMap<Method, ReqShield<T>>()\n"
         "    private val sharedReqShield: ReqShield<T> = ReqShield(ReqShieldConfiguration({ _, _, _ -> TODO() }, { TODO() }))\n"),
    ],
    # M6: a failing call drops the mapping (a stray remove). webflux and coroutine: ASPECT_MODULE_EDITS.
    "M6": [(
        "        return reqShield\n"
        "            .getAndSetReqShieldData(\n"
        "                cacheKey,\n"
        "                { joinPoint.proceed() as? T },\n"
        "                annotation.timeToLiveMillis,\n"
        "            ).value\n"
        "    }\n",
        "        try {\n"
        "            return reqShield\n"
        "                .getAndSetReqShieldData(\n"
        "                    cacheKey,\n"
        "                    { joinPoint.proceed() as? T },\n"
        "                    annotation.timeToLiveMillis,\n"
        "                ).value\n"
        "        } catch (e: Exception) {\n"
        "            reqShieldMap.remove(getTargetMethod(joinPoint))\n"
        "            throw e\n"
        "        }\n"
        "    }\n")],
    # M7: create first, then putIfAbsent, and ignore its result.
    "M7": [get_or_create("        val created = createReqShield(joinPoint)\n"
                         "        reqShieldMap.putIfAbsent(getTargetMethod(joinPoint), created)\n"
                         "        return created\n")],
    # KEY: the method of the signature, not the most specific method of the target class. Only the key clause names this
    # defect (DESIGN-B.md 1.6): the proof takes the key as given.
    "KEY": [get_or_create("        reqShieldMap.computeIfAbsent((joinPoint.signature as MethodSignature).method) { createReqShield(joinPoint) }\n", block=False)],
}
# The M6 edit of the other two modules: their around functions differ from core-spring's, so the stray remove goes
# into a try around the getOrCreateReqShield call (the same mutant: a failure path that drops the mapping).
M6_TRY = (
    "val reqShield = getOrCreateReqShield(joinPoint)\n",
    "val reqShield = try { getOrCreateReqShield(joinPoint) } catch (e: Exception) { reqShieldMap.remove(getTargetMethod(joinPoint)); throw e }\n",
)
ASPECT_MODULE_EDITS = {"webflux": {"M6": [M6_TRY]}, "coroutine": {"M6": [M6_TRY]}}

# ---- The client suite (DESIGN-E E4): req-shield core ReqShield.kt, the Kotlin side of spike/protocol2/mutants.py ----
CLIENT_FILE = "core/src/main/kotlin/com/linecorp/cse/reqshield/ReqShield.kt"
# executeCallable's release on failure (264-266) and runInBackground's release after a rejection (149-156).
SUPPLIER_RELEASE = ("            if (token != null && lockType != null) {\n"
                    "                reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                    "            }\n")
REJECT_RELEASE = ("            if (token != null) {\n"
                  "                // A failed release must not cost the caller its data; the lock then expires on its own\n"
                  "                try {\n"
                  "                    reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                  "                } catch (unlockError: Exception) {\n"
                  "                    log.error(\"Failed to unlock key '{}' after the executor rejected its task\", key, unlockError)\n"
                  "                }\n"
                  "            }\n")
# The same releases in the fixed code (fixed-core.patch: releaseQuietly).
FIXED_SUPPLIER_RELEASE = ("            if (token != null && lockType != null) {\n"
                          "                releaseQuietly(key, lockType, token, \"after the supplier failed\")\n"
                          "            }\n")
FIXED_REJECT_RELEASE = ("            if (token != null) {\n"
                        "                releaseQuietly(key, lockType, token, \"after the executor rejected its task\")\n"
                        "            }\n")
FALLBACK = "        return buildReqShieldData(executeCallable(callable, key, null, null), timeToLiveMillis)\n"
RECHECK = ("        if (token != null) {\n"
           "            var cacheCreationRequired = false\n"
           "            try {\n"
           "                // Another request may have filled the cache between our initial miss and lock acquisition.\n"
           "                val cachedData = executeGetCacheFunction(reqShieldConfig.getCacheFunction, key)\n"
           "                if (cachedData != null) return cachedData\n"
           "                cacheCreationRequired = true\n"
           "            } finally {\n"
           "                // On a miss, the existing creation path keeps the lock until its asynchronous write finishes.\n"
           "                if (!cacheCreationRequired) {\n"
           "                    {release}\n"
           "                }\n"
           "            }\n"
           "        }\n")
RECHECK_WITHOUT_FLAG = ("        if (token != null) {\n"
                        "            val cachedData =\n"
                        "                runCatching { reqShieldConfig.getCacheFunction.invoke(key) }.getOrElse {\n"
                        "                    {release1}\n"
                        "                    throw ClientException(ErrorCode.GET_CACHE_ERROR, cause = it)\n"
                        "                }\n"
                        "            if (cachedData != null) {\n"
                        "                {release2}\n"
                        "                return cachedData\n"
                        "            }\n"
                        "        }\n")
UNLOCK = "reqShieldConfig.keyLock.unLock(key, lockType, token)"
QUIET = "releaseQuietly(key, lockType, token, \"{}\")"
SET_WITH_FINALLY = ("        try {\n"
                    "            setFunction.invoke(key, value, value.timeToLiveMillis)\n"
                    "        } catch (e: Exception) {\n"
                    "            throw ClientException(ErrorCode.SET_CACHE_ERROR, cause = e)\n"
                    "        } finally {\n"
                    "            if (token != null) {\n"
                    "                // No retry needed: false means lock already released or expired (not an error)\n"
                    "                val unlocked = reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                    "                if (!unlocked) {\n"
                    "                    log.debug(\"Lock already released or expired for key '{}'\", key)\n"
                    "                }\n"
                    "            }\n"
                    "        }\n")
REFRESH_TASK = ("            runInBackground(key, lockType, token) {\n"
                "                val reqShieldData =\n"
                "                    buildReqShieldData(\n"
                "                        executeCallable(callable, key, lockType, token),\n"
                "                        timeToLiveMillis,\n"
                "                    )\n"
                "                executeSetCacheFunction(reqShieldConfig.setCacheFunction, key, reqShieldData, lockType, token)\n"
                "            }\n")

# Each mutant's Kotlin change is the one its spike/protocol2/mutants.py entry names (lines of ReqShield.kt at 2e792d2).
CLIENT_EDITS = {
    "original": [],
    # M1: executeCallable without the release in getOrElse (264-266 deleted).
    "M1": [(SUPPLIER_RELEASE, "")],
    # M2: runInBackground's catch only logs (149-156 deleted).
    "M2": [(REJECT_RELEASE, "")],
    # M3: the recheck's finally releases on every path (100: the condition deleted), a double release.
    "M3": [("                if (!cacheCreationRequired) {\n", "                if (true) {\n")],
    # M4: the fallback's data is written to the cache too.
    "M4": [(FALLBACK, "        val fallback = buildReqShieldData(executeCallable(callable, key, null, null), timeToLiveMillis)\n"
                      "        reqShieldConfig.setCacheFunction.invoke(key, fallback, timeToLiveMillis)\n"
                      "        return fallback\n")],
    # M5: a racy field lastToken, set after the create tryLock; the write task releases `lastToken ?: token` (243).
    "M5": [("    private val reqShieldConfig: ReqShieldConfiguration<T>,\n) {\n",
            "    private val reqShieldConfig: ReqShieldConfiguration<T>,\n) {\n    @Volatile private var lastToken: String? = null\n\n"),
           ("        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n",
            "        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n        lastToken = token\n"),
           ("                val unlocked = reqShieldConfig.keyLock.unLock(key, lockType, token)\n",
            "                val unlocked = reqShieldConfig.keyLock.unLock(key, lockType, lastToken ?: token)\n")],
    # M6: executeCallable releases LockType.CREATE instead of its lockType (265).
    "M6": [(SUPPLIER_RELEASE, SUPPLIER_RELEASE.replace("unLock(key, lockType, token)", "unLock(key, LockType.CREATE, token)"))],
    # M7: the refresh runs even when another request holds the update lock (68: `if (true)`).
    "M7": [("        if (onlyCreateCache || token != null) {\n", "        if (true) {\n")],
    # M8: the create lock in every mode (89 without the ONLY_UPDATE_CACHE check).
    "M8": [("        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n",
            "        val token = reqShieldConfig.keyLock.tryLock(key, lockType)\n")],
    # M9: executeCallable releases and returns null instead of throwing SUPPLIER_ERROR (267).
    "M9": [("            throw ClientException(ErrorCode.SUPPLIER_ERROR, cause = it)\n", "            null\n")],
    # M10: the fallback supplier is retried once when it fails.
    "M10": [(FALLBACK, "        return buildReqShieldData(\n"
                       "            runCatching { executeCallable(callable, key, null, null) }.getOrElse { executeCallable(callable, key, null, null) },\n"
                       "            timeToLiveMillis,\n"
                       "        )\n")],
    # M11: attempts++ moved from 182 into the catch: only a failed read counts as an attempt.
    "M11": [("            attempts++\n            sleepBetweenPolls(key)\n", "            sleepBetweenPolls(key)\n"),
            ("                if (++consecutiveFailures >= MAX_CONSECUTIVE_GET_CACHE_FAILURES) break\n",
             "                attempts++\n                if (++consecutiveFailures >= MAX_CONSECUTIVE_GET_CACHE_FAILURES) break\n")],
    # M12: createReqShieldData releases right after the supplier, before the background write.
    "M12": [("        runInBackground(key, lockType, token) {\n            executeSetCacheFunction(",
             "        if (token != null) reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
             "        runInBackground(key, lockType, token) {\n            executeSetCacheFunction(")],
    # C1: executeSetCacheFunction without finally: release in each catch (an Exception as SET_CACHE_ERROR, any other
    # Throwable rethrown) and after a normal return.
    "C1": [(SET_WITH_FINALLY,
            "        try {\n"
            "            setFunction.invoke(key, value, value.timeToLiveMillis)\n"
            "        } catch (e: Exception) {\n"
            "            if (token != null) reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
            "            throw ClientException(ErrorCode.SET_CACHE_ERROR, cause = e)\n"
            "        } catch (e: Throwable) {\n"
            "            if (token != null) reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
            "            throw e\n"
            "        }\n"
            "        if (token != null) reqShieldConfig.keyLock.unLock(key, lockType, token)\n")],
    # C2: the recheck without the flag: release when the read fails (then GET_CACHE_ERROR) and before the hit returns.
    "C2": [(RECHECK.replace("{release}", UNLOCK), RECHECK_WITHOUT_FLAG.replace("{release1}", UNLOCK).replace("{release2}", UNLOCK))],
    # C3: the refresh task releases in one finally around the supplier and the write.
    "C3": [(REFRESH_TASK,
            "            runInBackground(key, lockType, token) {\n"
            "                try {\n"
            "                    val reqShieldData =\n"
            "                        buildReqShieldData(\n"
            "                            executeCallable(callable, key, null, null),\n"
            "                            timeToLiveMillis,\n"
            "                        )\n"
            "                    executeSetCacheFunction(reqShieldConfig.setCacheFunction, key, reqShieldData, lockType, null)\n"
            "                } finally {\n"
            "                    if (token != null) reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
            "                }\n"
            "            }\n")],
    # The assumption toggles (DESIGN-E 4) change the sidecar only (client_sidecar).
    "A1_off": [], "A2_on": [], "A3_off": [], "A4_off": [], "A5_off": [],
}
# Where fixed-core.patch changed the text a mutant edits: the fixed base's releaseQuietly.
CLIENT_UNIT_EDITS = {
    "fixed": {
        "M1": [(FIXED_SUPPLIER_RELEASE, "")],
        "M2": [(FIXED_REJECT_RELEASE, "")],
        "M6": [(FIXED_SUPPLIER_RELEASE, FIXED_SUPPLIER_RELEASE.replace("releaseQuietly(key, lockType, token,", "releaseQuietly(key, LockType.CREATE, token,"))],
        "C2": [(RECHECK.replace("{release}", QUIET.format("after the cache recheck")),
                RECHECK_WITHOUT_FLAG.replace("{release1}", QUIET.format("after the cache recheck")).replace("{release2}", QUIET.format("after the cache recheck")))],
    },
}

# ---- The coroutine suite (DESIGN-E5 6.2 S9): req-shield core-kotlin-coroutine ReqShield.kt, the Kotlin side of
# spike/protocol2c/tools/mutants_c.py (lines of ReqShield.kt at 2e792d2). Two entries of mutants_c.py have no Kotlin or
# sidecar form and are not here: KC3 (a KeyLock whose tryLock does not suspend: KeyLock.kt and the signed CANCEL in
# tryLock's `throws` would change) and AF4 (A1 off for the supplier only: Errors are A1's, for every call). ----
COROUTINE_FILE = "core-kotlin-coroutine/src/main/kotlin/com/linecorp/cse/reqshield/kotlin/coroutine/ReqShield.kt"
NC_UNLOCK = ("{i}withContext(NonCancellable) {{\n"
             "{i}    reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
             "{i}}}\n")
# executeCallable's release on failure (245-249), in the code and in the fixed code (fixed-coroutine.patch: releaseQuietly).
CO_SUPPLIER_RELEASE = ("            if (token != null && lockType != null) {\n" + NC_UNLOCK.format(i="                ") +
                       "            }\n")
CO_FIXED_SUPPLIER_RELEASE = ("            if (token != null && lockType != null) {\n"
                             "                releaseQuietly(key, lockType, token, \"after the supplier failed\")\n"
                             "            }\n")
# The recheck's release (110-114) and executeSetCacheFunction's (226-230).
CO_RECHECK_RELEASE = "                if (!cacheCreationRequired) {\n" + NC_UNLOCK.format(i="                    ") + "                }\n"
CO_FIXED_RECHECK_RELEASE = ("                if (!cacheCreationRequired) {\n"
                            "                    releaseQuietly(key, lockType, token, \"after the cache recheck\")\n"
                            "                }\n")
CO_WRITE_RELEASE = "            if (token != null) {\n" + NC_UNLOCK.format(i="                ") + "            }\n"
CO_FALLBACK = "        return buildReqShieldData(executeCallable(callable, key, null, null), timeToLiveMillis)\n"
CO_RECHECK = ("        if (token != null) {\n"
              "            var cacheCreationRequired = false\n"
              "            try {\n"
              "                // Another request may have filled the cache between our initial miss and lock acquisition.\n"
              "                val cachedData = executeGetCacheFunction(reqShieldConfig.getCacheFunction, key)\n"
              "                if (cachedData != null) return cachedData\n"
              "                cacheCreationRequired = true\n"
              "            } finally {\n"
              "                // A hit, read failure, or cancellation must release the token; creation owns it on a miss.\n"
              "{release}"
              "            }\n"
              "        }\n")
CO_RECHECK_WITHOUT_FLAG = ("        if (token != null) {\n"
                           "            val cachedData =\n"
                           "                try {\n"
                           "                    executeGetCacheFunction(reqShieldConfig.getCacheFunction, key)\n"
                           "                } catch (e: Throwable) {\n"
                           "{release1}"
                           "                    throw e\n"
                           "                }\n"
                           "            if (cachedData != null) {\n"
                           "{release2}"
                           "                return cachedData\n"
                           "            }\n"
                           "        }\n")
CO_SET_TRY = ("        try {\n"
              "            currentCoroutineContext().ensureActive()\n"
              "            setFunction(key, value, value.timeToLiveMillis)\n"
              "        } catch (e: CancellationException) {\n"
              "            throw e\n"
              "        } catch (e: Exception) {\n"
              "            throw ClientException(ErrorCode.SET_CACHE_ERROR, cause = e)\n"
              "        } finally {\n"
              "            // Only the holder of a token has a lock to release.\n" + CO_WRITE_RELEASE +
              "        }\n")
CO_ONE_LINE_RELEASE = "if (token != null) withContext(NonCancellable) { reqShieldConfig.keyLock.unLock(key, lockType, token) }"
CO_REFRESH_TASK = ("                val reqShieldData =\n"
                   "                    buildReqShieldData(\n"
                   "                        executeCallable(callable, key, lockType, token),\n"
                   "                        timeToLiveMillis,\n"
                   "                    )\n"
                   "                executeSetCacheFunction(reqShieldConfig.setCacheFunction, key, reqShieldData, lockType, token)\n")
CO_LAUNCH = "reqShieldConfig.scope.launch(start = CoroutineStart.ATOMIC) {\n"
CO_POLL_CANCEL = "                } catch (e: CancellationException) {\n                    throw e\n                } catch (e: ClientException) {\n"
CO_SUPPLIER_CATCH = "        } catch (e: Exception) {\n            // Release the lock only when this call actually acquired one.\n"
CO_FIXED_REFRESH_LOCK = ("                    reqShieldConfig.keyLock.tryLock(key, lockType)\n"
                         "                } catch (e: CancellationException) {\n"
                         "                    throw e\n")


def quiet_inline(indent, situation):
    """releaseQuietly(key, lockType, token, SITUATION) inlined without withContext(NonCancellable): a cancellable release."""
    i = " " * indent
    return ("%stry {\n"
            "%s    reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
            "%s} catch (unlockError: Exception) {\n"
            "%s    log.error(\"[Req-Shield] failed to unlock key '{}' {}\", key, \"%s\", unlockError)\n"
            "%s}\n" % (i, i, i, i, situation, i))


# Each mutant's Kotlin change is the one its tools/mutants_c.py entry names; the comment gives the hand entry's name.
COROUTINE_EDITS = {
    "original": [],
    # M1_no_release_on_supplier_failure: executeCallable's catch without the release (245-249 deleted).
    "M1": [(CO_SUPPLIER_RELEASE, "")],
    # M3_double_release: the recheck's finally releases on every path (110: the condition deleted).
    "M3": [("                if (!cacheCreationRequired) {\n", "                if (true) {\n")],
    # M4_write_without_lock_after_fallback: the fallback's data is written to the cache too.
    "M4": [(CO_FALLBACK, CO_FALLBACK.replace("timeToLiveMillis)\n", "timeToLiveMillis)\n"
                                             "            .also { reqShieldConfig.setCacheFunction(key, it, timeToLiveMillis) }\n"))],
    # M5_unlock_with_stale_token: a racy field lastToken, set after the create tryLock; the write task releases
    # `lastToken ?: token` (228).
    "M5": [("    private val reqShieldConfig: ReqShieldConfiguration<T>,\n) {\n",
            "    private val reqShieldConfig: ReqShieldConfiguration<T>,\n) {\n    @Volatile private var lastToken: String? = null\n\n"),
           ("        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n",
            "        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n        lastToken = token\n"),
           (CO_WRITE_RELEASE, CO_WRITE_RELEASE.replace("unLock(key, lockType, token)", "unLock(key, lockType, lastToken ?: token)"))],
    # M6_unlock_wrong_lock_type: executeCallable releases LockType.CREATE instead of its lockType (247).
    "M6": [(CO_SUPPLIER_RELEASE, CO_SUPPLIER_RELEASE.replace("unLock(key, lockType, token)", "unLock(key, LockType.CREATE, token)"))],
    # M7_refresh_without_lock: no early return (73): the refresh runs although another request holds the lock.
    "M7": [("        if (!onlyCreateCache && token == null) return\n\n", "")],
    # M8_create_lock_in_update_only_mode: the create lock in every mode (99 without the ONLY_UPDATE_CACHE check).
    "M8": [("        val token = if (onlyUpdateCache) null else reqShieldConfig.keyLock.tryLock(key, lockType)\n",
            "        val token = reqShieldConfig.keyLock.tryLock(key, lockType)\n")],
    # M9_swallow_supplier_error: executeCallable returns null instead of throwing SUPPLIER_ERROR (251); a cancellation
    # still propagates.
    "M9": [("            throw ClientException(ErrorCode.SUPPLIER_ERROR, cause = e)\n", "            null\n")],
    # M10_retry_fallback_supplier: the fallback retries a failing supplier once, not on a cancellation. Not runCatching:
    # the sidecar does not `use` it, and it would catch the cancellation too. Not `catch (e: ClientException)`: the
    # tool rejects that catch here, as an RTE of the release in executeCallable may reach it (DESIGN-E5 2.1 item 3).
    "M10": [(CO_FALLBACK, "        return buildReqShieldData(\n"
                          "            try {\n"
                          "                executeCallable(callable, key, null, null)\n"
                          "            } catch (e: Exception) {\n"
                          "                if (e is CancellationException) throw e\n"
                          "                executeCallable(callable, key, null, null)\n"
                          "            },\n"
                          "            timeToLiveMillis,\n"
                          "        )\n")],
    # M11_only_failed_reads_count: attempts++ moved from 180 into the ClientException catch.
    "M11": [("            attempts++\n            delay(GET_CACHE_INTERVAL_MILLIS)\n", "            delay(GET_CACHE_INTERVAL_MILLIS)\n"),
            ("                    if (++consecutiveFailures >= MAX_CONSECUTIVE_GET_CACHE_FAILURES) break\n",
             "                    attempts++\n                    if (++consecutiveFailures >= MAX_CONSECUTIVE_GET_CACHE_FAILURES) break\n")],
    # M12_release_before_write: createReqShieldData releases right after the supplier, before the background write.
    "M12": [("            buildReqShieldData(\n                executeCallable(callable, key, lockType, token),\n",
             "            buildReqShieldData(\n                executeCallable(callable, key, lockType, token).also {\n"
             "                    " + CO_ONE_LINE_RELEASE + "\n"
             "                },\n")],
    # C1_write_release_without_finally: executeSetCacheFunction without finally: release in each catch (a cancellation
    # rethrown, another Exception as SET_CACHE_ERROR) and after a normal return. A1 is on, so no Throwable catch.
    "C1": [(CO_SET_TRY,
            "        try {\n"
            "            currentCoroutineContext().ensureActive()\n"
            "            setFunction(key, value, value.timeToLiveMillis)\n"
            "        } catch (e: CancellationException) {\n"
            "            " + CO_ONE_LINE_RELEASE + "\n"
            "            throw e\n"
            "        } catch (e: Exception) {\n"
            "            " + CO_ONE_LINE_RELEASE + "\n"
            "            throw ClientException(ErrorCode.SET_CACHE_ERROR, cause = e)\n"
            "        }\n"
            "        " + CO_ONE_LINE_RELEASE + "\n")],
    # C2_recheck_release_without_flag: try { get } catch (e: Throwable) { NC unLock; throw e }; if (hit) { NC unLock; return }.
    "C2": [(CO_RECHECK.replace("{release}", CO_RECHECK_RELEASE),
            CO_RECHECK_WITHOUT_FLAG.replace("{release1}", NC_UNLOCK.format(i="                    "))
            .replace("{release2}", NC_UNLOCK.format(i="                ")))],
    # C3_refresh_release_in_one_finally: the refresh block releases once, in one finally around the supplier and the
    # write; its supplier call and its write get no token.
    "C3": [(CO_REFRESH_TASK,
            "                try {\n"
            "                    val reqShieldData =\n"
            "                        buildReqShieldData(\n"
            "                            executeCallable(callable, key, null, null),\n"
            "                            timeToLiveMillis,\n"
            "                        )\n"
            "                    executeSetCacheFunction(reqShieldConfig.setCacheFunction, key, reqShieldData, lockType, null)\n"
            "                } finally {\n"
            "                    " + CO_ONE_LINE_RELEASE + "\n"
            "                }\n")],
    # K1_recheck_release_cancellable: the recheck's finally releases without withContext(NonCancellable) (111).
    "K1": [(CO_RECHECK_RELEASE, "                if (!cacheCreationRequired) {\n"
                                "                    reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                                "                }\n")],
    # K2_supplier_release_cancellable: executeCallable's release without withContext(NonCancellable) (246).
    "K2": [(CO_SUPPLIER_RELEASE, "            if (token != null && lockType != null) {\n"
                                 "                reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                                 "            }\n")],
    # K3_write_release_cancellable: executeSetCacheFunction's finally releases without withContext(NonCancellable) (227).
    "K3": [(CO_WRITE_RELEASE, "            if (token != null) {\n"
                              "                reqShieldConfig.keyLock.unLock(key, lockType, token)\n"
                              "            }\n")],
    # K4_launch_not_atomic: both launches (75, 138) without `start = CoroutineStart.ATOMIC`.
    "K4": [("        if (!onlyCreateCache && token == null) return\n\n        " + CO_LAUNCH,
            "        if (!onlyCreateCache && token == null) return\n\n        reqShieldConfig.scope.launch {\n"),
           ("            )\n        " + CO_LAUNCH, "            )\n        reqShieldConfig.scope.launch {\n")],
    # K5_supplier_catch_ioexception: executeCallable catches IOException only (243). The tool translates no catch of a
    # type outside the modeled kinds: the module is INCOMPLETE (DESIGN-E5 8 P3). The rethrow test 250 goes too:
    # an IOException is no CancellationException.
    "K5": [(CO_SUPPLIER_CATCH, CO_SUPPLIER_CATCH.replace("catch (e: Exception)", "catch (e: java.io.IOException)")),
           ("            if (e is CancellationException) throw e\n", "")],
    # K5b_supplier_catch_runtime: executeCallable catches RuntimeException only (243).
    "K5b": [(CO_SUPPLIER_CATCH, CO_SUPPLIER_CATCH.replace("catch (e: Exception)", "catch (e: RuntimeException)"))],
    # K6_write_release_outside_finally: executeSetCacheFunction releases after its try, not in finally.
    "K6": [("        } finally {\n            // Only the holder of a token has a lock to release.\n" + CO_WRITE_RELEASE + "        }\n",
            "        }\n"
            "        // Only the holder of a token has a lock to release.\n"
            "        if (token != null) {\n" + NC_UNLOCK.format(i="            ") +
            "        }\n")],
    # K7_get_wraps_cancel: executeGetCacheFunction without catch (e: CancellationException) (204): GET_CACHE_ERROR.
    "K7": [("        } catch (e: CancellationException) {\n            throw e\n        } catch (e: Exception) {\n"
            "            throw ClientException(ErrorCode.GET_CACHE_ERROR",
            "        } catch (e: Exception) {\n            throw ClientException(ErrorCode.GET_CACHE_ERROR")],
    # K8_supplier_wraps_cancel: executeCallable without `if (e is CancellationException) throw e` (250).
    "K8": [("            if (e is CancellationException) throw e\n", "")],
    # K9_poll_swallows_cancel: the polling catch takes Exception (172), and the cancellation catch (170) is gone.
    "K9": [(CO_POLL_CANCEL, "                } catch (e: Exception) {\n")],
    # K10_naive_fix_swallows_cancel: the core fix ported without the cancellation rethrow (fixed base only).
    "K10": [(CO_FIXED_REFRESH_LOCK, "                    reqShieldConfig.keyLock.tryLock(key, lockType)\n")],
    # KC1_poll_without_cancel_catch: no catch (e: CancellationException) at 170 (ClientException does not take it).
    "KC1": [(CO_POLL_CANCEL, "                } catch (e: ClientException) {\n")],
    # KC2_task_swallows_cancel: the refresh block swallows its own cancellation (83-84 deleted).
    "KC2": [("            } catch (e: CancellationException) {\n                throw e\n            } catch (e: Exception) {\n"
             "                log.error(\"[Req-Shield] failed to update",
             "            } catch (e: Exception) {\n                log.error(\"[Req-Shield] failed to update")],
    # The assumption toggles (DESIGN-E 4, UE6) change the sidecar only (client_sidecar).
    "A1_off": [], "A2_on": [], "A3_off": [], "A4_off": [], "A5_off": [], "A6_off": [],
}
# Where fixed-coroutine.patch changed the text a mutant edits: releaseQuietly. None: the mutant does not run on the base.
COROUTINE_UNIT_EDITS = {
    "original": {"K10": None},
    "fixed": {
        "M1": [(CO_FIXED_SUPPLIER_RELEASE, "")],
        "M6": [(CO_FIXED_SUPPLIER_RELEASE, CO_FIXED_SUPPLIER_RELEASE.replace("releaseQuietly(key, lockType, token,", "releaseQuietly(key, LockType.CREATE, token,"))],
        "C2": [(CO_RECHECK.replace("{release}", CO_FIXED_RECHECK_RELEASE),
                CO_RECHECK_WITHOUT_FLAG.replace("{release1}", "                    releaseQuietly(key, lockType, token, \"after the cache recheck\")\n")
                .replace("{release2}", "                releaseQuietly(key, lockType, token, \"after the cache recheck\")\n"))],
        "K1": [(CO_FIXED_RECHECK_RELEASE, "                if (!cacheCreationRequired) {\n" + quiet_inline(20, "after the cache recheck") + "                }\n")],
        "K2": [(CO_FIXED_SUPPLIER_RELEASE, "            if (token != null && lockType != null) {\n" + quiet_inline(16, "after the supplier failed") + "            }\n")],
    },
}

# The toggles: an `assume` block (its line and the indented source and reviewed lines under it) removed, so the
# assumption is off; or A2 added after A1's block, signed as the sidecar is (the fingerprint is the one `kv` computes).
CLIENT_ASSUME_OFF = {"A1_off": "A1", "A3_off": "A3", "A4_off": "A4", "A5_off": "A5", "A6_off": "A6"}
ASSUME_A2 = ("assume A2: lock-calls-return\n"
             "  source none \"mutant toggle A2_on\"\n"
             "  reviewed \"mutant toggle A2_on\" sha256 \"f3976b419809632a\"\n")


def assume_block(text, name):
    """The `assume NAME` block of a sidecar text; it must occur once."""
    found = re.findall(r"^assume %s:.*\n(?:  .*\n)*" % name, text, re.M)
    if len(found) != 1:
        raise ScriptError("the sidecar has %d 'assume %s' blocks (must be 1)" % (len(found), name))
    return found[0]


class Suite:
    """A set of units (KeyLocalLock variants, aspect modules, or the client module's bases), their mutants, and how a
    copy of a unit is made."""

    def __init__(self, units, edits, unit_edits, sidecar, copies, edited, client=False):
        self.units = units            # unit -> directory relative to the req-shield checkout
        self.edits = edits            # mutant -> edits
        self.unit_edits = unit_edits  # unit -> mutant -> edits that replace the shared ones (None: not on this unit)
        self.sidecar = sidecar        # unit -> sidecar file name
        self.copies = copies          # unit -> paths to copy, relative to the checkout (files or directories)
        self.edited = edited          # unit -> the file the edits apply to, relative to the checkout
        self.client = client          # a client module (DESIGN-E): bases, sidecar edits, the Properties rows

    def edits_for(self, unit, mutant):
        return self.unit_edits.get(unit, {}).get(mutant, self.edits[mutant])

    def runs(self, unit, mutant):
        """True if the mutant runs on the unit (a mutant of the fixed code only does not run on the original)."""
        return self.edits_for(unit, mutant) is not None


SUITES = {
    "keylocallock": Suite(
        VARIANT_DIRS, EDITS, VARIANT_EDITS, lambda v: "keylocallock.%s.kv" % v,
        # The support sources hold the library trusted funs, whose reviewed fingerprints `kv` checks (B6).
        lambda v: [os.path.join(VARIANT_DIRS[v], n) for n in ("KeyLock.kt", "KeyLocalLock.kt")] + [SUPPORT_DIR],
        lambda v: os.path.join(VARIANT_DIRS[v], "KeyLocalLock.kt")),
    "aspect": Suite(
        ASPECT_DIRS, ASPECT_EDITS, ASPECT_MODULE_EDITS, lambda m: "aspect.%s.kv" % m,
        lambda m: [ASPECT_DIRS[m]],
        lambda m: os.path.join(ASPECT_DIRS[m], ASPECT_FILES[m])),
    # The fixed base is a copy with --fixed-patch applied (spike/protocol2/fixed-core.patch), never req-shield itself.
    "client": Suite(
        {"original": "core", "fixed": "core"}, CLIENT_EDITS, CLIENT_UNIT_EDITS, lambda u: "reqshield.core.kv",
        lambda u: ["core/src/main/kotlin", SUPPORT_DIR], lambda u: CLIENT_FILE, client=True),
    # DESIGN-E5 S9: the coroutine variant; the fixed base is a copy with spike/protocol2c/fixed-coroutine.patch.
    "coroutine": Suite(
        {"original": "core-kotlin-coroutine", "fixed": "core-kotlin-coroutine"}, COROUTINE_EDITS, COROUTINE_UNIT_EDITS,
        lambda u: "reqshield.coroutine.kv", lambda u: ["core-kotlin-coroutine/src/main/kotlin", SUPPORT_DIR],
        lambda u: COROUTINE_FILE, client=True),
}

# `kv verify` exit codes (DESIGN-v0.md 8.3, Q7). 5 is PROVEN with --draft: only spec.py and aicode.py pass it.
VERDICTS = {0: "PROVEN", 1: "FAILED", 3: "INCOMPLETE", 4: "ERROR", 5: "PROVEN"}

# A FAILED action row ends with its sub-status in parentheses: property, invariant only, ... A reserve step (DESIGN-D.md
# 6.7) has a row like an action's: `step reserve OPERATION`.
ROW = re.compile(r"^  (?:action (\S+)|(stray action \S+|step reserve \S+))\s+\S+\s+(PROVEN|FAILED|UNSUPPORTED|ERROR)(?: \(([^()]+)\))?$")
OTHERS = re.compile(r"^  ((?:init|lemma \S+|probe) (?:PROVEN|FAILED|UNSUPPORTED|ERROR)(?: · |$))+")
# A generated obligation is named by what the tool generated (e.g. MI_OWN), without Silicon's reason in parentheses.
FINDING = re.compile(r"^      (?P<msg>[^:]+): (?:sidecar (?P<id>.+?) [\w./-]+\.kv:\d+:\d+|generated (?P<gen>[^()]+?)(?: \(.*\))?$|(?P<other>kotlin .+|no source range .+))")
# A sidecar error that `kv verify` prints to stderr.
SIDECAR_ERROR = re.compile(r": error\[([\w-]+)\]: ")
# One error of the property check (pass 2) of a FAILED action; after the prefix, the text of a finding.
PASS2 = "        pass 2 (property check): "


class ScriptError(Exception):
    pass


def copy_sources(suite, req_shield, root, unit):
    """Copies the unit's sources into ROOT, at their paths relative to the req-shield checkout (rule 2)."""
    shutil.rmtree(root, ignore_errors=True)
    for rel in suite.copies(unit):
        src, dst = os.path.join(req_shield, rel), os.path.join(root, rel)
        if os.path.isdir(src):
            shutil.copytree(src, dst)
        else:
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            shutil.copy(src, dst)


def kv_command(kv, command, root, classpath, kotlinc, out, sidecar):
    """The arguments of `KV COMMAND` on the copy ROOT, writing the Viper program to OUT."""
    return [kv, command, "--root", root, "--classpath", classpath, "--kotlinc", kotlinc, "--out", out, sidecar]


def make_root(suite, req_shield, out, unit, mutant, patch=None):
    root = os.path.join(out, "roots", "%s-%s" % (unit, mutant))
    copy_sources(suite, req_shield, root, unit)
    if suite.client and unit == "fixed":
        if not patch:
            raise ScriptError("the fixed base needs --fixed-patch")
        p = subprocess.run(["patch", "-p1", "-s", "-d", root, "-i", os.path.abspath(patch)], capture_output=True, text=True)
        if p.returncode != 0:
            raise ScriptError("fixed base: the patch does not apply:\n%s%s" % (p.stdout, p.stderr))
    path = os.path.join(root, suite.edited(unit))
    with open(path) as f:
        text = f.read()
    for old, new in suite.edits_for(unit, mutant):
        n = text.count(old)
        if n != 1:
            raise ScriptError("%s %s: edit matches %d times (must be 1): %r" % (unit, mutant, n, old))
        text = text.replace(old, new)
    with open(path, "w") as f:
        f.write(text)
    return root


def finding_id(line):
    """The obligation ID of a finding line, or None if the line is no finding."""
    f = FINDING.match(line)
    return f and (f.group("id") or f.group("gen") or f.group("other"))


def parse_report(text):
    """The action rows and, per row, the verdict and the set of failing obligation IDs (pass 1); the other rows'
    verdicts; and per action row with a sub-status, the sub-status and the obligation IDs of its property check."""
    rows, checks, current = {}, {}, None
    others = []
    for line in text.splitlines():
        m = ROW.match(line)
        if m:
            current = m.group(1) or m.group(2)
            rows[current] = (m.group(3), set())
            if m.group(4):
                checks[current] = (m.group(4), set())
            continue
        if OTHERS.match(line):
            others += [p.rsplit(" ", 1) for p in line.strip().split(" · ")]
            current = None
            continue
        if current and line.startswith("      ") and not line.startswith("       "):
            i = finding_id(line)
            if not i:
                if rows[current][0] == "UNSUPPORTED":
                    continue
                raise ScriptError("cannot read the finding line: %r" % line)
            rows[current][1].add(i)
            continue
        if current in checks and line.startswith(PASS2):
            i = finding_id("      " + line[len(PASS2):])
            if not i:
                raise ScriptError("cannot read the property check line: %r" % line)
            checks[current][1].add(i)
            continue
        if not line.startswith("      "):
            current = None
    return rows, others, checks


def client_sidecar(args, suite, unit, mutant):
    """The client sidecar of one run (DESIGN-E E4): the signed sidecar with the toggle's edits. Its `hole loop` names
    the loop by its function (DESIGN-E 12.5), so a Kotlin edit above the loop needs no sidecar edit."""
    with open(os.path.join(args.specs, suite.sidecar(unit))) as f:
        text = f.read()
    if mutant in CLIENT_ASSUME_OFF:
        text = text.replace(assume_block(text, CLIENT_ASSUME_OFF[mutant]), "")
    elif mutant == "A2_on":
        a1 = assume_block(text, "A1")
        text = text.replace(a1, a1 + ASSUME_A2)
    path = os.path.join(args.out, "sidecars", "%s-%s.kv" % (unit, mutant))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)
    return path


# The client report (DESIGN-E 6.7): one row per property ID after `Properties`.
PROPERTY = re.compile(r"^  (\S+)\s+(PROVEN|FAILED)  ")


def parse_client_report(text):
    """The failing property IDs of a client report, or None if it has no Properties rows (an ERROR run)."""
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("Properties")), None)
    if start is None:
        return None
    failed = set()
    for line in lines[start + 1:]:
        m = PROPERTY.match(line)
        if not m:
            break
        if m.group(2) == "FAILED":
            failed.add(m.group(1))
    return failed


def run_one(args, suite, variant, mutant):
    root = make_root(suite, args.req_shield, args.out, variant, mutant, args.fixed_patch)
    vpr = os.path.join(args.out, "%s-%s.vpr" % (variant, mutant))
    sidecar = client_sidecar(args, suite, variant, mutant) if suite.client else os.path.join(args.specs, suite.sidecar(variant))
    command = kv_command(args.kv, "verify", root, args.classpath, args.kotlinc, vpr, sidecar)
    start = time.time()
    try:
        p = subprocess.run(command, capture_output=True, text=True, timeout=args.timeout)
    except subprocess.TimeoutExpired:
        raise ScriptError("%s %s: kv verify did not finish in %d s" % (variant, mutant, args.timeout))
    seconds = time.time() - start
    with open(os.path.join(args.out, "%s-%s.report" % (variant, mutant)), "w") as f:
        f.write(p.stdout + p.stderr)
    if p.returncode == 4 and "compilation failed" in p.stderr:
        raise ScriptError("%s %s: the mutant does not compile (rule 3):\n%s" % (variant, mutant, p.stderr[-2000:]))
    if p.returncode == 2:
        raise ScriptError("%s %s: kv verify usage error:\n%s" % (variant, mutant, p.stderr))
    verdict = VERDICTS.get(p.returncode, "exit %d" % p.returncode)
    # The report's module line.
    first = next((line for line in p.stdout.splitlines() if "module: " in line), "")
    if p.stdout and "module: %s" % verdict not in first:
        raise ScriptError("%s %s: exit code says %s, the report says %r" % (variant, mutant, verdict, first))
    errors = set(SIDECAR_ERROR.findall(p.stderr))
    if suite.client:
        props = parse_client_report(p.stdout)
        return {"variant": variant, "mutant": mutant, "verdict": verdict, "failed": {"properties": props or set()} if props else {},
                "other": [] if props is not None else ["no Properties rows"], "errors": errors, "checks": {}, "seconds": seconds}
    rows, others, checks = parse_report(p.stdout)
    failed = {name: ids for name, (v, ids) in rows.items() if v == "FAILED"}
    not_proven = [name for name, (v, _) in rows.items() if v not in ("PROVEN", "FAILED")]
    not_proven += [" ".join(o) for o in others if o[-1] != "PROVEN"]
    return {"variant": variant, "mutant": mutant, "verdict": verdict, "failed": failed, "other": not_proven,
            "errors": errors,
            "checks": {name: c for name, c in checks.items() if name in failed}, "seconds": seconds}


def read_expected(path, suite):
    """Rows `unit  mutant  verdict  action  obligations`, columns separated by two or more spaces. A client suite row
    has no action column: `base  mutant  verdict  properties` (its failing properties)."""
    out = {}
    with open(path) as f:
        for n, line in enumerate(f, 1):
            line = line.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            # A row may end with a comment after two spaces and '#'.
            line = line.split("  #")[0]
            cols = re.split(r"\s{2,}", line.strip())
            if suite.client and len(cols) == 4:
                cols = cols[:3] + ["properties"] + cols[3:]
            if len(cols) != 5:
                raise ScriptError("%s:%d: expected %d columns, found %d: %r" % (path, n, 4 if suite.client else 5, len(cols), line))
            variant, mutant, verdict, action, obligations = cols
            if variant not in suite.units or mutant not in suite.edits:
                raise ScriptError("%s:%d: unknown variant or mutant: %r" % (path, n, line))
            if not suite.runs(variant, mutant):
                raise ScriptError("%s:%d: %s does not run on %s: %r" % (path, n, mutant, variant, line))
            ids = set() if obligations == "-" else {o.strip() for o in obligations.split(";")}
            if verdict == "ERROR" and not ids:
                raise ScriptError("%s:%d: an ERROR row names its sidecar error codes: %r" % (path, n, line))
            out[(variant, mutant)] = (verdict, None if action == "-" else action, ids)
    return out


def check(result, expected):
    """The differences between a run and its expected row, as text; empty if it matches."""
    verdict, action, ids = expected
    problems = []
    if result["verdict"] != verdict:
        problems.append("verdict %s, expected %s" % (result["verdict"], verdict))
    if verdict == "FAILED":
        want = {action: ids}
        if result["failed"] != want:
            problems.append("FAILED rows %s, expected %s" % (fmt(result["failed"]), fmt(want)))
    if verdict == "ERROR" and result["errors"] != ids:
        problems.append("sidecar errors {%s}, expected {%s}" % (", ".join(sorted(result["errors"])), ", ".join(sorted(ids))))
    # An expected INCOMPLETE (a client mutant the tool does not translate, by design) has no Properties rows.
    if result["other"] and verdict != "INCOMPLETE":
        problems.append("rows that are neither PROVEN nor FAILED: %s" % ", ".join(result["other"]))
    return problems


def fmt(failed, checks=None):
    """`action {obligations}` per FAILED action; with CHECKS, each followed by `(sub-status)` and its pass-2 IDs."""
    def check(a):
        if not checks or a not in checks:
            return ""
        sub, ids = checks[a]
        return " (%s%s)" % (sub, "; pass 2 {%s}" % ", ".join(sorted(ids)) if ids else "")
    return "; ".join("%s {%s}%s" % (a, ", ".join(sorted(ids)), check(a)) for a, ids in sorted(failed.items())) or "none"


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--suite", choices=sorted(SUITES), default="keylocallock")
    for name in ("--req-shield", "--out"):
        ap.add_argument(name, required=True)
    for name in ("--kv", "--classpath", "--kotlinc", "--specs", "--expected"):
        ap.add_argument(name)
    ap.add_argument("--roots-only", action="store_true", help="write the mutant copies and list them; run nothing")
    ap.add_argument("--jobs", type=int, default=2)
    ap.add_argument("--timeout", type=int, default=900, help="seconds per kv verify run")
    ap.add_argument("--only", help="comma-separated mutant names")
    ap.add_argument("--fixed-patch", help="the client suite's fixed base: this patch applied to a copy (-p1)")
    args = ap.parse_args()
    suite = SUITES[args.suite]
    try:
        only = set(args.only.split(",")) if args.only else None
        if only and not only <= set(suite.edits):
            raise ScriptError("unknown mutant(s): %s" % sorted(only - set(suite.edits)))
        if args.roots_only:
            for u in suite.units:
                for m in suite.edits:
                    if (only is None or m in only) and suite.runs(u, m):
                        print(u, m, make_root(suite, args.req_shield, args.out, u, m, args.fixed_patch))
            return 0
        absent = [n for n in ("kv", "classpath", "kotlinc", "specs", "expected") if getattr(args, n) is None]
        if absent:
            raise ScriptError("a verify run needs %s" % ", ".join("--" + n for n in absent))
        expected = read_expected(args.expected, suite)
        work = [k for k in expected if only is None or k[1] in only]
        missing = [(v, m) for v in suite.units for m in suite.edits
                   if (v, m) not in expected and (only is None or m in only) and suite.runs(v, m)]
        if missing:
            raise ScriptError("no expected row for %s" % missing)
        os.makedirs(args.out, exist_ok=True)
        start = time.time()
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs) as pool:
            results = list(pool.map(lambda k: run_one(args, suite, *k), work))
    except ScriptError as e:
        print("mutants.py: script error: %s" % e, file=sys.stderr)
        return 2
    bad = 0
    unit = {"keylocallock": "variant", "client": "base", "coroutine": "base"}.get(args.suite, "module")
    print("%-10s %-9s %-8s %-6s %s" % (unit, "mutant", "verdict", "time", "failing obligations"))
    for r in results:
        problems = check(r, expected[(r["variant"], r["mutant"])])
        bad += bool(problems)
        findings = "error {%s}" % ", ".join(sorted(r["errors"])) if r["errors"] else fmt(r["failed"], r["checks"])
        print("%-10s %-9s %-8s %5.1fs %s%s" % (r["variant"], r["mutant"], r["verdict"], r["seconds"], findings,
                                              "" if not problems else "   MISMATCH: " + "; ".join(problems)))
    print("%d run(s), %d mismatch(es), %.1f s wall clock; reports and Viper files in %s" % (len(results), bad, time.time() - start, args.out))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
