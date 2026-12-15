package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 13: a job an agent starts over MCP has a status file, always (JobArgs gives it one). Its writes while the job ran ended the job's
 * group of processes at the first of them, before any command, so that nothing the job's commands left running was ended or counted at
 * its end (found 2026-12-15). Here a job of {@code code}, started as an agent starts it, runs a command that leaves a process in a
 * session of its own: the job's document counts it, and it is gone after the job. The job is the real program, on a stand-in model;
 * whatever is left in the project's folder after the test is ended by its number, and none is expected.
 */
@Timeout(value = 240, unit = TimeUnit.SECONDS)
class McpJobLeftRunningTest {

    @TempDir Path tmp;
    Path home;
    String was;
    Path proj;

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    @BeforeEach
    void ownHome() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the jobs are ended by their process id with signals");
        tmp = tmp.toRealPath();
        home = tmp.resolve("mcp-test-home");
        was = McpKit.homeAt(home);
    }

    @AfterEach
    void noneLeft() throws Exception {
        try {
            McpKit.reap(home);
            List<Long> left = proj == null ? List.of() : inFolder(proj);
            for (Long pid : left) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            assertEquals(List.of(), left, "nothing of the job's runs in its project after the test");
        } finally { if (was != null) McpKit.homeBack(was); }
    }

    /** The processes of this account whose working folder lies in {@code dir}: from /proc, else from lsof (macOS). */
    static List<Long> inFolder(Path dir) {
        List<Long> out = new ArrayList<>();
        if (MAC) {
            try {
                Process p = new ProcessBuilder("/usr/sbin/lsof", "-a", "-u", System.getProperty("user.name"), "-d", "cwd", "-Fpn").redirectErrorStream(true).start();
                long pid = -1;
                for (String l : new String(p.getInputStream().readAllBytes()).split("\n")) {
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
        try (DirectoryStream<Path> s = Files.newDirectoryStream(Path.of("/proc"))) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (n.isEmpty() || !Character.isDigit(n.charAt(0)) || Long.parseLong(n) == ProcessHandle.current().pid()) continue;
                try { if (Files.readSymbolicLink(p.resolve("cwd")).toString().startsWith(dir.toString())) out.add(Long.parseLong(n)); }
                catch (IOException | RuntimeException e) { /* gone, or not this account's */ }
            }
        } catch (IOException e) {
            // no /proc
        }
        return out;
    }

    @Test
    void whatAJobsCommandLeftRunningIsCountedAndEndedAtItsEnd() throws Exception {
        proj = McpKit.project(tmp);
        // a process in a session of its own, as a server a command starts for the tests: setsid's sleep; on a Mac a Python, since macOS shows
        // the tag of no program of its own (perl, sleep), and one of those in a session of its own is said and not found (RunJobGroupTest)
        String alone = MAC ? "python3 -c 'import os, time; os.setsid(); time.sleep(311)'" : "setsid sleep 311";
        String leave = "(" + alone + " </dev/null >/dev/null 2>&1 &); sleep 0.5; echo left";
        try (RecordingModel m = new RecordingModel(req -> McpKit.called(req, "shell") ? McpKit.done()
                : RecordingModel.calls("shell", J.createObjectNode().put("command", leave)))) {
            ObjectNode args = J.createObjectNode().put("project", proj.toString()).put("goal", McpKit.TASK).put("drive", m.url()).put("model", "stand-in")
                    .put("check", "true");
            JsonNode r = McpServer.answer(legacy(1, "tools/call", call("code", args))).path("result");
            JsonNode doc = r.path("structuredContent");
            assertTrue(doc.isObject() && doc.has("status"), r.toString());
            assertTrue(m.requests().size() >= 2, "the command ran, then the job finished: " + m.requests().size());
            JsonNode left = doc.path("leftRunning");
            assertTrue(left.path("count").asInt(0) >= 1, "the job's document counts what its command left: " + doc);
            assertTrue(left.path("names").toString().toLowerCase(Locale.ROOT).contains(MAC ? "\"python" : "\"sleep"), "by its name: " + left);
            assertFalse(r.path("isError").asBoolean(true), r.toString());
        }
        assertTrue(McpKit.until(15_000, () -> inFolder(proj).isEmpty()), "what the command left ended with the job: " + inFolder(proj));
    }
}
