package org.codezaiku.verify;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 8: the bound a stock macOS gets (perl, as neither timeout nor gtimeout is there) answers as GNU timeout -k 10 does, on any
 * machine with perl: 124 at the limit, the command's own exit otherwise, 128 + its signal when one ended it, a TERM to the bound passed
 * on to the command. Before, a command past its limit died of SIGALRM (142), which the loop's check did not read as out of time.
 */
class TimeoutPerlTest {

    static int[] run(String line, int seconds) throws Exception {
        long t0 = System.currentTimeMillis();
        Process p = new ProcessBuilder("bash", "-c", line).redirectErrorStream(true).start();
        ChildOutput.all(p, seconds * 1000L);
        assertTrue(p.waitFor(seconds, TimeUnit.SECONDS), "the bound ended: " + line);
        return new int[]{p.exitValue(), (int) ((System.currentTimeMillis() - t0) / 1000)};
    }

    @Test
    void thePerlBoundAnswersAsGnuTimeoutDoes() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
        int[] out = run(Timeout.perlWrap(2, "sleep 30"), 20);
        assertEquals(124, out[0], "past its limit: 124, as GNU timeout");
        assertTrue(out[1] < 10, "at its limit: " + out[1] + " s");
        // a shell that forks for its command (macOS's bash 3.2 does for this one): its child, which holds the output, ends at the limit too
        int[] forked = run(Timeout.perlWrap(2, "sleep 30 2>&1; echo after"), 20);
        assertEquals(124, forked[0]);
        assertTrue(forked[1] < 10, "the output closed at the limit: " + forked[1] + " s");
        assertEquals(3, run(Timeout.perlWrap(10, "exit 3"), 20)[0], "its own exit");
        assertEquals(137, run(Timeout.perlWrap(10, "kill -9 $$"), 20)[0], "128 + the signal that ended it");
        int[] stubborn = run(Timeout.perlWrap(1, "trap '' TERM; sleep 60"), 40);
        assertEquals(124, stubborn[0], "one that ignores TERM: killed ten seconds later");
        assertTrue(stubborn[1] >= 10 && stubborn[1] < 30, stubborn[1] + " s");
    }

    /**
     * Round 8b: inside the sandbox, as a check and the tests run, the bound ends a shell's own child at the limit too. Inside macOS's
     * sandbox ps cannot run, so the command's tree could not be found there: the child held the output to its own end (20 s for a bound
     * of 2, measured on the Mac). The bound signals the command's own process group, which needs no ps.
     */
    @Test
    void insideTheSandboxTheBoundEndsAShellsOwnChildAtTheLimit(@TempDir Path tmp) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        String realHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
            Config.invalidate();
            Sandbox.forTests(real);
            Map<String, String> login = new LinkedHashMap<>();
            login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
            login.put("LANG", "C.UTF-8");
            Sandbox.loginForTests(login);
            Path project = Files.createDirectories(tmp.resolve("proj")).toRealPath();
            RulePaths.jobBegins(project);
            long t0 = System.currentTimeMillis();
            Process p = Sandbox.in(project).shell(Timeout.perlWrap(2, "sleep 20 2>&1; echo after")).redirectErrorStream(true).start();
            String out = ChildOutput.all(p, 30_000);
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            long took = System.currentTimeMillis() - t0;
            assertEquals(124, p.exitValue(), out);
            assertTrue(took < 8000, "the output closed at the limit, inside the sandbox: " + took + " ms; " + out);
            RulePaths.jobEnds(project);
        } finally {
            RulePaths.forgetForTests();
            Sandbox.forTests(null);
            Sandbox.loginForTests(null);
            System.setProperty("user.home", realHome);
            Config.invalidate();
        }
    }

    /**
     * Round 8b: the command's process group is numbered after a process of the bound's own, its holder, which is not in the group once the
     * command is and is ended last: while the bound can signal the group, that number cannot be anyone else's. Shown while a command runs
     * (its group's number is no number of its own; a process under that number lives, a child of the bound's, in another group) and
     * after (the holder gone with the bound).
     */
    @Test
    void theCommandsGroupIsNumberedAfterAProcessOfTheBoundsOwnUntilItsEnd() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
        String line = Timeout.perlWrap(30, "/usr/bin/perl -e '$| = 1; print getpgrp(), \" \", $$, \"\\n\"; sleep 30'");
        Process p = new ProcessBuilder("bash", "-c", "exec " + line).redirectErrorStream(true).start();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String[] w = ChildOutput.line(r, p, 15_000).strip().split(" ");
        long group = Long.parseLong(w[0]), command = Long.parseLong(w[1]);
        assertTrue(group != command, "the command's group is not numbered after the command: " + group);
        ProcessHandle holder = ProcessHandle.of(group).orElseThrow(() -> new AssertionError("a process under the group's number"));
        assertEquals(p.pid(), holder.parent().map(ProcessHandle::pid).orElse(-1L), "the holder is the bound's own child");
        Process pg = new ProcessBuilder("ps", "-o", "pgid=", "-p", String.valueOf(group)).start();
        long holderGroup = Long.parseLong(ChildOutput.all(pg, 10_000).strip());
        pg.waitFor();
        assertTrue(holderGroup != group, "and no longer in the group, so no signal to the group reaches it: " + holderGroup);
        assertEquals(p.pid(), holderGroup, "it moved to the bound's own group, which the bound made for it");
        p.toHandle().destroy();   // the bound passes TERM on to the group, then ends its holder
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        for (int i = 0; i < 50 && holder.isAlive(); i++) Thread.sleep(100);
        assertFalse(holder.isAlive(), "the holder ends with the bound");
    }

    /**
     * Round 8c: a command that stops the bound's holder (kill -STOP on its own group's leader) does not hold the bound: at its end the bound
     * ends its holder, which KILL reaches stopped, and reaps it. Before, the bound waited for it without end (the reviewer's run).
     */
    @Test
    void aCommandThatStopsTheHolderDoesNotHoldTheBound() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
        String line = Timeout.perlWrap(30, "/usr/bin/perl -e '$| = 1; my $g = getpgrp(); kill \"STOP\", $g; print \"stopped $g\\n\"'");
        long t0 = System.currentTimeMillis();
        Process p = new ProcessBuilder("bash", "-c", "exec " + line).redirectErrorStream(true).start();
        try {
            String out = ChildOutput.all(p, 10_000);
            assertTrue(p.waitFor(5, TimeUnit.SECONDS), "the bound ended: " + out);
            assertEquals(0, p.exitValue(), out);
            assertTrue(System.currentTimeMillis() - t0 < 5000, (System.currentTimeMillis() - t0) + " ms");
            long holder = Long.parseLong(out.strip().split(" ")[1]);
            assertFalse(ProcessHandle.of(holder).map(ProcessHandle::isAlive).orElse(false), "and its holder is gone");
        } finally {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    @Test
    void aTermToTheBoundReachesTheCommand() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")) && Files.isExecutable(Path.of("/bin/bash")), "skipped: no /usr/bin/perl or /bin/bash");
        // five times, the TERM sent as soon as the command is up: one that came while the bound was still making its holder killed the
        // bound and left the command holding the output (round 8c; half the time in a probe)
        for (int i = 0; i < 5; i++) {
            String line = Timeout.perlWrap(30, "trap 'echo termed; exit 7' TERM; echo \"up $$\"; while :; do sleep 0.1; done");
            Process p = new ProcessBuilder("bash", "-c", "exec " + line).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String up = ChildOutput.line(r, p, 15_000);
            assertTrue(up != null && up.startsWith("up "), up);
            long command = Long.parseLong(up.substring(3).strip());
            Optional<ProcessHandle> commandHandle = ProcessHandle.of(command);   // taken while it runs: its start time goes with it
            boolean ok = false;
            try {
                p.toHandle().destroy();   // SIGTERM, its output left open to read; passed on to the command's group (its sleep is told too)
                StringBuilder rest = new StringBuilder();
                for (String l; (l = ChildOutput.line(r, p, 15_000)) != null; ) rest.append(l).append('\n');
                assertTrue(rest.toString().contains("termed"), "the command was told: " + rest);
                assertTrue(p.waitFor(10, TimeUnit.SECONDS));
                assertEquals(7, p.exitValue(), "and its exit is the bound's");
                ok = true;
            } finally {
                // a command the bound left behind, by its handle (which carries its start time), so that a failing run leaves nothing
                if (!ok) commandHandle.ifPresent(h -> { h.descendants().forEach(ProcessHandle::destroyForcibly); h.destroyForcibly(); });
                p.destroyForcibly();
            }
        }
    }
}
