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
class McpJobLimitsTest extends McpJobLimitsTestBase {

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

    /** A server with a debugger port, a management port and a flight recording: none of them reaches its job, and the job starts. */
    @Test
    void aServersDebuggerManagementAndRecordingStayWithIt() throws Exception {
        int[] free = freePorts();
        int debug = free[0], management = free[1];
        Path jfr = tmp.resolve("server.jfr");
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone);
             McpKit.Server s = new McpKit.Server(home, tmp.resolve("server.err"),
                     "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + debug,
                     "-Dcom.sun.management.jmxremote.port=" + management, "-Dcom.sun.management.jmxremote.rmi.port=" + management, "-Dcom.sun.management.jmxremote.host=127.0.0.1",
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
}
