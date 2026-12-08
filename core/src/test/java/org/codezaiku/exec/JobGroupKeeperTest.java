package org.codezaiku.exec;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 8b: on macOS each launch of a job with no group runs in a session of its own with a KEEPER in it ({@link JobGroup#LEAD}), and
 * <b>CodeZaiku signals by a group's number only while a process of its own, known by its number AND its start time, has been a member of
 * that group without a break since the launch.</b> While such a member lives the system cannot give the group's number to anyone else (nor
 * make a session of that number), so every process in the launch's session is the launch's. A record whose keeper is gone signals nothing,
 * though a process of somebody else's now leads a session and a group of that number (the reviewer's case, built here by writing the record).
 *
 * <p>The lead is macOS's, but it is perl and /bin/ps only, so the keeper's own life (it ends when its launch left nothing, stays while
 * something is left, ends what is left when the program is killed outright, holds none of the command's output) is shown on Linux too,
 * where only a test leads and the launch is a process group. The job's end by a launch's number, and what a command under macOS's sandbox
 * can do to its keeper, are macOS's alone. Every process here is the test's own or its launches'; each is ended by its handle, or by the
 * job's end, and counted gone.
 */
class JobGroupKeeperTest {

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    @TempDir Path tmp;
    String realHome;
    Path project;
    final List<Process> started = new ArrayList<>();
    final List<Long> groups = new ArrayList<>();

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        assumeTrue(Programs.find(null, "perl").found() && Files.isExecutable(Path.of("/bin/ps")),
                "skipped: no perl or no /bin/ps here (the lead is macOS's, which has both)");
        project = Files.createDirectories(tmp.resolve("proj"));
    }

    @AfterEach void after() throws Exception {
        RulePaths.forgetForTests();   // every job's end: what its launches left, by their tag and their kept groups
        for (Process p : started) { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }
        for (long g : groups) assertTrue(until(() -> inGroup(g).isEmpty(), 5000), "nothing of the test's groups is left: " + inGroup(g));
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** A launch of {@code script} for the job tagged {@code tag}, led as macOS leads it; {@code program}, when given, stands for this program. */
    Process led(Path in, String tag, String script, Long program) throws IOException {
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put(JobGroup.TAG, tag);
        List<String> cmd = new ArrayList<>(JobGroup.leading(tag, List.of("/bin/sh", "-c", script), env));
        assertEquals(JobGroup.LEAD, cmd.get(2), "led: " + cmd);
        assertEquals(String.valueOf(ProcessHandle.current().pid()), cmd.get(4), "the keeper watches this program");
        if (program != null) cmd.set(4, String.valueOf(program));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(in.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(env);
        Process p = pb.start();
        started.add(p);
        return p;
    }

    /** All a process wrote, read within {@code millis}; null when its output was still open then (something holds it). */
    static String read(Process p, long millis) throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try { got.set(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)); } catch (IOException e) { got.set("read failed: " + e); }
        });
        t.join(millis);
        return got.get();
    }

    /** The launch recorded last for {@code tag}, waited for; its group kept for the count at the end. */
    JobGroup.Launch last(String tag) throws Exception {
        assertTrue(until(() -> !JobGroup.launches(tag).isEmpty(), 3000), "the launch is recorded");
        List<JobGroup.Launch> all = JobGroup.launches(tag);
        JobGroup.Launch l = all.get(all.size() - 1);
        groups.add(l.leader());
        return l;
    }

    /** The launch of {@code p} (its process is the launch's leader), waited for: the job's own git may have been launched before it. */
    JobGroup.Launch of(String tag, Process p) throws Exception {
        assertTrue(until(() -> JobGroup.launches(tag).stream().anyMatch(l -> l.leader() == p.pid()), 3000), "the launch is recorded");
        JobGroup.Launch l = JobGroup.launches(tag).stream().filter(x -> x.leader() == p.pid()).findFirst().orElseThrow();
        groups.add(l.leader());
        return l;
    }

    /** The processes now in group {@code g}, by /bin/ps. */
    static List<Long> inGroup(long g) {
        List<Long> out = new ArrayList<>();
        try {
            Process ps = new ProcessBuilder("/bin/ps", "-A", "-o", "pid=", "-o", "pgid=").redirectErrorStream(true).start();
            String text = ChildOutput.all(ps, 10_000);
            ps.waitFor(10, TimeUnit.SECONDS);
            JobGroup.pgids(text).forEach((pid, pg) -> { if (pg == g) out.add(pid); });
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    static boolean until(BooleanSupplier ok, long millis) throws InterruptedException {
        long by = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < by) { if (ok.getAsBoolean()) return true; Thread.sleep(50); }
        return ok.getAsBoolean();
    }

    static String beat(String file) { return "i=0; while :; do i=$((i+1)); echo $i > " + file + "; sleep 0.1; done"; }

    static long startSecond(Process p) { return p.toHandle().info().startInstant().orElseThrow().getEpochSecond(); }

    // ── the keeper's own life (perl and /bin/ps: shown on both systems) ────────────────────────────────────────────

    /** A launch that leaves nothing: its answer comes back as fast as without the lead (the keeper holds none of it), and its keeper ends. */
    @Test void aLaunchThatLeavesNothingAnswersAtOnceAndItsKeeperEnds() throws Exception {
        String tag = JobGroup.tag(project);
        long plain = Long.MAX_VALUE, withLead = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            Process p = new ProcessBuilder("/bin/sh", "-c", "echo hi").redirectErrorStream(true).start();
            assertEquals("hi\n", read(p, 5000));
            assertTrue(p.waitFor(5, TimeUnit.SECONDS));
            plain = Math.min(plain, (System.nanoTime() - t0) / 1_000_000);
            t0 = System.nanoTime();
            Process q = led(project, tag, "echo hi", null);
            assertEquals("hi\n", read(q, 5000), "the command's answer, whole, and its output closed with it");
            assertTrue(q.waitFor(5, TimeUnit.SECONDS));
            withLead = Math.min(withLead, (System.nanoTime() - t0) / 1_000_000);
        }
        System.out.println("a command, best of five: " + plain + " ms as it is, " + withLead + " ms led");
        assertTrue(withLead < plain + 150, "led, the answer comes back as fast: " + withLead + " ms against " + plain + " ms");
        JobGroup.Launch l = last(tag);
        assertTrue(l.keeper() != l.leader() && l.began() > 0 && l.keeperSecond() >= l.began(), l.toString());
        assertTrue(until(() -> JobGroup.keeperStart(l) == null, 3000), "the keeper ends once its launch has ended and left nothing");
        assertTrue(inGroup(l.leader()).isEmpty(), "and the group is gone: " + inGroup(l.leader()));
        for (JobGroup.Launch each : JobGroup.launches(tag)) assertTrue(until(() -> JobGroup.keeperStart(each) == null, 3000), "every one of the five: " + each);
        List<String> lines = Files.readAllLines(JobGroup.launchesOf(tag));
        for (JobGroup.Launch each : JobGroup.launches(tag)) assertTrue(lines.contains(each.keeper() + " ended"), "each ended by its own look, and said so: " + lines);
    }

    /** A launch that leaves a loop: its answer comes back at once, its keeper stays with the loop, and the job's end ends both, the keeper last. */
    @Test void aLaunchThatLeavesALoopKeepsItsKeeperAndTheJobsEndEndsBoth() throws Exception {
        String tag = JobGroup.tag(project);
        long t0 = System.nanoTime();
        Process p = led(project, tag, "(" + beat("beat-left") + ") </dev/null >/dev/null 2>&1 & echo left", null);
        assertEquals("left\n", read(p, 3000), "the answer, though the keeper stays: it holds none of the command's output");
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took < 2000, took + " ms");
        JobGroup.Launch l = last(tag);
        Thread.sleep(800);
        String keeper = JobGroup.keeperStart(l);
        assertNotNull(keeper, "the keeper stays while something of its launch is left: " + l);
        List<Long> in = inGroup(l.leader());
        assertTrue(in.contains(l.keeper()) && in.size() >= 2, "the keeper and the loop, in the launch's group: " + in);
        String was = Files.readString(project.resolve("beat-left"));
        Thread.sleep(300);
        assertFalse(was.equals(Files.readString(project.resolve("beat-left"))), "the loop runs");

        JobGroup.Ended e = JobGroup.end(project);
        assertTrue(e.count() >= 1, e.toString());
        assertTrue(e.names().stream().noneMatch(n -> n.startsWith("perl")), "the keeper is CodeZaiku's own, never counted: " + e.names());
        assertTrue(until(() -> inGroup(l.leader()).isEmpty(), 3000), "the loop and its keeper are gone: " + inGroup(l.leader()));
        assertNull(JobGroup.keeperStart(l));
        was = Files.readString(project.resolve("beat-left"));
        Thread.sleep(300);
        assertEquals(was, Files.readString(project.resolve("beat-left")), "the loop is ended");
        assertFalse(Files.exists(JobGroup.launchesOf(tag)), "the record goes with the job's end");
    }

    /**
     * The program killed outright (nothing of its end runs): each keeper sees it gone within a quarter of a second and ends its group, TERM
     * and then KILL two seconds later, itself with it; a loop that ignores TERM too.
     */
    @Test void theProgramKilledOutrightLeavesNothingOfALaunchsGroup() throws Exception {
        String tag = JobGroup.tag(project);
        Process program = new ProcessBuilder("sleep", "300").start();   // stands for this program
        started.add(program);
        Process p = led(project, tag, "(" + beat("beat-plain") + ") </dev/null >/dev/null 2>&1 & "
                + "(trap '' TERM; " + beat("beat-noterm") + ") </dev/null >/dev/null 2>&1 & echo left", program.pid());
        assertEquals("left\n", read(p, 3000));
        JobGroup.Launch l = last(tag);
        assertTrue(until(() -> inGroup(l.leader()).size() >= 3, 3000), "the keeper and the two loops: " + inGroup(l.leader()));
        long t0 = System.nanoTime();
        program.destroyForcibly();
        program.waitFor(10, TimeUnit.SECONDS);
        assertTrue(until(() -> inGroup(l.leader()).isEmpty(), 8000), "nothing of the group is left: " + inGroup(l.leader()));
        long took = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("the program killed outright: its launch's group gone " + took + " ms later");
        assertTrue(Files.readAllLines(JobGroup.launchesOf(tag)).contains(l.keeper() + " program-gone"), "the keeper saw the program gone");
        assertTrue(took < 4000, "within TERM, two seconds, KILL: " + took + " ms");
    }

    /** Two jobs in one program: each end ends its own launches' leftovers and keepers, and the other job's run on. */
    @Test void twoJobsInOneProgramEachEndTheirOwn() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("other"));
        String a = JobGroup.tag(project), b = JobGroup.tag(other);
        assertFalse(a.equals(b));
        assertEquals("a\n", read(led(project, a, "(" + beat("beat-a") + ") </dev/null >/dev/null 2>&1 & echo a", null), 3000));
        assertEquals("b\n", read(led(other, b, "(" + beat("beat-b") + ") </dev/null >/dev/null 2>&1 & echo b", null), 3000));
        JobGroup.Launch la = last(a), lb = last(b);
        Thread.sleep(800);
        assertNotNull(JobGroup.keeperStart(la));
        assertNotNull(JobGroup.keeperStart(lb));
        JobGroup.Ended ea = JobGroup.end(project);
        assertTrue(ea.count() >= 1, ea.toString());
        assertTrue(until(() -> inGroup(la.leader()).isEmpty(), 3000), "the first job's leftovers and keeper are gone");
        assertNotNull(JobGroup.keeperStart(lb), "the other job's keeper is not ended by the first's end");
        String was = Files.readString(other.resolve("beat-b"));
        Thread.sleep(300);
        assertFalse(was.equals(Files.readString(other.resolve("beat-b"))), "and its loop runs on");
        JobGroup.Ended eb = JobGroup.end(other);
        assertTrue(eb.count() >= 1, eb.toString());
        assertTrue(until(() -> inGroup(lb.leader()).isEmpty(), 3000), "then the other job's are gone with its end");
    }

    /**
     * A keeper is known by its number and the second it recorded as it started (that of its start as the system gives it, or up to two
     * after), and by nothing else.
     */
    @Test void aKeeperIsKnownByItsNumberAndItsStartSecond() throws Exception {
        Process x = new ProcessBuilder("sleep", "300").start();
        started.add(x);
        long s = startSecond(x);
        assertNotNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s)), "its number and its second");
        assertNotNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s + 1)), "the keeper reads the clock as it starts: the second after");
        assertNotNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s + 2)), "two after (Linux counts a start from the boot's whole second)");
        assertNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s - 1)), "a second before it started: another process that had the number");
        assertNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s + 3)), "three seconds after: another");
        x.destroyForcibly();
        x.waitFor(10, TimeUnit.SECONDS);
        assertNull(JobGroup.keeperStart(new JobGroup.Launch(1, 0, x.pid(), s)), "gone");
    }

    /**
     * On macOS a launch is a session of its own, its command the session's leader (getsid, system call 310): everything it starts stays in
     * it whatever group it moves to, and it has no terminal, so a command that asks the terminal for a password fails at once (with no
     * sandbox: "Device not configured"; under the sandbox /dev/tty is refused anyway) rather than stop in the background until the shell
     * tool's time limit, as round 8's group of its own did in a chat started in a terminal (measured on the Mac under `script`).
     */
    @Test void onMacOsALaunchIsASessionOfItsOwn() throws Exception {
        assumeTrue(MAC, "skipped: macOS alone (elsewhere only a test leads, and the launch is a process group)");
        String tag = JobGroup.tag(project);
        Process p = led(project, tag, "/usr/bin/perl -e 'my $s = syscall(310, 0); print $s == getppid() ? \"session of its own\\n\" : \"in $s\\n\"'; "
                + "(exec 3</dev/tty) 2>/dev/null && echo terminal || echo no-terminal", null);
        assertEquals("session of its own\nno-terminal\n", read(p, 5000));
        last(tag);
    }

    /**
     * The keeper's own end (the program gone) takes each process of its session with its start in the look that finds it, and signals it
     * only if that start is still the process's own just before the signal: a number that changed hands since the look is left alone.
     * The keeper's signalling, as {@link JobGroup#LEAD} has it, run on a process of the test's own: under a start it never had, not
     * signalled; under its own, ended.
     */
    @Test void theKeepersOwnEndSignalsAProcessOnlyUnderTheStartItWasSeenWith() throws Exception {
        Matcher hit = Pattern.compile("(?m)^sub hit \\{.*\\}$").matcher(JobGroup.LEAD);
        assertTrue(hit.find(), "the keeper's signalling, in the lead");
        Process x = new ProcessBuilder("sleep", "300").start();
        started.add(x);
        ProcessBuilder ps = new ProcessBuilder("/bin/ps", "-o", "lstart=", "-p", String.valueOf(x.pid()));
        ps.environment().put("LC_ALL", "C");
        ps.environment().put("TZ", "UTC0");   // the keeper's looks are in UTC, whatever the person's TZ
        Process look = ps.start();
        String start = ChildOutput.all(look, 10_000).strip();
        look.waitFor();
        assertTrue(start.matches("[A-Z][a-z]{2} [A-Z][a-z]{2} [ \\d]\\d \\d\\d:\\d\\d:\\d\\d \\d{4}"), start);
        String harness = hit.group() + "\nhit('KILL', $ARGV[0], $ARGV[1]);\n";
        // the keeper started as a person's shell with a POSIX TZ would start it (round 8c): its own look is in UTC all the same
        ProcessBuilder keeper = new ProcessBuilder("/usr/bin/perl", "-e", harness, String.valueOf(x.pid()), "Thu Jan  1 00:00:00 1970");
        keeper.environment().put("TZ", "JST-9");
        Process other = keeper.start();
        assertTrue(other.waitFor(10, TimeUnit.SECONDS));
        Thread.sleep(300);
        assertTrue(x.isAlive(), "under a start it never had: not signalled");
        ProcessBuilder ownStart = new ProcessBuilder("/usr/bin/perl", "-e", harness, String.valueOf(x.pid()), start);
        ownStart.environment().put("TZ", "JST-9");
        Process own = ownStart.start();
        assertTrue(own.waitFor(10, TimeUnit.SECONDS));
        assertTrue(x.waitFor(5, TimeUnit.SECONDS), "under its own start: ended");
    }

    // ── the job's end by a launch's number (macOS's) ─────────────────────────────────────────────────────────────

    /**
     * Round 8c, macOS: the end of a job ends what a launch left whatever this program's own zone. With a zone whose Java name ps reads
     * otherwise (Java's "GMT+09:00" from TZ=JST-9 is UTC-9 to ps; "GMT-05:00"; a zone with a half hour), the look compared every start in
     * two zones and the end ended nothing, silently (the reviewer's run). A launch leaves one of macOS's own programs (a sleep), found by
     * its session alone, so by its start too.
     */
    @Test void onMacOsTheEndEndsWhatALaunchLeftWhateverThisProgramsZone() throws Exception {
        assumeTrue(MAC, "skipped: macOS alone (elsewhere no launch is recorded and the end reads /proc)");
        TimeZone was = TimeZone.getDefault();
        try {
            for (String zone : List.of("GMT+09:00", "GMT-05:00", "Asia/Kolkata")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                Path in = Files.createDirectories(tmp.resolve("zone-" + zone.replace(':', '-').replace('/', '-')));
                String tag = JobGroup.tag(in);
                assertEquals("left\n", read(led(in, tag, "(sleep 301 </dev/null >/dev/null 2>&1 &); echo left", null), 5000));
                JobGroup.Launch l = last(tag);
                Thread.sleep(600);
                assertNotNull(JobGroup.keeperStart(l), "its keeper stays with the sleep");
                JobGroup.Ended e = JobGroup.end(in);
                assertTrue(e.count() >= 1 && e.names().contains("sleep") && e.failed() == null, zone + ": the sleep, found by its session and its start: " + e);
                assertTrue(until(() -> inGroup(l.leader()).isEmpty(), 3000), zone + ": nothing of the launch is left: " + inGroup(l.leader()));
            }
        } finally {
            TimeZone.setDefault(was);
        }
    }

    /**
     * The reviewer's case: a process of somebody else's (the test's own here) leads a session and a group whose number equals a recorded
     * launch's, and started after that launch's second. With the record's keeper gone, or a process under the keeper's number that
     * started in another second or is not in the launch, NOTHING is signalled. With a keeper alive in that session, its number and
     * second as recorded, what is in the session is the launch's and is ended, the keeper last. The coincidence is built by writing the
     * record, not by waiting for the numbers to come round.
     */
    @Test void aRecordWhoseKeeperIsGoneSignalsNothingThoughItsNumberIsAGroupsNow() throws Exception {
        assumeTrue(MAC, "skipped: macOS alone: elsewhere no launch is recorded and the end finds by the job's tag alone (Linux's group and its "
                + "fallback compare start times, round 7b)");
        String tag = JobGroup.tag(project);
        long began = Instant.now().getEpochSecond() - 5;
        // a process of somebody else's (the test's): the leader of a session and a group of its own, started after the second the record
        // names; its number is the record's launch's
        Process mine = new ProcessBuilder("/usr/bin/perl", "-e", "syscall(147) >= 0 or die; exec 'sleep', '300'").start();
        started.add(mine);
        assertTrue(until(() -> inGroup(mine.pid()).contains(mine.pid()), 3000), "it leads its group and its session");
        // a keeper gone: a process that has ended, its number recorded
        Process gone = new ProcessBuilder("/usr/bin/true").start();
        assertTrue(gone.waitFor(10, TimeUnit.SECONDS));
        long goneSecond = Instant.now().getEpochSecond();
        // a process that lives under a recorded keeper's number: recorded with another second than its start, and with its own second
        // but outside the group (a keeper is always in its launch's group)
        Process another = new ProcessBuilder("sleep", "300").start();
        started.add(another);
        Files.createDirectories(JobGroup.launchesOf(tag).getParent());
        Files.writeString(JobGroup.launchesOf(tag), mine.pid() + " " + began + " " + gone.pid() + " " + goneSecond + "\n"
                + mine.pid() + " " + began + " " + another.pid() + " " + (startSecond(another) - 100) + "\n"
                + mine.pid() + " " + began + " " + another.pid() + " " + startSecond(another) + "\n");
        JobGroup.Ended e = JobGroup.end(project);
        assertEquals(0, e.count(), "nothing is the job's: " + e);
        assertTrue(mine.isAlive(), "NOT signalled: the group's number is somebody else's now");
        assertTrue(another.isAlive(), "nor the process under the keeper's number");
        assertEquals(List.of(mine.pid()), inGroup(mine.pid()));

        // the control: a group with its keeper in it, alive, its number and second as recorded: the launch's, ended, the keeper last
        Path second = Files.createDirectories(tmp.resolve("second"));
        String tag2 = JobGroup.tag(second);
        Process leader = new ProcessBuilder("/usr/bin/perl", "-e", "syscall(147) >= 0 or die; if (!fork) { exec 'sleep', '301' } exec 'sleep', '302'").start();
        started.add(leader);
        assertTrue(until(() -> inGroup(leader.pid()).size() == 2, 3000), "the leader and its keeper: " + inGroup(leader.pid()));
        long keeper = inGroup(leader.pid()).stream().filter(x -> x != leader.pid()).findFirst().orElseThrow();
        long keeperSecond = ProcessHandle.of(keeper).orElseThrow().info().startInstant().orElseThrow().getEpochSecond();
        groups.add(leader.pid());
        Files.writeString(JobGroup.launchesOf(tag2), leader.pid() + " " + began + " " + keeper + " " + keeperSecond + "\n");
        JobGroup.Ended e2 = JobGroup.end(second);
        assertEquals(1, e2.count(), "the leader, the group's one member but its keeper: " + e2);
        assertTrue(until(() -> inGroup(leader.pid()).isEmpty(), 3000), "both gone, the keeper last: " + inGroup(leader.pid()));
        assertTrue(mine.isAlive(), "and the first one still lives");
    }

    /**
     * A command under macOS's sandbox cannot signal its keeper, which is outside it: not by {@code kill} on its number, not by {@code kill 0}
     * or {@code kill -9 -$$} to its group, not by {@code pkill}. While the command runs its keeper cannot have ended by itself, so its
     * being alive after the first three shows each refused; after {@code kill -9 -$$} has ended the command, the keeper writes "ended"
     * under its number once it has looked at the group, which a keeper killed could not. What the command sees of its group is printed.
     */
    @Test void aCommandUnderMacOsSandboxCannotSignalItsKeeper() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(MAC && real.kind() == Sandbox.Kind.SEATBELT && real.on(), "skipped: macOS's sandbox alone (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        RulePaths.jobBegins(project);
        String tag = JobGroup.tag(project);
        String file = JobGroup.launchesOf(tag).getFileName().toString();
        Process p = Sandbox.in(project).shell("read k; trap '' TERM; echo \"the group as the command sees it:\"; ps -A -o pid=,pgid=,command= 2>&1 | cut -c1-60; "
                + "kill -TERM 0; echo \"kill -TERM 0: $?\"; kill -9 $k; echo \"kill -9 keeper: $?\"; pkill -9 -f '" + file + "'; echo \"pkill: $?\"; "
                + "echo signalled; read go; kill -9 -$$; echo not-reached").redirectErrorStream(true).start();
        started.add(p);
        JobGroup.Launch l = of(tag, p);
        OutputStream in = p.getOutputStream();
        in.write((l.keeper() + "\n").getBytes(StandardCharsets.UTF_8));
        in.flush();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder said = new StringBuilder();
        for (String line; (line = ChildOutput.line(r, p, 15_000)) != null && !line.equals("signalled"); ) said.append(line).append('\n');
        System.out.println("a command under macOS's sandbox, against its keeper:\n" + said);
        assertNotNull(JobGroup.keeperStart(l), "the keeper lives after kill -TERM 0, kill -9 on its number and pkill: " + said);
        assertTrue(said.toString().contains("kill -9 keeper: 1"), "refused: " + said);
        in.write("go\n".getBytes(StandardCharsets.UTF_8));
        in.flush();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        assertEquals(137, p.exitValue(), "kill -9 -$$ ended the command");
        assertFalse(ChildOutput.all(p, 10_000).contains("not-reached"));
        assertTrue(until(() -> {
            try { return Files.readAllLines(JobGroup.launchesOf(tag)).contains(l.keeper() + " ended"); } catch (IOException e) { return false; }
        }, 3000), "the keeper outlived kill -9 -$$: it looked at the group after the command and ended by itself, and said so");
        RulePaths.jobEnds(project);
        assertEquals(0, JobGroup.lastEnded(project).count(), "nothing was left: " + JobGroup.lastEnded(project));
        assertTrue(inGroup(l.leader()).isEmpty());
    }

    // ── round 9: a perl without perl's syscall (shown on both systems: the stand-in says it is darwin) ─────────────────────────────

    /**
     * A perl that says it is macOS's and whose syscall dies as one built without it does ("The syscall function is unimplemented"): the
     * system's perl with one small module of the test's, started by a script as a person's PATH would give it.
     */
    static Path darwinWithoutSyscall(Path dir) throws IOException {
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Files.writeString(lib.resolve("DarwinWithoutSyscall.pm"), "package DarwinWithoutSyscall;\n"
                + "BEGIN { $^O = \"darwin\"; *CORE::GLOBAL::syscall = sub { my (undef, $file, $line) = caller; "
                + "die \"The syscall function is unimplemented at $file line $line.\\n\" } }\n1;\n");
        Path perl = dir.resolve("perl");
        Files.writeString(perl, "#!/bin/sh\nexec /usr/bin/perl -I'" + lib + "' -MDarwinWithoutSyscall \"$@\"\n");
        assertTrue(perl.toFile().setExecutable(true));
        return perl;
    }

    /**
     * Round 9: macOS's lead on a perl without syscall (a package manager's, first on the PATH, where /usr/bin has none) runs its command
     * all the same, in a session of its own made by POSIX's setsid, and records the launch as taken by its process group. The variables
     * perl reads for itself (here another perl's module, which dies as it loads) are not the lead's; the command gets them back.
     */
    @Test void aLeadOnAPerlWithoutSyscallRunsItsCommandInASessionAndRecordsTheGroupWay() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")), "skipped: no /usr/bin/perl for the stand-in to wrap");
        Path perl = darwinWithoutSyscall(tmp.resolve("perl-first"));
        Process check = new ProcessBuilder(perl.toString(), "-e", "print \"$^O \"; syscall(147)").redirectErrorStream(true).start();
        String said = ChildOutput.all(check, 30_000);
        assertTrue(said.contains("darwin") && said.contains("The syscall function is unimplemented at -e line 1."), "the stand-in: " + said);
        Path other = Files.createDirectories(tmp.resolve("other-perl-lib"));
        Files.writeString(other.resolve("DiesOnLoad.pm"), "die \"a module of another perl\\n\";\n");
        JobGroup.leadPerlForTests(perl);
        try {
            String tag = "lead-without-syscall";
            Map<String, String> env = new LinkedHashMap<>(System.getenv());
            env.put(JobGroup.TAG, tag);
            env.put("PERL5LIB", other.toString());
            env.put("PERL5OPT", "-MDiesOnLoad");
            List<String> cmd = new ArrayList<>(JobGroup.leading(tag, List.of("/bin/sh", "-c",
                    "echo ran; echo \"$PERL5OPT|$PERL5LIB\"; python3 -c 'import os; print(os.getsid(0))'"), env));
            assertEquals(perl.toString(), cmd.get(0), "led on the stand-in");
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(project.toFile()).redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(env);
            Process p = pb.start();
            started.add(p);
            String out = read(p, 30_000);
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            assertEquals("ran\n-MDiesOnLoad|" + other + "\n" + p.pid() + "\n", out, "the command ran, with its variables, in a session of its own");
            JobGroup.Launch l = of(tag, p);
            assertFalse(l.bySession(), "recorded as taken by its process group: " + l);
            assertTrue(until(() -> ProcessHandle.of(l.keeper()).map(h -> !h.isAlive()).orElse(true), 5000), "its keeper ended with the launch");
        } finally {
            JobGroup.leadPerlForTests(null);
        }
    }
}
