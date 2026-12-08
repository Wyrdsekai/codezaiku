package org.codezaiku.exec;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 7, under this machine's sandbox: one group for the whole job, ended when the job ends ({@link JobGroup}). What a command
 * leaves running (a plain background process, a setsid one, a double-forked one, one that ignores SIGTERM, one that forks in a loop)
 * is alive for the job's next command and gone after the job's end; on the program's kill path (SIGTERM) and when it is killed
 * outright (SIGKILL), within a bound; two jobs in two projects each end their own; a JVM, a Python process pool and node run inside;
 * {@code kill -9 -1} by a command ends that command's group-mates and not this program; and the fallback where no group can be made.
 * Each leftover writes a beat into the project (a scratch folder) and nothing else. How nothing is left is counted: by the group's
 * PID namespace in /proc, and by each process's own number.
 */
class JobGroupTest {

    @TempDir Path tmp;
    String realHome;
    Path project;
    final List<Process> started = new ArrayList<>();

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.Found real = Sandbox.probe();
        // Landlock's sandbox, or macOS's (round 8: there no group is made, and the tests of the end by the job's tag run there too)
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        project = Files.createDirectories(tmp.resolve("proj"));
    }

    private static Boolean groups;

    /**
     * Whether the sandbox's helper can make a group on this machine (a Linux that gives this account a user namespace), asked of the helper
     * itself once, the group it made ended at once. Where it cannot, a test that needs one skips with this sentence; the fallback is shown
     * by whereNoGroupCanBeMade…, withNoSandbox… and whereNoUserNamespaceMayBeMade….
     */
    static boolean groupsHere() throws Exception {
        if (groups == null && Sandbox.found().kind() != Sandbox.Kind.LANDLOCK) groups = false;   // macOS's sandbox makes none
        if (groups == null) {
            Process h = new ProcessBuilder(Sandbox.found().launcher(), "-I", "-S", Sandbox.helper().toString(), "--group").redirectErrorStream(true).start();
            String first = ChildOutput.line(new BufferedReader(new InputStreamReader(h.getInputStream(), StandardCharsets.UTF_8)), h, 15_000);
            h.getOutputStream().close();   // the holder ends its init
            if (!h.waitFor(10, TimeUnit.SECONDS)) h.destroyForcibly();
            groups = first != null && first.startsWith("group ");
        }
        return groups;
    }

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    /** A command in a session of its own: setsid where there is one, else perl's POSIX::setsid (a Mac has no setsid program). */
    static final String DETACH = MAC ? "perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV' --" : "setsid";

    /** A loop that writes a growing count into {@code file} every {@code every} seconds (a beat; macOS's date has no %N). */
    static String beat(String file, String every) { return "i=0; while :; do i=$((i+1)); echo $i > " + file + "; sleep " + every + "; done"; }

    static final String NO_GROUP = "skipped: this machine gives this account no user namespace (or is a Mac), so the job has no group; the fallback is shown by "
            + "whereNoGroupCanBeMade…, withNoSandbox… and whereNoUserNamespaceMayBeMade…";

    @AfterEach void after() throws Exception {
        JobGroup.refuseForTests = false;
        for (Process p : started) { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }   // each child program ended by its own handle
        RulePaths.forgetForTests();   // every group ended
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String run(Path proj, String script) throws Exception {
        Process p = Sandbox.in(proj).shell(script).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    /** A command that leaves the five kinds, each writing its beat into the project every 100 ms. */
    static final String LEAVE = String.join("; ",
            "beat() { i=0; while :; do i=$((i+1)); echo $i > \"beat-$1\"; sleep 0.1; done; }",
            "(beat plain </dev/null >/dev/null 2>&1 &)",
            // in a session of its own: setsid and a shell on Linux; on macOS a Python that calls setsid (macOS shows no environment of its own
            // programs, so one of those in a session of its own is found by nothing: RunJobGroupTest.onMacOsAProgramOfMacOsOwn… shows it)
            "(" + (MAC ? "python3 -c \"import os, time, itertools; os.setsid(); [(open('beat-setsid', 'w').write(str(i)), time.sleep(0.1)) for i in itertools.count()]\""
                    : DETACH + " sh -c '" + beat("beat-setsid", "0.1") + "'") + " </dev/null >/dev/null 2>&1 &)",
            "(sh -c '(" + beat("beat-double", "0.1") + ") &' </dev/null >/dev/null 2>&1 &)",
            "(sh -c 'trap \"\" TERM; " + beat("beat-noterm", "0.1") + "' </dev/null >/dev/null 2>&1 &)",
            "(sh -c 'i=0; while :; do i=$((i+1)); (echo $i > beat-forks; sleep 0.1) & sleep 0.1; done' </dev/null >/dev/null 2>&1 &)",
            "echo left");

    static final List<String> KINDS = List.of("plain", "setsid", "double", "noterm", "forks");

    /** The next command sees each beat change: each leftover runs for it. A beat is written by truncating and then writing, so an empty
     *  read is a beat caught mid-write and is read again; a kind is looked at for two seconds at most. */
    static final String SEE = "for k in plain setsid double noterm forks; do a=; i=0; while [ $i -lt 20 ]; do b=$(cat beat-$k 2>/dev/null); "
            + "if [ -n \"$b\" ]; then if [ -n \"$a\" ] && [ \"$a\" != \"$b\" ]; then echo alive-$k; break; fi; a=$b; fi; "
            + "i=$((i+1)); sleep 0.1; done; done";

    void noBeats(Path proj) throws Exception {
        Map<String, String> was = new LinkedHashMap<>();
        for (String k : KINDS) was.put(k, Files.exists(proj.resolve("beat-" + k)) ? Files.readString(proj.resolve("beat-" + k)) : "");
        Thread.sleep(500);
        for (String k : KINDS) assertEquals(was.get(k), Files.exists(proj.resolve("beat-" + k)) ? Files.readString(proj.resolve("beat-" + k)) : "", k + " still beats");
    }

    @Timeout(120)
    @Test void whatACommandLeavesRunsForTheNextAndIsGoneAfterTheJobsEnd() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        RulePaths.jobBegins(project);
        assertEquals("left\n", run(project, LEAVE));
        String seen = run(project, SEE);
        for (String k : KINDS) assertTrue(seen.contains("alive-" + k), k + " runs for the job's next command: " + seen);
        JobGroup.Group g = JobGroup.of(project, Sandbox.found());
        Map<Long, String> inside = JobGroup.members(g);
        assertTrue(inside.size() >= 5, "counted in the group's PID namespace: " + inside);
        RulePaths.jobEnds(project);   // the job's end
        JobGroup.Ended e = JobGroup.lastEnded(project);
        assertNotNull(e);
        assertTrue(e.grouped() && e.count() >= 5, e.toString());
        assertEquals(0, JobGroup.members(g).size(), "nothing in the group's PID namespace");
        for (Long pid : inside.keySet()) assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "ended: " + pid + " " + inside.get(pid));
        assertFalse(ProcessHandle.of(g.init()).isPresent() && ProcessHandle.of(g.init()).get().isAlive(), "the init is gone");
        assertFalse(g.holder().isAlive(), "and its holder");
        noBeats(project);
        assertTrue(JobGroup.line(e).startsWith("sandbox: " + e.count() + " processes still running at the job's end were ended with it: "), JobGroup.line(e));
        // what CodeZaiku runs for the job's end once its group is gone (the put-back's git, a worktree's end) makes no group and carries
        // no tag, so the end asked again, for the document, still says what was ended
        assertEquals("none\n", run(project, "echo ${CODEZAIKU_JOB:-none}"));
        assertNull(JobGroup.of(project, Sandbox.found()));
        assertEquals(e, JobGroup.end(project));
        // the next job makes a group of its own
        RulePaths.jobBegins(project);
        assertEquals("", run(project, SEE), "nothing of the earlier job's runs for the next job");
        RulePaths.jobEnds(project);
        assertEquals(0, JobGroup.lastEnded(project).count());
        assertNull(JobGroup.line(JobGroup.lastEnded(project)), "an ordinary end says nothing");
    }

    @Timeout(120)
    @Test void twoJobsAtOnceEachEndTheirOwn() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        Path other = Files.createDirectories(tmp.resolve("other"));
        RulePaths.jobBegins(project);
        RulePaths.jobBegins(other);
        run(project, LEAVE);
        run(other, LEAVE);
        JobGroup.Group ga = JobGroup.of(project, Sandbox.found()), gb = JobGroup.of(other, Sandbox.found());
        assertFalse(ga.spec().equals(gb.spec()));
        RulePaths.jobEnds(project);
        assertEquals(0, JobGroup.members(ga).size());
        assertTrue(JobGroup.members(gb).size() >= 5, "the other job's run on");
        assertTrue(run(other, SEE).contains("alive-plain"));
        // a second job of the same project in this program: its end leaves the group to the job that still runs
        RulePaths.jobBegins(other);
        assertNull(JobGroup.jobEnding(other), "another job of the project runs: its group stays");
        RulePaths.jobEnds(other);
        assertTrue(JobGroup.members(gb).size() >= 5);
        RulePaths.jobEnds(other);
        assertEquals(0, JobGroup.members(gb).size());
    }

    /** A program of its own (GroupChild), its group made, its leftovers running; then ended by a signal, or outright. */
    Process child(Path proj, boolean hook, String[] ready) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path home = Files.createDirectories(tmp.resolve("child-home"));
        List<String> cmd = new ArrayList<>(List.of(java, "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"), GroupChild.class.getName(),
                home.toString(), proj.toString(), LEAVE));
        if (hook) cmd.add("hook");
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("CODEZAIKU_SANDBOX", "on");
        Process p = pb.start();
        started.add(p);
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String line = ChildOutput.line(r, p, 30_000);
        assertTrue(line != null && line.startsWith("ready "), String.valueOf(line));
        String[] w = line.split(" ");
        ready[0] = w[1];
        ready[1] = w[2];
        return p;
    }

    static int inNamespace(long pidIno) { return inNamespace(pidIno, Long.MAX_VALUE, 0); }

    /** Clock ticks since the machine started (/proc/uptime, in Linux's USER_HZ of 100 a second, as /proc's start times are). */
    static long ticksSinceBoot() throws IOException {
        return (long) (Double.parseDouble(Files.readString(Path.of("/proc/uptime")).split(" ")[0]) * 100) + 1;
    }

    /**
     * The processes in the PID namespace {@code pidIno} that started no later than {@code ticks} after the machine started, and are not
     * the first process of a namespace whose first process is not {@code init}: a namespace whose number the kernel gave again, after
     * the group's had ended, holds only processes started after it, under a first process of its own.
     */
    static int inNamespace(long pidIno, long ticks, long init) {
        int n = 0;
        try (var s = Files.newDirectoryStream(Path.of("/proc"))) {
            for (Path p : s) {
                if (!p.getFileName().toString().chars().allMatch(Character::isDigit)) continue;
                try {
                    if (!Files.readSymbolicLink(p.resolve("ns/pid")).toString().equals("pid:[" + pidIno + "]")) continue;
                    if (ticks != Long.MAX_VALUE) {
                        String st = Files.readString(p.resolve("stat"));
                        String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
                        if (Long.parseLong(f[19]) > ticks) continue;   // field 22, its start time
                    }
                    if (init != 0 && !p.getFileName().toString().equals(String.valueOf(init))) {
                        for (String l : Files.readString(p.resolve("status")).split("\n"))
                            if (l.startsWith("NSpid:") && l.trim().endsWith(" 1") || l.startsWith("NSpid:") && l.trim().endsWith("\t1")) throw new IOException("another namespace's first");
                    }
                    n++;
                } catch (IOException | RuntimeException ignored) { }
            }
        } catch (IOException ignored) { }
        return n;
    }

    @Timeout(120)
    @Test void theProgramEndedBySigtermOrKilledOutrightLeavesNoneOfItsGroup() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        for (boolean outright : new boolean[]{false, true}) {
            Path proj = Files.createDirectories(tmp.resolve(outright ? "killed" : "termed"));
            String[] ready = new String[2];
            Process p = child(proj, !outright, ready);
            long pidIno = Long.parseLong(ready[1]);
            assertTrue(inNamespace(pidIno) >= 6, "the init and the leftovers: " + inNamespace(pidIno));
            long init = Long.parseLong(ready[0]);
            Optional<Instant> initStart = ProcessHandle.of(init).flatMap(h -> h.info().startInstant());
            long t0 = System.currentTimeMillis();
            if (outright) p.destroyForcibly(); else p.destroy();
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            long until = t0 + (outright ? 2000 : 8000);
            // once the group's init is gone no process can join its namespace, and the kernel may give the namespace's number to a new one
            // (a sandboxed program of another test running beside this one): what started after that is not the group's
            long bound = Long.MAX_VALUE;
            while (System.currentTimeMillis() < until) {
                if (bound == Long.MAX_VALUE && !ProcessHandle.of(init).filter(h -> h.info().startInstant().equals(initStart)).map(ProcessHandle::isAlive).orElse(false))
                    bound = ticksSinceBoot();
                if (inNamespace(pidIno, bound, init) == 0) break;
                Thread.sleep(20);
            }
            long took = System.currentTimeMillis() - t0;
            int all = inNamespace(pidIno), ours = inNamespace(pidIno, bound, init);
            if (all > ours)
                System.out.println("a namespace given the group's number after its init was gone, by another program, was not counted: " + (all - ours)
                        + " process(es)");
            assertEquals(0, ours, (outright ? "SIGKILL" : "SIGTERM") + ": nothing of the group left after " + took + " ms");
            System.out.println((outright ? "killed outright" : "SIGTERM") + ": the group gone " + took + " ms after the signal");
            noBeats(proj);
        }
    }

    @Timeout(120)
    @Test void aProcessInANamespaceACommandMadeEndsWithTheGroup() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/unshare")), "no unshare here");
        RulePaths.jobBegins(project);
        // a command may make a user and PID namespace of its own; what runs there is still inside the group's
        run(project, "(unshare -U -p -f sh -c 'while :; do date +%s%N > beat-nested; sleep 0.1; done' </dev/null >/dev/null 2>&1 &); echo made");
        String a = "", b = "";
        for (int i = 0; i < 40 && (a.isEmpty() || a.equals(b)); i++) {
            Thread.sleep(100);
            a = b;
            b = Files.exists(project.resolve("beat-nested")) ? Files.readString(project.resolve("beat-nested")) : "";
        }
        assumeTrue(!b.isEmpty() && !a.equals(b), "unshare could not make its namespaces here");
        RulePaths.jobEnds(project);
        assertTrue(JobGroup.lastEnded(project).count() >= 2, JobGroup.lastEnded(project).toString());
        String was = Files.readString(project.resolve("beat-nested"));
        Thread.sleep(500);
        assertEquals(was, Files.readString(project.resolve("beat-nested")), "the nested one ended with the group");
    }

    @Timeout(120)
    @Test void theGroupEndsWhenItsHolderIsKilledOutright() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        run(project, LEAVE);
        JobGroup.Group g = JobGroup.of(project, Sandbox.found());
        assertTrue(JobGroup.members(g).size() >= 5);
        long t0 = System.currentTimeMillis();
        g.holder().destroyForcibly();   // the holder dies by SIGKILL: the init sees its pipe close (and its parent-death signal)
        while (inNamespace(g.pidIno()) > 0 && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20);
        assertEquals(0, inNamespace(g.pidIno()), "nothing of the group left " + (System.currentTimeMillis() - t0) + " ms after its holder was killed");
        noBeats(project);
    }

    @Timeout(120)
    @Test void aCommandEndsWithItsLaunchAndIsToldOfATerm() throws Exception {
        run(project, "true");   // the group made
        // signalled politely, the launch passes SIGTERM on to the command, which may tidy up
        Process p = Sandbox.in(project).shell("trap 'echo termed > termed; exit 7' TERM; echo up; while :; do sleep 0.05; done").redirectErrorStream(true).start();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("up", ChildOutput.line(r, p, 30_000));
        p.destroy();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        for (int i = 0; i < 100 && !Files.exists(project.resolve("termed")); i++) Thread.sleep(20);
        assertEquals("termed\n", Files.readString(project.resolve("termed")));
        // killed outright, the launch takes the command with it, at once: not at the job's end
        p = Sandbox.in(project).shell("trap '' TERM; echo up; " + beat("beat-plain", "0.05")).redirectErrorStream(true).start();
        r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("up", ChildOutput.line(r, p, 30_000));
        p.destroyForcibly();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        Thread.sleep(200);
        noBeats(project);
    }

    /**
     * A command killed outright (an OOM kill, its own kill -9, the group's end) is said as killed, with its own output: the launch in the
     * group relays SIGKILL, which has no handler to set, as it relays any other signal (frozen25 crashed there: exit 1 and a traceback).
     */
    @Timeout(60)
    @Test void aCommandKilledOutrightIsSaidAsKilledAndNothingElse() throws Exception {
        Process p = Sandbox.in(project).shell("echo before; kill -9 $$; echo after").redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals("before\n", out, "its own output and nothing else");
        assertEquals(137, p.exitValue(), "killed by SIGKILL");
    }

    @Timeout(120)
    @Test void aJvmAPythonProcessPoolAndNodeRunInside() throws Exception {
        Files.writeString(project.resolve("Hello.java"), "public class Hello { public static void main(String[] a) throws Exception {\n"
                + " var pool = java.util.concurrent.Executors.newFixedThreadPool(4); var f = pool.submit(() -> Runtime.getRuntime().availableProcessors());\n"
                + " System.out.println(\"java ran, cpus \" + f.get() + \", pid \" + ProcessHandle.current().pid()); pool.shutdown(); } }\n");
        // the fork start method: Python 3.14's default, forkserver, makes a UNIX socket, which the sandbox closes (sandbox.sockets), with a
        // group or without one, as before round 7
        Files.writeString(project.resolve("pool.py"), "from concurrent.futures import ProcessPoolExecutor\nimport os, multiprocessing as mp\n"
                + "if __name__ == '__main__':\n    with ProcessPoolExecutor(3, mp_context=mp.get_context('fork')) as e: print('pool ran', sorted(e.map(abs, [-1, -2, -3])), os.getpid())\n");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String out = run(project, "'" + java + "' Hello.java; python3 pool.py; node -e \"console.log('node ran', require('child_process').execSync('echo child').toString().trim(), process.pid)\"; "
                + "echo shell-pid=$$; readlink /proc/self 2>/dev/null || echo no-proc");
        assertTrue(out.contains("java ran, cpus"), out);
        assertTrue(out.contains("pool ran [1, 2, 3]"), out);
        if (Files.isExecutable(Path.of("/usr/bin/node"))) assertTrue(out.contains("node ran child"), out);
        if (!MAC) assertTrue(out.matches("(?s).*shell-pid=\\d+\\n\\d+\\n.*"), "the shell's own number in the group, and /proc/self its number outside: " + out);
        else assertTrue(out.contains("no-proc"), "a Mac has no /proc: " + out);
    }

    @Timeout(120)
    @Test void killMinusOneEndsTheCommandsGroupMatesAndNotThisProgram() throws Exception {
        assumeTrue(groupsHere(), NO_GROUP);
        long me = ProcessHandle.current().pid();
        run(project, LEAVE);
        JobGroup.Group g = JobGroup.of(project, Sandbox.found());
        assumeTrue(g != null, "skipped: no group was made for this job (" + JobGroup.noGroup(project) + "): kill -9 -1 is not sent outside a group");
        int before = JobGroup.members(g).size();
        // a guard first: where this program could be signalled from the command, nothing is sent
        String out = run(project, "if kill -0 " + me + " 2>/dev/null; then echo UNSAFE; exit 9; fi; kill -9 -1; echo after-kill");
        assertFalse(out.contains("UNSAFE"), out);
        assertTrue(ProcessHandle.current().isAlive());
        assertTrue(g.holder().isAlive(), "the group's holder lives");
        assertTrue(ProcessHandle.of(g.init()).map(ProcessHandle::isAlive).orElse(false), "and its init");
        System.out.println("kill -9 -1: " + before + " in the group before, " + JobGroup.members(g).size() + " after; the command said " + out.strip());
    }

    @Timeout(120)
    @Test void whereNoGroupCanBeMadeTheJobsTagFindsWhatItLeft() throws Exception {
        JobGroup.refuseForTests = true;
        RulePaths.jobBegins(project);
        run(project, LEAVE);
        // one more that, sent SIGTERM, starts another before it ends: found again by a later look
        Files.writeString(project.resolve("respawn.sh"), "trap 'sh -c \"" + beat("beat-respawned", "0.1") + "\" </dev/null >/dev/null 2>&1 & exit 0' TERM\n"
                + "while :; do sleep 0.1; done\n");
        run(project, "(sh respawn.sh </dev/null >/dev/null 2>&1 &)");
        assertNull(JobGroup.of(project, Sandbox.found()));
        assertTrue(run(project, SEE).contains("alive-plain"));
        String tag = JobGroup.tag(project);
        assertTrue(JobGroup.tagged(tag).size() >= 5, "found by the job's tag: " + JobGroup.tagged(tag));
        RulePaths.jobEnds(project);
        JobGroup.Ended e = JobGroup.lastEnded(project);
        assertFalse(e.grouped());
        assertTrue(e.count() >= 5, e.toString());
        noBeats(project);
        assertTrue(Files.exists(project.resolve("beat-respawned")), "the one started at SIGTERM ran");
        String was = Files.readString(project.resolve("beat-respawned"));
        Thread.sleep(500);
        assertEquals(was, Files.readString(project.resolve("beat-respawned")), "and was found and ended too");
        assertTrue(JobGroup.tagged(tag).isEmpty(), "none carries it now");
        assertEquals("none\n", run(project, "echo ${CODEZAIKU_JOB:-none}"), "the end's own git carries no tag");
        assertEquals(e, JobGroup.end(project));
        // the sentence: on macOS one plain sentence of what may be left (JobGroup.MAC_NOTE), elsewhere the tag's
        String said = MAC ? "On macOS a process that put itself in a session of its own, or that a program outside the sandbox started, may still be running."
                : "This machine gives the job no group of its own (refused for this test, as on a machine that gives no user namespace), so a process a "
                + "command left running that clears its environment, or that a program started outside the sandbox, may outlive the job; those found by "
                + "the job's tag were ended with it.";
        assertTrue(JobGroup.line(e).endsWith("ended with it: " + String.join(", ", e.names()) + ". " + said), JobGroup.line(e));
    }

    /** The helper where this account may make no user namespace: a namespace of this test's own whose limit is 0, the helper run in it. */
    @Timeout(60)
    @Test void whereNoUserNamespaceMayBeMadeTheHelperSaysSoAndThePersonReadsWhy() throws Exception {
        assumeTrue(Sandbox.found().kind() == Sandbox.Kind.LANDLOCK, "skipped: the helper is Landlock's, on Linux (macOS's sandbox makes no group, its end by the job's tag is shown by whereNoGroupCanBeMade…)");
        // where this machine refuses one already, the helper is asked as it is; elsewhere in a namespace of the test's own whose limit is 0
        List<String> cmd = groupsHere()
                ? List.of("/usr/bin/unshare", "-Ur", "sh", "-c", "echo 0 > /proc/sys/user/max_user_namespaces || exit 99; exec \"$0\" -I -S \"$1\" --group",
                        Sandbox.found().launcher(), Sandbox.helper().toString())
                : List.of(Sandbox.found().launcher(), "-I", "-S", Sandbox.helper().toString(), "--group");
        assumeTrue(!groupsHere() || Files.isExecutable(Path.of("/usr/bin/unshare")), "no unshare here");
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null"))).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assumeTrue(p.exitValue() != 99, "no namespace of the test's own with a limit here: " + out);
        assertEquals(125, p.exitValue(), out);
        assertTrue(out.startsWith("sandbox: no group for the job ("), out);
        assertEquals("this account may not make a user namespace here", JobGroup.whyNone(out.lines().findFirst().orElse(null)));
        assertEquals("the sandbox's helper made none", JobGroup.whyNone(null));
    }

    @Timeout(120)
    @Test void withNoSandboxTheJobsTagIsWhatEndsItsLeftovers() throws Exception {
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.NONE, "none here", 0, false, null));
        RulePaths.jobBegins(project);
        run(project, LEAVE);
        assertTrue(run(project, SEE).contains("alive-plain"));
        RulePaths.jobEnds(project);
        JobGroup.Ended e = JobGroup.lastEnded(project);
        assertFalse(e.grouped());
        assertTrue(e.count() >= 5, e.toString());
        noBeats(project);
        assertEquals(MAC ? JobGroup.MAC_NOTE
                : "This machine gives the job no group of its own (its commands ran with no sandbox), so a process a command left running that "
                + "clears its environment, or that a program started outside the sandbox, may outlive the job; those found by the job's tag were ended "
                + "with it.", JobGroup.note(e));
        assertTrue(JobGroup.line(e).startsWith("sandbox: " + e.count() + " processes still running at the job's end were ended with it: "), JobGroup.line(e));
        // an ordinary job with no sandbox: its first line said its commands are not sandboxed, and its end says nothing more
        RulePaths.jobBegins(project);
        run(project, "true");
        RulePaths.jobEnds(project);
        assertEquals(0, JobGroup.lastEnded(project).count());
        assertNull(JobGroup.line(JobGroup.lastEnded(project)));
        assertNotNull(JobGroup.note(JobGroup.lastEnded(project)), "the document's note still says it");
    }

    /** Round 8b: on macOS a job that left nothing running says nothing at its end, in a sandbox too; its document's note is the one sentence. */
    @Timeout(60)
    @Test void onMacOsAJobThatLeftNothingSaysNothingAtItsEnd() throws Exception {
        assumeTrue(MAC, "skipped: macOS alone (elsewhere a job with no group says why at its end, as round 7 has it)");
        RulePaths.jobBegins(project);
        run(project, "echo plain");
        RulePaths.jobEnds(project);
        JobGroup.Ended e = JobGroup.lastEnded(project);
        assertEquals(0, e.count());
        assertNull(JobGroup.line(e), "nothing ended, nothing said");
        assertEquals("On macOS a process that put itself in a session of its own, or that a program outside the sandbox started, may still be running.",
                JobGroup.note(e));
    }
}
