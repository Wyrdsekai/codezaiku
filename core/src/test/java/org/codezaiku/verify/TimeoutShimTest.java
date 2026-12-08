package org.codezaiku.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ShellTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 8b: a {@code timeout} of CodeZaiku's own ({@link Timeout#SHIM}) for a job's commands on a machine that has none (every stock
 * Mac), where the shell tool's own advice ({@code timeout 5 …}, {@code timeout 600 …}) answered "command not found", 127. It is found
 * first on the job's PATH, in a folder of CodeZaiku's that no job writes, and answers as GNU timeout does for the forms a command is
 * written with. On a machine with its own (here, Linux), nothing is placed; there the tests stand for a machine with none.
 */
class TimeoutShimTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void before() throws Exception {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
    }

    @AfterEach void after() {
        Timeout.machineHasForTests = null;
        RulePaths.forgetForTests();
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** Perl's program that puts INT, QUIT and HUP back to their defaults and runs its arguments: what a test's runner left ignored, undone. */
    static final String DEFAULTS = "$SIG{$_} = 'DEFAULT' for qw(INT QUIT HUP); exec { $ARGV[0] } @ARGV or exit 127";

    /** {@code bash -c line}: its output, its exit, its seconds. */
    record Ran(String out, int exit, double seconds) { }

    static Ran bash(String line, ProcessBuilder pb) throws Exception {
        long t0 = System.nanoTime();
        Process p = pb.redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), line);
        return new Ran(out, p.exitValue(), (System.nanoTime() - t0) / 1e9);
    }

    /**
     * The forms a command is written with, run by the file the program places for a job's commands ({@link Timeout#jobBin}), as a job
     * gets it: GNU timeout's answers. The three a check is most often written with are run by GNU's own too, where this machine has it.
     */
    @Test void itAnswersAsGnuTimeoutDoesForTheFormsACommandIsWrittenWith() throws Exception {
        Timeout.machineHasForTests = false;
        Path bin = Timeout.jobBin();
        assertNotNull(bin, "placed");
        Path t = bin.resolve("timeout");
        Object[][] forms = {
                // what comes after "timeout", its exit, at most this many seconds, and words its output holds
                {"1 sleep 5", 124, 3.0, ""},
                {"5 echo hi", 0, 2.0, "hi"},
                {"1 sh -c 'exit 3'", 3, 2.0, ""},
                // a KILL sent (by -k, or as the signal): 137, as GNU's, which that KILL ends too
                {"-k 1 1 sh -c 'trap \"\" TERM; sleep 8'", 137, 4.0, ""},
                {"--kill-after=1 1 sh -c 'trap \"\" TERM; sleep 8'", 137, 4.0, ""},
                {"0.5 sleep 5", 124, 2.0, ""},
                {"1s sleep 5", 124, 3.0, ""},
                {"1m true", 0, 2.0, ""},
                {"0 true", 0, 2.0, ""},
                {"-s INT 1 sleep 5", 124, 3.0, ""},
                {"--signal=KILL 1 sleep 5", 137, 3.0, ""},
                {"-s KILL 1 sleep 5", 137, 3.0, ""},
                {"-s 9 1 sleep 5", 137, 3.0, ""},
                {"--signal=HUP 1 sleep 5", 124, 3.0, ""},
                {"1 sh -c 'kill -9 $$'", 137, 2.0, ""},
                // a command that stops the timeout's holder (its own group's leader) does not hold the timeout (round 8c)
                {"10 /usr/bin/perl -e 'kill \"STOP\", getpgrp(); print \"stopped\\n\"'", 0, 3.0, "stopped"},
                {"--preserve-status 1 sleep 5", 143, 3.0, ""},
                {"--foreground 5 echo fg", 0, 2.0, "fg"},
                {"-v 1 sleep 5", 124, 3.0, "sending signal TERM"},
                {"1 sh -c 'sleep 20 2>&1; echo after'", 124, 3.0, ""},
                {"--bogus 1 true", 125, 2.0, "Usage: timeout"},
                {"-s NOSUCH 1 true", 125, 2.0, "invalid signal"},
                {"x true", 125, 2.0, "invalid time interval"},
                {"5", 125, 2.0, "missing command"},
                {"1 /no/such/program", 127, 2.0, "failed to run command"},
        };
        // the forms run four at a time, each in programs of its own (they share nothing), and are judged one by one in their order
        ExecutorService four = Executors.newFixedThreadPool(4);
        List<Future<Ran>> ran = new ArrayList<>(), beside = new ArrayList<>();
        Path gnu = gnuTimeout();
        try {
            for (Object[] f : forms) {
                String line = t + " " + f[0];
                // each form started with INT, QUIT and HUP at their defaults: a runner started as a background job of a shell, or by nohup,
                // hands those down ignored, and an ignored signal stays ignored across exec, for GNU's timeout as for this one
                ran.add(four.submit(() -> bash(line, new ProcessBuilder("/usr/bin/perl", "-e", DEFAULTS, "/bin/bash", "-c", line))));
            }
            if (gnu != null) for (String form : BESIDE_GNU) {
                String ours = t + " " + form, theirs = gnu + " " + form;
                beside.add(four.submit(() -> bash(ours, new ProcessBuilder("/usr/bin/perl", "-e", DEFAULTS, "/bin/bash", "-c", ours))));
                beside.add(four.submit(() -> bash(theirs, new ProcessBuilder("/usr/bin/perl", "-e", DEFAULTS, "/bin/bash", "-c", theirs))));
            }
        } finally {
            four.shutdown();
        }
        for (int i = 0; i < forms.length; i++) {
            Object[] f = forms[i];
            Ran r = ran.get(i).get(90, TimeUnit.SECONDS);
            assertEquals(f[1], r.exit(), "timeout " + f[0] + ": " + r.out());
            assertTrue(r.seconds() < (double) f[2], "timeout " + f[0] + ": " + r.seconds() + " s");
            assertTrue(r.out().contains((String) f[3]), "timeout " + f[0] + ": " + r.out());
        }
        for (int i = 0; i < beside.size(); i += 2) {
            Ran ours = beside.get(i).get(90, TimeUnit.SECONDS), theirs = beside.get(i + 1).get(90, TimeUnit.SECONDS);
            String form = BESIDE_GNU.get(i / 2);
            assertEquals(theirs.exit(), ours.exit(), "timeout " + form + ": GNU's " + theirs + ", this one's " + ours);
            if (form.startsWith("-v")) assertTrue(ours.out().contains("sending signal TERM") && theirs.out().contains("sending signal TERM"), ours + " / " + theirs);
        }
    }

    /** The forms beside GNU's own: the verbose one, a KILL as the signal, the command's own status kept. */
    static final List<String> BESIDE_GNU = List.of("-v 1 sleep 5", "-s KILL 1 sleep 5", "--preserve-status 1 sleep 5");

    /** GNU's timeout, where this machine has one at /usr/bin/timeout; null elsewhere (a Mac has none). */
    static Path gnuTimeout() throws Exception {
        Path gnu = Path.of("/usr/bin/timeout");
        if (!Files.isExecutable(gnu)) return null;
        Process v = new ProcessBuilder(gnu.toString(), "--version").redirectErrorStream(true).start();
        return ChildOutput.all(v, 10_000).contains("GNU coreutils") ? gnu : null;
    }

    void sandboxOn() {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
    }

    /**
     * On a machine with no timeout of its own, a job's command finds CodeZaiku's first on its PATH, under the sandbox, and the lines the
     * shell tool tells a model to write run: a long run bounded, a server tried for five seconds (here two), each 124 at its limit.
     */
    @Test void onAMachineWithNoneAJobsCommandsFindCodeZaikusOwnAndTheToolsAdviceRuns() throws Exception {
        Timeout.machineHasForTests = false;
        sandboxOn();
        Path project = Files.createDirectories(tmp.resolve("proj"));
        RulePaths.jobBegins(project);
        Path bin = Timeout.jobBin();
        assertEquals(Config.home().resolve("job-bin"), bin);
        assertEquals(bin.toString(), Sandbox.in(project).shell("true").environment().get("PATH").split(":")[0], "first on the job's PATH");
        Ran where = bash("command -v timeout", Sandbox.in(project).shell("command -v timeout"));
        assertEquals(bin.resolve("timeout") + "\n", where.out(), "found by the job's command");
        Ran bounded = bash("timeout 1 sleep 5", Sandbox.in(project).shell("timeout 1 sleep 5; echo rc=$?"));
        assertTrue(bounded.out().contains("rc=124") && bounded.seconds() < 4, bounded.toString());
        Ran quick = bash("timeout 600 echo ran", Sandbox.in(project).shell("timeout 600 echo ran; echo rc=$?"));
        assertEquals("ran\nrc=0\n", quick.out());
        Ran writes = bash("a job writes its folder?", Sandbox.in(project).shell("echo x > '" + bin.resolve("timeout") + "'; echo rc=$?"));
        assertFalse(writes.out().contains("rc=0"), "no job writes it: " + writes.out());
        // the shell tool's own advice for a server, through the tool
        Files.writeString(project.resolve("serve.py"), "import http.server, socketserver\n"
                + "socketserver.TCPServer(('127.0.0.1', " + freePort() + "), http.server.SimpleHTTPRequestHandler).serve_forever()\n");
        String said = ChildOutput.within(90_000, () -> new ShellTool(new PathScope(project)).execute(new ObjectMapper().createObjectNode().put("command", "timeout 2 python3 serve.py")));
        assertTrue(said.startsWith("exit=124"), "it started and stayed up, as the tool says 124 means: " + said);
        assertFalse(said.contains("command not found"), said);
        RulePaths.jobEnds(project);
    }

    /**
     * Round 9: the timeout's own perl is the system's on macOS, and the variables perl reads for itself are the job's perl's: a module
     * path holding modules built for another perl (here, a Time::HiRes and one more module that die as they load) and switches that load
     * one (PERL5OPT). The timeout's perl starts without them and loads nothing of them; the command it runs gets them back as they were,
     * one unset staying unset.
     */
    @Test void itsPerlLoadsNothingOfTheJobsPerlAndTheCommandGetsItsVariablesBack() throws Exception {
        Timeout.machineHasForTests = false;
        sandboxOn();
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path lib = Files.createDirectories(project.resolve("other-perl-lib"));   // in the project: the job's commands read it
        Files.createDirectories(lib.resolve("Time"));
        Files.writeString(lib.resolve("Time").resolve("HiRes.pm"), "die \"a Time::HiRes built for another perl\\n\";\n");
        Files.writeString(lib.resolve("DiesOnLoad.pm"), "die \"a module of another perl\\n\";\n");
        RulePaths.jobBegins(project);
        try {
            assertNotNull(Timeout.jobBin());
            // the variables a job's command has, set by the command itself (as the job's own environment would give them)
            ProcessBuilder pb = Sandbox.in(project).shell("unset PERLLIB; PERL5LIB='" + lib + "' PERL5OPT=-MDiesOnLoad "
                    + "timeout 20 sh -c 'echo \"${PERL5OPT-unset}|${PERL5LIB-unset}|${PERLLIB-unset}\"'; echo rc=$?");
            Ran r = bash("timeout with another perl's variables", pb);
            assertEquals("-MDiesOnLoad|" + lib + "|unset\nrc=0\n", r.out(), "the command ran, with the variables as they were");
        } finally {
            RulePaths.jobEnds(project);
        }
    }

    /**
     * A check whose text starts with a dash runs as written (round 8b): every bounded command was {@code bash -c '<text>'}, and bash read
     * "-x" as its own option, "-c: option requires an argument", on both builds; it is now {@code bash -c -- '<text>'}.
     */
    @Test void aCheckThatStartsWithADashRunsAsWritten() throws Exception {
        sandboxOn();
        Path project = Files.createDirectories(tmp.resolve("proj"));
        ProjectTests.Ran r = ChildOutput.within(90_000, () -> ProjectTests.runCommand(project, "-x", 30));
        assertFalse(r.output().contains("option requires an argument"), r.output());
        assertTrue(r.output().contains("-x: command not found"), "run as written: " + r.output());
        assertEquals(127, r.exit(), r.output());
        assertEquals("ok", ChildOutput.within(90_000, () -> ProjectTests.runCommand(project, "echo ok", 30)).output().strip(), "an ordinary check as before");
    }

    /** A free loopback port, asked of the system: two test JVMs of one run (forks) never ask for the same one. */
    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); }
    }

    /** Where the machine has a timeout of its own, nothing is placed: the job's PATH and its rules are as they were. */
    @Test void whereTheMachineHasItsOwnNothingIsPlaced() throws Exception {
        Timeout.machineHasForTests = true;
        sandboxOn();
        Path project = Files.createDirectories(tmp.resolve("proj"));
        assertNull(Timeout.jobBin());
        assertFalse(Sandbox.in(project).shell("true").environment().get("PATH").contains("job-bin"));
        assertFalse(Files.exists(Config.home().resolve("job-bin")), "and no folder made");
    }
}
