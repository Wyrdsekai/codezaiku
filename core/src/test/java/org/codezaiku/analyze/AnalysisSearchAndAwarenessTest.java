package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatConsent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisSearchAndAwarenessTest {

    private static AnalyzeModel.AnalysisSnapshot sampleSnapshot() {
        long now = System.currentTimeMillis();
        AnalyzeModel.RepoRef repo = new AnalyzeModel.RepoRef("demo", "demo", "/tmp/demo", null, "abc1234", "root123", false);
        List<AnalyzeModel.StaticModule> mods = List.of(
                new AnalyzeModel.StaticModule("api", "api", "demo", "service", false, List.of("src/api/Router.java"), List.of("test/RouterTest.java"), 240),
                new AnalyzeModel.StaticModule("billing", "billing", "demo", "core", false, List.of("src/billing/InvoiceEngine.java"), List.of(), 480),
                new AnalyzeModel.StaticModule("storage", "storage", "demo", "store", false, List.of("src/storage/DbPool.java"), List.of("test/DbPoolTest.java"), 310)
        );
        List<AnalyzeModel.StaticEdge> edges = List.of(
                new AnalyzeModel.StaticEdge("api", "billing", "import", 3, false, null),
                new AnalyzeModel.StaticEdge("billing", "storage", "import", 4, false, null)
        );
        List<AnalyzeModel.ComponentMetrics> cms = List.of(
                new AnalyzeModel.ComponentMetrics("api", "api", "demo", false, List.of("src/api/Router.java"), List.of("test/RouterTest.java"),
                        240, 0, 0.0, 2, 0, 0, 1, 0.0, 0.2, null, false, false, 4, 90, 1, 2, 0.7, 0.5, "stable_low", 0, 0, Map.of(), 0),
                new AnalyzeModel.ComponentMetrics("billing", "billing", "demo", false, List.of("src/billing/InvoiceEngine.java"), List.of(),
                        480, 1, 0.33, 1, 0, 1, 1, 0.5, 0.4, null, false, false, 18, 900, 4, 1, 0.0, 1.0, "hotspot_high", 2, 0, Map.of(), 0),
                new AnalyzeModel.ComponentMetrics("storage", "storage", "demo", false, List.of("src/storage/DbPool.java"), List.of("test/DbPoolTest.java"),
                        310, 2, 0.67, 0, 0, 1, 0, 0.0, 0.4, null, false, false, 3, 40, 0, 2, 0.8, 0.5, "stable_low", 1, 0, Map.of(), 0)
        );
        List<AnalyzeModel.HiddenCoupling> hcs = List.of(
                new AnalyzeModel.HiddenCoupling("api", "storage", 5, 0.83, 0.71, 0.22, false, 180)
        );
        AnalyzeModel.ProductAnalytics analytics = new AnalyzeModel.ProductAnalytics(
                0.55, 0, List.of(), 0, 1, 1, 1, 0.12, "stable", 0.4, null, null, null, 2, 0.5,
                List.of(), cms, hcs, 42, true);

        ObjectNode briefBody = AnalyzeModel.COMPACT_JSON.createObjectNode().put("text", "Billing service handling invoices and database storage.");
        ObjectNode invBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("q", "A8").put("on", "billing").put("says", "Invoice totals must remain strictly immutable once settled.");
        ObjectNode findBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("top", 1).put("on", "billing").put("says", "Missing idempotency key on retryInvoiceCharge.");
        ObjectNode cjkBody = AnalyzeModel.COMPACT_JSON.createObjectNode()
                .put("on", "storage").put("says", "接続プール枯渇時のリトライ制限が未設定");

        List<AnalyzeModel.AnalysisNote> notes = List.of(
                new AnalyzeModel.AnalysisNote("brief:1", "brief", "demo", briefBody, List.of(), "high", "llm", null),
                new AnalyzeModel.AnalysisNote("answer:1", "answer", "demo", invBody,
                        List.of(new AnalyzeModel.Ground("demo", "src/billing/InvoiceEngine.java", 12, 18, "settled", null, null, true, false)),
                        "high", "llm", null),
                new AnalyzeModel.AnalysisNote("finding:1", "finding", "demo", findBody,
                        List.of(new AnalyzeModel.Ground("demo", "src/billing/InvoiceEngine.java", 40, 45, "retryInvoiceCharge", null, null, true, false)),
                        "high", "llm", null),
                new AnalyzeModel.AnalysisNote("finding:2", "finding", "demo", cjkBody, List.of(), "medium", "llm", null)
        );

        AnalyzeModel.FocusLens lens = new AnalyzeModel.FocusLens(
                "scaling", "Scaling & Bottlenecks", "Analyze horizontal scaling", List.of("scaling"), null,
                now, "snap-1", "test-model", 0.05, List.of("billing", "storage"), List.of("F1"),
                "DbPool caps connections at 10; shard billing queue before scaling replicas.",
                List.of(),
                List.of(new AnalyzeModel.LensRecommendation("rec:1", 1, "Add connection pooler", "Direct JDBC pool", "Introduce PgBouncer", "Extra hop", "Low", List.of("storage"), List.of())),
                List.of(new AnalyzeModel.LensHighlight("storage", "high", "pool cap")),
                List.of("src/storage/DbPool.java"), false, List.of());

        AnalyzeModel.SnapshotManifest manifest = new AnalyzeModel.SnapshotManifest(
                "snap-1", "demo-ws", "demo", now, "standard", "balanced", "deep-m", "fast-m",
                0.10, 12L, List.of(repo), notes.size(), 2, List.of("scaling"), AnalyzeModel.PROMPT_VERSION);

        return new AnalyzeModel.AnalysisSnapshot(
                manifest, List.of(repo), List.of(), List.of(), List.of(), List.of(),
                mods, edges, analytics, notes, List.of(lens), null, List.of());
    }

    @Test
    void searchSupportsCamelCaseCjkFocusLensesAndStaleTagging() {
        AnalyzeModel.AnalysisSnapshot snap = sampleSnapshot();

        // camelCase splitting finds retryInvoiceCharge from "invoice charge"
        List<AnalysisSearch.SearchHit> camelHits = AnalysisSearch.search(snap, "invoice charge", Set.of("src/billing/InvoiceEngine.java"), 5);
        assertFalse(camelHits.isEmpty());
        assertEquals("finding:1", camelHits.get(0).id());
        assertTrue(camelHits.get(0).stale(), "Notes citing modified files must be tagged stale");

        // Focus Lens search finds PgBouncer recommendation
        List<AnalysisSearch.SearchHit> lensHits = AnalysisSearch.search(snap, "PgBouncer", Set.of(), 5);
        assertFalse(lensHits.isEmpty());
        assertEquals("scaling", lensHits.get(0).source());

        // CJK bigram tokenization finds Japanese note
        List<AnalysisSearch.SearchHit> cjkHits = AnalysisSearch.search(snap, "接続プール", Set.of(), 5);
        assertFalse(cjkHits.isEmpty());
        assertEquals("finding:2", cjkHits.get(0).id());

        // Transitive impact_of on storage shows billing + api upstream, plus hidden coupling alert to api!
        String impact = AnalysisSearch.impactOf(snap, "src/storage/DbPool.java", Set.of());
        assertTrue(impact.contains("billing"));
        assertTrue(impact.contains("api"));
        assertTrue(impact.contains("Paired-edit alert"));

        // Dependency path api -> billing -> storage
        String path = AnalysisSearch.dependencyPath(snap, "api", "storage");
        assertTrue(path.contains("api -> billing -> storage"));
    }

    @Test
    void awarenessPromptCardIsCompactAndReviewEnrichmentSurfacesHotspotsCouplingsAndInvariants() {
        AnalyzeModel.AnalysisSnapshot snap = sampleSnapshot();
        AnalysisAwareness.Context ctx = new AnalysisAwareness.Context(null, snap, 2, Set.of("src/billing/InvoiceEngine.java"), true);

        String card = AnalysisAwareness.formatPromptCard(ctx);
        assertTrue(card.contains("demo"));
        assertTrue(card.contains("2 commit(s) behind HEAD"));
        assertTrue(card.contains("query_repo_map"));
        assertTrue(card.contains("impact_of"));
        assertTrue(card.length() < 1_400, "Orientation card must remain compact (~200 tokens), got " + card.length() + " chars");

        // Editing billing + api (missing storage hidden partner!) surfaces hotspot + missed coupling + A8 invariant
        String reviewNote = AnalysisAwareness.formatReviewEnrichment(snap, Set.of("src/billing/InvoiceEngine.java", "src/api/Router.java"));
        assertTrue(reviewNote.contains("Hotspot"));
        assertTrue(reviewNote.contains("billing"));
        assertTrue(reviewNote.contains("Missed coupling"));
        assertTrue(reviewNote.contains("storage"));
        assertTrue(reviewNote.contains("A8"));
    }

    @Test
    void chatConsentAllowsDryRunAndStaticAnalyzeRepoButStrictlyGatesPaidRunsEvenInYolo() {
        AtomicInteger prompts = new AtomicInteger();
        ChatConsent consent = new ChatConsent(ChatConsent.Mode.YOLO, (what, preview) -> {
            prompts.incrementAndGet();
            return ChatConsent.Answer.NO;
        });
        ObjectMapper m = new ObjectMapper();

        // dry_run=true -> $0 preflight, never prompts even in PLAN or YOLO
        ObjectNode dry = m.createObjectNode().put("depth", "deep").put("dry_run", true);
        assertNull(consent.permit("analyze_repo", dry));
        assertEquals(0, prompts.get());

        // depth=static without focus -> $0 deterministic, never prompts
        ObjectNode stat = m.createObjectNode().put("depth", "static");
        assertNull(consent.permit("analyze_repo", stat));
        assertEquals(0, prompts.get());

        // depth=standard -> calls LLM -> MUST prompt strictly even in YOLO mode!
        ObjectNode paid = m.createObjectNode().put("depth", "standard").put("optimize", "hybrid");
        String denied = consent.permit("analyze_repo", paid);
        assertNotNull(denied);
        assertEquals(1, prompts.get());

        // Focus Lens -> calls LLM -> MUST prompt strictly even in YOLO mode!
        ObjectNode lens = m.createObjectNode().put("depth", "static").put("focus", "scaling");
        assertNotNull(consent.permit("analyze_repo", lens));
        assertEquals(2, prompts.get());
    }

    @Test
    void searchWithNoMatchesReturnsEmptyAndStaticSnapshotIndexesFilenamesTablesAndDoors() {
        AnalyzeModel.AnalysisSnapshot snap = sampleSnapshot();

        // Zero-hit search must return an empty list, never throw IndexOutOfBoundsException(toIndex = 1)
        List<AnalysisSearch.SearchHit> none = AnalysisSearch.search(snap, "completelynonexistenttokenxyz", Set.of(), 8);
        assertTrue(none.isEmpty());

        // Static-only snapshot (no LLM notes mentioning filenames or tables) must still match filenames, tables, and doors
        AnalyzeModel.AnalysisSnapshot staticOnly = new AnalyzeModel.AnalysisSnapshot(
                snap.manifest(), snap.repos(), List.of(),
                List.of(new AnalyzeModel.StaticDoor("demo", "http", "/v1/invoices", "src/api/Router.java", 14, "POST /v1/invoices")),
                List.of(new AnalyzeModel.StaticTable("demo", "ledger_accounts", "schema.sql", 1, "sql")),
                List.of(),
                snap.staticModules(), snap.staticEdges(), snap.analytics(),
                List.of(), List.of(), null, List.of());

        List<AnalysisSearch.SearchHit> byFile = AnalysisSearch.search(staticOnly, "InvoiceEngine", Set.of(), 5);
        assertFalse(byFile.isEmpty(), "Static snapshot search must match module filenames");
        List<AnalysisSearch.SearchHit> byTable = AnalysisSearch.search(staticOnly, "ledger_accounts", Set.of(), 5);
        assertFalse(byTable.isEmpty(), "Static snapshot search must match SQL/ORM tables");
        List<AnalysisSearch.SearchHit> byDoor = AnalysisSearch.search(staticOnly, "invoices", Set.of(), 5);
        assertFalse(byDoor.isEmpty(), "Static snapshot search must match entry doors");
    }
}
