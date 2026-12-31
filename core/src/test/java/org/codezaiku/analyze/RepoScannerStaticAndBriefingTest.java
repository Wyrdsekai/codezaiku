package org.codezaiku.analyze;

import org.codezaiku.drive.SavedModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepoScannerStaticAndBriefingTest {

    @Test
    void scansRepoExtractsStaticGraphDoorsOpsAndRendersZeroJsBriefing(@TempDir Path tmp) throws Exception {
        Path repo = tmp.resolve("demo-app");
        Files.createDirectories(repo.resolve("src/api"));
        Files.createDirectories(repo.resolve("src/store"));
        Files.createDirectories(repo.resolve("tests"));

        Files.writeString(repo.resolve("README.md"), "# Demo App\nSimple service.\n");
        Files.writeString(repo.resolve(".env"), "API_KEY=supersecretvalue12345\n");
        Files.writeString(repo.resolve("requirements.txt"), "fastapi==0.124.4\nsqlmodel==0.0.27\n");
        Files.writeString(repo.resolve("Dockerfile"), "FROM python:3.13-slim\nCMD [\"uvicorn\", \"app:app\"]\n");
        Files.writeString(repo.resolve("src/api/routes.py"), """
                from store.db import save_item
                # TODO: add auth middleware
                @app.post("/items")
                def create_item():
                    return save_item()
                """);
        Files.writeString(repo.resolve("src/store/db.py"), """
                import sqlite3
                # CREATE TABLE items (id INTEGER PRIMARY KEY)
                def save_item():
                    return True
                """);
        Files.writeString(repo.resolve("tests/test_routes.py"), """
                def test_create():
                    assert True
                """);

        // Related sibling repo referenced by docker-compose.yml
        Path sibling = tmp.resolve("demo-web");
        Files.createDirectories(sibling);
        Files.writeString(sibling.resolve("package.json"), "{\"name\":\"demo-web\"}\n");
        Files.writeString(repo.resolve("docker-compose.yml"), "services:\n  api:\n    build: .\n  web:\n    build: ../demo-web\n");

        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(repo, "demo", "demo-app", null, false, List.of(), false);
        // .env MUST be excluded by name
        assertTrue(scan.files().stream().anyMatch(f -> f.relPath().equals(".env") && f.category() == AnalyzeModel.FileCategory.EXCLUDED));
        assertTrue(scan.pinnedDeps().stream().anyMatch(d -> d.name().equals("fastapi") && d.version().equals("0.124.4")));
        assertTrue(scan.relatedRepos().stream().anyMatch(r -> r.name().equals("demo-web")));

        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, System.currentTimeMillis());
        assertTrue(stat.modules().stream().anyMatch(m -> m.name().equals("api")));
        assertTrue(stat.modules().stream().anyMatch(m -> m.name().equals("store")));
        assertTrue(stat.modules().stream().anyMatch(m -> m.name().equals("Tests")));
        assertTrue(stat.edges().stream().anyMatch(e -> e.from().equals("api") && e.to().equals("store")));
        assertTrue(stat.doors().stream().anyMatch(d -> d.name().equals("/items")));
        assertTrue(stat.tables().stream().anyMatch(t -> t.name().equals("items")));
        assertTrue(stat.opsSignals().stream().anyMatch(s -> s.kind().equals("docker")));
        assertTrue(stat.opsSignals().stream().anyMatch(s -> s.kind().equals("stateful")));
        assertEquals(1, stat.satdEntries().size());

        AnalyzeModel.AnalysisSnapshot snap = StaticExtractor.buildStaticSnapshot(
                "ws-demo", "demo-app", "snap-1", List.of(scan), stat, List.of(), null, List.of(), System.currentTimeMillis(), 1);
        assertNotNull(snap.analytics());
        assertTrue(snap.analytics().dsmPropagationCost() > 0.0);

        String html = BriefingRenderer.renderHtml(snap, null);
        assertTrue(html.contains("default-src 'none'; style-src 'unsafe-inline'"));
        assertFalse(html.contains("<script"));
        assertTrue(html.contains("id=\"eng\""));
        assertTrue(html.contains("<svg viewBox=\"0 0 880"));
        assertTrue(html.contains("demo-app"));
        assertFalse(html.contains("supersecretvalue12345"));

        String md = BriefingRenderer.renderMarkdown(snap, null);
        assertTrue(md.contains("# demo-app"));
        String arch = BriefingRenderer.renderArchitectureDoc(snap);
        assertTrue(arch.contains("```mermaid"));
        String agents = BriefingRenderer.renderAgentsDoc(snap);
        assertTrue(agents.contains("# AGENTS.md"));
    }

    @Test
    void preflightEstimatesHybridLocalHostedAndFlagsPrepaidCredit() {
        SavedModels.Entry local = new SavedModels.Entry("local27", "http://localhost:8200", "qwen3.8-27b", null, null, 0, "");
        SavedModels.Entry hosted = new SavedModels.Entry("or-kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro",
                new double[]{0.30, 8.0, 0.15}, "medium", 0, "", "A");
        Map<String, SavedModels.Entry> pool = Map.of("default", local, "local27", local, "or-kimi", hosted);

        PreflightEstimator.ModelAssignment hybrid = PreflightEstimator.resolveModels(pool, null, null, AnalyzeModel.Optimize.HYBRID);
        assertTrue(hybrid.hybridLocalHosted());
        assertTrue(hybrid.deepEntry().hosted());
        assertFalse(hybrid.fastEntry().hosted());

        List<AnalyzeModel.ScannedFile> files = List.of(
                new AnalyzeModel.ScannedFile("r", "src/a.java", AnalyzeModel.FileCategory.CODE, "Java", 120_000, 3_500),
                new AnalyzeModel.ScannedFile("r", "tests/aTest.java", AnalyzeModel.FileCategory.TEST, "Java", 30_000, 900)
        );
        PreflightEstimator.PreflightPlan plan = PreflightEstimator.buildPlan(
                List.of(new AnalyzeModel.RepoRef("r", "app", "/tmp/app", null, "abc", "000", false)),
                files, 12, 24, 1, 5, 2, 3,
                AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.HYBRID, hybrid, pool);

        assertTrue(plan.selected().costHighUsd() > 0.0);
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("prepaid credit")));
        assertTrue(plan.alternatives().stream().anyMatch(o -> o.depth() == AnalyzeModel.Depth.STATIC && o.costHighUsd() == 0.0));
        assertTrue(plan.alternatives().stream().anyMatch(o -> o.optimize() == AnalyzeModel.Optimize.LOCAL_ONLY && o.costHighUsd() == 0.0));

        // Ensure git URL helper rejects file:// protocol
        assertTrue(AnalyzeGit.isGitUrl("https://github.com/Wyrdsekai/codezaiku"));
        assertTrue(AnalyzeGit.isGitUrl("git@github.com:Wyrdsekai/codezaiku.git"));
        assertFalse(AnalyzeGit.isGitUrl("file:///etc/passwd"));
        assertFalse(AnalyzeGit.isGitUrl("./local-dir"));
    }

    @Test
    void snapshotDiffAndBranchCheckDetectMissedHiddenCouplingsAndStaleLenses() {
        AnalyzeModel.ComponentMetrics cA = new AnalyzeModel.ComponentMetrics(
                "billing", "billing", "r", false, List.of("src/billing.java"), List.of(), 200,
                3, 0.5, 1, 0, 2, 1, 0.2, 0.2, null, false, false, 15, 300, 4, 1, 0.0, 1.0,
                "hotspot_high", 2, 0, Map.of(), 0);
        AnalyzeModel.ComponentMetrics cB = new AnalyzeModel.ComponentMetrics(
                "invoice", "invoice", "r", false, List.of("src/invoice.java"), List.of(), 150,
                1, 0.2, 1, 0, 1, 1, 0.1, 0.1, null, false, false, 5, 80, 1, 2, 0.9, 0.5,
                "stable_low", 0, 0, Map.of(), 0);
        AnalyzeModel.HiddenCoupling hc = new AnalyzeModel.HiddenCoupling("billing", "invoice", 7, 0.85, 0.70, 0.22, false, 180);
        AnalyzeModel.ProductAnalytics pa = new AnalyzeModel.ProductAnalytics(
                0.25, 0, List.of(), 0, 1, 1, 1, 0.15, "steady", 0.5, null, null, null, 0, 0.0,
                List.of(), List.of(cA, cB), List.of(hc), 50, true);
        AnalyzeModel.FocusLens lens = new AnalyzeModel.FocusLens(
                "data-model", "Data Model", "improve schema", List.of(), null, 1000L, "s1", "m", 0.5,
                List.of("billing"), List.of(), "summary", List.of(), List.of(), List.of(),
                List.of("src/billing.java"), false, List.of());
        AnalyzeModel.SnapshotManifest m1 = new AnalyzeModel.SnapshotManifest(
                "s1", "ws", "demo", 1000L, "static", "local-only", null, null, 0.0, 1, List.of(), 0, 0, List.of("data-model"), "v1");
        AnalyzeModel.AnalysisSnapshot snap = new AnalyzeModel.AnalysisSnapshot(
                m1, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), pa, List.of(), List.of(lens), null, List.of());

        SnapshotDiff.BranchArchCheck check = SnapshotDiff.checkBranchChanges(snap, Set.of("src/billing.java"));
        assertEquals(List.of("billing"), check.touchedComponents());
        assertEquals(1, check.hotspotWarnings().size());
        assertEquals(1, check.missedCouplingWarnings().size());
        assertTrue(check.missedCouplingWarnings().get(0).contains("invoice"));

        AnalyzeModel.SnapshotDiffData diff = SnapshotDiff.compare(snap, snap, Set.of("src/billing.java"));
        assertEquals(List.of("data-model"), diff.staleLenses());
    }

    @Test
    void exportGuardsAllowOsRootAliasesRefuseRepoSymlinksAndIgnoreInternalMetadata(@TempDir Path tmp) throws Exception {
        // macOS /var -> /private/var and /tmp -> /private/tmp are top-level OS aliases, not untrusted repo symlinks
        assertTrue(AnalysisStore.isSystemRootSymlink(Path.of("/var")));
        assertTrue(AnalysisStore.isSystemRootSymlink(Path.of("/tmp")));
        assertFalse(AnalysisStore.isSystemRootSymlink(Path.of("/tmp/repo/docs")));

        // User export refuses target symlinks and non-system parent directory symlinks
        Path victim = tmp.resolve("victim.txt");
        Files.writeString(victim, "keep");
        Path linkFile = tmp.resolve("link.html");
        try {
            Files.createSymbolicLink(linkFile, victim);
            assertThrows(IOException.class, () -> AnalysisStore.writeUserExport(linkFile, "overwrite"));
            assertEquals("keep", Files.readString(victim));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Symlink creation may require privilege on some Windows hosts
        }

        // Project export writes safely inside repo root and refuses escaping paths
        Path repo = tmp.resolve("proj");
        Files.createDirectories(repo);
        AnalysisStore.writeProjectExport(repo, "ARCHITECTURE.md", "# Arch\n");
        assertEquals("# Arch\n", Files.readString(repo.resolve("ARCHITECTURE.md")));
        assertThrows(IOException.class, () -> AnalysisStore.writeProjectExport(repo, "../escape.md", "bad"));

        // Internal CodeZaiku metadata files must not mark a clean repo dirty
        assertTrue(AnalyzeGit.isInternalMetadataPath(".codezaiku/project-id"));
        assertTrue(AnalyzeGit.isInternalMetadataPath(".codeplane/state.json"));
        assertFalse(AnalyzeGit.isInternalMetadataPath("src/main/App.java"));
    }
}
