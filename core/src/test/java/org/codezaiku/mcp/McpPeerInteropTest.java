package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.HostFleet;
import org.codezaiku.research.LibraryRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 tests for Slice E MCP peer-interop endpoints:
 * {@code ui_audit}, {@code fleet_status}, {@code ledger}, {@code rz_ask}, {@code rz_research},
 * and {@code subagent_run}.
 */
class McpPeerInteropTest {

    private static final ObjectMapper M = new ObjectMapper();

    @AfterEach
    void cleanup() throws Exception {
        LibraryRegistry.overrideForTests(null);
        Files.deleteIfExists(HostFleet.storeFile());
    }

    private static JsonNode call(String tool, ObjectNode args) throws Exception {
        ObjectNode req = M.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", 1);
        req.put("method", "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", tool);
        params.set("arguments", args);
        return McpServer.answer(req).path("result");
    }

    @Test
    void toolsListExposesAllSixPeerInteropTools() throws Exception {
        JsonNode tools = McpServer.answer(M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .path("result").path("tools");
        Map<String, JsonNode> byName = new HashMap<>();
        for (JsonNode t : tools) byName.put(t.path("name").asText(), t);

        for (String expected : List.of("ui_audit", "fleet_status", "ledger", "rz_ask", "rz_research", "subagent_run")) {
            assertNotNull(byName.get(expected), "tools/list must expose " + expected);
        }
    }

    @Test
    void ledgerFleetAndResearchZoshoMcpToolsExecuteCleanly(@TempDir Path project) throws Exception {
        // 1. ledger record + best over MCP JSON-RPC
        ObjectNode recArgs = M.createObjectNode()
                .put("project", project.toString())
                .put("action", "record")
                .put("kind", "experiment")
                .put("title", "MCP shared ablation")
                .put("metric_key", "f1")
                .put("verdict", "keep");
        recArgs.putObject("metrics").put("f1", "0.91");
        JsonNode recRes = call("ledger", recArgs);
        assertFalse(recRes.path("isError").asBoolean(false), recRes.toString());
        assertTrue(recRes.path("content").path(0).path("text").asText().contains("exp-001"));

        JsonNode bestRes = call("ledger", M.createObjectNode()
                .put("project", project.toString())
                .put("action", "best")
                .put("metric_key", "f1"));
        assertFalse(bestRes.path("isError").asBoolean(false));
        assertTrue(bestRes.path("content").path(0).path("text").asText().contains("0.91"));

        // 2. fleet_status over MCP JSON-RPC
        HostFleet.upsert(new HostFleet.HostProfile("gpu-box", List.of("gpu"), "/home/user/work", 85, List.of("nvidia-smi"), "lab gpu"));
        JsonNode fleetRes = call("fleet_status", M.createObjectNode().put("project", project.toString()));
        assertFalse(fleetRes.path("isError").asBoolean(false));
        assertTrue(fleetRes.path("content").path(0).path("text").asText().contains("gpu-box"));

        // 3. rz_ask + rz_research over MCP JSON-RPC
        LibraryRegistry.overrideForTests(List.of(new StubRz()));
        JsonNode askRes = call("rz_ask", M.createObjectNode().put("question", "quantization tradeoffs"));
        assertFalse(askRes.path("isError").asBoolean(false));
        assertTrue(askRes.path("content").path(0).path("text").asText().contains("Finding F-77"));

        JsonNode resRes = call("rz_research", M.createObjectNode().put("question", "sparse attention").put("mode", "quick"));
        assertFalse(resRes.path("isError").asBoolean(false));
        assertTrue(resRes.path("content").path(0).path("text").asText().contains("J-2026-42"));

        // 4. subagent_run rejects unknown skill cleanly with structured error (zero network)
        JsonNode badSkill = call("subagent_run", M.createObjectNode()
                .put("project", project.toString())
                .put("task", "inspect")
                .put("skill", "no-such-skill"));
        assertTrue(badSkill.path("isError").asBoolean(false));
        assertTrue(badSkill.path("content").path(0).path("text").asText().contains("Unknown skill"));
    }

    private static final class StubRz implements LibraryRegistry.Backend {
        @Override public String name() { return "default"; }
        @Override public String transport() { return "http"; }
        @Override public String role() { return "primary"; }
        @Override public String endpoint() { return "http://127.0.0.1:4649"; }
        @Override public boolean supportsPatents() { return false; }
        @Override public JsonNode status() { return M.createObjectNode().put("library_id", "stub"); }
        @Override public JsonNode ask(String q, int k) { return M.createObjectNode().put("holds_nothing", false).put("rendered", "Finding F-77 on " + q); }
        @Override public JsonNode search(String q, int l, String s, String k) { return M.createObjectNode(); }
        @Override public JsonNode get(String id) { return M.createObjectNode().put("id", id); }
        @Override public JsonNode read(String id, int max) { return M.createObjectNode().put("id", id); }
        @Override public JsonNode established(String topic) { return M.createObjectNode(); }
        @Override public JsonNode research(String q, String mode, int turns, List<String> sq) { return M.createObjectNode().put("job_id", "J-2026-42").put("state", "running"); }
        @Override public JsonNode job(String id) { return M.createObjectNode().put("job_id", id).put("state", "done"); }
        @Override public JsonNode jobs(int l, String s) { return M.createObjectNode(); }
        @Override public JsonNode patents(String a, String q, List<String> ids, int l) { throw new UnsupportedOperationException(); }
    }
}
