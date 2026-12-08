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
 * The fields, set-up and helpers of {@link McpJobLimitsTest} and {@link McpJobLimitsPartTwoTest}: one class of tests split in two by time,
 * so that a run with forks can put the halves side by side. No test is here.
 */
abstract class McpJobLimitsTestBase {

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

    /** The ids of the answers a server wrote, in order, read to the end of its output once it has ended. */
    static List<Integer> answered(McpKit.Server s, int atLeast) throws Exception {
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

    // ── 4. what the child is started with ────────────────────────────────────────────────────────────────────────────────────────

    /** Two free loopback ports, asked of the system at once: two test JVMs of one run (forks) never ask for the same ones. */
    static int[] freePorts() throws Exception {
        try (ServerSocket a = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); ServerSocket b = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return new int[]{a.getLocalPort(), b.getLocalPort()};
        }
    }
}
