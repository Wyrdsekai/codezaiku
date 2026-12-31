package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tier-1 schema, annotation, and input-validation tests for the {@code analyze} and
 * {@code analyze_products} MCP tools (zero subprocesses, zero network).
 */
class McpAnalyzeToolsTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode call(String toolName, ObjectNode args) {
        ObjectNode req = M.createObjectNode();
        req.put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", toolName);
        params.set("arguments", args);
        return McpServer.answer(req).path("result");
    }

    @Test
    void toolsListExposesAnalyzeAndAnalyzeProductsWithValidSchemasAndAnnotations() throws Exception {
        JsonNode tools = McpServer.answer(M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .path("result").path("tools");
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        for (JsonNode t : tools) byName.put(t.path("name").asText(), t);

        JsonNode analyze = byName.get("analyze");
        assertNotNull(analyze, "tools/list must expose analyze");
        JsonNode aProps = analyze.path("inputSchema").path("properties");
        assertTrue(aProps.has("project"));
        assertTrue(aProps.has("extraProjects"));
        assertEquals("string", aProps.path("extraProjects").path("items").path("type").asText());
        assertTrue(aProps.has("depth"));
        assertTrue(aProps.has("optimize"));
        assertTrue(aProps.has("focus"));
        assertTrue(aProps.has("preflightOnly"));
        assertTrue(aProps.has("approveSpend"));
        assertTrue(aProps.has("maxUsd"));
        assertTrue(aProps.has("async"));
        assertFalse(analyze.path("annotations").path("destructiveHint").asBoolean(true));
        assertTrue(analyze.path("annotations").path("openWorldHint").asBoolean(false));

        JsonNode products = byName.get("analyze_products");
        assertNotNull(products, "tools/list must expose analyze_products");
        JsonNode pProps = products.path("inputSchema").path("properties");
        assertTrue(pProps.has("action"));
        assertTrue(pProps.has("repos"));
        assertEquals("string", pProps.path("repos").path("items").path("type").asText());
        assertTrue(pProps.has("target"));
        assertTrue(pProps.has("productName"));
        assertFalse(products.path("annotations").path("destructiveHint").asBoolean(true));
        assertFalse(products.path("annotations").path("openWorldHint").asBoolean(true));

        JsonNode spec = byName.get("analyze_spec");
        assertNotNull(spec, "tools/list must expose analyze_spec");
        JsonNode sProps = spec.path("inputSchema").path("properties");
        assertTrue(sProps.has("project"));
        assertTrue(sProps.has("extraProjects"));
        assertTrue(sProps.has("targetStack"));
        assertTrue(sProps.has("scope"));
        assertTrue(sProps.has("fixFindings"));
        assertTrue(sProps.has("depth"));
        assertTrue(sProps.has("preflightOnly"));
        assertTrue(sProps.has("approveSpend"));
        assertTrue(sProps.has("maxUsd"));
        assertFalse(spec.path("annotations").path("destructiveHint").asBoolean(true));
        assertTrue(spec.path("annotations").path("openWorldHint").asBoolean(false));
    }

    @Test
    void analyzeAndAnalyzeProductsRejectFlagInjectionAndMalformedArgumentsCleanly() {
        // Missing project -> tool isError (not protocol crash)
        JsonNode missing = call("analyze", M.createObjectNode());
        assertTrue(missing.path("isError").asBoolean(false));
        assertTrue(missing.path("content").get(0).path("text").asText().contains("project"));

        // Leading-dash flag injection on project -> rejected
        JsonNode dashProj = call("analyze", M.createObjectNode().put("project", "--yes"));
        assertTrue(dashProj.path("isError").asBoolean(false));
        assertTrue(dashProj.path("content").get(0).path("text").asText().contains("cannot start with '-'"));

        // Leading-dash flag injection in extraProjects -> rejected
        ObjectNode dashExtraArgs = M.createObjectNode().put("project", "/tmp/demo");
        dashExtraArgs.putArray("extraProjects").add("--fresh");
        JsonNode dashExtra = call("analyze", dashExtraArgs);
        assertTrue(dashExtra.path("isError").asBoolean(false));

        // Unknown depth / optimize / format / non-positive maxUsd -> rejected cleanly
        assertTrue(call("analyze", M.createObjectNode().put("project", "/tmp/demo").put("depth", "ultra"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze", M.createObjectNode().put("project", "/tmp/demo").put("optimize", "turbo"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze", M.createObjectNode().put("project", "/tmp/demo").put("format", "pdf"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze", M.createObjectNode().put("project", "/tmp/demo").put("maxUsd", -2.0))
                .path("isError").asBoolean(false));

        // analyze_products input validation
        assertTrue(call("analyze_products", M.createObjectNode().put("action", "drop-all"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze_products", M.createObjectNode().put("action", "stitch"))
                .path("isError").asBoolean(false));
        ObjectNode badLink = M.createObjectNode().put("action", "link");
        badLink.putArray("repos").add("only-one");
        assertTrue(call("analyze_products", badLink).path("isError").asBoolean(false));
        assertTrue(call("analyze_products", M.createObjectNode().put("action", "ignore-missing").put("target", "--bad"))
                .path("isError").asBoolean(false));

        // analyze_spec input validation & flag-injection defense
        assertTrue(call("analyze_spec", M.createObjectNode()).path("isError").asBoolean(false));
        assertTrue(call("analyze_spec", M.createObjectNode().put("project", "--yes")).path("isError").asBoolean(false));
        assertTrue(call("analyze_spec", M.createObjectNode().put("project", "/tmp/demo").put("depth", "deep"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze_spec", M.createObjectNode().put("project", "/tmp/demo").put("format", "html"))
                .path("isError").asBoolean(false));
        assertTrue(call("analyze_spec", M.createObjectNode().put("project", "/tmp/demo").put("maxUsd", 0.0))
                .path("isError").asBoolean(false));
    }
}
