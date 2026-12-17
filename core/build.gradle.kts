val jacksonVersion: String by extra

plugins {
    `java-library`
    application
}

dependencies {
    // Jackson — build/parse the OpenAI-compatible chat JSON for the drive. Direct, not
    // transitive: it used to arrive via pekko-serialization-jackson, and when pekko went
    // this pin is what kept it.
    implementation("com.fasterxml.jackson.core:jackson-databind:${jacksonVersion}")
    // ResearchZosho, the research library, over HTTP: the published client, transport and types only
    implementation("org.researchzosho:client:0.1.0")

    // JLine — line editing and history for `codezaiku chat`. One jar, no transitives, and the
    // same version the sibling project's CLI already uses. `chat` degrades to a plain reader when
    // stdin is a pipe, so this is for the interactive case only.
    implementation("org.jline:jline:4.0.4")

    // Apache Lucene — read the framework-knowledge Library index (BM25 + HNSW dense).
    // 10.4.0 matches the on-disk codec (Lucene104) of ~/.codezaiku/ocean/library.
    implementation("org.apache.lucene:lucene-core:10.4.0")
    implementation("org.apache.lucene:lucene-analysis-common:10.4.0")
    implementation("org.apache.lucene:lucene-queryparser:10.4.0")

    // Apache PDFBox — PDF → text for web_fetch, the library's raw tier and `librarian add`.
    // Pure Java, so it works on all three platforms without poppler/pdftotext on PATH (the
    // household rule). the operator 2026-09-01: "pdf-to-text is an absolute" — two JA academic papers
    // on the keigo shelf were found and could not be read. The other document formats (DOCX,
    // PPTX, ODT, EPUB) are zip+XML and need no library — see tools/DocText.
    implementation("org.apache.pdfbox:pdfbox:3.0.8")

    // HTTP client is java.net.http (JDK built-in) — no dependency.

    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.junit.platform:junit-platform-launcher")   // ForkHome: each test JVM's home, set when its launcher opens
}

// Until now `:core:test` was NO-SOURCE — there was no test source set at all, so "tests pass"
// meant nothing. The first tests are the deterministic, security-relevant ones: path confinement
// and diff-anchored comment positioning. Both are pure functions over inputs and need no model.
// The tests' home (tasks.test below) emptied before every run of them: a run stopped in the middle of a test never reaches its
// @AfterEach, and what that test had set in its fork's home (a setting, a job's record) would be found by the next run's fork of the same
// number. Gradle's own delete: a link in that folder is removed as a link and never gone through (followSymlinks is false), so the
// folder a test linked to from there, which may be the person's, keeps its files. Kotlin's File.deleteRecursively() goes through a link.
val emptyTestHome = tasks.register<Delete>("emptyTestHome") { delete(layout.buildDirectory.dir("test-home")) }

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed") }
    dependsOn(emptyTestHome)
    // Two tiers, as ResearchZosho's suite has them. -Ptier=one, the public CI's command, leaves out the classes of gates-only-tests.txt:
    // the tests that start a real program, open a raw socket, sleep or wait on a real limit, which a shared runner fails now and then for
    // no fault of the program. With no option every test runs: the maintainers' machines before each release. TiersTest keeps the list.
    if (providers.gradleProperty("tier").orNull == "one") {
        val gatesOnly = file("gates-only-tests.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        filter { gatesOnly.forEach { excludeTestsMatching(it) } }
    }
    // Classes in parallel JVMs, each with a home of its own under the suite's (ForkHome): -PtestForks=N or CZ_TEST_FORKS=N; by default
    // half the machine's processors, at least two and at most four, as ResearchZosho's suite has it (GitHub's four-core runners take 2).
    maxParallelForks = ((findProperty("testForks") ?: System.getenv("CZ_TEST_FORKS"))?.toString()?.toIntOrNull()
        ?: Runtime.getRuntime().availableProcessors().let { if (it < 2) 1 else (it / 2).coerceIn(2, 4) })

    // Some tests assert the DOCS agree with the code (README examples dispatch, usage() matches the
    // arm chain). Gradle cannot see that from the classpath, so a doc-only edit left the task
    // UP-TO-DATE and replayed a stale pass — the tests looked green against a README they had never
    // read. Declaring the inputs is what makes those assertions mean anything.
    // BOTH layouts, for the same reason as `distributions` below: these docs are under docs/public/
    // here and at the root of the exported tree. Naming only one means the guard is silently inert
    // in the other — which is the tree the export's own test run uses, so the staleness this exists
    // to catch would go uncaught exactly where nobody is watching.
    inputs.files(fileTree(rootDir.resolve("docs/public")) { include("*.md") },
                 fileTree(rootDir) { include("*.md") })
        .withPropertyName("publicDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree(rootDir.resolve(".github")), fileTree(rootDir.resolve("packaging")),
                 fileTree(rootDir.resolve("scripts")))
        .withPropertyName("shippedText")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Constructing a FamiliarLoop reads the drive's context window, and that resolution THROWS when
    // no model server answers — which is the normal state during a unit-test run. An explicit value
    // short-circuits it, so a test can build a loop offline. No test depends on the resolution
    // itself; anything that did would set its own value.
    environment("CODEZAIKU_CTX", "8192")
    // Every test runs with a home of its own under the build folder, never the developer's. The tests that change settings swap
    // user.home for a folder of their own and put it back after, and seven of them then called Config.unset on the drive to make
    // the next read load the file again: with the real home back, that removed the developer's own drive setting at every run of
    // the suite (found 2026-11-10, when a setting made in the morning was gone by noon). A test that forgets now changes a file
    // under the build folder. SuiteHomeTest pins it.
    val testHome = layout.buildDirectory.dir("test-home").get().asFile
    doFirst { testHome.mkdirs() }   // emptied before the run by emptyTestHome (above)
    systemProperty("user.home", testHome.path)
    // The research pass before a plan would run inside every multi-step loop test; the test for it switches it on itself.
    environment("CODEZAIKU_RESEARCH_FIRST", "off")
    // No test reaches a library that happens to run on the machine: the bridge is pointed at a port nothing listens on.
    environment("CODEZAIKU_LIBRARIAN_URL", "http://127.0.0.1:9")
    // The suite must never read the developer's household config: with CODEZAIKU_EMBED set in
    // ~/.codezaiku/config, index tests reached the live embedder (2026-09-02). Explicitly off.
    environment("CODEZAIKU_EMBED", "off")
    // A chat a test starts keeps its sessions, its undo journal and its run log under the build folder, never under this machine's own
    // ~/.codezaiku/chat: two test runs had left stores there, with the ops tests' log lines inside them (2026-10-27).
    environment("CODEZAIKU_CHAT_DIR", layout.buildDirectory.dir("test-chat").get().asFile.absolutePath)
    environment("CODEZAIKU_RERANK", "off")
    // A fallback set in this machine's own config would send a test's job, on a stand-in server that is down on purpose, to the
    // machine's real model server, which starts its model. The tests of the fallback set one themselves (Fallback.NAMED_FOR_TESTS).
    environment("CODEZAIKU_FALLBACK", "off")
    // Every shell command a test runs would otherwise make a project environment (a Python venv) for its temporary folder under the
    // real ~/.codezaiku/envs: the first full run after ProjectEnv made seven, 86 MB (2026-09-29). ProjectEnvTest switches it on itself.
    environment("CODEZAIKU_PROJECT_ENV", "off")
    // The commands the tests run are not sandboxed: on a machine with Landlock or sandbox-exec every one of them would otherwise get
    // a home, a temp folder and an environment of its own, and the tests written before the sandbox read the machine's. SandboxTest
    // switches it on for itself.
    environment("CODEZAIKU_SANDBOX", "off")
    environment("CODEZAIKU_ENRICH", "both")
    // The GPU readers (Gpu) look at an empty kernel tree under the build folder, never this box's /sys and /dev: the build box has an
    // Intel iGPU beside its NVIDIA card, and a test faking "no card" went on to serve on it (2026-10-20). SuiteGpuTest pins it.
    val noSys = layout.buildDirectory.dir("tmp/no-sys").get().asFile
    doFirst { noSys.mkdirs() }
    systemProperty("codezaiku.sys", noSys.path)
    systemProperty("codezaiku.dev", noSys.path)
    // OpenRouter's public lists of providers and of who serves a model are read by nobody in the suite: a body bound for the router
    // gets its list of providers to leave out from the copy that ships (OpenRouterProviders). The tests of it stand in each reading.
    systemProperty("codezaiku.openrouter.lists", "off")
    // Nor does any test ask GitHub for the latest release: a chat's banner and doctor start the update check, and the suite points
    // GitHub's API at a port nothing listens on (until 2026-11-26 the suite's home held a codezaiku-latest.txt that came from GitHub).
    // The tests of the check stand GitHub in themselves (UpdateCheckTest).
    systemProperty("codezaiku.github.api", "http://127.0.0.1:9")
    // Nor does any test read the project's message from codezaiku.org (Notice): a test that stands GitHub in still asks nothing of the
    // site. The tests of the message stand the site in themselves (NoticeTest); a process a test starts reads nothing without it.
    systemProperty("codezaiku.notice.url", "http://127.0.0.1:9")
    // Nor is any test counted as an install: the day's check asks codezaiku.org only where a test names a stand-in for it
    // (codezaiku.site.url; InstallCountTest), and DO_NOT_TRACK is set besides, which the programs a test starts inherit.
    systemProperty("codezaiku.site.url", "http://127.0.0.1:9")
    environment("DO_NOT_TRACK", "1")
    // The start scripts an install ships, as generated: StartScriptJavaOptsTest runs the one for Linux and macOS and reads the other.
    dependsOn("startScripts")
    systemProperty("codezaiku.startScripts", layout.buildDirectory.dir("scripts").get().asFile.path)
    // The program's own jar: AutoUpdateInstallTest makes an install of this build from it, the start script and the libraries, as the
    // installer lays one out, and lets it update itself from a stand-in GitHub.
    dependsOn("jar")
    systemProperty("codezaiku.jar", tasks.named<Jar>("jar").get().archiveFile.get().asFile.path)
    // A suite run inside a container still tests installs that update themselves: the container probe says no, unless a test says yes.
    systemProperty("codezaiku.container", "no")
}

application {
    mainClass.set("org.codezaiku.FamiliarMain")
    // The launcher is `codezaiku`, not the gradle module name — `bin/core` is not a command
    // anyone would type, and it is what installDist produced by default.
    applicationName = "codezaiku"
    applicationDefaultJvmArgs = listOf(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        // Lucene calls a restricted Linker method, and without this the JVM prints four WARNING
        // lines before anything else. They are harmless and they are also the FIRST thing on
        // stderr, so a caller quoting stderr to explain a failure quotes these instead of the
        // reason. Granting the access silences them at the source rather than filtering later.
        "--enable-native-access=ALL-UNNAMED",
    )
}

// The knowledge library ships as DATA beside the code, not inside the jar: cards are content that is
// edited, linted and contributed to. They must travel with the distribution or an install silently has
// no fix cards and no knowledge packs (org.codezaiku.Install resolves them relative to the dist root).
/** The first of these that exists — see the note in `distributions` below. */
fun docFile(name: String): File =
    listOf(rootProject.file(name), rootProject.file("docs/public/$name")).firstOrNull { it.isFile }
        ?: error("neither $name nor docs/public/$name exists — the distribution would ship without it")

distributions {
    main {
        contents {
            from(rootProject.file("ops-knowledge")) { into("ops-knowledge") }
            from(rootProject.file("knowledge-packs")) { into("knowledge-packs") }
            // README and LICENSE sit under docs/public/ in the private tree and at the ROOT of the
            // exported one, because the export promotes the landing-page docs. Gradle SILENTLY skips
            // a `from()` whose path does not exist, so the public build produced a tarball with no
            // LICENSE in it and nothing complained — 0.1.0 shipped that way. Take whichever layout
            // this tree has; packaging/deb/build-deb.sh carries the same helper for the same reason.
            from(docFile("README.md")) { into("") }
            from(docFile("LICENSE")) { into("") }
        }
    }
}

/**
 * The start scripts an install ships read CODEZAIKU_JAVA_OPTS, as the source tree's bin/codezaiku does, so one variable sets the
 * program's Java options (a home of its own with -Duser.home, a heap cap) whichever launcher runs it. Gradle's own scripts read only
 * JAVA_OPTS and CODEZAIKU_OPTS: a run of the installed program given CODEZAIKU_JAVA_OPTS=-Duser.home=… used the real home (2026-12-05).
 * The options go after the default ones and before JAVA_OPTS and CODEZAIKU_OPTS, which keep working and still win. The same edit
 * as ResearchZosho's build makes for its own scripts.
 */
fun CreateStartScripts.readsCodezaikuJavaOpts() = doLast {
    val task = this as CreateStartScripts
    fun edit(f: File, from: String, to: String) {
        val text = f.readText()
        check(text.split(from).size == 2) { "${f.name}: gradle's start script changed, and the place that passes the Java options was not found once: $from" }
        f.writeText(text.replace(from, to))
    }
    edit(task.unixScript, "\"\$DEFAULT_JVM_OPTS \$JAVA_OPTS ", "\"\$DEFAULT_JVM_OPTS \$CODEZAIKU_JAVA_OPTS \$JAVA_OPTS ")
    edit(task.windowsScript, "%DEFAULT_JVM_OPTS% %JAVA_OPTS% ", "%DEFAULT_JVM_OPTS% %CODEZAIKU_JAVA_OPTS% %JAVA_OPTS% ")
    // cmd takes a program named without its folder from the folder it is started from before the PATH's, and CodeZaiku is started in a project,
    // which could hold a java.exe: Java is looked up on the PATH alone. (cmd's setting that leaves that folder out would do too, but every
    // command of a job would inherit it, and a project's own scripts may count on being found.)
    val bat = task.windowsScript
    val nl = if (bat.readText().contains("\r\n")) "\r\n" else "\n"
    edit(bat, "set JAVA_EXE=java.exe$nl%JAVA_EXE% -version >NUL 2>&1${nl}if %ERRORLEVEL% equ 0 goto execute$nl",
            "@rem Java from the PATH alone, never from the folder this is started from$nl"
            + "set JAVA_EXE=$nl"
            + "for %%i in (java.exe) do set JAVA_EXE=%%~\$PATH:i$nl"
            + "if defined JAVA_EXE \"%JAVA_EXE%\" -version >NUL 2>&1$nl"
            + "if defined JAVA_EXE if %ERRORLEVEL% equ 0 goto execute$nl")
}

tasks.named<CreateStartScripts>("startScripts") { readsCodezaikuJavaOpts() }

// Print the runtime classpath (used by bench runners to launch FamiliarMain without gradle startup cost).
tasks.register("printCp") {
    val cp = sourceSets["main"].runtimeClasspath
    doLast { println(cp.asPath) }
}
