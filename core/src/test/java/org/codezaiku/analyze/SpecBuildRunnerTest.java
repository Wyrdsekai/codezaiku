package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpecBuildRunnerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Path writeSpecBundle(Path specDir, List<RebuildSpec.BuildMilestone> milestones, boolean writeMarkdownFiles) throws Exception {
        Files.createDirectories(specDir);
        RebuildSpec.SpecDocument doc = new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION, "ws-1", "demo-product", "snap-1", 1700000000000L, "llm-grounded",
                "TypeScript + Node", null, true, "kimi", 0.5, 10L, List.of(), 10, 10, "Summary",
                RebuildSpec.DeterministicSurface.empty(), null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), null, milestones, List.of());
        Files.writeString(specDir.resolve("rebuild-spec.json"), JSON.writeValueAsString(doc), StandardCharsets.UTF_8);
        if (writeMarkdownFiles) {
            Path msDir = specDir.resolve("milestones");
            Files.createDirectories(msDir);
            for (var entry : RebuildSpec.renderMilestoneFiles(doc).entrySet()) {
                Files.writeString(msDir.resolve(entry.getKey()), entry.getValue(), StandardCharsets.UTF_8);
            }
        }
        return specDir;
    }

    private static RebuildSpec.BuildMilestone ms(String id, String slug, String title, List<String> deps) {
        return new RebuildSpec.BuildMilestone(id, slug, title, deps, "Goal " + id,
                List.of("src/" + slug), List.of(), List.of(), List.of("Step 1"), List.of("Test 1"), List.of("Done"), "M");
    }

    private static SpecBuildRunner.ExecutionResult okResult(double billed, double listCost, int tests) {
        return new SpecBuildRunner.ExecutionResult(0, "success", billed, listCost, 12, tests, 0, 0, false, false, 15L, "Done", null, null);
    }

    private static SpecBuildRunner.ExecutionResult failResult(double billed, String status, Integer checkExit, boolean ceilingStopped) {
        return new SpecBuildRunner.ExecutionResult(1, status, billed, billed, 20, 5, 1, checkExit, false, ceilingStopped, 25L, "Failed", null, "failed check");
    }

    @Test
    void topologicalOrderingRespectsDependsOnAndDetectsCycles(@TempDir Path dir) throws Exception {
        // Out-of-order declaration: M3 depends on M1 & M2, M2 depends on M1, M4 independent
        List<RebuildSpec.BuildMilestone> list = List.of(
                ms("M3", "api", "API layer", List.of("M02", "m1")),
                ms("M1", "core", "Core foundation", List.of()),
                ms("M4", "docs", "Docs", List.of("M99")), // unknown dep -> warning
                ms("M2", "auth", "Auth", List.of("1"))
        );
        Path spec = writeSpecBundle(dir.resolve("spec"), list, false);
        SpecBuildRunner.BuildPlan plan = SpecBuildRunner.loadPlan(spec, dir.resolve("build-state"));

        List<String> ids = plan.ordered().stream().map(SpecBuildRunner.MilestoneItem::normalizedId).toList();
        assertEquals(List.of("M1", "M4", "M2", "M3"), ids, "Kahn topological order preserving declaration priority among ready nodes");
        assertEquals(1, plan.warnings().size(), "Unknown dependency emits warning");
        assertTrue(plan.warnings().get(0).contains("M99"));
        for (SpecBuildRunner.MilestoneItem item : plan.ordered()) {
            assertTrue(Files.isRegularFile(item.promptFile()), "Missing markdown prompts materialized into build-state/prompts");
        }

        // Cycle detection
        List<RebuildSpec.BuildMilestone> cyclic = List.of(
                ms("M1", "a", "A", List.of("M2")),
                ms("M2", "b", "B", List.of("M1"))
        );
        Path cyclicSpec = writeSpecBundle(dir.resolve("cyclic"), cyclic, true);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> SpecBuildRunner.loadPlan(cyclicSpec, dir.resolve("build-cyclic")));
        assertTrue(ex.getMessage().toLowerCase().contains("cycle"), ex.getMessage());
    }

    @Test
    void plainMarkdownDirectoryLoadsInNaturalOrderWithoutSpecJson(@TempDir Path dir) throws Exception {
        Path mdDir = dir.resolve("prompts");
        Files.createDirectories(mdDir);
        Files.writeString(mdDir.resolve("M10-deploy.md"), "# Milestone 10: Deploy\n", StandardCharsets.UTF_8);
        Files.writeString(mdDir.resolve("M2-auth.md"), "# Milestone 2: Auth\n", StandardCharsets.UTF_8);
        Files.writeString(mdDir.resolve("M1-core.md"), "# Milestone 1: Core\n", StandardCharsets.UTF_8);
        Files.writeString(mdDir.resolve("README.md"), "# Ignore me\n", StandardCharsets.UTF_8);

        SpecBuildRunner.BuildPlan plan = SpecBuildRunner.loadPlan(mdDir, dir.resolve("state"));
        assertEquals(List.of("M1", "M2", "M10"), plan.ordered().stream().map(SpecBuildRunner.MilestoneItem::normalizedId).toList());
        assertEquals("Milestone 1: Core", plan.ordered().get(0).title());
    }

    @Test
    void budgetCeilingResumeFailureHaltAndCommitSemantics(@TempDir Path dir) throws Exception {
        Path spec = writeSpecBundle(dir.resolve("spec"), List.of(
                ms("M1", "core", "Core", List.of()),
                ms("M2", "auth", "Auth", List.of("M1")),
                ms("M3", "api", "API", List.of("M2"))
        ), true);
        Path workspace = dir.resolve("target");

        // Run 1: M1 passes & commits, M2 fails -> M3 must NOT run and M2 must NOT commit!
        List<String> executed = new ArrayList<>();
        List<String> committed = new ArrayList<>();
        SpecBuildRunner.MilestoneExecutor exec1 = (req, err) -> {
            executed.add(req.milestone().normalizedId());
            if ("M1".equals(req.milestone().normalizedId())) return okResult(1.20, 2.50, 14);
            return failResult(0.80, "failed", 1, false);
        };
        SpecBuildRunner.MilestoneCommitter commitFn = (ws, item, res) -> {
            committed.add(item.normalizedId());
            return "abc" + committed.size();
        };

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc1 = AnalyzeCli.cmdBuild(new String[]{
                spec.toString(), "-C", workspace.toString(),
                "--model", "kimi", "--check", "npm test", "--max-usd", "5.00", "--per-milestone-usd", "2.00", "--commit"
        }, new PrintStream(outBuf, true, StandardCharsets.UTF_8), new PrintStream(errBuf, true, StandardCharsets.UTF_8), exec1, commitFn);

        assertEquals(1, rc1, "Failed milestone returns non-zero exit");
        assertEquals(List.of("M1", "M2"), executed, "Halts after M2 failure; M3 does not run");
        assertEquals(List.of("M1"), committed, "Only passing M1 commits; broken M2 never commits");

        // Run 2 with --resume: M1 skipped (already passed), M2 retried & passes ($1.50), total cap $1.52 stops before M3!
        executed.clear();
        committed.clear();
        List<Double> seenCaps = new ArrayList<>();
        SpecBuildRunner.MilestoneExecutor exec2 = (req, err) -> {
            executed.add(req.milestone().normalizedId());
            seenCaps.add(req.maxUsd());
            return okResult(1.50, 3.00, 28);
        };

        outBuf.reset();
        int rc2 = AnalyzeCli.cmdBuild(new String[]{
                spec.toString(), "-C", workspace.toString(),
                "--check", "npm test", "--max-usd", "1.52", "--per-milestone-usd", "2.00", "--resume", "--commit", "--json"
        }, new PrintStream(outBuf, true, StandardCharsets.UTF_8), new PrintStream(errBuf, true, StandardCharsets.UTF_8), exec2, commitFn);

        assertEquals(1, rc2, "Stopped by total budget ceiling before M3");
        assertEquals(List.of("M2"), executed, "--resume skips already-passed M1, runs M2, halts before M3 on budget ceiling");
        assertEquals(List.of("M2"), committed, "M2 committed cleanly after passing");
        assertEquals(1.52, seenCaps.get(0), 1e-6, "Per-milestone cap clamped to remaining total budget");
        JsonNode json = JSON.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(json.path("stoppedByBudget").asBoolean(), "JSON reports budget stop");
        assertEquals(1, json.path("skipped").asInt());
        assertEquals(1, json.path("passed").asInt());

        // Run 3 with --resume and fresh budget: M1 & M2 skipped, M3 runs and completes!
        executed.clear();
        committed.clear();
        outBuf.reset();
        int rc3 = AnalyzeCli.cmdBuild(new String[]{
                spec.toString(), "-C", workspace.toString(),
                "--check", "npm test", "--max-usd", "4.00", "--resume", "--commit"
        }, new PrintStream(outBuf, true, StandardCharsets.UTF_8), new PrintStream(errBuf, true, StandardCharsets.UTF_8), exec2, commitFn);
        assertEquals(0, rc3, "Final resumed build succeeds");
        assertEquals(List.of("M3"), executed);
        assertEquals(List.of("M3"), committed);
    }

    @Test
    void dryRunAndSelectionFiltersCostZeroAndInvokeNothing(@TempDir Path dir) throws Exception {
        Path spec = writeSpecBundle(dir.resolve("spec"), List.of(
                ms("M1", "core", "Core", List.of()),
                ms("M2", "auth", "Auth", List.of("M1")),
                ms("M3", "api", "API", List.of("M2")),
                ms("M4", "ui", "UI", List.of("M3"))
        ), true);
        Path workspace = dir.resolve("target");
        AtomicInteger calls = new AtomicInteger();
        SpecBuildRunner.MilestoneExecutor never = (req, err) -> { calls.incrementAndGet(); return okResult(1.0, 1.0, 1); };
        SpecBuildRunner.MilestoneCommitter noCommit = (ws, item, res) -> "";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        int rc = AnalyzeCli.cmdBuild(new String[]{
                spec.toString(), "-C", workspace.toString(),
                "--from", "M2", "--to", "M3", "--max-usd", "10", "--dry-run", "--json"
        }, new PrintStream(outBuf, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()), never, noCommit);

        assertEquals(0, rc);
        assertEquals(0, calls.get(), "Dry run must never execute any milestone");
        JsonNode json = JSON.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(json.path("dryRun").asBoolean());
        assertEquals(2, json.path("count").asInt());
        assertEquals("M2", json.path("milestones").get(0).path("id").asText());
        assertEquals("M3", json.path("milestones").get(1).path("id").asText());
    }

    @Test
    void parsesRunResultDocumentPreferringBilledCeilingSpent() {
        String sample = """
                {
                  "status": "success",
                  "turns": 42,
                  "testsPassed": 47,
                  "testsFailed": 0,
                  "cost": 5.4325,
                  "ceiling": { "amount": 3.8, "spent": 2.3482, "stopped": false },
                  "check": { "command": "npm test", "exit": 0, "timedOut": false }
                }
                """;
        SpecBuildRunner.ExecutionResult r = SpecBuildRunner.parseResultDocument(sample, 0, 120L);
        assertTrue(r.passed(true));
        assertEquals(2.3482, r.billedUsd(), 1e-6, "Prefers OpenRouter actual billed ceiling.spent over static list cost");
        assertEquals(5.4325, r.listCostUsd(), 1e-6);
        assertEquals(47, r.testsPassed());
        assertFalse(r.ceilingStopped());
    }
}
