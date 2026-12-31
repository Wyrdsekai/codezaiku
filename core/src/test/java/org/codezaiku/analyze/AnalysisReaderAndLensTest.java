package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.DriveClient;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisReaderAndLensTest {

    private static SavedModels.Entry fakeEntry(String name, String drive, String model, double[] prices) {
        return new SavedModels.Entry(name, drive, model, prices, null, 0, "");
    }

    private static AnalyzeModel.AnalysisSnapshot buildFixtureSnapshot(Path root, List<RepoScanner.ScanOutput> scansOut) throws Exception {
        Files.createDirectories(root.resolve("src/api"));
        Files.createDirectories(root.resolve("src/store"));
        Files.writeString(root.resolve("src/api/Server.java"), """
                package demo.api;
                import demo.store.Ledger;
                public class Server {
                    private final Ledger ledger = new Ledger();
                    public String handle(String id) {
                        return ledger.fetch(id);
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("src/store/Ledger.java"), """
                package demo.store;
                import java.util.HashMap;
                import java.util.Map;
                public class Ledger {
                    private final Map<String, String> cache = new HashMap<>();
                    public String fetch(String id) {
                        return cache.getOrDefault(id, "missing");
                    }
                }
                """, StandardCharsets.UTF_8);

        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(root, "demo", "demo", null, false, List.of(), false);
        scansOut.add(scan);
        long now = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, now);
        return StaticExtractor.buildStaticSnapshot(
                "demo-ws", "demo", "snap-test-1",
                List.of(scan), stat, List.of(), null, List.of(), now, 1L);
    }

    @Test
    void fourWaveEnrichmentSnapsQuotesAppliesSecondLookAndRendersHtml(@TempDir Path dir) throws Exception {
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        AnalyzeModel.AnalysisSnapshot staticSnap = buildFixtureSnapshot(dir, scans);

        SavedModels.Entry deep = fakeEntry("deep", "https://api.anthropic.com", "claude-sonnet-4-6", new double[]{3.0, 15.0});
        SavedModels.Entry fast = fakeEntry("local", "http://127.0.0.1:9", "qwen-27b", null);
        PreflightEstimator.ModelAssignment assign = new PreflightEstimator.ModelAssignment(
                deep, fast, "medium", "default", 200_000, 32_768, true, false);

        AtomicInteger calls = new AtomicInteger();
        ModelRouter router = ModelRouter.forTest(assign, 200_000, 32_768, (seat, sys, user, maxTok, temp) -> {
            int n = calls.incrementAndGet();
            if (user.contains("DETERMINISTIC STATIC & GIT DIGEST")) {
                // Wave 1
                assertEquals(ModelRouter.Seat.DEEP, seat);
                return new ModelRouter.LlmReply("""
                        {
                          "brief": "In-memory ledger API serving lookups by ID.",
                          "stories": [{"title": "Request path", "text": "Server forwards lookups straight to Ledger."}],
                          "features": [{"name": "ID Lookup", "plain": "Fetches stored records.", "does": "Server delegates to Ledger.fetch."}],
                          "components": [
                            {"name": "src/api", "kind": "service", "plain": "HTTP entrypoint", "for": "Handles requests", "how": "Delegates to Ledger"},
                            {"name": "src/store", "kind": "store", "plain": "In-memory map store", "for": "Holds state", "how": "Unsynchronized HashMap"}
                          ],
                          "findings": [
                            {
                              "top": 1,
                              "severity": "high",
                              "on": "src/store",
                              "says": "Ledger uses an unsynchronized HashMap for shared state.",
                              "because": "Concurrent requests will race or corrupt map internals.",
                              "wrong_if": "Server is strictly single-threaded.",
                              "sure": "high",
                              "grounds": [{"file": "demo:src/store/Ledger.java", "from": 1, "to": 10, "quote": "private final Map<String, String> cache = new HashMap<>();"}]
                            },
                            {
                              "top": 2,
                              "severity": "high",
                              "on": "src/api",
                              "says": "Phantom SQL injection risk.",
                              "because": "Overstated claim to test retraction.",
                              "sure": "low",
                              "grounds": [{"file": "demo:src/api/Server.java", "from": 1, "to": 5, "quote": "nonexistent sql query"}]
                            }
                          ]
                        }
                        """, "stop", 500, 0, 0, 200, 0.01, deep.model(), "");
            }
            if (user.contains("Deep-dive Staff-Engineer inspection")) {
                // Wave 2 on FAST seat!
                assertEquals(ModelRouter.Seat.FAST, seat);
                return new ModelRouter.LlmReply("""
                        {
                          "answers": [
                            {
                              "q": "A3",
                              "on": "src/store",
                              "says": "State lives exclusively in an in-memory HashMap and vanishes on restart.",
                              "sure": "high",
                              "grounds": [{"file": "demo:src/store/Ledger.java", "from": 5, "to": 7, "quote": "return cache.getOrDefault(id, \\"missing\\");"}]
                            }
                          ],
                          "decisions": [{"type": "waiting", "what": "No persistence backing store", "why": "HashMap only", "how_settled": "in code", "date": "unknown"}]
                        }
                        """, "stop", 400, 0, 0, 150, 0.0, fast.model(), "");
            }
            if (user.contains("adversarial SECOND LOOK")) {
                // Wave 3 confirms finding 1, retracts finding 2
                assertEquals(ModelRouter.Seat.DEEP, seat);
                return new ModelRouter.LlmReply("""
                        {
                          "verdicts": [
                            {"id": "finding:w1_1", "verdict": "confirmed", "note": "HashMap is instantiated directly on line 5 without synchronization."},
                            {"id": "finding:w1_2", "verdict": "retracted", "note": "No SQL exists anywhere in Server.java."}
                          ],
                          "paths": [
                            {"name": "Lookup Path", "start": "src/api", "steps": ["Server.handle", "Ledger.fetch"], "says": "Direct synchronous in-memory lookup."}
                          ]
                        }
                        """, "stop", 300, 0, 0, 120, 0.01, deep.model(), "");
            }
            // Wave 4 flows
            return new ModelRouter.LlmReply("""
                    {
                      "flows": [
                        {
                          "name": "Record Lookup",
                          "plain": "Caller requests an ID and receives stored value.",
                          "ends": "Value or 'missing' returned.",
                          "stages": [
                            {
                              "order": 1,
                              "name": "Handle Request",
                              "plain": "Server receives ID.",
                              "cards": [
                                {"lane": "see", "text": "Returns value string"},
                                {"lane": "does", "text": "Calls Ledger.fetch(id)"},
                                {"lane": "wrong", "text": "Returns literal 'missing' when absent"}
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """, "stop", 250, 0, 0, 140, 0.01, deep.model(), "");
        });

        AnalyzeModel.AnalysisSnapshot enriched = AnalysisReader.enrich(
                staticSnap, Map.of("demo", dir), scans, router,
                AnalysisReader.ReadOptions.standard(AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.HYBRID, null));

        assertEquals("standard", enriched.manifest().depth());
        assertEquals("hybrid", enriched.manifest().optimize());
        assertEquals(4, calls.get());
        assertTrue(enriched.manifest().costUsd() > 0.0);

        // Finding 1 confirmed & snapped to exact line 5; Finding 2 retracted and removed from active findings
        List<AnalyzeModel.AnalysisNote> findings = enriched.notes().stream()
                .filter(n -> "finding".equals(n.type())).toList();
        assertTrue(findings.stream().anyMatch(f -> f.field("says").contains("unsynchronized HashMap")
                && f.secondLook() != null && "confirmed".equals(f.secondLook().verdict())
                && !f.grounds().isEmpty() && f.grounds().get(0).verified()
                && Integer.valueOf(5).equals(f.grounds().get(0).from())));
        assertFalse(findings.stream().anyMatch(f -> f.field("says").contains("Phantom SQL injection")));

        // Flows, answers, and brief present and render cleanly to strict-CSP HTML
        assertTrue(enriched.notes().stream().anyMatch(n -> "flow".equals(n.type())));
        assertTrue(enriched.notes().stream().anyMatch(n -> "answer".equals(n.type()) && !n.grounds().isEmpty() && n.grounds().get(0).verified()));
        String html = BriefingRenderer.renderHtml(enriched, null);
        assertTrue(html.contains("In-memory ledger API serving lookups by ID."));
        assertTrue(html.contains("Record Lookup"));
        assertTrue(html.contains("Calls Ledger.fetch(id)"), "Flow lane cards must render their text in HTML");
    }

    @Test
    void focusLensReusesBaseSnapshotChainsFromPriorLensAndSnapsQuotes(@TempDir Path dir) throws Exception {
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        AnalyzeModel.AnalysisSnapshot baseSnap = buildFixtureSnapshot(dir, scans);

        SavedModels.Entry deep = fakeEntry("deep", "http://127.0.0.1:9", "qwen-27b", null);
        PreflightEstimator.ModelAssignment assign = new PreflightEstimator.ModelAssignment(
                deep, deep, "default", "default", 32_768, 32_768, false, true);

        ModelRouter router = ModelRouter.forTest(assign, 32_768, 32_768, (seat, sys, user, maxTok, temp) ->
                new ModelRouter.LlmReply("""
                        {
                          "summary": "Ledger is single-node in-memory only; replace HashMap with ConcurrentHashMap or durable store.",
                          "highlights": [{"component": "src/store", "level": "high", "badge": "stateful bottleneck"}],
                          "findings": [
                            {
                              "top": 1,
                              "severity": "high",
                              "on": "src/store",
                              "says": "In-process HashMap prevents horizontal scaling.",
                              "because": "State is not shared across replicas.",
                              "sure": "high",
                              "grounds": [{"file": "demo:src/store/Ledger.java", "from": 1, "to": 10, "quote": "private final Map<String, String> cache = new HashMap<>();"}]
                            }
                          ],
                          "recommendations": [
                            {
                              "priority": 1,
                              "title": "Externalize Ledger storage",
                              "currentState": "HashMap in Ledger.java",
                              "proposal": "Introduce a Repository interface backed by Postgres or Redis.",
                              "tradeOffs": "Adds network latency and ops dependency.",
                              "migrationEffort": "Low — only Server calls Ledger.",
                              "components": ["src/store", "src/api"],
                              "grounds": [{"file": "demo:src/api/Server.java", "from": 1, "to": 8, "quote": "return ledger.fetch(id);"}]
                            }
                          ]
                        }
                        """, "stop", 300, 0, 0, 180, 0.0, deep.model(), ""));

        // First lens: preset "scaling"
        AnalyzeModel.FocusLens scalingLens = FocusLensRunner.run(
                baseSnap, Map.of("demo", dir), "scaling", null, null, router, false, null);
        assertEquals("scaling", scalingLens.slug());
        assertEquals(List.of("scaling"), scalingLens.presets());
        assertEquals(1, scalingLens.findings().size());
        assertTrue(scalingLens.findings().get(0).grounds().get(0).verified());
        assertEquals(5, scalingLens.findings().get(0).grounds().get(0).from());
        assertEquals(1, scalingLens.recommendations().size());
        assertTrue(scalingLens.recommendations().get(0).grounds().get(0).verified());
        assertEquals(6, scalingLens.recommendations().get(0).grounds().get(0).from());
        assertTrue(scalingLens.citedFiles().contains("demo:src/store/Ledger.java"));

        // Second lens chained via --from-lens scaling
        AnalyzeModel.AnalysisSnapshot withFirst = baseSnap.withLenses(List.of(scalingLens));
        AnalyzeModel.FocusLens chained = FocusLensRunner.run(
                withFirst, Map.of("demo", dir), "How should we design the new data model?", "data-model", "scaling", router, false, null);
        assertEquals("data-model", chained.slug());
        assertEquals("scaling", chained.fromLens());
    }

    @Test
    void catchUpCarryForwardPreservesUntouchedComponentNotesAndDropsChangedOnes() {
        ObjectNode untouchedBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("on", "src/api").put("says", "Unchanged API note");
        ObjectNode changedBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("on", "src/store").put("says", "Old store note");
        AnalyzeModel.AnalysisNote keep = new AnalyzeModel.AnalysisNote(
                "answer:1", "answer", "demo", untouchedBody,
                List.of(new AnalyzeModel.Ground("demo", "src/api/Server.java", 1, 2, "x", null, null, true, false)),
                "high", "llm", null);
        AnalyzeModel.AnalysisNote drop = new AnalyzeModel.AnalysisNote(
                "answer:2", "answer", "demo", changedBody,
                List.of(new AnalyzeModel.Ground("demo", "src/store/Ledger.java", 5, 5, "y", null, null, true, false)),
                "high", "llm", null);

        List<AnalyzeModel.AnalysisNote> merged = CatchUpRunner.carryForwardUntouchedNotes(
                List.of(keep, drop), List.of(), Set.of("src/store"), Set.of("demo:src/store/Ledger.java"));
        assertEquals(1, merged.size());
        assertEquals("answer:1", merged.get(0).id());
    }

    @Test
    void wave2TruncationContinuationIncludesRedactedSourceFilesAndPriorCoverage(@TempDir Path dir) throws Exception {
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        AnalyzeModel.AnalysisSnapshot staticSnap = buildFixtureSnapshot(dir, scans);

        SavedModels.Entry model = fakeEntry("local", "http://127.0.0.1:9", "qwen-27b", null);
        PreflightEstimator.ModelAssignment assign = new PreflightEstimator.ModelAssignment(
                model, model, "default", "default", 32_768, 32_768, false, true);

        List<String> contPrompts = new ArrayList<>();
        ModelRouter router = ModelRouter.forTest(assign, 32_768, 32_768, (seat, sys, user, maxTok, temp) -> {
            if (user.contains("DETERMINISTIC STATIC & GIT DIGEST")) {
                return new ModelRouter.LlmReply("""
                        {"brief":"Ledger app","components":[{"name":"src/store","kind":"store","plain":"Store"}]}
                        """, "stop", 200, 0, 0, 100, 0.0, model.model(), "");
            }
            if (user.contains("Deep-dive Staff-Engineer inspection")) {
                // Simulate max_tokens truncation with partial valid JSON
                return new ModelRouter.LlmReply("""
                        {"answers":[{"q":"A3","on":"src/store","says":"Uses HashMap.","sure":"high","grounds":[]}],"findings":[]}
                        """, "length", 300, 0, 0, 4_096, 0.0, model.model(), "");
            }
            if (user.contains("hit the output token limit")) {
                contPrompts.add(user);
                return new ModelRouter.LlmReply("""
                        {"answers":[],"findings":[{"top":1,"severity":"medium","on":"src/store","says":"No eviction policy on cache.","because":"Unbounded map growth.","sure":"high","grounds":[{"file":"demo:src/store/Ledger.java","from":5,"to":5,"quote":"private final Map<String, String> cache = new HashMap<>();"}]}],"decisions":[],"screens":[],"tech":[]}
                        """, "stop", 300, 0, 0, 200, 0.0, model.model(), "");
            }
            if (user.contains("adversarial SECOND LOOK")) {
                return new ModelRouter.LlmReply("{\"verdicts\":[],\"paths\":[]}", "stop", 100, 0, 0, 50, 0.0, model.model(), "");
            }
            return new ModelRouter.LlmReply("{\"flows\":[]}", "stop", 100, 0, 0, 50, 0.0, model.model(), "");
        });

        AnalyzeModel.AnalysisSnapshot enriched = AnalysisReader.enrich(
                staticSnap, Map.of("demo", dir), scans, router,
                AnalysisReader.ReadOptions.standard(AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.LOCAL_ONLY, null));

        assertEquals(1, contPrompts.size(), "Wave 2 truncation must trigger one continuation call");
        assertTrue(contPrompts.get(0).contains("<<<SOURCE_FILE"), "Continuation prompt must include redacted source files");
        assertTrue(contPrompts.get(0).contains("A3@src/store"), "Continuation prompt must summarize already-covered items");
        assertTrue(enriched.notes().stream().anyMatch(n -> "finding".equals(n.type()) && n.field("says").contains("No eviction policy")));
        assertTrue(enriched.notes().stream().anyMatch(n -> "answer".equals(n.type()) && n.field("says").contains("Uses HashMap")));
    }

    @Test
    void hostedOptimizationsWirePriceSortThinkingFloorsUniformEffortAndSharedPrefixCaching(@TempDir Path dir) throws Exception {
        // 1. OpenRouter provider.sort="price" + ZDR preserve existing ignore/max_price
        ObjectNode body = AnalyzeModel.COMPACT_JSON.createObjectNode();
        body.putObject("provider").putArray("ignore").add("some-host");
        DriveClient.applyOpenRouterRouting(body, "price", true);
        assertEquals("price", body.path("provider").path("sort").asText());
        assertTrue(body.path("provider").path("zdr").asBoolean());
        assertEquals("deny", body.path("provider").path("data_collection").asText());
        assertEquals("some-host", body.path("provider").path("ignore").get(0).asText());
        assertEquals("price", ModelRouter.resolveOpenRouterSort(AnalyzeModel.Optimize.BALANCED));
        assertEquals("throughput", ModelRouter.resolveOpenRouterSort(AnalyzeModel.Optimize.SPEED));

        // 2. Effort handoff: OpenRouter Kimi K3.1 Pro uses medium/low; Claude direct keeps uniform effort for cache hits
        SavedModels.Entry kimi = fakeEntry("kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro", new double[]{0.30, 8.0, 0.15});
        PreflightEstimator.ModelAssignment kimiAssign = PreflightEstimator.resolveModels(Map.of("default", kimi), null, null, AnalyzeModel.Optimize.BALANCED);
        assertEquals("medium", kimiAssign.deepEffort());
        assertEquals("low", kimiAssign.fastEffort());

        SavedModels.Entry claude = fakeEntry("claude", "https://api.anthropic.com", "claude-sonnet-5-5", new double[]{2.0, 10.0, 0.10});
        PreflightEstimator.ModelAssignment claudeAssign = PreflightEstimator.resolveModels(Map.of("default", claude), null, null, AnalyzeModel.Optimize.BALANCED);
        assertEquals(claudeAssign.deepEffort(), claudeAssign.fastEffort(), "Claude same-model seats must share uniform effort for prompt caching");

        // 3. Message prefix structure keeps untrusted repo code strictly in role=user for both OpenRouter and Claude
        ArrayNode orMsgs = ModelRouter.buildMessages(AnalyzeModel.COMPACT_JSON, kimi.drive(), "SYS", "SHARED_CODE", "WAVE_TASK");
        assertEquals(4, orMsgs.size());
        assertEquals("system", orMsgs.get(0).path("role").asText());
        assertEquals("user", orMsgs.get(1).path("role").asText());
        assertEquals("assistant", orMsgs.get(2).path("role").asText());
        assertEquals("user", orMsgs.get(3).path("role").asText());

        ArrayNode claudeMsgs = ModelRouter.buildMessages(AnalyzeModel.COMPACT_JSON, claude.drive(), "SYS", "SHARED_CODE", "WAVE_TASK");
        assertEquals(3, claudeMsgs.size());
        assertEquals("system", claudeMsgs.get(0).path("role").asText());
        assertEquals("user", claudeMsgs.get(1).path("role").asText());
        assertEquals("system", claudeMsgs.get(2).path("role").asText());

        // 4. Hosted shared prefix reused identically across Waves 1-4 + thinking-aware max_tokens >= 16384
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        AnalyzeModel.AnalysisSnapshot staticSnap = buildFixtureSnapshot(dir, scans);
        List<String> observedPrefixes = new ArrayList<>();
        List<Integer> observedMaxToks = new ArrayList<>();

        ModelRouter router = ModelRouter.forPrefixTest(kimiAssign, 1_000_000, 1_000_000, (seat, sys, shared, user, maxTok, temp) -> {
            observedPrefixes.add(shared);
            observedMaxToks.add(maxTok);
            if (user.contains("DETERMINISTIC STATIC & GIT DIGEST")) {
                return new ModelRouter.LlmReply("{\"brief\":\"Ledger\",\"findings\":[{\"top\":1,\"severity\":\"high\",\"on\":\"src/store\",\"says\":\"Unsynchronized map\",\"because\":\"races\",\"sure\":\"high\",\"grounds\":[]}]}",
                        "stop", 10_000, 0, 0, 500, 0.01, kimi.model(), "");
            }
            if (user.contains("Deep-dive Staff-Engineer inspection")) {
                return new ModelRouter.LlmReply("{\"answers\":[{\"q\":\"A3\",\"on\":\"src/store\",\"says\":\"In-memory map\",\"sure\":\"high\",\"grounds\":[]}]}",
                        "stop", 10_000, 8_000, 0, 400, 0.005, kimi.model(), "");
            }
            if (user.contains("adversarial SECOND LOOK")) {
                return new ModelRouter.LlmReply("{\"verdicts\":[{\"id\":\"finding:w1_1\",\"verdict\":\"confirmed\",\"note\":\"ok\"}],\"paths\":[]}",
                        "stop", 10_000, 8_500, 0, 300, 0.004, kimi.model(), "");
            }
            return new ModelRouter.LlmReply("{\"flows\":[]}", "stop", 10_000, 8_500, 0, 300, 0.004, kimi.model(), "");
        });

        // Verify hosted 1M reasoning seat gets calibrated 64K / 65536 thinking headroom
        assertEquals(65_536, router.effectiveMaxTokens(ModelRouter.Seat.DEEP, 6_144));
        assertEquals(64_000, router.effectiveMaxTokens(ModelRouter.Seat.FAST, 4_096));

        AnalysisReader.enrich(staticSnap, Map.of("demo", dir), scans, router,
                AnalysisReader.ReadOptions.standard(AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.BALANCED, null));

        assertEquals(4, observedPrefixes.size());
        assertNotNull(observedPrefixes.get(0));
        assertTrue(observedPrefixes.get(0).contains("<<<SOURCE_FILE"));
        for (int i = 1; i < observedPrefixes.size(); i++) {
            assertEquals(observedPrefixes.get(0), observedPrefixes.get(i), "Wave " + (i + 1) + " must share byte-identical prefix");
        }
        for (int maxTok : observedMaxToks) {
            assertTrue(maxTok >= 16_384, "Hosted thinking seat must have >= 16384 max_tokens, got " + maxTok);
        }
        assertTrue(router.summaryLine().contains("% cached"), "Summary should surface prompt cache hit rate: " + router.summaryLine());

        // 5. Same-commit repeat warning fires when HEAD commit & depth match
        AnalyzeModel.RepoRef r = new AnalyzeModel.RepoRef("demo", "demo", dir.toString(), null, "deadbeef1234", "0000", false);
        AnalyzeModel.SnapshotManifest m = new AnalyzeModel.SnapshotManifest("snap-prev", "ws", "demo", 1L, "standard", "balanced",
                kimi.model(), kimi.model(), 1.0, 10L, List.of(r), 5, 1, List.of(), "v1");
        AnalyzeModel.AnalysisSnapshot prev = new AnalyzeModel.AnalysisSnapshot(
                m, List.of(r), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, List.of(), List.of(), null, List.of());
        String warn = AnalyzeCli.sameCommitRepeatWarning(prev, List.of(r), AnalyzeModel.Depth.STANDARD);
        assertNotNull(warn);
        assertTrue(warn.contains("snap-prev") && warn.contains("--force"));
    }

    @Test
    void deepModeRunsSoloModuleWave2ParallelWave3AndPerPathWave4AndPreflightSeparatesTestTokens(@TempDir Path dir) throws Exception {
        // 1. Preflight separates code+doc tokens (standard = 1 shard) from code+doc+test tokens (deep = 2 shards on 340K cap)
        SavedModels.Entry kimi = fakeEntry("kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro", new double[]{0.30, 8.0, 0.15});
        PreflightEstimator.ModelAssignment kimiAssign = PreflightEstimator.resolveModels(Map.of("default", kimi), null, null, AnalyzeModel.Optimize.BALANCED);
        List<AnalyzeModel.ScannedFile> files = List.of(
                new AnalyzeModel.ScannedFile("r", "src/core.ts", AnalyzeModel.FileCategory.CODE, "TypeScript", 750_000, 18_000),
                new AnalyzeModel.ScannedFile("r", "tests/core.test.ts", AnalyzeModel.FileCategory.TEST, "TypeScript", 540_000, 14_000)
        );
        PreflightEstimator.PreflightPlan plan = PreflightEstimator.buildPlan(
                List.of(new AnalyzeModel.RepoRef("r", "app", "/tmp/app", null, "abc", "000", false)),
                files, 12, 20, 0, 15, 2, 3, AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.BALANCED, kimiAssign, Map.of("default", kimi));
        assertEquals(1, plan.selected().shards(), "Standard excludes tests so 250K code tokens fit in 1 Kimi whole-view shard");
        PreflightEstimator.DepthOption deepAlt = plan.alternatives().stream()
                .filter(a -> a.depth() == AnalyzeModel.Depth.DEEP).findFirst().orElseThrow();
        assertEquals(2, deepAlt.shards(), "Deep includes tests (430K tokens) -> 2 shards on 340K cap");
        assertFalse(deepAlt.summary().contains("60-question"), "Deep description must match actual pipeline honestly");

        // 2. DEEP mode executes 1 component per Wave-2 call + parallel per-path Wave-4 calls
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        AnalyzeModel.AnalysisSnapshot staticSnap = buildFixtureSnapshot(dir, scans);
        AtomicInteger wave2Calls = new AtomicInteger();
        AtomicInteger wave4SinglePathCalls = new AtomicInteger();

        ModelRouter router = ModelRouter.forPrefixTest(kimiAssign, 1_000_000, 1_000_000, (seat, sys, shared, user, maxTok, temp) -> {
            if (user.contains("DETERMINISTIC STATIC & GIT DIGEST")) {
                return new ModelRouter.LlmReply("{\"brief\":\"Ledger\",\"findings\":[{\"top\":1,\"severity\":\"high\",\"on\":\"src/store\",\"says\":\"HashMap race\",\"because\":\"concurrent writes\",\"sure\":\"high\",\"grounds\":[]}]}",
                        "stop", 5_000, 0, 0, 500, 0.01, kimi.model(), "");
            }
            if (user.contains("Deep-dive Staff-Engineer inspection")) {
                wave2Calls.incrementAndGet();
                return new ModelRouter.LlmReply("{\"answers\":[{\"q\":\"E1\",\"on\":\"src/store\",\"says\":\"No retry\",\"sure\":\"high\",\"grounds\":[]}]}",
                        "stop", 5_000, 4_000, 0, 400, 0.005, kimi.model(), "");
            }
            if (user.contains("adversarial SECOND LOOK")) {
                return new ModelRouter.LlmReply("""
                        {
                          "verdicts": [{"id": "finding:w1_1", "verdict": "confirmed", "note": "confirmed"}],
                          "paths": [
                            {"name": "Lookup Journey", "start": "src/api", "steps": ["Server.handle", "Ledger.fetch"], "says": "Read path"},
                            {"name": "Write Journey", "start": "src/api", "steps": ["Server.put", "Ledger.put"], "says": "Write path"}
                          ]
                        }
                        """, "stop", 5_000, 4_000, 0, 400, 0.005, kimi.model(), "");
            }
            if (user.contains("Build ONE deeply detailed 4-lane Product Flow Blueprint")) {
                wave4SinglePathCalls.incrementAndGet();
                String flowName = user.contains("Lookup Journey") ? "Lookup Journey" : "Write Journey";
                return new ModelRouter.LlmReply("{\"flows\":[{\"name\":\"" + flowName + "\",\"plain\":\"Trace\",\"ends\":\"Done\",\"stages\":[{\"order\":1,\"name\":\"S1\",\"plain\":\"Step\",\"cards\":[{\"lane\":\"does\",\"text\":\"Executes\"}]}]}]}",
                        "stop", 5_000, 4_000, 0, 400, 0.005, kimi.model(), "");
            }
            return new ModelRouter.LlmReply("{\"flows\":[]}", "stop", 5_000, 4_000, 0, 200, 0.002, kimi.model(), "");
        });

        AnalyzeModel.AnalysisSnapshot deepSnap = AnalysisReader.enrich(
                staticSnap, Map.of("demo", dir), scans, router,
                AnalysisReader.ReadOptions.standard(AnalyzeModel.Depth.DEEP, AnalyzeModel.Optimize.BALANCED, null));

        assertEquals(2, wave2Calls.get(), "DEEP mode must run 1 solo Wave-2 call per module (api + store = 2)");
        assertEquals(2, wave4SinglePathCalls.get(), "DEEP mode must run 1 dedicated Wave-4 flow call per discovered path");
        long flowCount = deepSnap.notes().stream().filter(n -> "flow".equals(n.type())).count();
        assertEquals(2, flowCount);
    }
}
