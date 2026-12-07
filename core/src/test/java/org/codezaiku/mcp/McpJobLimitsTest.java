package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.codezaiku.mcp.McpKit.modern;
import static org.codezaiku.mcp.McpKit.taskParams;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 4b: where a job runs and what its arguments mean, how many run and when they end, what its process is started with, and when it
 * is dead. Every process a test starts names its home in its command line; each test ends them by their process id and checks that none
 * is left.
 */
@Timeout(value = 240, unit = TimeUnit.SECONDS)
class McpJobLimitsTest {

    @TempDir Path tmp;
    Path home;
    String was;

    @BeforeEach
    void ownHome() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the jobs are ended by their process id with signals");
        home = tmp.resolve("mcp-test-home");
        was = McpKit.homeAt(home);
    }

    @AfterEach
    void noneLeft() throws Exception {
        try {
            List<Long> left = McpKit.reap(home);
            System.out.println("processes naming " + home + " ended after the test: " + left);
            assertEquals(List.of(), McpKit.under(home), "none is left");
        } finally { if (was != null) McpKit.homeBack(was); }
    }

    static JsonNode result(JsonNode env) {
        assertFalse(env.has("error"), env.toString());
        return env.path("result");
    }

    static String text(JsonNode r) { return r.path("content").path(0).path("text").asText(); }

    static String refusedWith(JsonNode env) {
        JsonNode r = result(env);
        assertTrue(r.path("isError").asBoolean(false), "the tool's error: " + r);
        return text(r);
    }

    ObjectNode codeArgs(String project, RecordingModel m) {
        return J.createObjectNode().put("project", project).put("goal", McpKit.TASK).put("drive", m.url()).put("model", "stand-in").put("noCommit", true);
    }

    List<Path> folders() throws Exception {
        Path root = home.resolve(".codezaiku/mcp-jobs");
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> s = Files.list(root)) { return s.filter(p -> p.getFileName().toString().startsWith("j")).sorted().toList(); }
    }

    McpJobs.Job only() throws Exception {
        List<Path> f = folders();
        assertEquals(1, f.size(), f.toString());
        return new McpJobs.Job(f.get(0).getFileName().toString(), J.readTree(Files.readString(f.get(0).resolve("job.json"))).path("part").asText(), f.get(0));
    }

    static boolean gone(long pid) { return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); }

    // ── 2. where a job runs, and what its arguments mean ──────────────────────────────────────────────────────────────────────────

    /** A relative project is the server's working directory's; the job's document is the project's, not its folder's. */
    @Test
    void aRelativeProjectIsTheServersWorkingDirectorys() throws Exception {
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp).toRealPath();
            Path cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            String rel = cwd.relativize(proj).toString();
            assertFalse(Path.of(rel).isAbsolute(), rel);
            JsonNode r = result(McpServer.answer(legacy(1, "tools/call", call("code", codeArgs(rel, m)))));
            JsonNode doc = r.path("structuredContent");
            assertFalse(r.path("isError").asBoolean(true), r.toString());
            assertEquals(proj.toString(), Path.of(doc.path("workspacePath").asText()).toRealPath().toString(), doc.toString());
            assertTrue(Files.readString(proj.resolve("calc.py")).contains("def add"), "the work is in the project");
            List<String> launched = List.of(Files.readString(only().dir().resolve("launched"), StandardCharsets.UTF_8).split("\u0000"));
            assertEquals(cwd.resolve(rel).normalize().toString(), launched.get(launched.indexOf("-C") + 1), "made absolute before the child had it");
            assertTrue(McpKit.until(15_000, () -> McpKit.under(home).isEmpty()));
        }
    }

    /** A project that is no folder or begins with '-', and a scope that begins with '-' or names a patch outside the project, start nothing. */
    @Test
    void whatTheChildWouldMisreadIsRefusedBeforeAnythingStarts() throws Exception {
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp);
            Path outside = Files.writeString(tmp.resolve("outside.diff"), "--- a/x\n+++ b/x\n@@ -1 +1 @@\n-a\n+b\n");
            Files.createSymbolicLink(proj.resolve("link.diff"), outside);
            Path written = tmp.resolve("written-by-git.txt");
            assertTrue(refusedWith(McpServer.answer(legacy(1, "tools/call", call("code", codeArgs(tmp.resolve("no-such-folder").toString(), m))))).contains("is no folder"));
            assertTrue(refusedWith(McpServer.answer(legacy(2, "tools/call", call("code", codeArgs("--no-web", m))))).startsWith("project --no-web begins with '-'"));
            for (boolean newForm : List.of(true, false)) {
                ObjectNode review = J.createObjectNode().put("project", proj.toString()).put("drive", m.url()).put("model", "stand-in");
                if (newForm) review.put("brief", "Look at it.");
                String why = refusedWith(McpServer.answer(legacy(3, "tools/call", call("review", review.deepCopy().put("scope", "--output=" + written)))));
                assertTrue(why.startsWith("scope --output=" + written + " begins with '-'"), why);
                for (String scope : List.of("@" + outside, "@" + proj.resolve("link.diff"), "@/etc/hosts", "@" + proj.resolve("no-such.diff")))
                    assertTrue(refusedWith(McpServer.answer(legacy(4, "tools/call", call("review", review.deepCopy().put("scope", scope)))))
                            .contains("over MCP a patch is read from a file inside the project"), scope);
            }
            assertFalse(Files.exists(written), "git wrote nothing");
            assertEquals(List.of(), folders(), "nothing started");
            assertEquals(List.of(), m.requests(), "no model was called");
        }
    }

    /** A patch inside the project, named from the server's working directory, reaches the child as its real, absolute path. */
    @Test
    void aPatchInsideTheProjectReachesTheChildAbsolute() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {   // the review is held: what matters is what it was started with
            Path proj = McpKit.project(tmp);
            Path patch = Files.writeString(proj.resolve("change.diff"), "--- a/calc.py\n+++ b/calc.py\n@@ -1,2 +1,2 @@\n-def sub(a, b):\n+def sub(a, b):  # same\n     return a - b\n");
            String rel = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().relativize(patch).toString();
            JsonNode r = result(McpServer.answer(legacy(1, "tools/call", call("review", J.createObjectNode().put("project", proj.toString()).put("scope", "@" + rel)
                    .put("brief", "Look at it.").put("drive", m.url()).put("model", "stand-in").put("async", true)))));
            String id = r.path("structuredContent").path("jobId").asText();
            McpJobs.Job job = McpJobs.open(id);
            assertNotNull(job, r.toString());
            List<String> launched = List.of(Files.readString(job.dir().resolve("launched"), StandardCharsets.UTF_8).split("\u0000"));
            int at = launched.indexOf("review");
            assertEquals(List.of(proj.toAbsolutePath().normalize().toString(), "@" + patch.toRealPath()), launched.subList(at + 1, at + 3));
            assertTrue(McpKit.until(60_000, () -> McpJobs.state(job).phase() == McpJobs.Phase.RUNNING));
            long pid = McpKit.pidOf(job);
            assertTrue(McpJobs.cancel(job));
            assertTrue(McpKit.until(30_000, () -> gone(pid)), "its process ended");
        }
    }

    /** A child that ends before its first status file is seen as soon as it has ended, with what it wrote on stderr: nothing waits 120 seconds. */
    @Test
    void aChildThatEndsBeforeItsFirstStatusFileIsSeenAtOnce() throws Exception {
        Path proj = McpKit.project(tmp);
        McpJobs.Job job = McpJobs.create("run", List.of(), proj.toString());
        long t0 = System.currentTimeMillis();
        // an option the child itself refuses (the server would have refused it first): it ends at once, before any status file
        McpJobs.launch(job, "run", List.of("-C", proj.toString(), "--text", "x", "--max-usd", "0", "--status-file", job.dir().resolve("status.json").toString(),
                "--output-format", "json", "-q"), false, null);
        assertTrue(McpKit.until(30_000, () -> !McpJobs.state(job).live()), "seen as ended");
        long took = System.currentTimeMillis() - t0;
        System.out.println("a child that refused its options was seen as ended " + took + " ms after its start");
        assertTrue(took < 30_000, took + " ms");
        assertFalse(Files.exists(job.dir().resolve("status.json")));
        JsonNode t = result(McpServer.answer(modern(1, "tasks/get", taskParams(job.id()), true)));
        assertEquals("completed", t.path("status").asText(), t.toString());
        assertTrue(t.path("result").path("isError").asBoolean(false));
        assertTrue(t.path("result").path("structuredContent").path("error").asText()
                .contains("Its last words: codezaiku run: --max-usd is an amount of dollars above 0"), t.toString());
    }

    // ── 5. a job is dead only when its process is gone ───────────────────────────────────────────────────────────────────────────

    /** A job whose process lives and has written nothing, long after it started, is starting, not dead; a cancel reaches it. */
    @Test
    void aJobWhoseProcessLivesAndWroteNothingIsStartingAndACancelReachesIt() throws Exception {
        McpJobs.Job job = McpJobs.create("run", List.of(), "/p");
        ObjectNode j = (ObjectNode) J.readTree(Files.readString(job.dir().resolve("job.json")));
        Files.writeString(job.dir().resolve("job.json"), j.put("createdAt", Instant.now().minusSeconds(600).toString()).toString());   // ten minutes ago
        Process slow = new ProcessBuilder("perl", "-e", "sleep 300", "--", McpJobs.MARK + job.dir()).start();   // alive, writing nothing
        try {
            Files.writeString(job.dir().resolve("pid"), slow.pid() + "\n");
            assertEquals(McpJobs.Phase.STARTING, McpJobs.state(job).phase());
            JsonNode t = result(McpServer.answer(modern(1, "tasks/get", taskParams(job.id()), true)));
            assertEquals("working", t.path("status").asText(), t.toString());
            assertEquals("starting", t.path("statusMessage").asText());
            assertEquals("complete", result(McpServer.answer(modern(2, "tasks/cancel", taskParams(job.id()), true))).path("resultType").asText());
            assertTrue(slow.waitFor(10, TimeUnit.SECONDS), "the cancel reached it");
            JsonNode after = result(McpServer.answer(modern(3, "tasks/get", taskParams(job.id()), true)));
            assertEquals("cancelled", after.path("status").asText(), "ended by the cancel before it wrote its end: " + after);
        } finally {
            slow.destroyForcibly();
            slow.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /** The branches of the check that guards a signal this machine does not take, as the function they are, with made-up process facts. */
    @Test
    void aJobsProcessIsKnownByItsFolderOrItsStart() {
        McpJobs.Job j = new McpJobs.Job("j20261206-000000-00000000", "x".repeat(32), Path.of("/h/.codezaiku/mcp-jobs/j20261206-000000-00000000"));
        Instant made = Instant.parse("2026-12-06T00:00:00Z");
        String mark = McpJobs.MARK + j.dir();
        // the command line read whole from /proc (Linux)
        assertTrue(McpJobs.isThatJob(new McpJobs.Facts(true, "java\u0000" + mark + "\u0000-cp\u0000x\u0000", null, null, null), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, "java\u0000" + mark + "0\u0000", null, null, null), j, made, true), "another folder's");
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(false, "java\u0000" + mark + "\u0000", null, null, null), j, made, true), "not alive");
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, "sleep\u0000300\u0000", null, null, made.plusSeconds(1)), j, made, true),
                "a command line that does not name it is not it, whenever it started");
        // the command line as Java reads it (macOS)
        assertTrue(McpJobs.isThatJob(new McpJobs.Facts(true, null, "/usr/bin/java " + mark + " -cp x", null, null), j, made, true));
        assertTrue(McpJobs.isThatJob(new McpJobs.Facts(true, null, "/usr/bin/java -cp x " + mark, null, null), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, "/usr/bin/java " + mark + "0 -cp x", null, null), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, "sleep 300", null, made.plusSeconds(1)), j, made, true));
        // its arguments only
        assertTrue(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, List.of(mark, "-cp", "x"), null), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, List.of("-cp", "x"), made.plusSeconds(1)), j, made, true));
        // its start alone: within a minute after the folder was made, and only where a start may be taken
        assertTrue(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, null, made.plusSeconds(2)), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, null, made.plusSeconds(2)), j, made, false), "a scan of every process goes by the folder only");
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, null, made.plusSeconds(61)), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, null, made.minusSeconds(5)), j, made, true));
        assertFalse(McpJobs.isThatJob(new McpJobs.Facts(true, null, null, null, null), j, made, true), "nothing known: not it");
    }

    // ── 3. jobs have a number and an end ─────────────────────────────────────────────────────────────────────────────────────────

    /** At most mcp.jobs jobs run at once in one home; a call past that is refused in a sentence that says which run and how to end them. */
    @Test
    void aCallPastTheJobsThatMayRunIsRefused() throws Exception {
        Config.set(McpJobs.JOBS, "1");
        try (RecordingModel m = new RecordingModel(req -> null)) {
            Path proj = McpKit.project(tmp);
            String first = result(McpServer.answer(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m).put("async", true)))))
                    .path("structuredContent").path("jobId").asText();
            McpJobs.Job job = McpJobs.open(first);
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the first is at work");
            String why = refusedWith(McpServer.answer(modern(2, "tools/call", call("code", codeArgs(proj.toString(), m)), true)));
            assertTrue(why.startsWith("1 job started over MCP is running in this home, the most at once (the setting mcp.jobs, 1): " + job.name()
                    + " (process " + McpKit.pidOf(job) + "). Read one with job_status or tasks/get by the id its call returned, end one with tasks/cancel "
                    + "or by its process id, or call again when one has ended."), why);
            assertFalse(why.contains(job.part()), "no other call's secret");
            assertEquals(1, folders().size(), "nothing started");
            long pid = McpKit.pidOf(job);
            assertTrue(McpJobs.cancel(job));
            assertTrue(McpKit.until(30_000, () -> !McpJobs.state(job).live()), "not counted once it has ended");
            String second = result(McpServer.answer(legacy(3, "tools/call", call("code", codeArgs(proj.toString(), m).put("async", true)))))
                    .path("structuredContent").path("jobId").asText();
            McpJobs.Job next = McpJobs.open(second);
            assertNotNull(next, "taken once the first ended");
            assertTrue(McpKit.until(60_000, () -> McpJobs.state(next).live() && McpKit.pidOf(next) > 0));
            long nextPid = McpKit.pidOf(next);
            assertTrue(McpJobs.cancel(next));
            assertTrue(McpKit.until(30_000, () -> gone(pid) && gone(nextPid)), "both processes ended");
        } finally { Config.unset(McpJobs.JOBS); }
    }

    /** A call that waits for its job, given up (notifications/cancelled): the job is ended as a cancel ends one, and the call is not answered. */
    @Test
    void aWaitingCallGivenUpEndsItsJob() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"))) {
            Path proj = McpKit.project(tmp);
            s.send(legacy(7, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job is at work");
            McpJobs.Job job = only();
            long pid = McpKit.pidOf(job);
            s.send(J.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/cancelled").set("params", J.createObjectNode().put("requestId", 7).put("reason", "test")));
            assertTrue(McpKit.until(20_000, () -> gone(pid)), "its job ended");
            assertTrue(Files.exists(job.dir().resolve("cancelled")));
            assertTrue(J.readTree(Files.readString(job.dir().resolve("document.json"))).path("interrupted").asBoolean(false), "its document written on its way out");
            Thread.sleep(1_000);
            for (String l : s.written()) assertFalse(l.contains("\"id\":7"), "the call given up is not answered: " + l);
            JsonNode t = result(McpServer.answer(modern(9, "tasks/get", taskParams(job.id()), true)));
            assertEquals("cancelled", t.path("status").asText(), t.toString());
            assertEquals("ended when the call that waited for it was given up", t.path("statusMessage").asText());
            JsonNode pong = s.ask(legacy(8, "ping", null), 30_000);
            assertEquals("{}", pong.path("result").toString(), "the server goes on");
        }
    }

    /** A call that waits for its job when the server's input closes: the job ends, then the server. */
    @Test
    void aWaitingCallsJobEndsWhenTheServersInputCloses() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"))) {
            Path proj = McpKit.project(tmp);
            s.send(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job is at work");
            McpJobs.Job job = only();
            long pid = McpKit.pidOf(job);
            s.closeInput();
            assertTrue(s.p.waitFor(30, TimeUnit.SECONDS), "the server ended");
            assertTrue(McpKit.until(20_000, () -> gone(pid)), "its job ended");
            assertTrue(Files.exists(job.dir().resolve("cancelled")));
            JsonNode t = result(McpServer.answer(modern(2, "tasks/get", taskParams(job.id()), true)));
            assertEquals("cancelled", t.path("status").asText(), t.toString());
            assertEquals("ended when the server that waited for it ended", t.path("statusMessage").asText());
        }
    }

    /** A call that waits for its job when the server is signalled (SIGTERM): the job ends with it. */
    @Test
    void aWaitingCallsJobEndsWhenTheServerIsSignalled() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"))) {
            Path proj = McpKit.project(tmp);
            s.send(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job is at work");
            McpJobs.Job job = only();
            long pid = McpKit.pidOf(job);
            assertTrue(s.p.toHandle().destroy());   // SIGTERM
            assertTrue(s.p.waitFor(30, TimeUnit.SECONDS), "the server ended");
            assertTrue(McpKit.until(20_000, () -> gone(pid)), "its job ended");
            assertTrue(Files.readString(job.dir().resolve("cancelled")).contains(McpJobs.BY_SERVER));
            String doc = Files.readString(job.dir().resolve("document.json"));
            assertTrue(J.readTree(doc).path("interrupted").asBoolean(false), "document: " + doc + "\nstderr: " + Files.readString(job.dir().resolve("stderr.txt"))
                    + "\nserver: " + Files.readString(tmp.resolve("server.err")));
        }
    }

    /** A job handed back as a task, or started with async, goes on when its server ends, by its input closing or by a signal. */
    @Test
    void aTaskOrAsyncJobOutlivesItsServersEnd() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {
            Path proj = McpKit.project(tmp);
            for (boolean signal : List.of(false, true)) {
                long pid;
                McpJobs.Job job;
                try (McpKit.Server s = new McpKit.Server(home, tmp.resolve("server-" + signal + ".err"))) {
                    int before = m.requests().size();
                    JsonNode r = signal ? s.ask(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m).put("async", true))), 120_000)
                            : s.ask(modern(1, "tools/call", call("code", codeArgs(proj.toString(), m)), true), 120_000);
                    String id = signal ? r.path("result").path("structuredContent").path("jobId").asText() : r.path("result").path("taskId").asText();
                    job = McpJobs.open(id);
                    assertNotNull(job, r.toString());
                    assertTrue(McpKit.until(60_000, () -> m.requests().size() > before), "the job is at work");
                    pid = McpKit.pidOf(job);
                    if (signal) assertTrue(s.p.toHandle().destroy()); else s.closeInput();
                    assertTrue(s.p.waitFor(30, TimeUnit.SECONDS), "the server ended");
                }
                Thread.sleep(3_000);
                assertFalse(gone(pid), (signal ? "async, server signalled" : "a task, server's input closed") + ": the job goes on");
                assertEquals(McpJobs.Phase.RUNNING, McpJobs.state(job).phase());
                assertFalse(Files.exists(job.dir().resolve("cancelled")));
                assertTrue(McpJobs.cancel(job));
                assertTrue(McpKit.until(30_000, () -> gone(pid)));
            }
        }
    }

    /** A job this server started is left alone by the server's end even where no command line can be read (as on Windows). */
    @Test
    void aJobStartedHereOutlivesTheServersEndWhereNoCommandLineCanBeRead() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {
            Path proj = McpKit.project(tmp);
            long pid;
            McpJobs.Job job;
            try (McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"), "-Dcodezaiku.mcp.noCommandLinesForTests=true")) {
                JsonNode r = s.ask(modern(1, "tools/call", call("code", codeArgs(proj.toString(), m)), true), 120_000);
                job = McpJobs.open(r.path("result").path("taskId").asText());
                assertNotNull(job, r.toString());
                assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job is at work");
                pid = McpKit.pidOf(job);
                s.closeInput();
                assertTrue(s.p.waitFor(30, TimeUnit.SECONDS), "the server ended");
            }
            Thread.sleep(3_000);
            assertFalse(gone(pid), "the job goes on");
            assertFalse(Files.exists(job.dir().resolve("cancelled")));
            assertTrue(McpJobs.cancel(job));
            assertTrue(McpKit.until(30_000, () -> gone(pid)));
        }
    }

    /**
     * Calls given up, or read before the input closed, are looked at before anything is started for them: they start nothing. Here the
     * server is busy with a call that waits for its job while the next call and its notifications/cancelled arrive.
     */
    @Test
    void aCallGivenUpBeforeItIsLookedAtStartsNothing() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"))) {
            Path proj = McpKit.project(tmp);
            s.send(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the first call's job is at work, the server waiting for it");
            s.send(modern(2, "tools/call", call("code", codeArgs(proj.toString(), m)), true));
            s.send(J.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/cancelled").set("params", J.createObjectNode().put("requestId", 2)));
            s.send(J.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/cancelled").set("params", J.createObjectNode().put("requestId", 1)));
            JsonNode pong = s.ask(legacy(3, "ping", null), 60_000);
            assertEquals("{}", pong.path("result").toString());
            assertEquals(1, folders().size(), "the second call started nothing: " + folders());
            long pid = McpKit.pidOf(only());
            assertTrue(McpKit.until(20_000, () -> gone(pid)), "the first call's job ended with its call");
        }
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server-2.err"))) {
            for (Path f : folders()) McpJobs.discard(new McpJobs.Job(f.getFileName().toString(), "", f));
            Path proj = McpKit.project(tmp.resolve("second"));
            s.send(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the first call's job is at work");
            s.send(modern(2, "tools/call", call("code", codeArgs(proj.toString(), m)), true));
            s.send(legacy(3, "ping", null));   // and a request that starts nothing, read before the input closed like the call before it
            s.closeInput();   // the second call was read before the input closed
            assertTrue(s.p.waitFor(30, TimeUnit.SECONDS), "the server ended");
            assertEquals(1, folders().size(), "the call read before the input closed started nothing: " + folders());
            assertEquals(List.of(3), answered(s, 1), "the request that starts nothing is answered; neither call is");
        }
    }

    /**
     * A client that writes its requests and closes its end reads the answers after ({@code echo … | codezaiku mcp}, as 0.3.21 answered
     * it): what a closed input ends is a tool's call, and every other request read before the input closed is answered, in order.
     */
    @Test
    void requestsWrittenBeforeTheInputClosedAreAnswered() throws Exception {
        for (int round = 0; round < 3; round++) {
            try (McpKit.Server s = new McpKit.Server(home, tmp.resolve("server-piped-" + round + ".err"))) {
                ObjectNode greeting = J.createObjectNode().put("protocolVersion", "2024-11-05");
                greeting.set("capabilities", J.createObjectNode());
                s.send(legacy(1, "initialize", greeting));
                s.send(legacy(2, "tools/list", null));
                s.send(legacy(3, "ping", null));
                s.closeInput();   // written and closed before the server has read a line
                assertTrue(s.p.waitFor(60, TimeUnit.SECONDS), "the server ended");
                assertEquals(List.of(1, 2, 3), answered(s, 3), "round " + round + ": every request written before the input closed is answered, in order");
            }
        }
    }

    /** The ids of the answers a server wrote, in order, read to the end of its output once it has ended. */
    private static List<Integer> answered(McpKit.Server s, int atLeast) throws Exception {
        List<String> lines = new ArrayList<>();
        McpKit.until(5_000, () -> { lines.addAll(s.written()); return lines.size() >= atLeast; });
        Thread.sleep(300);
        lines.addAll(s.written());
        List<Integer> ids = new ArrayList<>();
        for (String l : lines) {
            try { JsonNode n = J.readTree(l); if (n.has("id")) ids.add(n.get("id").asInt()); } catch (IOException notJson) { /* a JVM agent's own line */ }
        }
        return ids;
    }

    /** A job started for a call whose answer could not be given (the call was given up while its task was made) is ended as a cancel ends one. */
    @Test
    void aJobWhoseAnswerCouldNotBeGivenIsEnded() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null);
             McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"), "-Dcodezaiku.statusFile.stallForTests=3000")) {   // its first status file comes late
            Path proj = McpKit.project(tmp);
            s.send(modern(1, "tools/call", call("code", codeArgs(proj.toString(), m)), true));
            assertTrue(McpKit.until(30_000, () -> { try { return !folders().isEmpty() && Files.exists(folders().get(0).resolve("pid")); } catch (Exception e) { return false; } }),
                    "its job was started");
            s.send(J.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/cancelled").set("params", J.createObjectNode().put("requestId", 1)));
            McpJobs.Job job = only();
            long pid = McpJobs.launchedPid(job);
            assertTrue(McpKit.until(30_000, () -> gone(pid)), "its job ended");
            assertTrue(Files.readString(job.dir().resolve("cancelled")).contains(McpJobs.BY_CALL));
            JsonNode pong = s.ask(legacy(2, "ping", null), 30_000);
            assertEquals("{}", pong.path("result").toString());
            for (String l : s.written()) assertFalse(l.contains("\"id\":1"), "not answered: " + l);
        }
    }

    /** A call that waits for its job when the server is killed outright: the job sees its server gone and ends as a cancel ends one. */
    @Test
    void aWaitingCallsJobEndsWhenTheServerIsKilled() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null); McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"))) {
            Path proj = McpKit.project(tmp);
            s.send(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))));
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job is at work");
            McpJobs.Job job = only();
            long pid = McpKit.pidOf(job);
            assertTrue(s.p.toHandle().destroyForcibly());   // SIGKILL: nothing of the server's own end runs
            assertTrue(s.p.waitFor(10, TimeUnit.SECONDS));
            long t0 = System.currentTimeMillis();
            assertTrue(McpKit.until(30_000, () -> gone(pid)), "its job ended");
            System.out.println("the job ended " + (System.currentTimeMillis() - t0) + " ms after its server was killed");
            JsonNode d = J.readTree(Files.readString(job.dir().resolve("document.json")));
            assertTrue(d.path("interrupted").asBoolean(false), d.toString());
            JsonNode t = result(McpServer.answer(modern(2, "tasks/get", taskParams(job.id()), true)));
            assertEquals("cancelled", t.path("status").asText(), t.toString());
            assertEquals("ended when the server that waited for it ended", t.path("statusMessage").asText());
        }
    }

    // ── 4. what the child is started with ────────────────────────────────────────────────────────────────────────────────────────

    static void free(int port) throws Exception {
        try (ServerSocket ss = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) { assertTrue(ss.isBound()); }
    }

    /** A server with a debugger port, a management port and a flight recording: none of them reaches its job, and the job starts. */
    @Test
    void aServersDebuggerManagementAndRecordingStayWithIt() throws Exception {
        free(4761);
        free(4762);
        Path jfr = tmp.resolve("server.jfr");
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone);
             McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"),
                     "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:4761",
                     "-Dcom.sun.management.jmxremote.port=4762", "-Dcom.sun.management.jmxremote.rmi.port=4762", "-Dcom.sun.management.jmxremote.host=127.0.0.1",
                     "-Djava.rmi.server.hostname=127.0.0.1", "-Dcom.sun.management.jmxremote.authenticate=false", "-Dcom.sun.management.jmxremote.ssl=false",
                     "-XX:StartFlightRecording=filename=" + jfr, "-Xmx384m", "-Djava.io.tmpdir=" + Files.createDirectories(tmp.resolve("jt")),
                     "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=4763", "-Djava.net.useSystemProxies=false", "-Djavax.net.ssl.trustStoreType=PKCS12")) {
            Path proj = McpKit.project(tmp);
            JsonNode r = s.ask(legacy(1, "tools/call", call("code", codeArgs(proj.toString(), m))), 180_000).path("result");
            assertFalse(r.path("isError").asBoolean(true), "the job started and ended: " + r + " " + Files.readString(tmp.resolve("server.err")));
            assertNotNull(r.path("structuredContent").path("status").textValue(), r.toString());
            List<String> launched = List.of(Files.readString(only().dir().resolve("launched"), StandardCharsets.UTF_8).split("\u0000"));
            for (String a : launched) {
                assertFalse(a.contains("jdwp") || a.contains("jmxremote") || a.contains("FlightRecording") || a.contains("rmi.server"), "stays with the server: " + a);
            }
            assertTrue(launched.contains("-Xmx384m"), "a memory size is repeated: " + launched);
            for (String taken : List.of("-Djava.io.tmpdir=" + tmp.resolve("jt"), "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=4763",
                    "-Djava.net.useSystemProxies=false", "-Djavax.net.ssl.trustStoreType=PKCS12"))
                assertTrue(launched.contains(taken), "the temporary folder, the proxy and the trust store, as the server has them: " + taken);
            assertTrue(McpKit.until(15_000, () -> McpKit.under(home).stream().noneMatch(p -> p.pid() != s.p.pid())), "the job ended by itself");
        }
    }

    /** What a job is given of the server's options, by the list of what is taken. */
    @Test
    void theOptionsAJobIsGivenAreTheListsAndNothingElse() {
        for (String taken : List.of("--add-opens=java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED", "-Xmx2g", "-Xms64m", "-Xss2m",
                "-XX:MaxRAMPercentage=50", "-Dcodezaiku.sys=/x", "-Dfile.encoding=UTF-8", "-Duser.language=ja", "-Djava.io.tmpdir=/t",
                "-Dhttp.proxyHost=proxy", "-Dhttp.proxyPort=3128", "-Dhttps.proxyHost=proxy", "-Dhttps.proxyPort=3128", "-Dhttp.nonProxyHosts=localhost|*.lan",
                "-DsocksProxyHost=s", "-DsocksProxyPort=1080", "-Djava.net.useSystemProxies=true", "-Djavax.net.ssl.trustStore=/ca.p12",
                "-Djavax.net.ssl.trustStoreType=PKCS12", "-Djavax.net.ssl.trustStorePassword=changeit"))
            assertTrue(McpJobs.safeToRepeat(taken), taken);
        for (String left : List.of("-agentlib:jdwp=transport=dt_socket,server=y,address=5005", "-agentpath:/p.so", "-Xrunjdwp:x", "-Xdebug", "-javaagent:a.jar",
                "-Dcom.sun.management.jmxremote.port=9010", "-XX:StartFlightRecording=filename=r.jfr", "-Dcodezaiku.mcp.job=/x", "-Dorg.gradle.native=false",
                "-Djava.security.manager=allow", "-Duser.home=/h"))
            assertFalse(McpJobs.safeToRepeat(left), left);
    }

    /** Where the home's file system takes no lock, the number of jobs is not kept, the server says so once, and jobs start. */
    @Test
    void whereNoLockCanBeTakenJobsStartWithoutTheNumber() throws Exception {
        Files.createDirectories(home.resolve(".codezaiku/mcp-jobs/" + McpJobs.LOCK));   // a folder where the lock's file would be: no lock is had
        Config.set(McpJobs.JOBS, "1");
        PrintStream err = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        McpJobs.NO_LOCK_SAID.set(false);
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            McpJobs.Made one = McpJobs.createWithin("run", "/p"), two = McpJobs.createWithin("run", "/p");
            assertNotNull(one.job());
            assertNotNull(two.job(), "not refused: there is no count to refuse by");
        } finally {
            System.setErr(err);
            Config.unset(McpJobs.JOBS);
        }
        String text = said.toString(StandardCharsets.UTF_8);
        assertTrue(text.startsWith("codezaiku mcp: the number of jobs started over MCP cannot be kept in "), text);
        assertEquals(1, text.split("cannot be kept", -1).length - 1, "said once: " + text);
    }

    /** A folder once found dead (or ended) is marked so and not read again: the count of running jobs costs nothing for it afterwards. */
    @Test
    void aFolderFoundOverIsNotReadAgain() throws Exception {
        List<McpJobs.Job> gone = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            McpJobs.Job j = McpJobs.create("run", List.of(), "/p");
            Files.writeString(j.dir().resolve("status.json"), J.createObjectNode().put("state", "running").put("pid", 2_147_483_000L + i).toString());
            Files.writeString(j.dir().resolve("pid"), (2_147_483_000L + i) + "\n");
            gone.add(j);
        }
        long t0 = System.nanoTime();
        assertEquals(List.of(), McpJobs.running());
        long first = System.nanoTime() - t0;
        for (McpJobs.Job j : gone) assertEquals("dead", Files.readString(j.dir().resolve(McpJobs.OVER)).strip(), j.name());
        // one of them now names a live process that names its folder: it is not read again, so it stays what it was found to be
        McpJobs.Job back = gone.get(0);
        Process alive = new ProcessBuilder("perl", "-e", "sleep 300", "--", McpJobs.MARK + back.dir()).start();
        try {
            Files.writeString(back.dir().resolve("status.json"), J.createObjectNode().put("state", "running").put("pid", alive.pid()).toString());
            t0 = System.nanoTime();
            assertEquals(List.of(), McpJobs.running(), "a folder found dead is not read again");
            long second = System.nanoTime() - t0;
            assertEquals(McpJobs.Phase.DEAD, McpJobs.state(back).phase());
            System.out.println("the running jobs counted among 40 dead folders: " + first / 1_000_000 + " ms the first time, " + second / 1_000_000 + " ms after");
        } finally {
            alive.destroyForcibly();
            alive.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /** The server's bound on a wait for a place is a setting in minutes (30), given to a job; a job no call waits for is tied to nothing. */
    @Test
    void theLineWaitSettingIsMinutesAndGivenOnlyWhenNoWaitWas() throws Exception {
        assertEquals(30, McpJobs.lineWaitMinutes());
        Config.set(McpJobs.LINE_WAIT, "5");
        try { assertEquals(5, McpJobs.lineWaitMinutes()); } finally { Config.unset(McpJobs.LINE_WAIT); }
        McpJobs.Job j = McpJobs.create("run", List.of(), "/p");
        List<String> none = McpJobs.program(j, "run", List.of(), false, null), given = McpJobs.program(j, "run", List.of(), false, 30);
        assertTrue(none.stream().noneMatch(a -> a.startsWith("-Dcodezaiku.mcp.lineWait=")), none.toString());
        assertTrue(given.contains("-Dcodezaiku.mcp.lineWait=30"));
        assertTrue(none.stream().noneMatch(a -> a.startsWith("-Dcodezaiku.mcp.server=")), "a job no call waits for is tied to nothing");
    }
}
