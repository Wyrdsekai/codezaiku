package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 7b, item 7, under this machine's sandbox with a stand-in model: what run runs in the sandbox after the loop (the caller's
 * check, the project's tests for the verdict and for --report) runs inside the job's group, which ends after it and before the end's
 * own git. A server a command left running for the tests is there for the check; what the check or the tests leave running is counted
 * in leftRunning and gone after the job; after the job's end nothing is launched for it but CodeZaiku's own git (run with --check, with
 * --report, with neither, and a review whose model ran a command). Every process here writes into the test's folder and nothing else;
 * what is still running in that folder after each test is ended by its number and counted (none is expected).
 */
class RunJobGroupTest {

    @TempDir Path tmp;
    String realHome;

    /**
     * A free loopback port, for the server a job leaves for its check: asked of the system once for the class, not a number of the test's
     * own, so that two test JVMs of one run (forks) never ask for the same one.
     */
    static final int PORT = freePort();

    static int freePort() {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    @BeforeEach void before() throws Exception {
        tmp = tmp.toRealPath();
        Sandbox.Found machine = Sandbox.probe();
        // Landlock's sandbox (a group where a user namespace can be made, else the tag), or macOS's (the tag, found with ps -E): round 8
        assumeTrue(machine.on(), "skipped: no sandbox on this machine (" + machine.why() + ")");
        realHome = RunPins.homeAt(tmp.resolve("home"));
        Sandbox.forTests(machine);
        RulePaths.forgetForTests();
        JobGroup.recordAfterEndForTests(true);
    }

    @AfterEach void after() {
        JobGroup.recordAfterEndForTests(false);
        RulePaths.forgetForTests();   // every group ended
        Sandbox.forTests(null);
        if (realHome != null) RunPins.homeBack(realHome);
        List<Long> left = inFolder(tmp);
        for (Long pid : left) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        assertEquals(List.of(), left, "nothing of the test's still running in its folder");
    }

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    /** A command in a session of its own: setsid where there is one, else perl's POSIX::setsid (a Mac has no setsid program). */
    static final String DETACH = MAC ? "perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV' --" : "setsid";

    /**
     * A beat in a session of its own: setsid and a shell loop on Linux; on macOS a Python that calls setsid itself, as macOS shows no
     * environment of its own programs and one of those in a session of its own is found by neither the tag nor a group (the note says
     * so, and onMacOsAProgramOfMacOsOwnInASessionOfItsOwnIsSaid… shows it).
     */
    static String detachedBeat(String file) {
        return MAC ? "python3 -c \"import os, time, itertools; os.setsid(); [(open('" + file + "', 'w').write(str(i)), time.sleep(0.1)) for i in itertools.count()]\""
                : DETACH + " sh -c '" + beat(file) + "'";
    }

    /** The name of the beat in a session of its own: its shell, or on macOS the Python (Xcode's: Python; a python.org one: python3). */
    static final String ALONE = MAC ? "Python" : "sh";

    /** A sleep in a session of its own, as above. */
    static String detachedSleep(int seconds) {
        return MAC ? "python3 -c \"import os, time; os.setsid(); time.sleep(" + seconds + ")\"" : DETACH + " sleep " + seconds;
    }

    /** A shell loop that writes a growing count into {@code file} every 0.1 s (macOS's date has no %N). */
    static String beat(String file) { return "i=0; while :; do i=$((i+1)); echo $i > " + file + "; sleep 0.1; done"; }

    /** The processes of this account whose working folder lies in {@code dir}, by their numbers: from /proc on Linux, from lsof on macOS. */
    static List<Long> inFolder(Path dir) {
        if (MAC) return inFolderMac(dir);
        List<Long> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(Path.of("/proc"))) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (n.isEmpty() || !Character.isDigit(n.charAt(0)) || Long.parseLong(n) == ProcessHandle.current().pid()) continue;
                try {
                    String cwd = Files.readSymbolicLink(p.resolve("cwd")).toString();
                    if (cwd.startsWith(dir.toString())) out.add(Long.parseLong(n));
                } catch (IOException | RuntimeException e) {
                    // gone, or not this account's
                }
            }
        } catch (IOException e) {
            // no /proc
        }
        return out;
    }

    static List<Long> inFolderMac(Path dir) {
        List<Long> out = new ArrayList<>();
        try {
            Process p = new ProcessBuilder("/usr/sbin/lsof", "-a", "-u", System.getProperty("user.name"), "-d", "cwd", "-Fpn").redirectErrorStream(true).start();
            long pid = -1;
            for (String l : ChildOutput.all(p, 30_000).split("\n")) {
                if (l.startsWith("p")) { try { pid = Long.parseLong(l.substring(1)); } catch (NumberFormatException e) { pid = -1; } }
                else if (l.startsWith("n") && pid > 0 && pid != ProcessHandle.current().pid() && l.substring(1).startsWith(dir.toString())) out.add(pid);
            }
            p.waitFor(30, TimeUnit.SECONDS);
        } catch (IOException e) {
            // no lsof
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    static boolean listening(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** A stand-in model that runs {@code command} once, then is done. */
    static RecordingModel runsOnce(String command) throws Exception {
        return new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"Done.\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", command)));
    }

    /** After the job's end, only CodeZaiku's own git was launched for it. */
    static void onlyGitAfterTheEnd() {
        List<String> after = JobGroup.afterEndForTests();
        System.out.println("launched after the job's end: " + after.size() + " " + after.stream().map(l -> l.length() > 60 ? l.substring(0, 60) + "…" : l).toList());
        for (String l : after) assertTrue(l.startsWith("git "), "launched after the job's end: " + l + " (all: " + after + ")");
    }

    static void stillAfter(Path file) throws Exception {
        assertTrue(Files.exists(file), file + " was written");
        String was = Files.readString(file);
        Thread.sleep(500);
        assertEquals(was, Files.readString(file), file.getFileName() + " still beats after the job");
    }

    /** A gradle project whose tests leave a sleep and a setsid writer running, and pass. */
    static Path testsLeaveProcesses(Path dir) throws Exception {
        Path proj = RunPins.project(dir);
        Files.writeString(proj.resolve("build.gradle"), "// the build of this project\n");
        Path g = Files.writeString(proj.resolve("gradlew"), "#!/bin/sh\n"
                + "[ \"$1\" = --version ] && exit 0\n"   // a wrapper that can start answers its version (ProjectFacts)
                + "(sleep 304 >/dev/null 2>&1 &)\n"
                + "(" + detachedBeat("beat-tests") + " >/dev/null 2>&1 &)\n"
                + "sleep 0.3\n"
                + "mkdir -p build/test-results/test\n"
                + "printf '<testsuite name=\"t\" tests=\"1\" failures=\"0\" errors=\"0\">\\n</testsuite>\\n' > build/test-results/test/TEST-t.xml\n"
                + "exit 0\n");
        assertTrue(g.toFile().setExecutable(true));
        return proj;
    }

    /** Where there is no group (macOS): the document says so, and its note is the one plain sentence of what may be left (round 8b). */
    static void noteSaid(JsonNode doc) {
        JsonNode l = doc.path("leftRunning");
        assertFalse(l.path("grouped").asBoolean(true), l.toString());
        assertEquals("On macOS a process that put itself in a session of its own, or that a program outside the sandbox started, may still be running.",
                l.path("note").asText(), l.toString());
        assertEquals(JobGroup.note(new JobGroup.Ended(0, List.of(), false, "macOS's sandbox makes none")), l.path("note").asText(), l.toString());
    }

    static void counted(JsonNode doc, int least, String... names) {
        JsonNode l = doc.path("leftRunning");
        assertTrue(l.path("count").asInt(0) >= least, "counted: " + l);
        for (String n : names) assertTrue(l.path("names").toString().contains("\"" + n), n + " named: " + l);
    }

    /**
     * The options of a job with a status file, as every job an agent starts over MCP has one: a file outside the workspace, written at
     * once and then every second, so that writes fall before the job's first command and between its commands. None: no status file.
     */
    String[] withStatus(boolean status, String... argv) throws Exception {
        List<String> out = new ArrayList<>(List.of(argv));
        if (!status) return out.toArray(new String[0]);
        Config.set(StatusFile.EVERY, "1");
        Path file = Files.createDirectories(tmp.resolve("outside")).resolve("status-" + STATUS_FILES.incrementAndGet() + ".json");
        out.addAll(List.of("--status-file", file.toString()));
        lastStatus = file;
        return out.toArray(new String[0]);
    }

    static final AtomicInteger STATUS_FILES = new AtomicInteger();
    Path lastStatus;

    /** The status file's last write is the document whole: its leftRunning is the one on stdout. */
    void statusEndsAsTheDocument(boolean status, JsonNode doc) throws Exception {
        if (!status) return;
        JsonNode end = RecordingModel.J.readTree(Files.readString(lastStatus));
        assertEquals("ended", end.path("state").asText(), end.toString());
        assertEquals(doc.path("leftRunning"), end.path("leftRunning"), "the status file's last write holds the document's leftRunning");
    }

    @Timeout(180)
    @Test void aServerAJobLeftRunningIsThereForTheCallersCheckAndGoneAfterTheJob() throws Exception { serverLeftForTheCheck(false); }

    /** Round 13: the same with a status file. Its writes while the job ran ended the job's group before the first command (found 12-15). */
    @Timeout(180)
    @Test void withAStatusFileAServerAJobLeftRunningIsThereForTheCallersCheckAndGoneAfterTheJob() throws Exception { serverLeftForTheCheck(true); }

    void serverLeftForTheCheck(boolean status) throws Exception {
        assumeTrue(!listening(PORT), "port " + PORT + " is taken on this machine");
        Path proj = RunPins.project(tmp);
        // the project's own fixture server, as a project whose tests need one has it; started by the job under a timeout, as the shell
        // tool asks of a server, and left running for the tests
        Files.writeString(proj.resolve("fixture.py"), "import http.server\n"
                + "class H(http.server.BaseHTTPRequestHandler):\n"
                + "    def do_GET(self):\n        self.send_response(200); self.end_headers(); self.wfile.write(b'ok')\n"
                + "    def log_message(self, *a): pass\n"
                + "http.server.HTTPServer(('127.0.0.1', " + PORT + "), H).serve_forever()\n");
        String start = "(python3 fixture.py >/dev/null 2>&1 &); for i in $(seq 1 100); do "
                + "python3 -c \"import socket; socket.create_connection(('127.0.0.1', " + PORT + "), 1)\" 2>/dev/null && break; sleep 0.1; done; echo up";
        String check = "python3 -c \"import urllib.request; urllib.request.urlopen('http://127.0.0.1:" + PORT + "/', timeout=5).read(); print('the server answered')\"";
        try (RecordingModel m = runsOnce(start)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, withStatus(status, "--drive", m.url(), "--model", "stand-in", "--check", check));
            assertEquals(0, r.doc().path("check").path("exit").asInt(-1), "the check met the server: " + r.doc());
            assertEquals("success", r.doc().path("status").asText(), r.doc().toString());
            counted(r.doc(), 1);
            // the fixture's program by its own name: python3 here, Python where it is Xcode's (a Mac's python3)
            assertTrue(r.doc().path("leftRunning").path("names").toString().matches("(?s).*\"(python3[.0-9]*|Python)\".*"), r.doc().path("leftRunning").toString());
            if (MAC) noteSaid(r.doc());
            statusEndsAsTheDocument(status, r.doc());
        }
        assertFalse(listening(PORT), "the server ended with the job");
        onlyGitAfterTheEnd();
    }

    /** The beats changed: each of the files given counts on while the command watches it for up to two seconds. */
    static String seen(String... files) {
        StringBuilder b = new StringBuilder();
        for (String f : files) b.append("a=$(cat ").append(f).append(" 2>/dev/null); i=0; while [ $i -lt 20 ]; do sleep 0.1; ")
                .append("b=$(cat ").append(f).append(" 2>/dev/null); [ -n \"$a\" ] && [ -n \"$b\" ] && [ \"$a\" != \"$b\" ] && { echo alive-").append(f)
                .append("; break; }; i=$((i+1)); done; ");
        return b.toString();
    }

    /**
     * Round 8, on Linux and on macOS (where it is the end of a job with no group, by the tag): a command leaves a plain process and one
     * in a session of its own; the next command meets them; the caller's check meets them, before the job ends; the job's end ends
     * them, and leftRunning counts them (on macOS with grouped false and the note).
     */
    @Timeout(180)
    @Test void whatACommandLeavesMeetsTheNextCommandAndTheCheckAndEndsWithTheJob() throws Exception {
        Path proj = RunPins.project(tmp);
        String leave = "(" + beat("beat-plain") + ") </dev/null >/dev/null 2>&1 & (" + detachedBeat("beat-alone") + " </dev/null >/dev/null 2>&1 &); echo left";
        String next = seen("beat-plain", "beat-alone");
        String check = "[ -n \"$(" + seen("beat-plain") + ")\" ] && [ -n \"$(" + seen("beat-alone") + ")\" ]";
        try (RecordingModel m = new RecordingModel(req -> {
            int n = 0;
            for (JsonNode msg : req.path("messages")) if ("assistant".equals(msg.path("role").asText())) n += msg.path("tool_calls").size();
            return n == 0 ? RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", leave))
                    : n == 1 ? RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", next))
                    : RecordingModel.calls("task_done", "{\"summary\":\"Done.\"}");
        })) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", check);
            String answered = m.requests().toString();
            assertTrue(answered.contains("alive-beat-plain") && answered.contains("alive-beat-alone"), "the next command met both: " + answered);
            assertEquals(0, r.doc().path("check").path("exit").asInt(-1), "the check met both, before the job ended: " + r.doc());
            counted(r.doc(), 2);
            if (MAC) noteSaid(r.doc());
        }
        stillAfter(proj.resolve("beat-plain"));
        stillAfter(proj.resolve("beat-alone"));
        assertEquals(List.of(), inFolder(proj), "nothing of the job's runs in the project");
        onlyGitAfterTheEnd();
    }

    /**
     * Round 8, macOS alone: one of macOS's own programs (a shell, its sleep) that a command sent off in a session of its own is found by
     * neither the job's tag (macOS shows no environment of its own programs) nor a group of its commands; it outlives the job, and the
     * document's note says that it may (round 8b: one plain sentence). The test ends it by its number.
     */
    @Timeout(180)
    @Test void onMacOsAProgramOfMacOsOwnInASessionOfItsOwnIsSaidAndOutlivesTheJob() throws Exception {
        assumeTrue(MAC, "skipped: macOS alone (elsewhere the job's group, or the tag, finds it)");
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = runsOnce("(" + DETACH + " sh -c '" + beat("beat-own") + "' </dev/null >/dev/null 2>&1 &); echo left")) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            noteSaid(r.doc());
            assertTrue(r.doc().path("leftRunning").path("note").asText().contains("a process that put itself in a session of its own"), r.doc().toString());
        }
        String was = Files.readString(proj.resolve("beat-own"));
        Thread.sleep(500);
        assertFalse(was.equals(Files.readString(proj.resolve("beat-own"))), "it outlived the job, as the note says it may");
        List<Long> left = inFolder(proj);
        assertFalse(left.isEmpty(), "found by its working folder");
        for (Long pid : left) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);   // ended by its number
        assertTrue(until(() -> inFolder(proj).isEmpty()), "and gone");
    }

    static boolean until(BooleanSupplier check) throws InterruptedException {
        for (int i = 0; i < 50 && !check.getAsBoolean(); i++) Thread.sleep(100);
        return check.getAsBoolean();
    }

    @Timeout(180)
    @Test void whatTheCallersCheckLeavesRunningIsCountedAndEndedWithTheJob() throws Exception { checkLeaves(false); }

    /** Round 13: the same with a status file. */
    @Timeout(180)
    @Test void withAStatusFileWhatTheCallersCheckLeavesRunningIsCountedAndEndedWithTheJob() throws Exception { checkLeaves(true); }

    void checkLeaves(boolean status) throws Exception {
        Path proj = RunPins.project(tmp);
        String check = "(sleep 303 >/dev/null 2>&1 &); (" + detachedBeat("beat-check") + " >/dev/null 2>&1 &); sleep 0.3; exit 0";
        try (RecordingModel m = runsOnce("echo hello")) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, withStatus(status, "--drive", m.url(), "--model", "stand-in", "--check", check));
            assertEquals(0, r.doc().path("check").path("exit").asInt(-1), r.doc().toString());
            counted(r.doc(), 2, "sleep", ALONE);
            if (MAC) noteSaid(r.doc());
            statusEndsAsTheDocument(status, r.doc());
        }
        stillAfter(proj.resolve("beat-check"));
        assertEquals(List.of(), inFolder(proj), "nothing the check started runs in the project");
        onlyGitAfterTheEnd();
    }

    @Timeout(180)
    @Test void whatTheProjectsOwnTestsLeaveRunningIsCountedAndEndedWithTheJob() throws Exception { testsLeave(false); }

    /** Round 13: the same with a status file. */
    @Timeout(180)
    @Test void withAStatusFileWhatTheProjectsOwnTestsLeaveRunningIsCountedAndEndedWithTheJob() throws Exception { testsLeave(true); }

    void testsLeave(boolean status) throws Exception {
        for (boolean report : new boolean[]{false, true}) {
            Path proj = testsLeaveProcesses(Files.createDirectories(tmp.resolve(report ? "report" : "verdict")));
            JobGroup.recordAfterEndForTests(true);
            try (RecordingModel m = runsOnce("echo hello")) {
                List<String> argv = new ArrayList<>(List.of("--drive", m.url(), "--model", "stand-in"));
                if (report) argv.add("--report");
                RunPins.Ran r = RunPins.run(proj, RunPins.TASK, withStatus(status, argv.toArray(new String[0])));
                assertTrue(r.doc().path("testsRan").asBoolean(false), (report ? "--report: " : "") + r.doc());
                counted(r.doc(), 2, "sleep", ALONE);
                if (MAC) noteSaid(r.doc());
                statusEndsAsTheDocument(status, r.doc());
            }
            stillAfter(proj.resolve("beat-tests"));
            assertEquals(List.of(), inFolder(proj), "nothing the tests started runs in the project");
            onlyGitAfterTheEnd();
        }
    }

    @Timeout(180)
    @Test void aReviewWhoseModelRanACommandLaunchesOnlyGitAfterItsEnd() throws Exception {
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        AtomicInteger ids = new AtomicInteger();
        try (RecordingModel m = new RecordingModel(req -> {
            ObjectNode call = !RunPins.called(req, "shell")
                    ? RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command",
                            "(sleep 305 >/dev/null 2>&1 &); (" + detachedSleep(306) + " >/dev/null 2>&1 &); echo looked"))
                    : !RunPins.called(req, "report_finding")
                    ? RecordingModel.calls("report_finding", RecordingModel.J.createObjectNode().put("severity", "high").put("file", "calc.py")
                            .put("existing_code", "    return a * b").put("problem", "add multiplies its arguments instead of adding them"))
                    : RecordingModel.calls("task_done", "{\"summary\":\"One defect reported.\"}");
            ((ObjectNode) call.path("tool_calls").get(0)).put("id", "c" + ids.incrementAndGet());
            return call;
        })) {
            RunVerb.Args a = RunVerb.Args.parseReview(new String[]{proj.toString(), "--uncommitted", "--output-format", "json", "--drive", m.url(), "--model", "stand-in"});
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RunVerb.State s = new RunVerb.State(a, proj.toAbsolutePath().normalize(), new PrintStream(out, true, StandardCharsets.UTF_8));
            s.baseline();
            ReviewVerb.execute(s);
            s.statusEnds(System.currentTimeMillis() + 10_000);
            JsonNode doc = RecordingModel.J.readTree(out.toString(StandardCharsets.UTF_8));
            assertEquals("reviewed", doc.path("status").asText(), doc.toString());
        }
        // a review's commands may only read the project: what its command left is found by its working folder, the project
        assertEquals(List.of(), inFolder(proj), "nothing the review's command started runs in the project");
        onlyGitAfterTheEnd();
    }
}
