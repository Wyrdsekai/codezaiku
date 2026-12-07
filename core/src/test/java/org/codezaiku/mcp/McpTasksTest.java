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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.codezaiku.mcp.McpKit.modern;
import static org.codezaiku.mcp.McpKit.taskParams;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M3: a job of code, review or ask is a process of its own with its state in a folder of its own, and its task outlives the server. The
 * server is this process (McpServer.answer), or the program's own server started as a host starts it; every job is the real program,
 * started by the server, on a stand-in model. Every process a test starts names its home in its command line; each test ends them by
 * their process id and checks that none is left.
 */
@Timeout(value = 240, unit = TimeUnit.SECONDS)
class McpTasksTest {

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

    static final Pattern TASK_ID = Pattern.compile("j\\d{8}-\\d{6}-[0-9a-f]{8}\\.[A-Za-z0-9_-]{32}");

    ObjectNode codeArgs(Path proj, RecordingModel m) {
        return J.createObjectNode().put("project", proj.toString()).put("goal", McpKit.TASK).put("drive", m.url()).put("model", "stand-in");
    }

    static JsonNode result(JsonNode env) {
        assertFalse(env.has("error"), env.toString());
        return env.path("result");
    }

    static JsonNode get(String id) { return result(McpServer.answer(modern(50, "tasks/get", taskParams(id), true))); }

    /** tasks/get until the task is not working, at most {@code ms}. */
    static JsonNode settled(String id, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        JsonNode t = get(id);
        while (t.path("status").asText().equals("working") && System.currentTimeMillis() < end) { Thread.sleep(300); t = get(id); }
        return t;
    }

    static void await(CountDownLatch go) {
        try { go.await(180, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** A document as a tool's result: structured, the same as text, of the job named. */
    static JsonNode documentOf(JsonNode r) throws Exception {
        JsonNode doc = r.path("structuredContent");
        assertTrue(doc.isObject() && doc.has("status"), r.toString());
        assertEquals(doc, J.readTree(r.path("content").path(0).path("text").asText()), "the document as text too");
        assertEquals("text", r.path("content").path(0).path("type").asText());
        return doc;
    }

    @Test
    void aCallInTheNewFormStartsTheProgramAndReturnsItsDocument() throws Exception {
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp);
            JsonNode r = result(McpServer.answer(legacy(1, "tools/call", call("code", codeArgs(proj, m).put("check", "grep -q 'def add' calc.py")))));
            JsonNode doc = documentOf(r);
            assertFalse(r.path("isError").asBoolean(true), r.toString());
            assertFalse(doc.path("status").asText().equals("failed"), doc.toString());
            assertEquals("calc.py", doc.path("files").path(0).asText(), doc.toString());
            assertEquals(0, doc.path("check").path("exit").asInt(-1), "the new argument reached the job, and its check passed: " + doc.path("check"));
            // its folder, its owner's alone, with what was asked, its status file, its document
            Path root = home.resolve(".codezaiku/mcp-jobs");
            List<Path> dirs;
            try (var s = Files.list(root)) { dirs = s.filter(p -> p.getFileName().toString().startsWith("j")).toList(); }
            assertEquals(1, dirs.size());
            Path dir = dirs.get(0);
            assertEquals(dir.getFileName().toString(), doc.path("taskId").asText(), "the job's own id when the caller gave none");
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
            assertEquals("ended", J.readTree(Files.readString(dir.resolve("status.json"))).path("state").asText());
            assertEquals(doc, J.readTree(Files.readString(dir.resolve("document.json"))));
            assertEquals(32, J.readTree(Files.readString(dir.resolve("job.json"))).path("part").asText().length());
            // the program found itself: this Java, its class path, its main class, the home this process reads, in a session of its own
            List<String> launched = List.of(Files.readString(dir.resolve("launched"), StandardCharsets.UTF_8).split("\u0000"));
            int java = 0;
            if (McpJobs.onPath("setsid") != null) { assertTrue(launched.get(0).endsWith("setsid"), launched.toString()); java = 1; }
            else if (McpJobs.onPath("perl") != null) { assertTrue(launched.get(0).endsWith("perl"), launched.toString()); java = launched.indexOf("--") + 1; }
            assertEquals(ProcessHandle.current().info().command().orElseThrow(), launched.get(java));
            assertEquals(McpJobs.MARK + dir, launched.get(java + 1), "the job's folder named first, where a short reading of its command line finds it");
            assertEquals(System.getProperty("java.class.path"), launched.get(launched.indexOf("-cp") + 1));
            assertEquals("run", launched.get(launched.indexOf("org.codezaiku.FamiliarMain") + 1));
            String lastHome = null;
            for (String a : launched) if (a.startsWith("-Duser.home=")) lastHome = a;
            assertEquals("-Duser.home=" + home, lastHome, "the last -Duser.home, which is the one the job reads");
            for (String a : launched.subList(java + 2, launched.indexOf("-cp")))
                assertTrue(McpJobs.safeToRepeat(a) || a.startsWith("-Duser.home=") || a.startsWith("-Dcodezaiku.mcp."), "only options safe to repeat: " + a);
            assertTrue(launched.contains("-Dcodezaiku.mcp.server=" + ProcessHandle.current().pid()), "a call that waits: its job tied to this server: " + launched);
            assertTrue(launched.contains("-Dcodezaiku.mcp.lineWait=30"), "no wait given: the server's bound on a wait for a place");
            assertEquals(Files.readString(dir.resolve("pid")).strip(), J.readTree(Files.readString(dir.resolve("status.json"))).path("pid").asText(),
                    "the process started is the job itself: nothing forked between");
            assertTrue(McpKit.until(15_000, () -> McpKit.under(home).isEmpty()), "the job's process ended by itself, after its document: " + McpKit.under(home));
        }
    }

    @Test
    void aTaskFromItsStartToCompleted() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (RecordingModel m = new RecordingModel(req -> { await(go); return McpKit.writesThenDone(req); })) {
            Path proj = McpKit.project(tmp);
            long t0 = System.currentTimeMillis();
            JsonNode created = result(McpServer.answer(modern(1, "tools/call", call("code", codeArgs(proj, m)), true)));
            System.out.println("the task came back in " + (System.currentTimeMillis() - t0) + " ms");
            assertEquals("task", created.path("resultType").asText(), created.toString());
            String id = created.path("taskId").asText();
            assertTrue(TASK_ID.matcher(id).matches(), id);
            assertTrue(id.length() <= 128 && id.chars().allMatch(c -> c > 32 && c < 127), "at most 128 printable ASCII characters: " + id);
            assertEquals("working", created.path("status").asText());
            assertEquals(McpJobs.keptMs(), created.path("ttlMs").asLong(), "the lifetime told is the days the folder is kept");
            assertEquals(7L * 86_400_000L, created.path("ttlMs").asLong());
            assertEquals(TaskAnswers.POLL_MS, created.path("pollIntervalMs").asInt());
            Instant.parse(created.path("createdAt").asText());
            Instant.parse(created.path("lastUpdatedAt").asText());
            assertEquals("codezaiku", created.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
            assertFalse(created.has("content") || created.has("result") || created.has("cacheScope"), "flat, a task and nothing else: " + created);
            // durably created: its first status file is there, and tasks/get resolves it
            McpJobs.Job job = McpJobs.open(id);
            assertNotNull(job);
            assertTrue(Files.exists(job.dir().resolve("status.json")), "its first status file was there before the task came back");
            assertEquals(id.substring(id.indexOf('.') + 1), J.readTree(Files.readString(job.dir().resolve("job.json"))).path("part").asText(), "the secret part kept in its folder");
            JsonNode working = get(id);
            assertEquals("complete", working.path("resultType").asText());
            assertEquals("working", working.path("status").asText());
            assertFalse(working.path("statusMessage").asText().isBlank(), working.toString());
            assertFalse(working.has("result"));
            assertTrue(McpKit.until(60_000, () -> get(id).path("statusMessage").asText().startsWith("running, turn 1 of")), "a few plain words: " + get(id));
            assertEquals("complete", result(McpServer.answer(modern(2, "tasks/update", taskParams(id).put("inputResponses", "{}"), true))).path("resultType").asText());
            long pid = McpKit.pidOf(job);
            assertTrue(McpJobs.stillThatJob(pid, job), "its process, by its command line");
            go.countDown();
            JsonNode done = settled(id, 120_000);
            assertEquals("completed", done.path("status").asText(), done.toString());
            JsonNode res = done.path("result");
            assertEquals("complete", res.path("resultType").asText());
            assertFalse(res.path("isError").asBoolean(true));
            JsonNode doc = documentOf(res);
            assertEquals(job.name(), doc.path("taskId").asText());
            assertFalse(done.has("pollIntervalMs"));
            long ran = Instant.parse(done.path("lastUpdatedAt").asText()).toEpochMilli() - Instant.parse(done.path("createdAt").asText()).toEpochMilli();
            assertEquals(McpJobs.keptMs() + ran, done.path("ttlMs").asLong(), "from its creation until its folder is removed, its days after its end");
            assertFalse(Instant.parse(done.path("lastUpdatedAt").asText()).isBefore(Instant.parse(done.path("createdAt").asText())));
            assertTrue(McpKit.until(10_000, () -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)), "its process ended");
        }
    }

    @Test
    void aClientOfTheRevisionThatDidNotDeclareTheExtensionWaitsForTheDocument() throws Exception {
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp);
            JsonNode r = result(McpServer.answer(modern(1, "tools/call", call("code", codeArgs(proj, m)), false)));
            assertEquals("complete", r.path("resultType").asText(), r.toString());
            assertNotNull(documentOf(r));
            assertFalse(r.path("isError").asBoolean(true));
            // and an ask, which is new: the same, as its own document
            JsonNode a = result(McpServer.answer(modern(2, "tools/call", call("ask", J.createObjectNode().put("project", proj.toString())
                    .put("question", "What does sub return?").put("drive", m.url()).put("model", "stand-in").put("maxTurns", 3)), false)));
            assertEquals("complete", a.path("resultType").asText(), a.toString());
            assertTrue(documentOf(a).has("taskId"), a.toString());
            assertTrue(McpKit.until(15_000, () -> McpKit.under(home).isEmpty()), "the jobs' processes ended by themselves: " + McpKit.under(home));
        }
    }

    @Test
    void anOlderClientGetsAnIdAtOnceAndReadsTheJobWithJobStatus() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (RecordingModel m = new RecordingModel(req -> { await(go); return McpKit.writesThenDone(req); })) {
            Path proj = McpKit.project(tmp);
            JsonNode r = result(McpServer.answer(legacy(1, "tools/call", call("code", codeArgs(proj, m).put("noCommit", true).put("async", true)))));
            String id = r.path("structuredContent").path("jobId").asText();
            assertTrue(TASK_ID.matcher(id).matches(), r.toString());
            assertEquals("job " + id + " submitted (running). Poll it with the job_status tool: {\"jobId\": \"" + id + "\"}.", r.path("content").path(0).path("text").asText());
            JsonNode s = result(McpServer.answer(legacy(2, "tools/call", call("job_status", J.createObjectNode().put("jobId", id)))));
            assertTrue(s.path("content").path(0).path("text").asText().startsWith("status: running ("), s.toString());
            assertEquals("running", s.path("structuredContent").path("state").asText());
            go.countDown();
            assertTrue(McpKit.until(120_000, () -> !result(McpServer.answer(legacy(3, "tools/call", call("job_status", J.createObjectNode().put("jobId", id)))))
                    .path("structuredContent").path("state").asText().equals("running")));
            JsonNode end = result(McpServer.answer(legacy(4, "tools/call", call("job_status", J.createObjectNode().put("jobId", id)))));
            JsonNode doc = documentOf(end);
            assertFalse(end.path("isError").asBoolean(true), end.toString());
            assertTrue(doc.path("noCommit").isObject(), "the new argument reached the job: " + doc);
            // the same files are read by a client of the revision as a task
            assertEquals("completed", get(id).path("status").asText());
            assertTrue(McpKit.until(15_000, () -> McpKit.under(home).isEmpty()), "the job's process ended by itself: " + McpKit.under(home));
        }
    }

    @Test
    void aCancelEndsTheJobAndItsTaskIsCancelled() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {   // the model holds its answer: the job is at work
            Path proj = McpKit.project(tmp);
            String id = result(McpServer.answer(modern(1, "tools/call", call("code", codeArgs(proj, m)), true))).path("taskId").asText();
            assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job reached the model");
            McpJobs.Job job = McpJobs.open(id);
            long pid = McpKit.pidOf(job);
            JsonNode ack = result(McpServer.answer(modern(2, "tasks/cancel", taskParams(id), true)));
            assertEquals("complete", ack.path("resultType").asText());
            assertEquals(Set.of("resultType", "_meta"), McpJobArgsTest.fields(ack), "acknowledged with nothing: " + ack);
            JsonNode t = settled(id, 30_000);
            assertEquals("cancelled", t.path("status").asText(), t.toString());
            assertFalse(t.has("result"));
            assertTrue(McpKit.until(10_000, () -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)), "its process ended");
            JsonNode doc = J.readTree(Files.readString(job.dir().resolve("document.json")));
            assertTrue(doc.path("interrupted").asBoolean(false), "the job wrote its document on its way out: " + doc);
            assertTrue(Files.exists(job.dir().resolve("cancelled")));
            // a cancel of a task that has ended is acknowledged and signals nothing; it stays cancelled
            assertEquals("complete", result(McpServer.answer(modern(3, "tasks/cancel", taskParams(id), true))).path("resultType").asText());
            assertEquals("cancelled", get(id).path("status").asText());
            // job_status of the same: the document, an error, since the job was ended
            JsonNode s = result(McpServer.answer(legacy(4, "tools/call", call("job_status", J.createObjectNode().put("jobId", id)))));
            assertTrue(s.path("isError").asBoolean(false), s.toString());
        }
    }

    @Test
    void idsThatOpenNothingAreAnsweredAlike() throws Exception {
        McpJobs.Job real = McpJobs.create("run", List.of(), "/p");
        McpJobs.Job noJobFile = McpJobs.create("run", List.of(), "/p");
        Files.delete(noJobFile.dir().resolve("job.json"));
        String wrongPart = real.name() + "." + "A".repeat(32);
        String noFolder = "j20260101-000000-00000000." + real.part();
        List<String> ids = new ArrayList<>(List.of("", "nonsense", "../../etc/passwd", real.name(), wrongPart, noFolder, noJobFile.id(), real.id() + " ",
                real.id() + "x", "x".repeat(300), real.name() + "/../" + real.name() + "." + real.part(), real.id().toUpperCase(Locale.ROOT)));
        Files.writeString(home.resolve("outside.json"), "{}");
        ids.add("../outside");
        String message = null;
        for (String id : ids) for (String m : List.of("tasks/get", "tasks/update", "tasks/cancel")) {
            JsonNode env = McpServer.answer(modern(1, m, taskParams(id), true));
            assertEquals(-32602, env.path("error").path("code").asInt(), m + " " + id + " -> " + env);
            if (message == null) message = env.path("error").path("message").asText();
            assertEquals(message, env.path("error").path("message").asText(), "alike for every reason: " + id);
            assertFalse(env.path("error").has("data"), env.toString());
        }
        assertEquals(McpJobs.NO_SUCH_TASK, message);
        // with no id at all
        assertEquals(message, McpServer.answer(modern(2, "tasks/get", J.createObjectNode(), true)).path("error").path("message").asText());
        // and the real one opens
        assertEquals("working", get(real.id()).path("status").asText(), "a job started, its first status file not yet there");
        // job_status says an id that opens nothing as it always did
        JsonNode s = result(McpServer.answer(legacy(3, "tools/call", call("job_status", J.createObjectNode().put("jobId", wrongPart)))));
        assertEquals("no such job: " + wrongPart, s.path("content").path(0).path("text").asText());
    }

    /**
     * A second server process reads and cancels a task the first started, after the first was killed: the job lives in a session of its
     * own, so the first server's death does not end it, and its state is in its folder, not in either server.
     */
    @Test
    void aSecondServerReadsAndCancelsATaskTheFirstStartedAfterTheFirstWasKilled() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {
            Path proj = McpKit.project(tmp);
            String id;
            long first;
            try (McpKit.Server a = new McpKit.Server(home, tmp.resolve("server-a.err"))) {
                first = a.p.pid();
                JsonNode created = a.ask(modern(1, "tools/call", call("code", codeArgs(proj, m)), true), 120_000);
                assertEquals("task", created.path("result").path("resultType").asText(), created.toString());
                id = created.path("result").path("taskId").asText();
                assertTrue(McpKit.until(60_000, () -> !m.requests().isEmpty()), "the job reached the model");
                long job = McpKit.pidOf(McpJobs.open(id));
                if (Files.isReadable(Path.of("/proc/self/stat"))) {   // the session read from /proc, where there is one
                    assertEquals(job, sessionOf(job), "the job leads a session of its own");
                    assertFalse(sessionOf(job) == sessionOf(first), "not the server's session");
                } else System.out.println("no /proc here: the job's session is not read");
                assertTrue(ProcessHandle.of(first).orElseThrow().destroyForcibly());   // SIGKILL: nothing of the server's own end runs
                assertTrue(a.p.waitFor(10, TimeUnit.SECONDS));
            }
            McpJobs.Job job = McpJobs.open(id);
            long pid = McpKit.pidOf(job);
            assertTrue(pid > 0 && pid != first);
            Thread.sleep(500);
            assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the job outlived the server that started it");
            assertFalse(ProcessHandle.of(pid).orElseThrow().parent().map(p -> p.pid() == first).orElse(false));
            try (McpKit.Server b = new McpKit.Server(home, tmp.resolve("server-b.err"))) {
                JsonNode t = b.ask(modern(2, "tasks/get", taskParams(id), true), 30_000).path("result");
                assertEquals("working", t.path("status").asText(), t.toString());
                assertTrue(t.path("statusMessage").asText().startsWith("running"), t.toString());
                JsonNode ack = b.ask(modern(3, "tasks/cancel", taskParams(id), true), 30_000);
                assertEquals("complete", ack.path("result").path("resultType").asText(), ack.toString());
                long end = System.currentTimeMillis() + 30_000;
                JsonNode now = b.ask(modern(4, "tasks/get", taskParams(id), true), 30_000).path("result");
                for (int i = 5; now.path("status").asText().equals("working") && System.currentTimeMillis() < end; i++) {
                    Thread.sleep(300);
                    now = b.ask(modern(i, "tasks/get", taskParams(id), true), 30_000).path("result");
                }
                assertEquals("cancelled", now.path("status").asText(), now.toString());
                // and a client of the era before reads the same job through the second server
                JsonNode s = b.ask(legacy(99, "tools/call", call("job_status", J.createObjectNode().put("jobId", id))), 30_000).path("result");
                assertTrue(s.path("structuredContent").path("interrupted").asBoolean(false), s.toString());
            }
            assertTrue(McpKit.until(10_000, () -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)), "the job's process ended");
        }
    }

    /** A job whose process died with no end written is said as that, with what its status file last held. */
    @Test
    void aJobThatDiesIsSaidAsDeadWithWhatItsStatusFileLastHeld() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> null)) {
            Path proj = McpKit.project(tmp);
            String id = result(McpServer.answer(modern(1, "tools/call", call("code", codeArgs(proj, m)), true))).path("taskId").asText();
            McpJobs.Job job = McpJobs.open(id);
            assertTrue(McpKit.until(60_000, () -> get(id).path("statusMessage").asText().startsWith("running, turn 1 of")), get(id).toString());
            long pid = McpKit.pidOf(job);
            assertTrue(ProcessHandle.of(pid).orElseThrow().destroyForcibly(), "SIGKILL: it writes nothing more");
            assertTrue(McpKit.until(10_000, () -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)));
            JsonNode t = get(id);
            assertEquals("completed", t.path("status").asText(), t.toString());
            assertEquals("its process is gone and it wrote no end", t.path("statusMessage").asText());
            JsonNode r = t.path("result");
            assertTrue(r.path("isError").asBoolean(false));
            JsonNode doc = documentOf(r);
            assertTrue(doc.path("dead").asBoolean(false), doc.toString());
            assertEquals("failed", doc.path("status").asText());
            assertTrue(doc.path("error").asText().startsWith("The job's process is gone and it wrote no end; its status file last said: running, turn 1 of "), doc.toString());
            assertEquals("running", doc.path("lastStatus").path("state").asText());
            JsonNode s = result(McpServer.answer(legacy(2, "tools/call", call("job_status", J.createObjectNode().put("jobId", id)))));
            assertTrue(s.path("isError").asBoolean(false));
            assertEquals(doc, s.path("structuredContent"));
            // cancelling a dead job signals nothing
            assertFalse(McpJobs.cancel(job));
        }
    }

    /** A process id the system gave to something else is never signalled: the status file names a live process that is not this job. */
    @Test
    void aProcessIdGivenToSomethingElseIsNeverSignalled() throws Exception {
        McpJobs.Job job = McpJobs.create("run", List.of(), "/p");
        Process other = new ProcessBuilder("sleep", "300").start();   // its command line does not name the job's folder
        try {
            ObjectNode st = J.createObjectNode().put("kind", "codezaiku status file").put("state", "running").put("pid", other.pid())
                    .put("started", Instant.now().minusSeconds(5).toString()).put("turn", 2).put("maxTurns", 40);
            Files.writeString(job.dir().resolve("status.json"), st.toString());
            assertFalse(McpJobs.stillThatJob(other.pid(), job));
            assertEquals(McpJobs.Phase.DEAD, McpJobs.state(job).phase(), "the job is gone; the process at its id is another's");
            assertFalse(McpJobs.cancel(job));
            assertEquals("complete", result(McpServer.answer(modern(1, "tasks/cancel", taskParams(job.id()), true))).path("resultType").asText());
            Thread.sleep(300);
            assertTrue(other.isAlive(), "the other process was not signalled");
            assertFalse(Files.exists(job.dir().resolve("cancelled")));
        } finally {
            other.destroyForcibly();
            other.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /** A folder is removed its days after its job ended; a running job's never, and a younger one is kept. The setting changes the days. */
    @Test
    void aFolderIsRemovedItsDaysAfterItsJobEnded() throws Exception {
        McpJobs.Job old = ended(8), young = ended(6);
        McpJobs.Job running = McpJobs.create("run", List.of(), "/p");
        // a process that names its folder in its command line, and starts nothing of its own
        Process alive = new ProcessBuilder("perl", "-e", "sleep 300", "--", McpJobs.MARK + running.dir()).start();
        try {
            Files.writeString(running.dir().resolve("status.json"), J.createObjectNode().put("state", "running").put("pid", alive.pid())
                    .put("started", Instant.now().toString()).toString());
            McpJobs.agedForTests(running, 30);
            assertEquals(McpJobs.Phase.RUNNING, McpJobs.state(running).phase());
            McpJobs.prune();
            assertFalse(Files.exists(old.dir()), "ended 8 days ago: removed");
            assertTrue(Files.exists(young.dir()), "ended 6 days ago: kept");
            assertTrue(Files.exists(running.dir()), "running: kept, whatever its age");
            assertNull(McpJobs.open(old.id()));
            Config.set(McpJobs.DAYS, "2");
            try {
                McpJobs.prune();
                assertFalse(Files.exists(young.dir()), "with the setting at 2 days");
                assertTrue(Files.exists(running.dir()));
                assertEquals(2L * 86_400_000L, McpJobs.keptMs());
            } finally { Config.unset(McpJobs.DAYS); }
        } finally {
            alive.destroyForcibly();
            alive.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /** The session a process is in, from /proc (Linux): the fourth field after its name. */
    static long sessionOf(long pid) throws Exception {
        String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
        return Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[3]);
    }

    /** A job that ended is completed, a tool's error when its document says it failed or that it was ended; any other ending is not. */
    @Test
    void anEndedJobIsCompletedAndAnErrorOnlyWhenItFailedOrWasEnded() throws Exception {
        for (String[] c : new String[][]{{"failed", "false", "true"}, {"success", "false", "false"}, {"incomplete", "false", "false"},
                {"untested", "false", "false"}, {"failed", "true", "true"}}) {
            McpJobs.Job j = McpJobs.create("run", List.of(), "/p");
            Files.writeString(j.dir().resolve("document.json"), J.createObjectNode().put("taskId", j.name()).put("status", c[0])
                    .put("interrupted", Boolean.parseBoolean(c[1])).toString());
            JsonNode t = get(j.id());
            assertEquals("completed", t.path("status").asText(), String.join(",", c) + " " + t);
            assertEquals(Boolean.parseBoolean(c[2]), t.path("result").path("isError").asBoolean(), String.join(",", c) + " " + t);
            assertEquals("ended: " + c[0], t.path("statusMessage").asText());
            JsonNode s = result(McpServer.answer(legacy(1, "tools/call", call("job_status", J.createObjectNode().put("jobId", j.id())))));
            assertEquals(Boolean.parseBoolean(c[2]), s.path("isError").asBoolean(), "job_status alike: " + s);
        }
    }

    /** A job's folder as if it ended {@code days} days ago. */
    McpJobs.Job ended(int days) throws Exception {
        McpJobs.Job j = McpJobs.create("run", List.of(), "/p");
        Files.writeString(j.dir().resolve("status.json"), J.createObjectNode().put("state", "ended").put("status", "success").toString());
        Files.writeString(j.dir().resolve("document.json"), J.createObjectNode().put("status", "success").put("taskId", j.name()).toString());
        McpJobs.agedForTests(j, days);
        assertEquals(McpJobs.Phase.ENDED, McpJobs.state(j).phase());
        return j;
    }
}
