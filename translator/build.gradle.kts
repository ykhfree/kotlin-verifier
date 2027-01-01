// Translator v0 for the Kotlin-subset verifier (DESIGN-v0.md).
// The `kv` CLI runs the K2 compiler in-process with this project's FIR plugin.
// The compiler plugin API is unstable, so every Kotlin artifact here is pinned to one compiler version.

plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories {
    mavenCentral()
}

val kotlinCompilerVersion = "2.4.21"

// req-shield checkout that holds the KeyLocalLock sources. Read only. The default is a worktree pinned at 2e792d2,
// the commit every test, gate and measurement was made on; the working branch moves on (PROTOCOL2.md 7).
val reqShieldDir = providers.gradleProperty("reqShieldDir").getOrElse("/Users/ykhfree/IdeaProjects/req-shield-verifier-pin")

// Test fixtures taken from the req-shield experiments: hand Viper models, pilot drafts, spec snapshots and AI-written
// KeyLocalLock copies. NOTICE.md there names their origin and license.
val fixtureDir = layout.projectDirectory.dir("src/test/fixtures/req-shield")

// Compile classpath of req-shield's core, core-kotlin-coroutine and core-reactor modules, with the versions from
// req-shield's libs.versions.toml. KeyLocalLock needs nothing else.
val reqShieldClasspath: Configuration by configurations.creating

// Compile classpath of req-shield's three Spring aspect modules (DESIGN-B.md): core-spring, core-spring-webflux and
// core-spring-webflux-kotlin-coroutine. One classpath serves all three; their ReqShield packages differ.
val aspectClasspath: Configuration by configurations.creating

dependencies {
    // The plugin part compiles against the compiler API and does not bundle it.
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinCompilerVersion")
    // The kv CLI runs that compiler in-process, so the CLI needs it at run time.
    runtimeOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinCompilerVersion")

    testImplementation(kotlin("test"))
    // The FIR shape fixtures of DESIGN-E 6.10 E0 read FIR in tests; the runtime already has the compiler.
    testCompileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinCompilerVersion")

    reqShieldClasspath("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
    reqShieldClasspath("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.1")
    reqShieldClasspath("org.slf4j:slf4j-api:1.7.36")
    reqShieldClasspath("io.projectreactor:reactor-core:3.7.19")
    reqShieldClasspath(files("$reqShieldDir/support/build/libs/support-1.0.0.jar"))

    // DESIGN-B.md 6.2 rule 4: the jars the three Spring aspect modules compile against, from the Gradle cache.
    // The ReqShield classes come from the jars req-shield built from the same commit (build/libs), as the support jar.
    for (coordinates in listOf(
        "org.jetbrains.kotlin:kotlin-stdlib:2.0.21",
        "org.jetbrains:annotations:13.0",
        "org.springframework:spring-context:6.2.19",
        "org.springframework:spring-aop:6.2.19",
        "org.springframework:spring-beans:6.2.19",
        "org.springframework:spring-core:6.2.19",
        "org.springframework:spring-expression:6.2.19",
        "org.springframework:spring-jcl:6.2.19",
        "org.aspectj:aspectjweaver:1.9.25.1",
        "org.slf4j:slf4j-api:1.7.36",
        "io.projectreactor:reactor-core:3.7.19",
        "org.reactivestreams:reactive-streams:1.0.4",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.1",
        "org.jetbrains.kotlinx:kotlinx-coroutines-reactor:1.8.1",
        "org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.8.1",
    )) {
        aspectClasspath(coordinates) { isTransitive = false }
    }
    aspectClasspath(
        files(
            "$reqShieldDir/support/build/libs/support-1.0.0.jar",
            "$reqShieldDir/core/build/libs/core-1.0.0.jar",
            "$reqShieldDir/core-reactor/build/libs/core-reactor-1.0.0.jar",
            "$reqShieldDir/core-kotlin-coroutine/build/libs/core-kotlin-coroutine-1.0.0.jar",
        ),
    )
}

application {
    applicationName = "kv"
    mainClass.set("kv.cli.MainKt")
}

// The kv version in the report's Tools line is the git commit. It is in the jar only, so a commit does not make the
// tests, which run from the class directories, out of date.
val commit =
    providers.exec {
        commandLine("git", "describe", "--always", "--dirty")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }
tasks.jar { manifest { attributes("Implementation-Version" to commit) } }

// req-shield's library modules compile with these flags.
val reqShieldKotlincArgs = "-language-version 2.0 -api-version 2.0 -jvm-target 17 -Xjsr305=strict"

tasks.test {
    useJUnitPlatform()
    systemProperty("kv.reqShieldDir", reqShieldDir)
    systemProperty("kv.reqShieldClasspath", reqShieldClasspath.asPath)
    systemProperty("kv.reqShieldKotlincArgs", reqShieldKotlincArgs)
    systemProperty("kv.aspectClasspath", aspectClasspath.asPath)
    systemProperty("kv.specDir", rootProject.layout.projectDirectory.dir("../specs").asFile.absolutePath)
    // A system property names only the path. Without this, a change of a spec leaves the tests up to date.
    inputs.dir(rootProject.layout.projectDirectory.dir("../specs")).withPathSensitivity(PathSensitivity.RELATIVE)
    // The DESIGN-C pilot: the reference snapshot (packet/sources.json, tools/snapshot.py) and the drafts (frozen-final).
    systemProperty("kv.pilotDir", fixtureDir.dir("pilot-c").asFile.absolutePath)
    // The M5 gate (vpr_normalize.py) and the hand-written target models.
    systemProperty("kv.spikeDir", fixtureDir.dir("spike").asFile.absolutePath)
    // The req-shield fixtures that are not under pilot-c or spike (specdraft, aicode, AI-CODE-4.1.md).
    systemProperty("kv.fixtureDir", fixtureDir.asFile.absolutePath)
    // The M8 mutant script (scripts/mutants.py), tested with a fake kv.
    systemProperty("kv.scriptsDir", layout.projectDirectory.dir("scripts").asFile.absolutePath)
    // The Kotlin compiler's own classpath: the sandbox compile.sh of scripts/aicode.py runs it as a plain kotlinc.
    systemProperty("kv.compilerClasspath", configurations.runtimeClasspath.get().asPath)
}

// `./gradlew discoverReqShield`, `resolveReqShield`, `lowerReqShield`, `emitReqShield` and `verifyReqShield`: run
// `kv discover`, `kv resolve`, `kv lower`, `kv emit` and `kv verify` on the three KeyLocalLock variants (verify needs
// Silicon: VIPER_HOME or the default install). The sidecar specs live in ../specs/reqshield.
val discoverReqShield by tasks.registering {
    group = "kv"
    description = "Lists the ConcurrentHashMap.compute sites of the three req-shield KeyLocalLock variants."
}
val resolveReqShield by tasks.registering {
    group = "kv"
    description = "Binds the names of the three KeyLocalLock sidecars to FIR symbols."
}
val lowerReqShield by tasks.registering {
    group = "kv"
    description = "Prints the KVIR of the three KeyLocalLock variants and checks W1-W14."
}
val emitReqShield by tasks.registering {
    group = "kv"
    description = "Writes the Viper programs of the three KeyLocalLock variants to build/kv/."
}
val verifyReqShield by tasks.registering {
    group = "kv"
    description = "Verifies the three KeyLocalLock variants with Silicon and prints the reports."
}

/**
 * Runs the kv CLI with [args]: the command first, then its arguments after the compile classpath [cp] (default: the
 * KeyLocalLock one) and the req-shield flags.
 */
fun JavaExec.kv(
    vararg args: String,
    cp: Configuration = reqShieldClasspath,
) {
    group = "kv"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("kv.cli.MainKt")
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(args[0], "--classpath", cp.asPath, "--kotlinc", reqShieldKotlincArgs) + args.drop(1)
        },
    )
}

for ((variant, dir) in listOf(
    "Coroutine" to "core-kotlin-coroutine/src/main/kotlin/com/linecorp/cse/reqshield/kotlin/coroutine",
    "Core" to "core/src/main/kotlin/com/linecorp/cse/reqshield",
    "Reactor" to "core-reactor/src/main/kotlin/com/linecorp/cse/reqshield/reactor",
)) {
    val sidecar = layout.projectDirectory.file("../specs/reqshield/keylocallock.${variant.lowercase()}.kv").asFile.path
    val discover = tasks.register<JavaExec>("discover$variant") { kv("discover", "$reqShieldDir/$dir/KeyLock.kt", "$reqShieldDir/$dir/KeyLocalLock.kt") }
    val resolve = tasks.register<JavaExec>("resolve$variant") { kv("resolve", "--root", reqShieldDir, sidecar) }
    val lower = tasks.register<JavaExec>("lower$variant") { kv("lower", "--root", reqShieldDir, sidecar) }
    val vpr = layout.buildDirectory.file("kv/keylocallock.${variant.lowercase()}.vpr").get().asFile.path
    val emit = tasks.register<JavaExec>("emit$variant") { kv("emit", "--root", reqShieldDir, "--out", vpr, sidecar) }
    val verify = tasks.register<JavaExec>("verify$variant") { kv("verify", "--root", reqShieldDir, "--out", vpr, sidecar) }
    discoverReqShield { dependsOn(discover) }
    resolveReqShield { dependsOn(resolve) }
    lowerReqShield { dependsOn(lower) }
    emitReqShield { dependsOn(emit) }
    verifyReqShield { dependsOn(verify) }
}

// `./gradlew discoverAspect`, `resolveAspect`, `lowerAspect`, `emitAspect` and `verifyAspect`: run `kv discover`,
// `kv resolve`, `kv lower`, `kv emit` and `kv verify` on the three req-shield Spring aspect modules (DESIGN-B.md 8,
// B0-B3; verify needs Silicon). Each module also has its own tasks, e.g. `discoverAspectCoreSpring`. emit and verify
// write build/kv/aspect.{core-spring,webflux,coroutine}.vpr.
// The sidecars are ../specs/reqshield/aspect.{core-spring,webflux,coroutine}.kv.
val discoverAspect by tasks.registering {
    group = "kv"
    description = "Lists the ConcurrentHashMap action calls of the three req-shield Spring aspect modules."
}
val resolveAspect by tasks.registering {
    group = "kv"
    description = "Binds the names of the three Spring aspect sidecars to FIR symbols."
}
val lowerAspect by tasks.registering {
    group = "kv"
    description = "Prints the KVIR of the three Spring aspect modules and checks W1-W16."
}
val emitAspect by tasks.registering {
    group = "kv"
    description = "Writes the Viper programs of the three Spring aspect modules to build/kv/."
}
val verifyAspect by tasks.registering {
    group = "kv"
    description = "Verifies the three Spring aspect modules with Silicon and prints the reports."
}

for ((module, dir, spec) in listOf(
    Triple("CoreSpring", "core-spring", "core-spring"),
    Triple("Webflux", "core-spring-webflux", "webflux"),
    Triple("Coroutine", "core-spring-webflux-kotlin-coroutine", "coroutine"),
)) {
    val sidecar = layout.projectDirectory.file("../specs/reqshield/aspect.$spec.kv").asFile.path
    val discover = tasks.register<JavaExec>("discoverAspect$module") { kv("discover", "$reqShieldDir/$dir/src/main/kotlin", cp = aspectClasspath) }
    val resolve = tasks.register<JavaExec>("resolveAspect$module") { kv("resolve", "--root", reqShieldDir, sidecar, cp = aspectClasspath) }
    val lower = tasks.register<JavaExec>("lowerAspect$module") { kv("lower", "--root", reqShieldDir, sidecar, cp = aspectClasspath) }
    val vpr = layout.buildDirectory.file("kv/aspect.$spec.vpr").get().asFile.path
    val emit = tasks.register<JavaExec>("emitAspect$module") { kv("emit", "--root", reqShieldDir, "--out", vpr, sidecar, cp = aspectClasspath) }
    val verify = tasks.register<JavaExec>("verifyAspect$module") { kv("verify", "--root", reqShieldDir, "--out", vpr, sidecar, cp = aspectClasspath) }
    discoverAspect { dependsOn(discover) }
    resolveAspect { dependsOn(resolve) }
    lowerAspect { dependsOn(lower) }
    emitAspect { dependsOn(emit) }
    verifyAspect { dependsOn(verify) }
}

// `./gradlew discoverClient`: DESIGN-E 6.10 E0. `kv discover --client` on req-shield's core module: the client module
// candidates (ReqShield), their entries and their tasks. The core module compiles with the KeyLocalLock classpath.
val discoverClient by tasks.registering(JavaExec::class) {
    description = "Lists the client module candidates of req-shield's core module (DESIGN-E)."
    kv("discover", "--client", "$reqShieldDir/core/src/main/kotlin")
}

// `./gradlew resolveClient`: DESIGN-E 6.10 E1. `kv resolve` on the core sidecar ../specs/reqshield/reqshield.core.kv
// (signed 2026-10-27, DESIGN-E 2.5).
val resolveClient by tasks.registering(JavaExec::class) {
    description = "Binds the names of the ReqShield core sidecar to FIR symbols (DESIGN-E)."
    kv("resolve", "--root", reqShieldDir, layout.projectDirectory.file("../specs/reqshield/reqshield.core.kv").asFile.path)
}

// `./gradlew lowerClient`: DESIGN-E 6.10 E2. `kv lower` on the same sidecar: the KVIR of the entry, its two
// tasks and the ledger, checked against W1-W22.
val lowerClient by tasks.registering(JavaExec::class) {
    description = "Prints the KVIR of the ReqShield core sidecar and checks W1-W22 (DESIGN-E)."
    kv("lower", "--root", reqShieldDir, layout.projectDirectory.file("../specs/reqshield/reqshield.core.kv").asFile.path)
}

// `./gradlew discoverClientCoroutine`, `resolveClientCoroutine`, `lowerClientCoroutine` and `verifyClientCoroutine`:
// DESIGN-E5 6.2 S7. The same for req-shield's core-kotlin-coroutine module and its sidecar
// ../specs/reqshield/reqshield.coroutine.kv (signed 2026-10-30, DESIGN-E 13.1). verify writes
// build/kv/reqshield.coroutine.vpr (needs Silicon); like `kv verify` it exits 1 on FAILED, which the pinned code is
// (DESIGN-E5 8 P1), so the task fails until req-shield has the fix.
val coroutineClientSidecar = layout.projectDirectory.file("../specs/reqshield/reqshield.coroutine.kv").asFile.path
val discoverClientCoroutine by tasks.registering(JavaExec::class) {
    description = "Lists the client module candidates of req-shield's core-kotlin-coroutine module (DESIGN-E5)."
    kv("discover", "--client", "$reqShieldDir/core-kotlin-coroutine/src/main/kotlin")
}
val resolveClientCoroutine by tasks.registering(JavaExec::class) {
    description = "Binds the names of the coroutine ReqShield sidecar to FIR symbols (DESIGN-E5)."
    kv("resolve", "--root", reqShieldDir, coroutineClientSidecar)
}
val lowerClientCoroutine by tasks.registering(JavaExec::class) {
    description = "Prints the KVIR of the coroutine ReqShield sidecar and checks W1-W22 (DESIGN-E5)."
    kv("lower", "--root", reqShieldDir, coroutineClientSidecar)
}
val verifyClientCoroutine by tasks.registering(JavaExec::class) {
    description = "Verifies the coroutine ReqShield with Silicon and prints the client report (DESIGN-E5)."
    kv("verify", "--root", reqShieldDir, "--out", layout.buildDirectory.file("kv/reqshield.coroutine.vpr").get().asFile.path, coroutineClientSidecar)
}

// `./gradlew mutantsReqShield`: M8 (DESIGN-v0.md 6 and 7). Applies the Kotlin mutants to temp copies of the three
// KeyLocalLock variants, runs the installed `kv verify` on each, and checks the verdicts and failing obligations
// against scripts/mutants-expected.txt. Needs python3 and Silicon. It takes about a minute, so `test` does not run it.
// Options: -PmutantJobs=N (parallel runs, default 3), -PmutantOnly=SB1,SB2 (a subset).
val mutantsReqShield by tasks.registering(Exec::class) {
    group = "kv"
    description = "Runs the M8 Kotlin mutant script on the three KeyLocalLock variants."
    dependsOn(tasks.installDist)
    executable = "python3"
    val kv = layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path
    val out = layout.buildDirectory.dir("kv/mutants").get().asFile.path
    val specs = layout.projectDirectory.dir("../specs/reqshield").asFile.path
    val jobs = providers.gradleProperty("mutantJobs").getOrElse("3")
    val only = providers.gradleProperty("mutantOnly").orNull
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-I", "scripts/mutants.py", "--kv", kv, "--req-shield", reqShieldDir, "--classpath", reqShieldClasspath.asPath,
                "--kotlinc", reqShieldKotlincArgs, "--specs", specs, "--expected", "scripts/mutants-expected.txt", "--out", out,
                "--jobs", jobs,
            ) + (only?.let { listOf("--only", it) } ?: emptyList())
        },
    )
}

// `./gradlew mutantsAspect`: B4 (DESIGN-B.md 7.2 and 8). The same script with `--suite aspect`: the Kotlin mutants
// M1-M7, R1 and R2 on temp copies of the three Spring aspect modules, checked against
// scripts/aspect-mutants-expected.txt. Needs python3 and Silicon. Options: -PmutantJobs=N, -PmutantOnly=M1,M2.
val mutantsAspect by tasks.registering(Exec::class) {
    group = "kv"
    description = "Runs the B4 Kotlin mutant script on the three Spring aspect modules."
    dependsOn(tasks.installDist)
    executable = "python3"
    val kv = layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path
    val out = layout.buildDirectory.dir("kv/aspect-mutants").get().asFile.path
    val specs = layout.projectDirectory.dir("../specs/reqshield").asFile.path
    val jobs = providers.gradleProperty("mutantJobs").getOrElse("3")
    val only = providers.gradleProperty("mutantOnly").orNull
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-I", "scripts/mutants.py", "--suite", "aspect", "--kv", kv, "--req-shield", reqShieldDir, "--classpath", aspectClasspath.asPath,
                "--kotlinc", reqShieldKotlincArgs, "--specs", specs, "--expected", "scripts/aspect-mutants-expected.txt", "--out", out,
                "--jobs", jobs,
            ) + (only?.let { listOf("--only", it) } ?: emptyList())
        },
    )
}

// `./gradlew mutantsClient`: DESIGN-E E4. The same script with `--suite client`: the Kotlin mutants M1-M12, the controls
// C1-C3 and the assumption toggles of src/test/fixtures/req-shield/spike/protocol2/mutants.py on req-shield core ReqShield, on the original code and
// on a copy with src/test/fixtures/req-shield/spike/protocol2/fixed-core.patch, checked against scripts/client-mutants-expected.txt (the full failing
// sets of src/test/fixtures/req-shield/spike/protocol2/expected-verdicts.txt). Needs python3, patch and Silicon. Options: -PmutantJobs=N, -PmutantOnly=M1,C2.
val mutantsClient by tasks.registering(Exec::class) {
    group = "kv"
    description = "Runs the E4 Kotlin mutant script on the client module ReqShield (original and fixed)."
    dependsOn(tasks.installDist)
    executable = "python3"
    val kv = layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path
    val out = layout.buildDirectory.dir("kv/client-mutants").get().asFile.path
    val specs = layout.projectDirectory.dir("../specs/reqshield").asFile.path
    val patch = fixtureDir.file("spike/protocol2/fixed-core.patch").asFile.path
    val jobs = providers.gradleProperty("mutantJobs").getOrElse("2")
    val only = providers.gradleProperty("mutantOnly").orNull
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-I", "scripts/mutants.py", "--suite", "client", "--kv", kv, "--req-shield", reqShieldDir, "--classpath", reqShieldClasspath.asPath,
                "--kotlinc", reqShieldKotlincArgs, "--specs", specs, "--expected", "scripts/client-mutants-expected.txt", "--out", out,
                "--jobs", jobs, "--fixed-patch", patch,
            ) + (only?.let { listOf("--only", it) } ?: emptyList())
        },
    )
}

// `./gradlew mutantsCoroutine`: DESIGN-E5 6.2 S9. The same script with `--suite coroutine`: the Kotlin mutants, controls
// and assumption toggles of src/test/fixtures/req-shield/spike/protocol2c/tools/mutants_c.py on req-shield core-kotlin-coroutine ReqShield, on the
// original code and on a copy with src/test/fixtures/req-shield/spike/protocol2c/fixed-coroutine.patch, checked against
// scripts/coroutine-mutants-expected.txt (the full failing sets of src/test/fixtures/req-shield/spike/protocol2c/verdicts.txt). Needs python3, patch
// and Silicon. Options: -PmutantJobs=N, -PmutantOnly=M1,K4.
val mutantsCoroutine by tasks.registering(Exec::class) {
    group = "kv"
    description = "Runs the E5 Kotlin mutant script on the coroutine client module ReqShield (original and fixed)."
    dependsOn(tasks.installDist)
    executable = "python3"
    val kv = layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path
    val out = layout.buildDirectory.dir("kv/coroutine-mutants").get().asFile.path
    val specs = layout.projectDirectory.dir("../specs/reqshield").asFile.path
    val patch = fixtureDir.file("spike/protocol2c/fixed-coroutine.patch").asFile.path
    val jobs = providers.gradleProperty("mutantJobs").getOrElse("2")
    val only = providers.gradleProperty("mutantOnly").orNull
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-I", "scripts/mutants.py", "--suite", "coroutine", "--kv", kv, "--req-shield", reqShieldDir, "--classpath", reqShieldClasspath.asPath,
                "--kotlinc", reqShieldKotlincArgs, "--specs", specs, "--expected", "scripts/coroutine-mutants-expected.txt", "--out", out,
                "--jobs", jobs, "--fixed-patch", patch,
            ) + (only?.let { listOf("--only", it) } ?: emptyList())
        },
    )
}

// `./gradlew mechanicalMutants`: the mechanical mutation measurement of MUTATION.md. scripts/mechanical.py lists the
// mutation sites of the six modules with `kv mutation-sites`, applies each to a temp copy, runs `kv emit`, and runs
// `kv verify` (Silicon, with its budget) once per normalized model hash. It writes results.jsonl, summary.md and
// judge/ to build/kv/mutation-results (-PmutantResults=DIR); the copies, models and reports go to build/kv/mechanical. Needs python3 and Silicon.
// Options: -PmutantJobs=N (parallel runs, default 3), -PmutantModules=keylocallock.core,aspect.webflux (a subset),
// -PmutantResults=DIR (another results directory, relative to this project, e.g. for a re-measurement).
val mechanicalMutants by tasks.registering(Exec::class) {
    group = "kv"
    description = "Runs the MUTATION.md mechanical mutation measurement on the six req-shield modules."
    dependsOn(tasks.installDist)
    executable = "python3"
    val kv = layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path
    val work = layout.buildDirectory.dir("kv/mechanical").get().asFile.path
    val results = layout.projectDirectory.dir(providers.gradleProperty("mutantResults").getOrElse(layout.buildDirectory.dir("kv/mutation-results").get().asFile.path)).asFile.path
    val specs = layout.projectDirectory.dir("../specs/reqshield").asFile.path
    val normalizer = fixtureDir.file("spike/vpr_normalize.py").asFile.path
    val jobs = providers.gradleProperty("mutantJobs").getOrElse("3")
    val modules = providers.gradleProperty("mutantModules").orNull
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-I", "scripts/mechanical.py", "--kv", kv, "--req-shield", reqShieldDir, "--classpath", reqShieldClasspath.asPath,
                "--aspect-classpath", aspectClasspath.asPath, "--kotlinc", reqShieldKotlincArgs, "--specs", specs, "--normalizer", normalizer,
                "--work", work, "--results", results, "--jobs", jobs,
            ) + (modules?.let { listOf("--modules", it) } ?: emptyList())
        },
    )
}

// `./gradlew aicodeEnv`: the AI-written-code measurement of AI-CODE.md. Writes build/kv/aicode-env.json, which
// scripts/aicode.py reads (and scripts/spec.py, DESIGN-C.md C5, when it creates a run): the installed kv, the req-shield checkout, the KeyLocalLock compile classpath and flags, the
// compiler's own classpath (for the sandbox compile.sh), the specs, the AI-CODE.md 4.1 excerpt, the results directory (-PaicodeResults=DIR) and
// the work directory for sandboxes and copies (-PaicodeWork=DIR, default build/kv/aicode-work).
val aicodeEnv by tasks.registering {
    group = "kv"
    description = "Writes build/kv/aicode-env.json for scripts/aicode.py (AI-CODE.md) and scripts/spec.py (DESIGN-C.md)."
    dependsOn(tasks.installDist)
    val env = layout.buildDirectory.file("kv/aicode-env.json")
    val work = providers.gradleProperty("aicodeWork").getOrElse(layout.buildDirectory.dir("kv/aicode-work").get().asFile.path)
    outputs.upToDateWhen { false }
    doLast {
        val values =
            mapOf(
                "kv" to layout.buildDirectory.file("install/kv/bin/kv").get().asFile.path,
                "kvInstall" to layout.buildDirectory.dir("install/kv").get().asFile.path,
                "reqShield" to reqShieldDir,
                "classpath" to reqShieldClasspath.asPath,
                "kotlinc" to reqShieldKotlincArgs,
                "compilerClasspath" to configurations.runtimeClasspath.get().asPath,
                "specs" to layout.projectDirectory.dir("../specs/reqshield").asFile.canonicalPath,
                "aiCode" to fixtureDir.file("AI-CODE-4.1.md").asFile.canonicalPath,
                "results" to providers.gradleProperty("aicodeResults").getOrElse(layout.buildDirectory.dir("kv/aicode-results").get().asFile.path),
                "work" to File(work).absolutePath,
            )
        env.get().asFile.apply {
            parentFile.mkdirs()
            writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(values)) + "\n")
        }
        println("wrote ${env.get().asFile.path}")
    }
}
