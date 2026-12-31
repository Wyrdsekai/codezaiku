package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.mcp.McpServer;
import org.codezaiku.tools.ImpactOfTool;
import org.codezaiku.tools.QueryRepoMapTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalyzeCliAndWebTest {

    private record CliOut(int code, String stdout, String stderr) { }

    private static CliOut runCli(String[] args, String stdin, boolean interactive, ModelRouter router) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = AnalyzeCli.run(
                args,
                new BufferedReader(new StringReader(stdin == null ? "" : stdin)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                interactive,
                router);
        return new CliOut(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void preflightDryRunNonInteractiveGateStaticRunExportsAndFocusLensFlow(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("sample-app");
        Files.createDirectories(repo.resolve("src/web"));
        Files.createDirectories(repo.resolve("src/db"));
        Files.writeString(repo.resolve("src/web/Api.java"), """
                package sample.web;
                import sample.db.Repo;
                public class Api {
                    private final Repo repo = new Repo();
                    public String get(String k) { return repo.find(k); }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("src/db/Repo.java"), """
                package sample.db;
                public class Repo {
                    public String find(String k) { return k; }
                }
                """, StandardCharsets.UTF_8);

        // 1. Non-interactive without --yes refuses paid standard depth at $0
        CliOut refused = runCli(new String[]{repo.toString()}, "", false, null);
        assertEquals(2, refused.code());
        assertTrue(refused.stderr().contains("--yes"));

        // 2. --dry-run prints $0 preflight estimate and exits 0
        CliOut dry = runCli(new String[]{repo.toString(), "--dry-run"}, "", false, null);
        assertEquals(0, dry.code());
        assertTrue(dry.stdout().contains("Preflight:"));
        assertTrue(dry.stdout().contains("Static facts ($0 ready)"));

        // 3. Interactive cancel ('q') aborts cleanly at $0
        CliOut cancelled = runCli(new String[]{repo.toString()}, "q\n", true, null);
        assertEquals(0, cancelled.code());
        assertTrue(cancelled.stderr().contains("Cancelled at preflight"));

        // 4. Static $0 analysis + custom --out + --export-context
        Path customHtml = dir.resolve("brief.html");
        CliOut stat = runCli(new String[]{
                repo.toString(), "--depth", "static", "--out", customHtml.toString(), "--export-context"
        }, "", false, null);
        assertEquals(0, stat.code(), stat.stderr());
        assertTrue(Files.isRegularFile(customHtml));
        assertTrue(Files.readString(customHtml, StandardCharsets.UTF_8).contains("default-src 'none'"));
        assertTrue(Files.isRegularFile(repo.resolve("ARCHITECTURE.md")));
        assertTrue(Files.isRegularFile(repo.resolve("AGENTS.md")));

        // 5. status, ask, and export subcommands work instantly at $0
        CliOut status = runCli(new String[]{"status", repo.toString()}, "", false, null);
        assertEquals(0, status.code());
        assertTrue(status.stdout().contains("sample-app"));

        CliOut ask = runCli(new String[]{"ask", repo.toString(), "src/web"}, "", false, null);
        assertEquals(0, ask.code());
        assertTrue(ask.stdout().contains("src/web"));

        CliOut expMd = runCli(new String[]{"export", repo.toString(), "--format", "md"}, "", false, null);
        assertEquals(0, expMd.code());
        assertTrue(expMd.stdout().contains("# sample-app"));

        // 6. Follow-up Focus Lens reuses saved Base snapshot at $0 base cost
        SavedModels.Entry fake = new SavedModels.Entry("local", "http://127.0.0.1:9", "qwen-27b", null, null, 0, "");
        PreflightEstimator.ModelAssignment assign = new PreflightEstimator.ModelAssignment(
                fake, fake, "default", "default", 32_768, 32_768, false, true);
        ModelRouter mockRouter = ModelRouter.forTest(assign, 32_768, 32_768, (seat, sys, user, maxTok, temp) ->
                new ModelRouter.LlmReply("""
                        {
                          "summary": "Repo has no persistence layer yet.",
                          "highlights": [{"component": "src/db", "level": "high", "badge": "stub repo"}],
                          "findings": [
                            {
                              "top": 1, "severity": "medium", "on": "src/db",
                              "says": "Repo.find echoes key directly instead of querying storage.",
                              "because": "Stub implementation.",
                              "grounds": [{"file": "sample-app:src/db/Repo.java", "from": 1, "to": 5, "quote": "public String find(String k) { return k; }"}]
                            }
                          ],
                          "recommendations": [
                            {
                              "priority": 1, "title": "Back Repo with durable store",
                              "currentState": "Returns key literal",
                              "proposal": "Inject a JDBC DataSource",
                              "tradeOffs": "Requires DB schema",
                              "migrationEffort": "Low",
                              "components": ["src/db"],
                              "grounds": [{"file": "sample-app:src/db/Repo.java", "from": 1, "to": 5, "quote": "public String find(String k) { return k; }"}]
                            }
                          ]
                        }
                        """, "stop", 200, 0, 0, 120, 0.0, "qwen-27b", ""));

        CliOut lensRun = runCli(new String[]{
                repo.toString(), "--focus", "How could the data model be improved?", "--lens-name", "data-model", "--yes"
        }, "", false, mockRouter);
        assertEquals(0, lensRun.code(), lensRun.stderr());
        assertTrue(lensRun.stdout().contains("data-model"));

        CliOut lensList = runCli(new String[]{"lens", repo.toString()}, "", false, null);
        assertEquals(0, lensList.code());
        assertTrue(lensList.stdout().contains("data-model"));

        // 7. Verify agent tools & MCP expose query_repo_map and impact_of cleanly
        ObjectMapper m = new ObjectMapper();
        String parts = new QueryRepoMapTool(repo).execute(m.createObjectNode().put("mode", "parts"));
        assertTrue(parts.contains("web") || parts.contains("db"), "parts was: " + parts);
        String impact = new ImpactOfTool(repo).execute(m.createObjectNode().put("target", "src/db/Repo.java"));
        assertTrue(impact.contains("Blast radius"));

        var listResp = McpServer.answer(m.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        assertTrue(listResp.toString().contains("\"query_repo_map\""));
        assertTrue(listResp.toString().contains("\"impact_of\""));

        ObjectNode callReq = m.createObjectNode();
        callReq.put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call");
        callReq.putObject("params").put("name", "query_repo_map")
                .putObject("arguments").put("project", repo.toString()).put("mode", "parts");
        var callResp = McpServer.answer(callReq);
        assertFalse(callResp.path("result").path("isError").asBoolean(true));

        // 8. Verify WebAnalyze explorer HTML/JS has strict external script & zero innerHTML XSS sinks
        assertTrue(WebAnalyze.EXPLORER_HTML.contains("<script src=\"/analyze/explorer.js\"></script>"));
        assertFalse(WebAnalyze.EXPLORER_JS.contains("innerHTML"));
    }

    @Test
    void mcpAnalyzeAndAnalyzeProductsSupportStaticPreflightSpendGateAndZeroCostStitch(@TempDir Path dir) throws Exception {
        Path apiDir = dir.resolve("shop-api");
        Path webDir = dir.resolve("shop-web");
        Files.createDirectories(apiDir.resolve("src/routes"));
        Files.createDirectories(webDir.resolve("src/client"));
        Files.writeString(apiDir.resolve("package.json"), "{\"name\":\"shop-api\"}\n", StandardCharsets.UTF_8);
        Files.writeString(apiDir.resolve("src/routes/items.ts"), """
                app.get('/api/v2/shop/items', listItems);
                app.post('/api/v2/shop/orders', createOrder);
                """, StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("package.json"), "{\"name\":\"shop-web\"}\n", StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("src/client/api.ts"), """
                export const a = () => fetch('/api/v2/shop/items');
                export const b = () => fetch('/api/v2/shop/orders');
                """, StandardCharsets.UTF_8);

        ObjectMapper m = new ObjectMapper();

        // 1. Default MCP analyze call runs $0 static analysis, saves snapshot, and immediately unlocks query_repo_map
        ObjectNode staticReq = m.createObjectNode();
        staticReq.put("jsonrpc", "2.0").put("id", 10).put("method", "tools/call");
        staticReq.putObject("params").put("name", "analyze")
                .putObject("arguments").put("project", apiDir.toString()).put("json", true);
        var staticResp = McpServer.answer(staticReq).path("result");
        assertFalse(staticResp.path("isError").asBoolean(true), staticResp.toString());
        String staticText = staticResp.path("content").get(0).path("text").asText();
        assertTrue(staticText.contains("\"depth\" : \"static\""), staticText);
        assertTrue(staticText.contains("\"workspaceName\" : \"shop-api\""), staticText);

        // 2. preflightOnly:true returns $0 JSON cost/shard plan cleanly (isError=false)
        ObjectNode preReq = m.createObjectNode();
        preReq.put("jsonrpc", "2.0").put("id", 11).put("method", "tools/call");
        preReq.putObject("params").put("name", "analyze")
                .putObject("arguments").put("project", apiDir.toString())
                .put("depth", "standard").put("preflightOnly", true).put("json", true);
        var preResp = McpServer.answer(preReq).path("result");
        assertFalse(preResp.path("isError").asBoolean(true), preResp.toString());
        assertTrue(preResp.path("content").get(0).path("text").asText().contains("\"estimatedTokens\""));

        // 3. Requesting LLM depth or focus WITHOUT approveSpend:true returns $0 preflight + approval gate (isError=true)
        ObjectNode unapprovedReq = m.createObjectNode();
        unapprovedReq.put("jsonrpc", "2.0").put("id", 12).put("method", "tools/call");
        unapprovedReq.putObject("params").put("name", "analyze")
                .putObject("arguments").put("project", apiDir.toString()).put("depth", "standard");
        var unapprovedResp = McpServer.answer(unapprovedReq).path("result");
        assertTrue(unapprovedResp.path("isError").asBoolean(false), "Unapproved LLM depth must require approveSpend:true");
        String unapprovedText = unapprovedResp.path("content").get(0).path("text").asText();
        assertTrue(unapprovedText.contains("Preflight:") && unapprovedText.contains("approveSpend: true"), unapprovedText);

        ObjectNode unapprovedFocusReq = m.createObjectNode();
        unapprovedFocusReq.put("jsonrpc", "2.0").put("id", 13).put("method", "tools/call");
        unapprovedFocusReq.putObject("params").put("name", "analyze")
                .putObject("arguments").put("project", apiDir.toString()).put("focus", "scaling");
        var unapprovedFocusResp = McpServer.answer(unapprovedFocusReq).path("result");
        assertTrue(unapprovedFocusResp.path("isError").asBoolean(false), "Unapproved Focus Lens must require approveSpend:true");
        assertTrue(unapprovedFocusResp.path("content").get(0).path("text").asText().contains("approveSpend: true"));

        // 4. Analyze second repo via MCP -> analyze_products detects 1 multi-repo product and stitches at $0!
        ObjectNode webReq = m.createObjectNode();
        webReq.put("jsonrpc", "2.0").put("id", 14).put("method", "tools/call");
        webReq.putObject("params").put("name", "analyze")
                .putObject("arguments").put("project", webDir.toString());
        assertFalse(McpServer.answer(webReq).path("result").path("isError").asBoolean(true));

        ObjectNode listProdReq = m.createObjectNode();
        listProdReq.put("jsonrpc", "2.0").put("id", 15).put("method", "tools/call");
        listProdReq.putObject("params").put("name", "analyze_products")
                .putObject("arguments").put("action", "list").put("json", true);
        var listProdResp = McpServer.answer(listProdReq).path("result");
        assertFalse(listProdResp.path("isError").asBoolean(true), listProdResp.toString());
        String listProdText = listProdResp.path("content").get(0).path("text").asText();
        assertTrue(listProdText.contains("shop-api") && listProdText.contains("shop-web"), listProdText);

        ObjectNode stitchReq = m.createObjectNode();
        stitchReq.put("jsonrpc", "2.0").put("id", 16).put("method", "tools/call");
        ObjectNode stitchArgs = stitchReq.putObject("params").put("name", "analyze_products").putObject("arguments");
        stitchArgs.put("action", "stitch").put("productName", "shop-suite").put("json", true);
        stitchArgs.putArray("repos").add("shop-api").add("shop-web");
        var stitchResp = McpServer.answer(stitchReq).path("result");
        assertFalse(stitchResp.path("isError").asBoolean(true), stitchResp.toString());
        String stitchText = stitchResp.path("content").get(0).path("text").asText();
        assertTrue(stitchText.contains("shop-suite") && stitchText.contains("\"costUsd\" : 0.0"), stitchText);

        // 5. Override actions (unlink, link, ignore-missing) work over MCP
        ObjectNode unlinkReq = m.createObjectNode();
        unlinkReq.put("jsonrpc", "2.0").put("id", 17).put("method", "tools/call");
        ObjectNode unlinkArgs = unlinkReq.putObject("params").put("name", "analyze_products").putObject("arguments");
        unlinkArgs.put("action", "unlink");
        unlinkArgs.putArray("repos").add("shop-api").add("shop-web");
        assertFalse(McpServer.answer(unlinkReq).path("result").path("isError").asBoolean(true));

        ObjectNode linkReq = m.createObjectNode();
        linkReq.put("jsonrpc", "2.0").put("id", 18).put("method", "tools/call");
        ObjectNode linkArgs = linkReq.putObject("params").put("name", "analyze_products").putObject("arguments");
        linkArgs.put("action", "link").put("productName", "shop-linked");
        linkArgs.putArray("repos").add("shop-api").add("shop-web");
        assertFalse(McpServer.answer(linkReq).path("result").path("isError").asBoolean(true));

        ObjectNode ignoreReq = m.createObjectNode();
        ignoreReq.put("jsonrpc", "2.0").put("id", 19).put("method", "tools/call");
        ignoreReq.putObject("params").put("name", "analyze_products")
                .putObject("arguments").put("action", "ignore-missing").put("target", "infra-deployment");
        assertFalse(McpServer.answer(ignoreReq).path("result").path("isError").asBoolean(true));
    }
}
