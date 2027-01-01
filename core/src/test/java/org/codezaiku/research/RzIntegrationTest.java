package org.codezaiku.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.RzTools;
import org.codezaiku.tools.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 tests for Slice D: multi-instance dual-mode {@link LibraryRegistry},
 * all 9 {@link RzTools} including reactive {@link ChatTasks} wakeups on {@code rz_research},
 * MCP patent routing, graceful degradation, and the bundled {@code rz-researcher} skill.
 */
class RzIntegrationTest {

    private static final ObjectMapper J = new ObjectMapper();

    @AfterEach
    void cleanup() throws Exception {
        LibraryRegistry.overrideForTests(null);
        RzTools.pollIntervalForTests(10_000L);
        Files.deleteIfExists(LibraryRegistry.configFile());
    }

    @Test
    void multiInstanceConfigPersistsAndLoadsWithoutLeakingSecrets() throws Exception {
        LibraryRegistry.putInstance(new LibraryRegistry.InstanceSpec(
                "deep-box", "http://192.168.1.30:4649/", "CODEZAIKU_RZ_DEEP_TOKEN", "deep"));
        List<LibraryRegistry.InstanceSpec> loaded = LibraryRegistry.configuredInstances();
        assertEquals(1, loaded.size());
        assertEquals("deep-box", loaded.get(0).name());
        assertEquals("http://192.168.1.30:4649", loaded.get(0).url());
        assertEquals("CODEZAIKU_RZ_DEEP_TOKEN", loaded.get(0).tokenKey());
        assertEquals("deep", loaded.get(0).role());
    }

    @Test
    void allNineRzToolsRouteAcrossHttpAndMcpAndWakeOnAsyncResearch(@TempDir Path tmp) throws Exception {
        AtomicInteger jobPolls = new AtomicInteger(0);
        FakeBackend primaryHttp = new FakeBackend("default", "http", "primary", "http://127.0.0.1:4649", false, jobPolls);
        FakeBackend mcpPatents = new FakeBackend("librarian-patents", "mcp", "mcp", "mcp:librarian", true, new AtomicInteger(0));
        LibraryRegistry.overrideForTests(List.of(primaryHttp, mcpPatents));
        RzTools.pollIntervalForTests(20L);

        ChatTasks tasks = new ChatTasks(tmp.resolve("tasks"), s -> { }, tmp);
        CountDownLatch woke = new CountDownLatch(1);
        AtomicReference<ChatTasks.WakeEvent> wakeEvent = new AtomicReference<>();
        tasks.onWake(ev -> {
            wakeEvent.set(ev);
            woke.countDown();
        });

        LibraryRegistry reg = new LibraryRegistry();
        assertTrue(reg.hasAnyBackend());
        assertTrue(reg.formatSummary().contains("default [http, role=primary]"));
        assertTrue(reg.formatSummary().contains("librarian-patents [mcp, role=mcp, patents]"));

        Map<String, Tool> byName = RzTools.all(reg, tasks).stream().collect(Collectors.toMap(Tool::name, t -> t));
        assertEquals(9, byName.size());

        // 1. rz_status
        String st = byName.get("rz_status").execute(J.createObjectNode());
        assertTrue(st.contains("\"reachable\" : true"), st);
        assertTrue(st.contains("librarian-patents"), st);

        // 2. rz_ask ($0 shelf)
        String ask = byName.get("rz_ask").execute(J.createObjectNode().put("question", "signal denoising"));
        assertTrue(ask.contains("Finding F-101: wavelet shrinkage"), ask);

        // 3. rz_search, rz_get, rz_read, rz_established
        assertTrue(byName.get("rz_search").execute(J.createObjectNode().put("query", "Kalman")).contains("F-101"));
        assertTrue(byName.get("rz_get").execute(J.createObjectNode().put("id", "I-2026-07")).contains("Full investigation body"));
        assertTrue(byName.get("rz_read").execute(J.createObjectNode().put("id", "S-42").put("max_chars", 4000)).contains("Source extract"));
        assertTrue(byName.get("rz_established").execute(J.createObjectNode().put("topic", "filtering")).contains("Settled consensus"));

        // 4. rz_patents automatically routes to the patent-capable MCP backend even when primary is HTTP
        String patSearch = byName.get("rz_patents").execute(J.createObjectNode().put("action", "search").put("query", "optical tracking"));
        assertTrue(patSearch.contains("US-2025-123456"), patSearch);
        String patClaims = byName.get("rz_patents").execute(
                J.createObjectNode().put("action", "claims").set("ids", J.createArrayNode().add("US-2025-123456")));
        assertTrue(patClaims.contains("Claim 1: A method comprising"), patClaims);

        // 5. rz_research launches async RZ_JOB in ChatTasks and fires a reactive WakeEvent when done
        String launched = byName.get("rz_research").execute(
                J.createObjectNode().put("question", "Compare Kalman vs particle filters").put("mode", "broad"));
        assertTrue(launched.contains("\"job_id\" : \"J-2026-99\""), launched);
        assertTrue(launched.contains("\"task_id\" : \"task-"), launched);

        assertTrue(woke.await(5, TimeUnit.SECONDS), "expected async RZ job watcher to emit WakeEvent");
        ChatTasks.WakeEvent ev = wakeEvent.get();
        assertNotNull(ev);
        assertEquals(ChatTasks.Kind.RZ_JOB, ev.kind());
        assertEquals(ChatTasks.State.DONE, ev.state());
        assertFalse(ev.routineHeartbeat());
        assertTrue(ev.summary().contains("I-2026-07"), ev.summary());

        // 6. rz_job auto-fetches investigation body when done
        String jobReport = byName.get("rz_job").execute(J.createObjectNode().put("job_id", "J-2026-99"));
        assertTrue(jobReport.contains("Full investigation body"), jobReport);
    }

    @Test
    void degradesGracefullyWhenNoRzOrPatentBackendAvailable(@TempDir Path root) throws Exception {
        LibraryRegistry.overrideForTests(List.of());
        LibraryRegistry reg = new LibraryRegistry();
        assertFalse(reg.hasAnyBackend());

        Map<String, Tool> byName = RzTools.all(reg, null).stream().collect(Collectors.toMap(Tool::name, t -> t));
        String ask = byName.get("rz_ask").execute(J.createObjectNode().put("question", "anything"));
        assertTrue(ask.contains("unavailable") && ask.contains("web_search"), ask);

        // HTTP-only backend without patent MCP server gives clear guidance
        LibraryRegistry.overrideForTests(List.of(
                new FakeBackend("default", "http", "primary", "http://127.0.0.1:4649", false, new AtomicInteger(0))));
        String pat = byName.get("rz_patents").execute(J.createObjectNode().put("action", "search").put("query", "sensor"));
        assertTrue(pat.contains("CODEZAIKU_MCP_SERVERS"), pat);

        // Bundled rz-researcher skill is discovered cleanly
        Skill skill = SkillRegistry.find(root, "rz-researcher").orElseThrow();
        assertEquals("research", skill.defaultMode());
        assertEquals("fast", skill.modelHint());
        assertTrue(skill.body().contains("rz_ask"));
        assertTrue(skill.body().contains("rz_patents"));
        assertTrue(skill.body().contains("source-to-sentence"));
    }

    private record FakeBackend(
            String name,
            String transport,
            String role,
            String endpoint,
            boolean supportsPatents,
            AtomicInteger jobPolls
    ) implements LibraryRegistry.Backend {

        @Override public JsonNode status() {
            return J.createObjectNode().put("library_id", "lib-" + name).put("findings", 42);
        }

        @Override public JsonNode ask(String question, int k) {
            return J.createObjectNode()
                    .put("holds_nothing", false)
                    .put("rendered", "Finding F-101: wavelet shrinkage improves SNR on " + question);
        }

        @Override public JsonNode search(String query, int limit, String subject, String kind) {
            ObjectNode o = J.createObjectNode();
            o.putArray("hits").addObject().put("id", "F-101").put("title", "Kalman vs Wavelet");
            return o;
        }

        @Override public JsonNode get(String id) {
            return J.createObjectNode().put("id", id).put("state", "settled").put("body", "Full investigation body for " + id);
        }

        @Override public JsonNode read(String id, int maxChars) {
            return J.createObjectNode().put("id", id).put("text", "Source extract for " + id);
        }

        @Override public JsonNode established(String topic) {
            return J.createObjectNode().put("topic", topic).put("rendered", "Settled consensus on " + topic);
        }

        @Override public JsonNode research(String question, String mode, int turns, List<String> subQuestions) {
            return J.createObjectNode().put("job_id", "J-2026-99").put("state", "running");
        }

        @Override public JsonNode job(String jobId) {
            int n = jobPolls.incrementAndGet();
            if (n < 2) {
                return J.createObjectNode().put("job_id", jobId).put("state", "running").put("elapsed_s", 1);
            }
            return J.createObjectNode().put("job_id", jobId).put("state", "done").put("investigation", "I-2026-07");
        }

        @Override public JsonNode jobs(int limit, String state) {
            ObjectNode o = J.createObjectNode();
            o.putArray("active");
            o.putArray("finished").addObject().put("job_id", "J-2026-99").put("state", "done");
            return o;
        }

        @Override public JsonNode patents(String action, String query, List<String> ids, int limit) {
            if ("claims".equals(action)) {
                return J.createObjectNode().put("id", ids.get(0)).put("claims", "Claim 1: A method comprising optical detection...");
            }
            ObjectNode o = J.createObjectNode();
            o.putArray("patents").addObject().put("id", "US-2025-123456").put("title", "Optical Tracking System");
            return o;
        }
    }
}
