package org.codezaiku.verify;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.shape.ProjectFacts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A Gradle project's tests (round 8, ruled in 8b): the project's own wrapper when it can START ({@code ./gradlew --version}), and then
 * its result is the result, whatever it is; a wrapper that cannot start hands on to a gradle on the PATH, as before; where there is none,
 * that is no runner. The wrappers here stand in for the real cases: one whose build fails with no report (a compile error), one whose jar
 * is missing ("Could not find or load main class …GradleWrapperMain"), one whose distribution could not be fetched (a closed network),
 * one that is not executable. The gradle on the PATH is a stand-in too, which leaves a mark in the project when it runs.
 */
class GradleWrapperVerdictTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void before() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        assumeTrue(!Files.exists(Path.of("/usr/bin/gradle")) && !Files.exists(Path.of("/bin/gradle")), "skipped: this machine has a gradle in /usr/bin or /bin");
        Sandbox.forTests(Sandbox.probe());
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static final String REPORT = "mkdir -p build/test-results/test\n"
            + "printf '<testsuite name=\"t\" tests=\"1\" failures=\"0\" errors=\"0\">\\n</testsuite>\\n' > build/test-results/test/TEST-t.xml\n";

    /** A project whose wrapper is {@code wrapper} (null: none; executable or not), with a gradle of the machine's on the PATH or none. */
    Path project(String name, String wrapper, boolean executable, boolean gradleOnPath) throws Exception {
        Map<String, String> login = new LinkedHashMap<>();
        if (gradleOnPath) {
            Path bin = Files.createDirectories(tmp.resolve("bin"));
            Path gradle = Files.writeString(bin.resolve("gradle"), "#!/bin/sh\necho \"$@\" >> gradle-ran\n" + REPORT + "exit 0\n");
            assertTrue(gradle.toFile().setExecutable(true));
            login.put("PATH", bin + ":/usr/bin:/bin");
        } else {
            login.put("PATH", "/usr/bin:/bin");   // no gradle of the machine's own
        }
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        Path p = Files.createDirectories(tmp.resolve(name));
        Files.writeString(p.resolve("build.gradle"), "// the build of this project\n");
        if (wrapper != null) {
            Path g = Files.writeString(p.resolve("gradlew"), wrapper);
            assertTrue(g.toFile().setExecutable(executable));
        }
        return p;
    }

    /** A wrapper that starts (it answers its version) and whose build fails before any test runs. */
    static final String RED = "#!/bin/sh\n[ \"$1\" = --version ] && { echo 'Gradle 8.14'; exit 0; }\necho 'error: compilation failed'\nexit 1\n";
    static final String GREEN = "#!/bin/sh\n[ \"$1\" = --version ] && { echo 'Gradle 8.14'; exit 0; }\n" + REPORT + "exit 0\n";
    static final String NO_JAR = "#!/bin/sh\necho 'Error: Could not find or load main class org.gradle.wrapper.GradleWrapperMain'\n"
            + "echo 'Caused by: java.lang.ClassNotFoundException: org.gradle.wrapper.GradleWrapperMain'\nexit 1\n";
    static final String NO_DISTRIBUTION = "#!/bin/sh\necho 'Downloading https://services.gradle.org/distributions/gradle-8.14-bin.zip'\n"
            + "echo 'Exception in thread \"main\" java.net.UnknownHostException: services.gradle.org'\nexit 1\n";

    @Test void aWrapperThatStartsAndFailsWithNoReportIsARedSuiteWhereNoGradleIsOnThePath() throws Exception {
        Path p = project("red", RED, true, false);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertFalse(r.output().contains("command not found"), "no gradle looked for after the project's own wrapper: " + r.output());
        assertTrue(r.verdict().ran(), "the suite ran: " + r.verdict() + " " + r.output());
        assertFalse(r.verdict().passed(), "and is red");
    }

    @Test void aWrapperThatStartsAndFailsIsNotHandedOnToAGradleOfTheMachines() throws Exception {
        Path p = project("red-with-gradle", RED, true, true);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertTrue(r.verdict().ran() && !r.verdict().passed(), "the wrapper's result is the result: " + r.verdict() + " " + r.output());
        assertFalse(Files.exists(p.resolve("gradle-ran")), "the machine's gradle never ran");
    }

    @Test void aWrapperThatStartsAndPassesIsTheResult() throws Exception {
        Path p = project("green", GREEN, true, true);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertTrue(r.verdict().ran() && r.verdict().passed(), r.verdict() + " " + r.output());
        assertFalse(r.output().contains("Gradle 8.14"), "a wrapper that starts: its version is not shown: " + r.output());
        assertFalse(Files.exists(p.resolve("gradle-ran")), "the machine's gradle never ran");
    }

    @Test void aWrapperWhoseJarIsMissingHandsOnToTheMachinesGradle() throws Exception {
        Path p = project("no-jar", NO_JAR, true, true);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertTrue(Files.exists(p.resolve("gradle-ran")), "the machine's gradle ran the tests: " + r.output());
        assertTrue(r.output().startsWith("Error: Could not find or load main class org.gradle.wrapper.GradleWrapperMain"), "what the wrapper said, first: " + r.output());
        assertTrue(Files.readString(p.resolve("gradle-ran")).contains("test --rerun-tasks"), Files.readString(p.resolve("gradle-ran")));
        assertTrue(r.verdict().ran() && r.verdict().passed(), r.verdict() + " " + r.output());
    }

    @Test void aWrapperWhoseDistributionCouldNotBeFetchedHandsOnToTheMachinesGradle() throws Exception {
        Path p = project("no-distribution", NO_DISTRIBUTION, true, true);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertTrue(Files.exists(p.resolve("gradle-ran")), "the machine's gradle ran the tests: " + r.output());
        assertTrue(r.verdict().ran() && r.verdict().passed(), r.verdict() + " " + r.output());
    }

    @Test void aWrapperThatIsNotExecutableHandsOnToTheMachinesGradle() throws Exception {
        Path p = project("not-executable", GREEN, false, true);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertTrue(Files.exists(p.resolve("gradle-ran")), "the machine's gradle ran the tests: " + r.output());
        assertTrue(r.verdict().ran() && r.verdict().passed(), r.verdict() + " " + r.output());
    }

    /**
     * Round 8c: the compile check ({@link ProjectFacts#buildCheckCommand}) takes the same rule as the tests: the wrapper when it can start,
     * its result the result; one that cannot start hands on to a gradle on the PATH, what it said shown first. It was
     * {@code ./gradlew -q classes || gradle -q classes}: a project that does not compile, on a machine with no gradle, answered its compile
     * errors and then "gradle: command not found", 127. (Nothing in CodeZaiku has called the compile check since the single loop,
     * d1b4cfd0; it is run here as its own command text.)
     */
    @Test void theCompileCheckTakesTheSameRule() throws Exception {
        String red = check(project("compile-red", RED, true, false), false);
        assertTrue(red.startsWith("1|") && red.contains("error: compilation failed") && !red.contains("command not found"),
                "a project that does not compile, no gradle installed: the wrapper's failure, nothing looked for after it: " + red);
        Path p = project("compile-red-gradle", RED, true, true);
        assertTrue(check(p, true).startsWith("1|"), "with a gradle installed, the wrapper's result all the same");
        assertFalse(Files.exists(p.resolve("gradle-ran")), "the machine's gradle never ran");
        Path q = project("compile-no-jar", NO_JAR, true, true);
        String handed = check(q, true);
        assertTrue(handed.startsWith("0|Error: Could not find or load main class org.gradle.wrapper.GradleWrapperMain") && Files.exists(q.resolve("gradle-ran")),
                "a wrapper that cannot start: what it said, then the machine's gradle: " + handed);
        String none = check(project("compile-no-jar-no-gradle", NO_JAR, true, false), false);
        assertTrue(none.startsWith("127|") && none.indexOf("GradleWrapperMain") < none.indexOf("gradle: command not found"), none);
    }

    /** The compile check's command text run in {@code p}, with or without the gradle stand-in on the PATH: "exit|output". */
    String check(Path p, boolean gradleOnPath) throws Exception {
        String cmd = ProjectFacts.buildCheckCommand(p);
        assertTrue(cmd != null && cmd.contains("./gradlew --version"), cmd);
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-c", cmd).directory(p.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", (gradleOnPath ? tmp.resolve("bin") + ":" : "") + "/usr/bin:/bin");
        Process r = pb.start();
        String out = ChildOutput.all(r, 60_000);
        assertTrue(r.waitFor(10, TimeUnit.SECONDS));
        return r.exitValue() + "|" + out;
    }

    @Test void aWrapperThatCannotStartWithNoGradleOnThePathIsNoRunnerNotARedSuite() throws Exception {
        Path p = project("no-jar-no-gradle", NO_JAR, true, false);
        ProjectTests.Run r = ChildOutput.within(180_000, () -> ProjectTests.run(p));
        assertFalse(r.verdict().ran(), "no runner: untested, not failed: " + r.verdict() + " " + r.output());
        // round 8b: what the wrapper said is shown before the hand-on, so the person reads why it could not start
        assertTrue(r.output().contains("Could not find or load main class org.gradle.wrapper.GradleWrapperMain"), r.output());
        assertTrue(r.output().indexOf("GradleWrapperMain") < r.output().indexOf("gradle: command not found"), r.output());
    }
}
