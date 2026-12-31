package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.SavedModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalyzeScaleHardeningTest {

    private static SavedModels.Entry fakeEntry(String name, String drive, String model, double[] prices) {
        return new SavedModels.Entry(name, drive, model, prices, null, 0, "");
    }

    @Test
    void hostedThinkingFloorsAutoEscalateOnEmptyTruncationAndPreflightCalibratesReasoningModels(@TempDir Path dir) throws Exception {
        SavedModels.Entry kimi = fakeEntry("kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro", new double[]{0.30, 8.0, 0.15});
        SavedModels.Entry plain = fakeEntry("gpt4o", "https://api.openai.com/v1", "gpt-4o", new double[]{2.50, 10.0, 1.25});
        SavedModels.Entry local = fakeEntry("local", "http://127.0.0.1:9", "qwen-27b", null);

        PreflightEstimator.ModelAssignment kimiAssign = PreflightEstimator.resolveModels(
                Map.of("default", kimi), null, null, AnalyzeModel.Optimize.BALANCED);
        PreflightEstimator.ModelAssignment plainAssign = PreflightEstimator.resolveModels(
                Map.of("default", plain), null, null, AnalyzeModel.Optimize.BALANCED);
        PreflightEstimator.ModelAssignment localAssign = PreflightEstimator.resolveModels(
                Map.of("default", local), null, null, AnalyzeModel.Optimize.LOCAL_ONLY);

        // 1. Hosted 1M reasoning floors are 64K / 65536 (not 16K/24K which truncates Kimi thinking!),
        //    and explicit escalation up to 114688/120000 is honored; local stays bounded at <= 8192.
        ModelRouter kimiRouter = ModelRouter.forTest(kimiAssign, 1_000_000, 1_000_000, (s, sys, u, m, t) -> null);
        ModelRouter localRouter = ModelRouter.forTest(localAssign, 32_768, 32_768, (s, sys, u, m, t) -> null);
        assertEquals(64_000, kimiRouter.effectiveMaxTokens(ModelRouter.Seat.FAST, 4_096));
        assertEquals(65_536, kimiRouter.effectiveMaxTokens(ModelRouter.Seat.DEEP, 6_144));
        assertEquals(114_688, kimiRouter.effectiveMaxTokens(ModelRouter.Seat.DEEP, 114_688));
        assertTrue(localRouter.effectiveMaxTokens(ModelRouter.Seat.DEEP, 6_144) <= 8_192);

        // 2. Preflight estimates noticeably higher reasoning output tokens for Kimi K3.1 Pro than non-reasoning gpt-4o
        assertTrue(PreflightEstimator.isReasoningHeavyModel(kimi.model()));
        assertFalse(PreflightEstimator.isReasoningHeavyModel(plain.model()));
        PreflightEstimator.DepthOption kimiStd = PreflightEstimator.estimateOption(
                AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.BALANCED, 120_000, 12, kimiAssign);
        PreflightEstimator.DepthOption plainStd = PreflightEstimator.estimateOption(
                AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.BALANCED, 120_000, 12, plainAssign);
        assertTrue(kimiStd.estimatedOutputTokens() > plainStd.estimatedOutputTokens() * 2,
                "Reasoning-heavy Kimi must budget realistic thinking+output tokens vs non-reasoning model: "
                        + kimiStd.estimatedOutputTokens() + " vs " + plainStd.estimatedOutputTokens());

        // 3. Truncated Wave-1 call with empty/unparseable JSON automatically escalates ONCE to > 65536
        Files.createDirectories(dir.resolve("src/core"));
        Files.writeString(dir.resolve("src/core/App.java"), "package p; public class App { int run() { return 1; } }\n", StandardCharsets.UTF_8);
        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(dir, "app", "app", null, false, List.of(), false);
        long now = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, now);
        AnalyzeModel.AnalysisSnapshot staticSnap = StaticExtractor.buildStaticSnapshot(
                "ws-app", "app", "snap-1", List.of(scan), stat, List.of(), null, List.of(), now, 1L);

        List<Integer> wave1MaxToks = new ArrayList<>();
        ModelRouter escRouter = ModelRouter.forPrefixTest(kimiAssign, 1_000_000, 1_000_000, (seat, sys, shared, user, maxTok, temp) -> {
            if (user.contains("DETERMINISTIC STATIC & GIT DIGEST")) {
                wave1MaxToks.add(maxTok);
                if (wave1MaxToks.size() == 1) {
                    // Thinking consumed all 65,536 tokens before emitting valid JSON!
                    return new ModelRouter.LlmReply("", "length", 5_000, 0, 0, 65_536, 0.50, kimi.model(), "");
                }
                return new ModelRouter.LlmReply("{\"brief\":\"Recovered after max_tokens escalation\"}",
                        "stop", 5_000, 4_500, 0, 72_000, 0.55, kimi.model(), "");
            }
            return new ModelRouter.LlmReply("{}", "stop", 1_000, 900, 0, 100, 0.001, kimi.model(), "");
        });

        AnalyzeModel.AnalysisSnapshot res = AnalysisReader.enrich(
                staticSnap, Map.of("app", dir), List.of(scan), escRouter,
                AnalysisReader.ReadOptions.standard(AnalyzeModel.Depth.QUICK, AnalyzeModel.Optimize.BALANCED, null));

        assertEquals(2, wave1MaxToks.size(), "Empty truncated Wave-1 must auto-retry once with escalated max_tokens");
        assertTrue(wave1MaxToks.get(1) > wave1MaxToks.get(0) && wave1MaxToks.get(1) >= 100_000,
                "Escalated retry must raise max_tokens >= 100K, got: " + wave1MaxToks);
        assertTrue(res.notes().stream().anyMatch(n -> "brief".equals(n.type()) && n.field("text").contains("Recovered after max_tokens escalation")));
    }

    @Test
    void sizeAwareWave2BatchingKeepsLargeOrHotSubsystemsSoloAndPacksSmallHelpers() {
        SavedModels.Entry kimi = fakeEntry("kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro", new double[]{0.30, 8.0, 0.15});
        AnalyzeModel.StaticModule bigSub = new AnalyzeModel.StaticModule(
                "engine", "engine", "r", "logic", false,
                List.of("r:a.java", "r:b.java", "r:c.java", "r:d.java", "r:e.java", "r:f.java"), List.of(), 1_200);
        AnalyzeModel.StaticModule hotMod = new AnalyzeModel.StaticModule(
                "auth", "auth", "r", "guard", false, List.of("r:auth.java", "r:jwt.java"), List.of(), 200);
        AnalyzeModel.StaticModule small1 = new AnalyzeModel.StaticModule("types", "types", "r", "logic", false, List.of("r:t.java"), List.of(), 40);
        AnalyzeModel.StaticModule small2 = new AnalyzeModel.StaticModule("consts", "consts", "r", "logic", false, List.of("r:c.java"), List.of(), 30);
        AnalyzeModel.StaticModule small3 = new AnalyzeModel.StaticModule("fmt", "fmt", "r", "logic", false, List.of("r:f.java"), List.of(), 50);
        AnalyzeModel.StaticModule small4 = new AnalyzeModel.StaticModule("ids", "ids", "r", "logic", false, List.of("r:i.java"), List.of(), 35);

        List<AnalyzeModel.StaticModule> mods = List.of(bigSub, hotMod, small1, small2, small3, small4);
        Set<String> prioritySolo = Set.of("auth");

        List<List<AnalyzeModel.StaticModule>> stdBatches = AnalysisReader.batchModulesSizeAware(
                mods, List.of(), prioritySolo, 1_000_000, kimi, AnalyzeModel.Depth.STANDARD);
        // bigSub solo, hotMod solo, 4 small helpers packed into 1 batch => 3 batches total!
        assertEquals(3, stdBatches.size(), "Expected 3 size-aware STANDARD batches, got: " + stdBatches);
        assertEquals(List.of("engine"), stdBatches.get(0).stream().map(AnalyzeModel.StaticModule::id).toList());
        assertEquals(List.of("auth"), stdBatches.get(1).stream().map(AnalyzeModel.StaticModule::id).toList());
        assertEquals(4, stdBatches.get(2).size());

        List<List<AnalyzeModel.StaticModule>> deepBatches = AnalysisReader.batchModulesSizeAware(
                mods, List.of(), prioritySolo, 1_000_000, kimi, AnalyzeModel.Depth.DEEP);
        // bigSub solo, hotMod solo, 4 small helpers packed 2+2 => 4 batches total (vs 6 naive solo)!
        assertEquals(4, deepBatches.size(), "Expected 4 size-aware DEEP batches on >5 modules, got: " + deepBatches);
        assertEquals(1, deepBatches.get(0).size());
        assertEquals(1, deepBatches.get(1).size());
        assertEquals(2, deepBatches.get(2).size());
        assertEquals(2, deepBatches.get(3).size());
    }

    @Test
    void backendBatchesSkipScreensPromptFilterPlaceholderNoiseAndWave3GuardsUniversalClaims(@TempDir Path dir) throws Exception {
        // 1. Backend-only Java module omits screens schema in Wave 2; UI TSX module includes screens schema
        AnalyzeModel.StaticModule backendMod = new AnalyzeModel.StaticModule("store", "store", "r", "database", false, List.of("r:src/store/Db.java"), List.of(), 80);
        AnalyzeModel.StaticModule uiMod = new AnalyzeModel.StaticModule("web", "web", "r", "logic", false, List.of("r:src/web/Dashboard.tsx"), List.of(), 120);
        AnalysisReader.RedactedFile backendFile = new AnalysisReader.RedactedFile("r", "src/store/Db.java", "r:src/store/Db.java", "store", AnalyzeModel.FileCategory.CODE, "class Db {}", 1, "h1", null);
        AnalysisReader.RedactedFile uiFile = new AnalysisReader.RedactedFile("r", "src/web/Dashboard.tsx", "r:src/web/Dashboard.tsx", "web", AnalyzeModel.FileCategory.CODE, "export function Dashboard(){ return <div/>; }", 1, "h2", null);

        assertFalse(AnalysisReader.batchHasUiSurface(List.of(backendMod), List.of(backendFile)));
        assertTrue(AnalysisReader.batchHasUiSurface(List.of(uiMod), List.of(uiFile)));

        String backendPrompt = QuestionCatalog.wave2ComponentBatchPrompt("app", List.of("store"), List.of("A1"), "", "code", false);
        String uiPrompt = QuestionCatalog.wave2ComponentBatchPrompt("app", List.of("web"), List.of("A1"), "", "code", true);
        assertFalse(backendPrompt.contains("\"screens\""), "Backend-only Wave 2 prompt must omit screens section");
        assertTrue(uiPrompt.contains("\"screens\""), "UI Wave 2 prompt must include screens section");

        // 2. Placeholder "none" / "none found" entries in screens & tech are filtered out
        ObjectNode noisyWave2 = (ObjectNode) AnalyzeModel.COMPACT_JSON.readTree("""
                {
                  "screens": [
                    {"name": "None found", "on": "store", "plain": "No UI"},
                    {"name": "Settings Page", "on": "web", "plain": "Configures tokens"}
                  ],
                  "tech": [
                    {"name": "none", "sort": "screens", "for": "none found"},
                    {"name": "PostgreSQL", "sort": "database", "version": "16", "for": "Primary store"}
                  ]
                }
                """);
        List<AnalyzeModel.AnalysisNote> collected = new ArrayList<>();
        AnalysisReader.collectWave2Notes(noisyWave2, collected);
        assertEquals(1, collected.stream().filter(n -> "screen".equals(n.type())).count());
        assertEquals(1, collected.stream().filter(n -> "tech".equals(n.type())).count());

        // 3. Wave-3 excerpt-only prompt warns against retracting repo-wide universal claims
        String excerptPrompt = QuestionCatalog.wave3SettlePrompt("app", "[]", "excerpt", false);
        assertTrue(excerptPrompt.toLowerCase().contains("excerpts") && excerptPrompt.toLowerCase().contains("universal"),
                "Excerpt-only Wave 3 prompt must warn about universal claims: " + excerptPrompt);

        // 4. Multi-shard reduce digest cap prevents HTTP 400 payload explosion
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 4_000; i++) huge.append("Shard line ").append(i).append(" — detailed finding text exceeding limit\n");
        String capped = AnalysisReader.capLines(huge.toString(), 60_000);
        assertTrue(capped.length() <= 60_100, "Capped digest must stay within 60K chars, got " + capped.length());
        assertTrue(capped.contains("truncated"));
    }

    @Test
    void indexedQuoteSnapperAndSampledBetweennessScaleCleanly(@TempDir Path dir) throws Exception {
        // 1. Indexed QuoteSnapper resolves exact line numbers accurately in a 1,500-line file with duplicate lines
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 1_500; i++) {
            if (i == 120 || i == 980) big.append("    final String sentinel = computeValue(input);\n");
            else big.append("    int line").append(i).append(" = ").append(i).append(";\n");
        }
        Files.createDirectories(dir.resolve("src"));
        Files.writeString(dir.resolve("src/Big.java"), big.toString(), StandardCharsets.UTF_8);

        AnalyzeModel.Ground gNear980 = new AnalyzeModel.Ground("r", "src/Big.java", 975, 985,
                "final String sentinel = computeValue(input);", null, null, false, false);
        AnalyzeModel.AnalysisNote note = new AnalyzeModel.AnalysisNote("f:1", "finding", "r",
                AnalyzeModel.COMPACT_JSON.createObjectNode().put("says", "test"), List.of(gNear980), "high", "llm", null);
        int[] stats = new int[2];
        List<AnalyzeModel.AnalysisNote> snapped = QuoteSnapper.snapNotes(List.of(note), Map.of("r", dir), stats);
        assertEquals(1, stats[1]);
        assertEquals(980, snapped.get(0).grounds().get(0).from(), "Must snap to occurrence closest to hint line 975");

        // 2. Sampled Brandes betweenness on a 600-node hub-and-spoke graph stays fast and identifies the hub
        List<String> nodes = new ArrayList<>(600);
        List<AnalyzeModel.StaticEdge> edges = new ArrayList<>();
        nodes.add("hub");
        for (int i = 1; i < 300; i++) {
            String src = "in_" + i;
            nodes.add(src);
            edges.add(new AnalyzeModel.StaticEdge(src, "hub", "import", 1, false, null));
        }
        for (int i = 1; i < 300; i++) {
            String dst = "out_" + i;
            nodes.add(dst);
            edges.add(new AnalyzeModel.StaticEdge("hub", dst, "import", 1, false, null));
        }
        GraphAnatomy.AnatomyResult anatomy = GraphAnatomy.compute(nodes, edges);
        assertTrue(anatomy.betweenness().get("hub") > 0.10, "Sampled Brandes must still score central hub high: " + anatomy.betweenness().get("hub"));
        assertEquals(0.0, anatomy.betweenness().get("in_1"), 1e-6);
    }

    @Test
    void snapshotCacheSlimProjectionCrossWorkspaceDedupAndInferredCompanionRoles(@TempDir Path dir) throws Exception {
        // 1. Cross-workspace same-commit dedup finds an existing snapshot at matching (rootCommitSha, commitSha) & depth
        AnalyzeModel.RepoRef r1 = new AnalyzeModel.RepoRef("demo", "demo", dir.resolve("checkout1").toString(),
                "https://github.com/org/demo", "abc1234567", "root00001111", false);
        AnalyzeModel.RepoRef r2 = new AnalyzeModel.RepoRef("demo", "demo", dir.resolve("checkout2").toString(),
                "https://github.com/org/demo", "abc1234567", "root00001111", false);
        AnalyzeModel.SnapshotManifest m = new AnalyzeModel.SnapshotManifest("snap-existing", "ws-c1", "demo",
                System.currentTimeMillis(), "standard", "balanced", "kimi", "kimi", 1.2, 30L, List.of(r1), 10, 2, List.of(), "v1");
        AnalyzeModel.AnalysisSnapshot snap = new AnalyzeModel.AnalysisSnapshot(
                m, List.of(r1), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, List.of(), List.of(), null, List.of());
        AnalyzeModel.WorkspaceConfig ws = new AnalyzeModel.WorkspaceConfig("ws-c1", "demo", List.of(r1), List.of(), "snap-existing", m.createdMs());
        AnalysisStore.saveSnapshot(ws, snap);

        AnalyzeModel.SnapshotManifest match = AnalysisStore.findMatchingSnapshotByCommit(List.of(r2), AnalyzeModel.Depth.STANDARD);
        assertNotNull(match, "Should detect existing snapshot at same commit across second checkout/workspace");
        assertEquals("snap-existing", match.snapshotId());
        assertNull(AnalysisStore.findMatchingSnapshotByCommit(List.of(r2), AnalyzeModel.Depth.DEEP),
                "Standard snapshot must not satisfy a deeper DEEP request");

        // Snapshot LRU cache returns loaded snapshot and updates when a new lens is saved
        AnalyzeModel.AnalysisSnapshot loaded1 = AnalysisStore.loadSnapshot("ws-c1", "snap-existing");
        assertNotNull(loaded1);
        AnalyzeModel.FocusLens lens = new AnalyzeModel.FocusLens("scaling", "Scaling", "scale", List.of("scaling"), null,
                System.currentTimeMillis(), "snap-existing", "m", 0.0, List.of(), List.of(), "ok", List.of(), List.of(), List.of(), List.of(), false, List.of());
        AnalysisStore.saveLens("ws-c1", "snap-existing", lens);
        AnalyzeModel.AnalysisSnapshot loaded2 = AnalysisStore.loadSnapshot("ws-c1", "snap-existing");
        assertNotNull(loaded2);
        assertEquals(1, loaded2.lenses().size(), "Cache must invalidate when a new Focus Lens is saved");

        // 2. WebAnalyze.slimSnapshot trims high-volume notes while preserving brief, components, and top findings
        List<AnalyzeModel.AnalysisNote> hugeNotes = new ArrayList<>();
        hugeNotes.add(new AnalyzeModel.AnalysisNote("brief:1", "brief", null, AnalyzeModel.COMPACT_JSON.createObjectNode().put("text", "Brief"), List.of(), "high", "llm", null));
        for (int i = 0; i < 3_000; i++) {
            hugeNotes.add(new AnalyzeModel.AnalysisNote("answer:" + i, "answer", null,
                    AnalyzeModel.COMPACT_JSON.createObjectNode().put("q", "A1").put("says", "Answer " + i), List.of(), "medium", "llm", null));
        }
        AnalyzeModel.AnalysisSnapshot bigSnap = new AnalyzeModel.AnalysisSnapshot(
                m, List.of(r1), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, hugeNotes, List.of(), null, List.of());
        AnalyzeModel.AnalysisSnapshot slim = WebAnalyze.slimSnapshot(bigSnap);
        assertTrue(slim.notes().size() < 600, "Slim projection must bound massive note lists for browser RAM, got " + slim.notes().size());
        assertTrue(slim.notes().stream().anyMatch(n -> "brief".equals(n.type())));

        // 3. Inferred missing companion-repo roles: unconsumed published topic + SSE_SERVICE_URL + missing IaC repo
        Path apiDir = dir.resolve("pulse-api");
        Path webDir = dir.resolve("pulse-web");
        Files.createDirectories(apiDir.resolve("src/routes"));
        Files.createDirectories(webDir.resolve("src/client"));
        Files.writeString(apiDir.resolve("package.json"), "{\"name\":\"pulse-api\"}\n", StandardCharsets.UTF_8);
        Files.writeString(apiDir.resolve("src/routes/jobs.ts"), """
                const sseUrl = process.env.SSE_SERVICE_URL;
                app.post('/api/v2/pulse/dispatch', () => publish('pulse.analytics.jobs', {}));
                app.get('/api/v2/pulse/status', status);
                """, StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("package.json"), "{\"name\":\"pulse-web\"}\n", StandardCharsets.UTF_8);
        Files.writeString(webDir.resolve("src/client/api.ts"), """
                fetch('/api/v2/pulse/dispatch');
                fetch('/api/v2/pulse/status');
                """, StandardCharsets.UTF_8);

        RepoScanner.ScanOutput sApi = RepoScanner.scanRepo(apiDir, "pulse-api", "pulse-api", "https://github.com/pulse/pulse-api", false, List.of(), false);
        RepoScanner.ScanOutput sWeb = RepoScanner.scanRepo(webDir, "pulse-web", "pulse-web", "https://github.com/pulse/pulse-web", false, List.of(), false);
        long now = System.currentTimeMillis();
        AnalyzeModel.AnalysisSnapshot snapApi = StaticExtractor.buildStaticSnapshot("w1", "pulse-api", "s1", List.of(sApi), StaticExtractor.extract(List.of(sApi), false, now), List.of(), null, List.of(), now, 1L);
        AnalyzeModel.AnalysisSnapshot snapWeb = StaticExtractor.buildStaticSnapshot("w2", "pulse-web", "s2", List.of(sWeb), StaticExtractor.extract(List.of(sWeb), false, now), List.of(), null, List.of(), now, 1L);
        AnalyzeModel.RepoFingerprint fpApi = ProductTopology.extractFingerprint(sApi, snapApi, List.of());
        AnalyzeModel.RepoFingerprint fpWeb = ProductTopology.extractFingerprint(sWeb, snapWeb, List.of());

        ProductTopology.TopologyReport report = ProductTopology.analyze(List.of(fpApi, fpWeb), List.of(), Set.of(), Map.of());
        assertEquals(1, report.products().size());
        List<AnalyzeModel.MissingRepoCandidate> missing = report.products().get(0).missingRepos();
        assertTrue(missing.stream().anyMatch(c -> c.name().toLowerCase().contains("pulse.analytics.jobs")),
                "Should infer missing queue consumer for unconsumed published topic: " + missing);
        assertTrue(missing.stream().anyMatch(c -> c.name().toLowerCase().contains("sse")),
                "Should infer missing companion service from SSE_SERVICE_URL: " + missing);
        assertTrue(missing.stream().anyMatch(c -> c.name().toLowerCase().contains("infra")),
                "Should infer missing IaC/deployment repo on multi-repo backend with 0 infra files: " + missing);
    }

    @Test
    void multiShardWave1CheckpointsEachShardAndResumesWithoutRereading(@TempDir Path dir) throws Exception {
        // Build 3 modules with enough code bytes to exceed a small 8192-token window -> forces multi-shard Wave 1
        for (String mod : List.of("alpha", "beta", "gamma")) {
            Files.createDirectories(dir.resolve("src/" + mod));
            StringBuilder sb = new StringBuilder("package demo." + mod + ";\npublic class " + mod + "Svc {\n");
            for (int i = 0; i < 240; i++) {
                sb.append("    public int fn").append(i).append("(int x) { return x + ").append(i).append("; }\n");
            }
            sb.append("}\n");
            Files.writeString(dir.resolve("src/" + mod + "/" + mod + "Svc.java"), sb.toString(), StandardCharsets.UTF_8);
        }

        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(dir, "big", "big", null, false, List.of(), false);
        long now = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, now);
        AnalyzeModel.AnalysisSnapshot staticSnap = StaticExtractor.buildStaticSnapshot(
                "ws-shard-resume", "big", "snap-shard-1", List.of(scan), stat, List.of(), null, List.of(), now, 1L);

        SavedModels.Entry local = fakeEntry("local", "http://127.0.0.1:9", "qwen-27b", null);
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(
                Map.of("default", local), null, null, AnalyzeModel.Optimize.LOCAL_ONLY);

        // Run 1: fail intentionally during shard reduce AFTER individual shards finish & checkpoint!
        AtomicInteger shardCallsRun1 = new AtomicInteger();
        ModelRouter failingReduceRouter = ModelRouter.forTest(assign, 8_192, 8_192, (seat, sys, user, maxTok, temp) -> {
            if (user.contains("You are reading SHARD")) {
                shardCallsRun1.incrementAndGet();
                return new ModelRouter.LlmReply("{\"shardSummary\":\"Shard OK\",\"contracts\":[\"api\"],\"components\":[],\"connections\":[],\"findings\":[],\"answers\":[]}",
                        "stop", 1_000, 0, 0, 120, 0.0, local.model(), "");
            }
            throw new RuntimeException("simulated reduce interruption");
        });
        boolean threw = false;
        try {
            AnalysisReader.enrich(staticSnap, Map.of("big", dir), List.of(scan), failingReduceRouter,
                    new AnalysisReader.ReadOptions(AnalyzeModel.Depth.QUICK, AnalyzeModel.Optimize.LOCAL_ONLY, "run-shard-test", true, Set.of(), null));
        } catch (RuntimeException expected) {
            threw = true;
        }
        assertTrue(threw && shardCallsRun1.get() >= 2, "Expected >=2 shards to execute before reduce failure, got: " + shardCallsRun1.get());

        // Run 2 with resume=true: MUST reuse all wave1_s<i> checkpoints with ZERO re-reads of individual shards!
        AtomicInteger shardCallsRun2 = new AtomicInteger();
        AtomicInteger reduceCallsRun2 = new AtomicInteger();
        ModelRouter resumeRouter = ModelRouter.forTest(assign, 8_192, 8_192, (seat, sys, user, maxTok, temp) -> {
            if (user.contains("You are reading SHARD")) {
                shardCallsRun2.incrementAndGet();
                return new ModelRouter.LlmReply("{\"shardSummary\":\"Should not re-run\"}", "stop", 100, 0, 0, 50, 0.0, local.model(), "");
            }
            reduceCallsRun2.incrementAndGet();
            return new ModelRouter.LlmReply("{\"brief\":\"Merged cleanly after per-shard resume\"}", "stop", 1_000, 0, 0, 120, 0.0, local.model(), "");
        });

        AnalyzeModel.AnalysisSnapshot resumed = AnalysisReader.enrich(
                staticSnap, Map.of("big", dir), List.of(scan), resumeRouter,
                new AnalysisReader.ReadOptions(AnalyzeModel.Depth.QUICK, AnalyzeModel.Optimize.LOCAL_ONLY, "run-shard-test", true, Set.of(), null));

        assertEquals(0, shardCallsRun2.get(), "Resuming after reduce failure must NOT re-run already-checkpointed Wave-1 shards");
        assertEquals(1, reduceCallsRun2.get(), "Reduce step must run once on resume");
        assertTrue(resumed.notes().stream().anyMatch(n -> "brief".equals(n.type()) && n.field("text").contains("Merged cleanly after per-shard resume")));
    }
}
