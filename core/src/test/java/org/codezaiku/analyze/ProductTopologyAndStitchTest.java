package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductTopologyAndStitchTest {

    private static AnalyzeModel.RepoFingerprint scanAndFingerprint(
            Path dir, String name, String remoteUrl, List<AnalyzeModel.AnalysisSnapshot> snapOut) {
        String id = AnalysisStore.slugify(name);
        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(dir, id, name, remoteUrl, false, List.of(), false);
        long now = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, now);
        AnalyzeModel.AnalysisSnapshot snap = StaticExtractor.buildStaticSnapshot(
                "ws-" + id, name, "snap-" + id, List.of(scan), stat, List.of(), null, List.of(), now, 1L);
        if (snapOut != null) snapOut.add(snap);
        return ProductTopology.extractFingerprint(scan, snap, List.of());
    }

    @Test
    void clustersMultiDayReposIntoSeparateProductsAndDetectsMissingRepoEWithoutInfraFalsePositives(@TempDir Path tmp) throws Exception {
        // Repo A (Day 1): Orders backend exposing /api/v2/orders/* and /api/v2/customers/*
        Path dirA = tmp.resolve("orders-api");
        Files.createDirectories(dirA.resolve("src/routes"));
        Files.writeString(dirA.resolve("package.json"), "{\"name\":\"@shop/orders-api\"}\n", StandardCharsets.UTF_8);
        Files.writeString(dirA.resolve("src/routes/orders.ts"), """
                app.get('/api/v2/orders/list', listOrders);
                app.post('/api/v2/orders/create', createOrder);
                app.get('/api/v2/customers/profile', getProfile);
                """, StandardCharsets.UTF_8);
        Files.writeString(dirA.resolve("schema.sql"), "CREATE TABLE order_ledger_entries (id TEXT PRIMARY KEY);\n", StandardCharsets.UTF_8);

        // Repo C (Day 4): Orders web UI calling A's exact HTTP routes (no shared git/compose needed!)
        Path dirC = tmp.resolve("orders-web");
        Files.createDirectories(dirC.resolve("src/client"));
        Files.writeString(dirC.resolve("package.json"), "{\"name\":\"@shop/orders-web\"}\n", StandardCharsets.UTF_8);
        Files.writeString(dirC.resolve("src/client/api.ts"), """
                export const load = () => fetch('/api/v2/orders/list');
                export const make = () => axios.post('/api/v2/orders/create');
                export const prof = () => fetch('/api/v2/customers/profile');
                """, StandardCharsets.UTF_8);

        // Repo B (Day 4): Billing engine (separate product!) referencing D AND unanalyzed E + postgres/redis
        Path dirB = tmp.resolve("billing-core");
        Files.createDirectories(dirB.resolve("src/events"));
        Files.writeString(dirB.resolve("package.json"), "{\"name\":\"@acme/billing-core\"}\n", StandardCharsets.UTF_8);
        Files.writeString(dirB.resolve("docker-compose.yml"), """
                services:
                  billing-core:
                    build: .
                  billing-worker:
                    build: ../billing-worker
                  tax-engine:
                    build: ../tax-engine
                  db:
                    image: postgres:16-alpine
                  cache:
                    image: redis:7-alpine
                  proxy:
                    image: nginx:latest
                """, StandardCharsets.UTF_8);
        Files.writeString(dirB.resolve("src/events/pub.ts"), "publish('billing.settlement.events', payload);\n", StandardCharsets.UTF_8);

        // Repo D (Day 4): Billing worker sharing queue topic with B and also importing @acme/tax-engine (E!)
        Path dirD = tmp.resolve("billing-worker");
        Files.createDirectories(dirD.resolve("src/jobs"));
        Files.writeString(dirD.resolve("package.json"), """
                {
                  "name": "@acme/billing-worker",
                  "dependencies": {
                    "@acme/tax-engine": "^1.2.0"
                  }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(dirD.resolve("src/jobs/consume.ts"), "subscribe('billing.settlement.events', handle);\n", StandardCharsets.UTF_8);

        // Repo E exists on disk beside B & D, NOT YET ANALYZED!
        Path dirE = tmp.resolve("tax-engine");
        Files.createDirectories(dirE);
        Files.writeString(dirE.resolve("README.md"), "# Tax Engine\n", StandardCharsets.UTF_8);

        List<AnalyzeModel.AnalysisSnapshot> snaps = new ArrayList<>();
        AnalyzeModel.RepoFingerprint fpA = scanAndFingerprint(dirA, "orders-api", "https://github.com/shop/orders-api", snaps);
        AnalyzeModel.RepoFingerprint fpC = scanAndFingerprint(dirC, "orders-web", "https://github.com/shop/orders-web", snaps);
        AnalyzeModel.RepoFingerprint fpB = scanAndFingerprint(dirB, "billing-core", "https://github.com/acme/billing-core", snaps);
        AnalyzeModel.RepoFingerprint fpD = scanAndFingerprint(dirD, "billing-worker", "https://github.com/acme/billing-worker", snaps);

        ProductTopology.TopologyReport report = ProductTopology.analyze(
                List.of(fpA, fpB, fpC, fpD), List.of(), Set.of(), Map.of());

        // MUST produce 2 disjoint products: {A, C} and {B, D}!
        assertEquals(2, report.products().size(), "Expected 2 disjoint products ({A,C} and {B,D}), got: " + report.products());

        AnalyzeModel.ProductCluster prodAC = report.productForRepo(fpA.repoKey());
        AnalyzeModel.ProductCluster prodBD = report.productForRepo(fpB.repoKey());
        assertNotNull(prodAC);
        assertNotNull(prodBD);
        assertFalse(prodAC.productId().equals(prodBD.productId()), "A+C and B+D must be separate products");
        assertTrue(prodAC.repoKeys().contains(fpC.repoKey()), "A and C must cluster together via shared HTTP routes");
        assertFalse(prodAC.repoKeys().contains(fpB.repoKey()));
        assertTrue(prodBD.repoKeys().contains(fpD.repoKey()), "B and D must cluster together via compose + shared topic");

        // Product B+D MUST flag missing repo E ("tax-engine") with local sibling path, and NEVER flag postgres/redis/nginx!
        List<AnalyzeModel.MissingRepoCandidate> missingBD = prodBD.missingRepos();
        assertTrue(missingBD.stream().anyMatch(m -> m.name().toLowerCase().contains("tax-engine")
                        && "high".equals(m.confidence())
                        && m.referencedBy().contains("billing-core")
                        && m.referencedBy().contains("billing-worker")
                        && dirE.toAbsolutePath().normalize().toString().equals(m.localPathCandidate())),
                "Expected high-confidence missing repo tax-engine referenced by both B & D with local path, got: " + missingBD);
        assertFalse(missingBD.stream().anyMatch(m -> m.name().toLowerCase().contains("postgres")
                || m.name().toLowerCase().contains("redis")
                || m.name().toLowerCase().contains("nginx")), "Third-party infra must never be flagged as missing product repos");

        // Explicit user overrides: unlink B and D -> now 3 products; ignore-missing tax-engine -> marks ignored
        ProductTopology.TopologyReport unlinked = ProductTopology.analyze(
                List.of(fpA, fpB, fpC, fpD),
                List.of(new AnalyzeModel.ProductOverride("unlink", "billing-core", "billing-worker", null)),
                Set.of("tax-engine"),
                Map.of());
        assertEquals(3, unlinked.products().size());
        assertTrue(unlinked.productForRepo(fpB.repoKey()).missingRepos().stream()
                .filter(m -> m.name().toLowerCase().contains("tax-engine")).allMatch(AnalyzeModel.MissingRepoCandidate::ignored));

        // $0 ProductStitcher combines A + C preserving existing notes and adding cross-repo edges
        ObjectNode llmFindingBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("on", "routes").put("severity", "high").put("says", "Missing auth on /api/v2/orders/create");
        AnalyzeModel.AnalysisSnapshot snapA = snaps.get(0);
        List<AnalyzeModel.AnalysisNote> notesWithLlm = new ArrayList<>(snapA.notes());
        notesWithLlm.add(new AnalyzeModel.AnalysisNote("finding:a1", "finding", "orders-api", llmFindingBody, List.of(), "high", "llm", null));
        AnalyzeModel.AnalysisSnapshot snapAWithFinding = new AnalyzeModel.AnalysisSnapshot(
                snapA.manifest(), snapA.repos(), snapA.pinnedDeps(), snapA.doors(), snapA.tables(), snapA.opsSignals(),
                snapA.staticModules(), snapA.staticEdges(), snapA.analytics(), notesWithLlm, snapA.lenses(), null, snapA.limits());

        ProductStitcher.StitchResult stitched = ProductStitcher.stitchInMemory(
                prodAC.name(), List.of(fpA, fpC), List.of(snapAWithFinding, snaps.get(1)),
                prodAC.links(), prodAC.missingRepos(), System.currentTimeMillis());

        assertEquals(2, stitched.snapshot().repos().size());
        assertEquals(0.0, stitched.snapshot().manifest().costUsd(), 1e-9, "Stitching reuses prior analyses at $0");
        assertTrue(stitched.snapshot().analytics().crossRepoEdgeCount() >= 1, "Stitched graph must contain cross-repo contract edge");
        assertTrue(stitched.snapshot().notes().stream().anyMatch(n -> n.field("says").contains("Missing auth on /api/v2/orders/create")),
                "Stitched product must carry forward existing LLM findings from member repos");
        String html = BriefingRenderer.renderHtml(stitched.snapshot(), null);
        assertTrue(html.contains("Stitched Product"));
    }

    @Test
    void clustersExpressSubRouterSplitReposAndDetectsSameOrgMissingPackageWithoutFalsePositives(@TempDir Path tmp) throws Exception {
        String sharedSplitRootSha = "12789e9a4ca9c35d65a9c950a7e18e5106bbdce8";

        // Server exposing Express sub-router leaf paths + parameterized path
        Path srvDir = tmp.resolve("orbiter");
        Files.createDirectories(srvDir.resolve("src/routes/user/apps"));
        Files.createDirectories(srvDir.resolve("src/routes/user/system"));
        Files.writeString(srvDir.resolve("package.json"), "{\"name\":\"orbiter\",\"dependencies\":{\"express\":\"^5.0.0\"}}\n", StandardCharsets.UTF_8);
        Files.writeString(srvDir.resolve("src/routes/user/apps/AppRouter.ts"), """
                router.post('/enablebasedomainssl', enableSsl);
                router.post('/removecustomdomain', removeDomain);
                router.post('/apps/appData/:appName', appData);
                """, StandardCharsets.UTF_8);
        Files.writeString(srvDir.resolve("src/routes/user/system/SystemRouter.ts"), """
                router.post('/changerootdomain', changeRoot);
                router.get('/diskusage', diskUsage);
                router.get('/loadbalancerinfo', lbInfo);
                """, StandardCharsets.UTF_8);

        // Frontend calling full mounted paths + depending on same-org package `orbiter-api` + REACT_APP_API_URL
        Path feDir = tmp.resolve("orbiter-frontend");
        Files.createDirectories(feDir.resolve("src/api"));
        Files.writeString(feDir.resolve("package.json"), """
                {
                  "name": "app-frontend",
                  "dependencies": {
                    "react": "^18.2.0",
                    "orbiter-api": "^0.0.29"
                  }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(feDir.resolve("src/api/client.ts"), """
                const base = process.env.REACT_APP_API_URL || '';
                export const a = () => fetch('/user/apps/appdata/web');
                export const b = () => fetch('/user/system/diskusage');
                export const c = () => fetch('/user/apps/appdefinitions');
                export const d = () => fetch('/user/system/info');
                """, StandardCharsets.UTF_8);

        // CLI calling mounted routes + having repository.url in package.json (must NOT self-ref as package-dep!)
        Path cliDir = tmp.resolve("orbiter-cli");
        Files.createDirectories(cliDir.resolve("src/api"));
        Files.writeString(cliDir.resolve("package.json"), """
                {
                  "name": "orbiter",
                  "repository": {
                    "type": "git",
                    "url": "https://github.com/orbiter/orbiter-cli"
                  },
                  "dependencies": {
                    "commander": "^12.0.0"
                  }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(cliDir.resolve("src/api/ApiManager.ts"), """
                export const r1 = () => api.post('/user/apps/appdefinitions/enablebasedomainssl');
                export const r2 = () => api.post('/user/apps/appdefinitions/removecustomdomain');
                export const r3 = () => api.post('/user/system/changerootdomain');
                export const r4 = () => api.get('/user/system/loadbalancerinfo');
                export const r5 = () => api.get('/user/apps/appdefinitions');
                export const r6 = () => api.get('/user/system/info');
                """, StandardCharsets.UTF_8);

        // Unrelated repo (different org, no shared routes/tables)
        Path otherDir = tmp.resolve("micro-web");
        Files.createDirectories(otherDir.resolve("src/web"));
        Files.writeString(otherDir.resolve("src/web/app.py"), "@app.route('/uploads/<path:name>')\ndef up(): pass\n", StandardCharsets.UTF_8);

        // Simulated git commit events with 12 contributors per repo where only lead maintainer + 1 other overlap (Jaccard ~0.09)
        List<AnalyzeModel.GitCommitEvent> srvEv = syntheticAuthors("a_lead", "a_co1", "a_s1", "a_s2", "a_s3", "a_s4", "a_s5", "a_s6", "a_s7", "a_s8", "a_s9", "a_s10");
        List<AnalyzeModel.GitCommitEvent> feEv = syntheticAuthors("a_lead", "a_co1", "a_f1", "a_f2", "a_f3", "a_f4", "a_f5", "a_f6", "a_f7", "a_f8", "a_f9", "a_f10");
        List<AnalyzeModel.GitCommitEvent> cliEv = syntheticAuthors("a_lead", "a_c1", "a_c2", "a_c3", "a_c4", "a_c5", "a_c6", "a_c7", "a_c8", "a_c9", "a_c10", "a_c11");

        AnalyzeModel.RepoFingerprint fpSrv = withRootSha(scanAndFingerprintWithGit(srvDir, "orbiter", "https://github.com/orbiter/orbiter", srvEv), sharedSplitRootSha);
        AnalyzeModel.RepoFingerprint fpFe = withRootSha(scanAndFingerprintWithGit(feDir, "orbiter-frontend", "https://github.com/orbiter/orbiter-frontend", feEv), sharedSplitRootSha);
        AnalyzeModel.RepoFingerprint fpCli = withRootSha(scanAndFingerprintWithGit(cliDir, "orbiter-cli", "https://github.com/orbiter/orbiter-cli", cliEv), sharedSplitRootSha);
        AnalyzeModel.RepoFingerprint fpOther = scanAndFingerprintWithGit(otherDir, "micro-web", "https://github.com/pallets/micro-web", List.of());

        // Verify workspaceIdFor distinguishes split repos sharing a rootCommitSha when remoteUrl differs!
        String wsSrv = AnalysisStore.workspaceIdFor(List.of(new AnalyzeModel.RepoRef("orbiter", "orbiter", srvDir.toString(), "https://github.com/orbiter/orbiter", "aaa", sharedSplitRootSha, false)));
        String wsCli = AnalysisStore.workspaceIdFor(List.of(new AnalyzeModel.RepoRef("orbiter-cli", "orbiter-cli", cliDir.toString(), "https://github.com/orbiter/orbiter-cli", "bbb", sharedSplitRootSha, false)));
        assertFalse(wsSrv.substring(wsSrv.lastIndexOf('-') + 1).equals(wsCli.substring(wsCli.lastIndexOf('-') + 1)),
                "Split repos with different remoteUrl must have distinct workspace hashes: " + wsSrv + " vs " + wsCli);

        // Verify package.json repository.url is NOT parsed as a package-dep, and REACT_APP_API_URL is NOT an internal service ref
        assertFalse(fpCli.outboundRefs().stream().anyMatch(r -> "package-dep".equals(r.kind()) && r.target().contains("orbiter-cli")),
                "repository.url must not be misread as package-dep: " + fpCli.outboundRefs());
        assertFalse(fpFe.outboundRefs().stream().anyMatch(r -> r.target().contains("react-app")),
                "REACT_APP_API_URL must not create fake react-app missing repo ref: " + fpFe.outboundRefs());

        ProductTopology.TopologyReport report = ProductTopology.analyze(
                List.of(fpSrv, fpFe, fpCli, fpOther), List.of(), Set.of(), Map.of());

        assertEquals(2, report.products().size(), "Expected 2 products (orbiter family + micro-web), got: " + report.products());
        assertEquals("orbiter", report.products().get(0).name(), "Multi-repo product must sort ahead of single-repo product");
        AnalyzeModel.ProductCluster orb = report.productForRepo(fpSrv.repoKey());
        assertNotNull(orb);
        assertEquals(3, orb.repoKeys().size(), "Expected all 3 orbiter repos clustered together, got: " + orb);
        assertTrue(orb.repoKeys().contains(fpFe.repoKey()));
        assertTrue(orb.repoKeys().contains(fpCli.repoKey()));
        assertFalse(orb.repoKeys().contains(fpOther.repoKey()));

        // Verify HTTP sub-router contract actually fired between server <-> cli and server <-> frontend!
        assertTrue(orb.links().stream().anyMatch(l -> l.evidence().stream().anyMatch(e -> "http-contract".equals(e.kind()))),
                "Expected http-contract evidence matching Express sub-router leaf routes, got: " + orb.links());

        // Verify same-org dependency `orbiter-api` is detected as a missing sibling repo!
        assertTrue(orb.missingRepos().stream().anyMatch(m -> m.name().equalsIgnoreCase("orbiter-api") && "high".equals(m.confidence())),
                "Expected missing sibling repo orbiter-api detected from package.json, got: " + orb.missingRepos());
    }

    @Test
    void multiRepoStaticExtractWithMatchingTestFilesDoesNotThrowConcurrentModification(@TempDir Path tmp) throws Exception {
        Path r1 = tmp.resolve("svc-alpha");
        Files.createDirectories(r1.resolve("src/orders"));
        Files.createDirectories(r1.resolve("tests"));
        Files.writeString(r1.resolve("src/orders/engine.py"), "def run(): return 1\n", StandardCharsets.UTF_8);
        Files.writeString(r1.resolve("tests/test_engine.py"), "def test_run(): assert True\n", StandardCharsets.UTF_8);

        Path r2 = tmp.resolve("svc-beta");
        Files.createDirectories(r2.resolve("src/billing"));
        Files.createDirectories(r2.resolve("tests"));
        Files.writeString(r2.resolve("src/billing/engine.py"), "def bill(): return 2\n", StandardCharsets.UTF_8);
        Files.writeString(r2.resolve("tests/test_engine.py"), "def test_bill(): assert True\n", StandardCharsets.UTF_8);

        RepoScanner.ScanOutput s1 = RepoScanner.scanRepo(r1, "svc-alpha", "svc-alpha", null, false, List.of(), false);
        RepoScanner.ScanOutput s2 = RepoScanner.scanRepo(r2, "svc-beta", "svc-beta", null, false, List.of(), false);

        StaticExtractor.StaticResult res = StaticExtractor.extract(List.of(s1, s2), false, System.currentTimeMillis());
        AnalyzeModel.StaticModule alphaOrders = res.modules().stream()
                .filter(m -> m.name().equals("svc-alpha/orders")).findFirst().orElse(null);
        assertNotNull(alphaOrders);
        assertTrue(alphaOrders.testFiles().stream().allMatch(f -> f.startsWith("svc-alpha:")),
                "Test files attached to svc-alpha must come only from svc-alpha, got: " + alphaOrders.testFiles());
        assertFalse(alphaOrders.testFiles().isEmpty(), "Expected matching test_engine.py attached to svc-alpha/orders");
    }

    private static AnalyzeModel.RepoFingerprint scanAndFingerprintWithGit(
            Path dir, String name, String remoteUrl, List<AnalyzeModel.GitCommitEvent> events) {
        String id = AnalysisStore.slugify(name);
        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(dir, id, name, remoteUrl, false, List.of(), false);
        long now = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(List.of(scan), false, now);
        AnalyzeModel.AnalysisSnapshot snap = StaticExtractor.buildStaticSnapshot(
                "ws-" + id, name, "snap-" + id, List.of(scan), stat, events, null, List.of(), now, 1L);
        return ProductTopology.extractFingerprint(scan, snap, events);
    }

    private static AnalyzeModel.RepoFingerprint withRootSha(AnalyzeModel.RepoFingerprint fp, String rootSha) {
        return new AnalyzeModel.RepoFingerprint(
                fp.repoKey(), fp.repoId(), fp.workspaceId(), fp.snapshotId(), fp.name(), fp.rootPath(),
                fp.remoteUrl(), fp.gitOrg(), rootSha, fp.headCommitSha(), fp.analyzedMs(), fp.depth(),
                fp.packageNames(), fp.exposedRoutes(), fp.calledRoutes(), fp.tables(), fp.topics(),
                fp.envVars(), fp.authorKeys(), fp.outboundRefs());
    }

    private static List<AnalyzeModel.GitCommitEvent> syntheticAuthors(String... keys) {
        List<AnalyzeModel.GitCommitEvent> out = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) {
            int commits = Math.max(1, keys.length - i);
            for (int c = 0; c < commits; c++) {
                out.add(new AnalyzeModel.GitCommitEvent("sha" + i + "_" + c, 1_700_000_000_000L, keys[i], false, List.of("src/a.ts"), 5, 1));
            }
        }
        return out;
    }
}
