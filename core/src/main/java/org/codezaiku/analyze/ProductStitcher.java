package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Incremental {@code $0} Product Stitcher.
 *
 * <p>Combines already-analyzed repositories (e.g. {@code A} analyzed 3 days ago and {@code C} analyzed
 * today) into one unified multi-repo Product {@link AnalyzeModel.AnalysisSnapshot} without re-reading
 * or re-paying for {@code A} or {@code C}. Reuses 100% of their saved LLM/static notes, findings, Q&amp;A,
 * flows, Focus Lenses, doors, tables, ops signals, and git metrics; synthesizes cross-repo contract
 * edges from {@link ProductTopology}; recomputes combined DSM, cross-repo Blast Radius, and cycles;
 * and surfaces any detected missing sibling repositories ({@code E}) directly in the stitched briefing.
 */
public final class ProductStitcher {

    private ProductStitcher() { }

    public record StitchResult(
            AnalyzeModel.WorkspaceConfig workspace,
            AnalyzeModel.AnalysisSnapshot snapshot,
            List<AnalyzeModel.RepoLink> crossRepoLinks,
            List<AnalyzeModel.MissingRepoCandidate> missingRepos
    ) { }

    /**
     * Stitches saved snapshots for {@code memberFingerprints} into a unified Product snapshot at {@code $0}
     * and persists it (with HTML/MD/JSON exports) under {@code ~/.codezaiku/analysis/}.
     */
    public static StitchResult stitchAndSave(
            String productName,
            List<AnalyzeModel.RepoFingerprint> memberFingerprints,
            List<AnalyzeModel.RepoLink> links,
            List<AnalyzeModel.MissingRepoCandidate> missingRepos) throws IOException {

        if (memberFingerprints == null || memberFingerprints.size() < 2) {
            throw new IllegalArgumentException("Stitching requires at least 2 analyzed repositories.");
        }

        List<AnalyzeModel.AnalysisSnapshot> memberSnaps = new ArrayList<>();
        List<AnalyzeModel.RepoFingerprint> validFps = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint fp : memberFingerprints) {
            AnalyzeModel.AnalysisSnapshot snap = loadBestSnapshotForRepo(fp);
            if (snap == null) {
                throw new IllegalArgumentException("No saved snapshot found for repository '" + fp.name()
                        + "'. Analyze it first with: codezaiku analyze " + fp.rootPath());
            }
            memberSnaps.add(snap);
            validFps.add(fp);
        }

        StitchResult built = stitchInMemory(productName, validFps, memberSnaps, links, missingRepos, System.currentTimeMillis());
        AnalysisStore.saveSnapshot(built.workspace(), built.snapshot());
        AnalysisStore.saveExport(built.workspace().workspaceId(), built.snapshot().manifest().snapshotId(),
                "briefing.html", BriefingRenderer.renderHtml(built.snapshot(), null));
        AnalysisStore.saveExport(built.workspace().workspaceId(), built.snapshot().manifest().snapshotId(),
                "briefing.md", BriefingRenderer.renderMarkdown(built.snapshot(), null));
        AnalysisStore.saveExport(built.workspace().workspaceId(), built.snapshot().manifest().snapshotId(),
                "briefing.json", AnalyzeModel.JSON.writeValueAsString(built.snapshot()));
        return built;
    }

    /** Pure in-memory stitcher (used by both live CLI and unit tests). */
    public static StitchResult stitchInMemory(
            String productName,
            List<AnalyzeModel.RepoFingerprint> fps,
            List<AnalyzeModel.AnalysisSnapshot> snaps,
            List<AnalyzeModel.RepoLink> links,
            List<AnalyzeModel.MissingRepoCandidate> missingRepos,
            long nowMs) {

        List<AnalyzeModel.RepoRef> allRepos = new ArrayList<>();
        List<AnalyzeModel.PinnedDep> allDeps = new ArrayList<>();
        List<AnalyzeModel.StaticDoor> allDoors = new ArrayList<>();
        List<AnalyzeModel.StaticTable> allTables = new ArrayList<>();
        List<AnalyzeModel.OpsSignal> allOps = new ArrayList<>();
        List<AnalyzeModel.StaticModule> allModules = new ArrayList<>();
        List<AnalyzeModel.StaticEdge> allEdges = new ArrayList<>();
        List<AnalyzeModel.AnalysisNote> allNotes = new ArrayList<>();
        List<AnalyzeModel.FocusLens> allLenses = new ArrayList<>();
        List<AnalyzeModel.HiddenCoupling> allHidden = new ArrayList<>();
        List<String> allLimits = new ArrayList<>();

        Map<String, String> repoKeyToPrimaryMod = new LinkedHashMap<>();
        Map<String, AnalyzeModel.ComponentMetrics> oldMetricsByQualId = new LinkedHashMap<>();
        Set<String> seenLensSlugs = new LinkedHashSet<>();
        Set<String> seenRepoIds = new LinkedHashSet<>();

        int totalGitCommits = 0;
        boolean anyGit = false;
        int totalSatd = 0;
        int totalFossils = 0;
        String highestDepth = "static";
        String optUsed = "local-only";
        String deepModel = null;
        String fastModel = null;
        double priorCostSum = 0.0;

        for (int i = 0; i < fps.size(); i++) {
            AnalyzeModel.RepoFingerprint fp = fps.get(i);
            AnalyzeModel.AnalysisSnapshot snap = snaps.get(i);
            AnalyzeModel.RepoRef rawRef = findMatchingRepoRef(fp, snap);
            String repoId = uniqueId(rawRef.id(), seenRepoIds);
            AnalyzeModel.RepoRef ref = new AnalyzeModel.RepoRef(
                    repoId, rawRef.name(), rawRef.rootPath(), rawRef.remoteUrl(),
                    rawRef.commitSha(), rawRef.rootCommitSha(), rawRef.cloned());
            allRepos.add(ref);

            if (AnalyzeModel.Depth.parse(snap.manifest().depth()).ordinal() > AnalyzeModel.Depth.parse(highestDepth).ordinal()) {
                highestDepth = snap.manifest().depth();
                optUsed = snap.manifest().optimize();
                deepModel = snap.manifest().deepModel();
                fastModel = snap.manifest().fastModel();
            }
            priorCostSum += snap.manifest().costUsd();

            String prefix = ref.name() + "/";
            Map<String, String> modIdRemap = new HashMap<>();

            if (snap.staticModules() != null) {
                for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                    if (snap.repos().size() > 1 && m.repoId() != null && !m.repoId().equals(rawRef.id())) continue;
                    String qId = m.id().startsWith(prefix) ? m.id() : prefix + m.id();
                    String qName = m.name().startsWith(prefix) ? m.name() : prefix + m.name();
                    modIdRemap.put(m.id(), qId);
                    modIdRemap.put(m.name(), qId);
                    List<String> qFiles = m.files().stream().map(f -> qualifyFile(repoId, f)).toList();
                    List<String> qTests = m.testFiles().stream().map(f -> qualifyFile(repoId, f)).toList();
                    allModules.add(new AnalyzeModel.StaticModule(qId, qName, repoId, m.kind(), m.outside(), qFiles, qTests, m.lines()));
                    if (!m.outside() && !qName.endsWith("Tests") && !qName.endsWith("Infra & Deployment")) {
                        repoKeyToPrimaryMod.putIfAbsent(fp.repoKey(), qId);
                    }
                }
                if (!repoKeyToPrimaryMod.containsKey(fp.repoKey()) && !modIdRemap.isEmpty()) {
                    repoKeyToPrimaryMod.put(fp.repoKey(), modIdRemap.values().iterator().next());
                }
            }

            if (snap.staticEdges() != null) {
                for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
                    String f = modIdRemap.get(e.from());
                    String t = modIdRemap.get(e.to());
                    if (f != null && t != null && !f.equals(t)) {
                        allEdges.add(new AnalyzeModel.StaticEdge(f, t, e.kind(), e.weight(), e.crossRepo(), e.detail()));
                    }
                }
            }

            if (snap.pinnedDeps() != null) {
                for (AnalyzeModel.PinnedDep d : snap.pinnedDeps()) {
                    allDeps.add(new AnalyzeModel.PinnedDep(repoId, d.name(), d.version(), d.sourceFile(), d.ecosystem()));
                }
            }
            if (snap.doors() != null) {
                for (AnalyzeModel.StaticDoor d : snap.doors()) {
                    allDoors.add(new AnalyzeModel.StaticDoor(repoId, d.kind(), d.name(), d.file(), d.line(), d.detail()));
                }
            }
            if (snap.tables() != null) {
                for (AnalyzeModel.StaticTable t : snap.tables()) {
                    allTables.add(new AnalyzeModel.StaticTable(repoId, t.name(), t.file(), t.line(), t.storeKind()));
                }
            }
            if (snap.opsSignals() != null) {
                for (AnalyzeModel.OpsSignal s : snap.opsSignals()) {
                    allOps.add(new AnalyzeModel.OpsSignal(repoId, s.kind(), s.name(), s.file(), s.line(), s.detail(), s.severity()));
                }
            }

            if (snap.analytics() != null) {
                totalGitCommits += snap.analytics().gitCommitCount();
                if (snap.analytics().gitAvailable()) anyGit = true;
                totalSatd += snap.analytics().satdTotal();
                if (snap.analytics().components() != null) {
                    for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                        String qId = modIdRemap.get(cm.id());
                        if (qId != null) {
                            oldMetricsByQualId.put(qId, cm);
                            totalFossils += cm.satdFossilCount();
                        }
                    }
                }
                if (snap.analytics().hiddenCouplings() != null) {
                    for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                        String a = modIdRemap.get(hc.compA());
                        String b = modIdRemap.get(hc.compB());
                        if (a != null && b != null) {
                            allHidden.add(new AnalyzeModel.HiddenCoupling(
                                    a, b, hc.support(), hc.confidenceAB(), hc.confidenceBA(),
                                    hc.leverage(), hc.hasStaticEdge(), hc.windowDays()));
                        }
                    }
                }
            }

            // Carry forward all per-repo notes (skipping single-repo static brief/band so the stitched product has one clean brief)
            if (snap.notes() != null) {
                for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                    if ("brief".equals(n.type()) || "band".equals(n.type())) continue;
                    ObjectNode body = n.body() == null ? AnalyzeModel.COMPACT_JSON.createObjectNode() : n.body().deepCopy();
                    remapBodyField(body, "name", modIdRemap);
                    remapBodyField(body, "on", modIdRemap);
                    remapBodyField(body, "from", modIdRemap);
                    remapBodyField(body, "to", modIdRemap);
                    List<AnalyzeModel.Ground> gs = n.grounds() == null ? List.of() : n.grounds().stream()
                            .map(g -> new AnalyzeModel.Ground(
                                    g.repoId() == null ? repoId : g.repoId(),
                                    qualifyFile(repoId, g.file()),
                                    g.from(), g.to(), g.quote(), g.changeRef(), g.date(),
                                    g.verified(), g.stale()))
                            .toList();
                    allNotes.add(new AnalyzeModel.AnalysisNote(
                            repoId + ":" + n.id(), n.type(), repoId, body, gs, n.sure(), n.how(), n.secondLook()));
                }
            }

            // Carry forward Focus Lenses from member repos
            if (snap.lenses() != null) {
                for (AnalyzeModel.FocusLens l : snap.lenses()) {
                    String slug = seenLensSlugs.add(l.slug()) ? l.slug() : AnalysisStore.slugify(repoId + "-" + l.slug());
                    seenLensSlugs.add(slug);
                    allLenses.add(new AnalyzeModel.FocusLens(
                            slug, l.title() + " (" + ref.name() + ")", l.prompt(), l.presets(), l.fromLens(),
                            l.createdMs(), l.baseSnapshotId(), l.model(), l.costUsd(), l.targetComponents(),
                            l.focusQuestions(), l.summary(), l.findings(), l.recommendations(), l.highlights(),
                            l.citedFiles(), l.stale(), l.staleFiles()));
                }
            }
        }

        // Synthesize cross-repo edges & connection notes from ProductTopology links
        List<AnalyzeModel.RepoLink> effectiveLinks = links == null ? List.of() : links;
        Set<String> seenCrossEdges = new LinkedHashSet<>();
        for (AnalyzeModel.RepoLink lk : effectiveLinks) {
            String fromMod = repoKeyToPrimaryMod.get(lk.fromRepoKey());
            String toMod = repoKeyToPrimaryMod.get(lk.toRepoKey());
            if (fromMod == null || toMod == null || fromMod.equals(toMod)) continue;
            String ek = GraphAnatomy.edgeKey(fromMod, toMod);
            if (!seenCrossEdges.add(ek)) continue;
            String summary = lk.evidence().stream().map(AnalyzeModel.RepoLinkEvidence::detail).findFirst().orElse("cross-repo product link");
            allEdges.add(new AnalyzeModel.StaticEdge(fromMod, toMod, "cross_repo", Math.max(1, lk.evidence().size()), true, summary));

            ObjectNode cb = AnalyzeModel.COMPACT_JSON.createObjectNode();
            cb.put("from", fromMod);
            cb.put("to", toMod);
            cb.put("form", "cross_repo");
            cb.put("passes", summary);
            allNotes.add(new AnalyzeModel.AnalysisNote(
                    "connection:stitch_" + AnalyzeGit.shortSha(ek), "connection", null, cb, List.of(), lk.confidence(), "static+stitch", null));
        }

        // Recompute combined GraphAnatomy across all stitched repos
        List<String> compIds = allModules.stream().filter(m -> !m.outside()).map(AnalyzeModel.StaticModule::id).toList();
        GraphAnatomy.AnatomyResult anatomy = GraphAnatomy.compute(compIds, allEdges);

        // Rebuild ComponentMetrics with unified cross-repo blast radius/cycles while preserving per-repo git metrics
        Map<String, Integer> findingCounts = new HashMap<>();
        for (AnalyzeModel.AnalysisNote n : allNotes) {
            if ("finding".equals(n.type())) {
                String on = n.field("on");
                if (!on.isBlank()) findingCounts.merge(on, 1, Integer::sum);
            }
        }
        List<AnalyzeModel.ComponentMetrics> stitchedMetrics = new ArrayList<>();
        int tfAtRisk = 0;
        int activeBursts = 0;
        for (AnalyzeModel.StaticModule m : allModules) {
            AnalyzeModel.ComponentMetrics old = oldMetricsByQualId.get(m.id());
            int churnCommits = old == null ? 0 : old.churn90dCommits();
            int churnLines = old == null ? 0 : old.churn90dLines();
            int burst = old == null ? 0 : old.activeBurstLen();
            Integer tf = old == null ? null : old.truckFactor();
            if (tf != null && tf == 1) tfAtRisk++;
            if (burst >= GitBehavior.BURST_MIN_LEN) activeBursts++;
            int fc = findingCounts.getOrDefault(m.id(), findingCounts.getOrDefault(m.name(), old == null ? 0 : old.openFindingsCount()));

            stitchedMetrics.add(new AnalyzeModel.ComponentMetrics(
                    m.id(), m.name(), m.repoId(), m.outside(), m.files(), m.testFiles(), m.lines(),
                    anatomy.blastCount().getOrDefault(m.id(), 0),
                    anatomy.blastShare().getOrDefault(m.id(), 0.0),
                    anatomy.outboundReach().getOrDefault(m.id(), 0),
                    old == null ? 0 : old.flowReachCount(),
                    anatomy.fanIn().getOrDefault(m.id(), 0),
                    anatomy.fanOut().getOrDefault(m.id(), 0),
                    anatomy.betweenness().getOrDefault(m.id(), 0.0),
                    anatomy.pageRank().getOrDefault(m.id(), 0.0),
                    null,
                    anatomy.inCycleNodes().contains(m.id()),
                    anatomy.linkOverloadNodes().contains(m.id()),
                    churnCommits, churnLines, burst, tf,
                    old == null ? null : old.ownershipEntropy90d(),
                    old == null ? null : old.topAuthorDoaShare(),
                    old == null ? "stable_low" : old.hotspotQuadrant(),
                    fc, old == null ? 0 : old.agingFindingsCount(),
                    old == null ? Map.of() : old.satdBuckets(),
                    old == null ? 0 : old.satdFossilCount()
            ));
        }

        // Surface any active missing sibling repositories transparently in notes & limits
        List<AnalyzeModel.MissingRepoCandidate> activeMissing = missingRepos == null ? List.of()
                : missingRepos.stream().filter(m -> !m.ignored()).toList();
        for (int i = 0; i < activeMissing.size(); i++) {
            AnalyzeModel.MissingRepoCandidate m = activeMissing.get(i);
            String hint = m.localPathCandidate() != null ? " (local folder found: " + m.localPathCandidate() + ")"
                    : (m.remoteUrlCandidate() != null ? " (remote: " + m.remoteUrlCandidate() + ")" : "");
            allLimits.add("Missing sibling repository '" + m.name() + "' [" + m.confidence() + "] referenced by "
                    + String.join(", ", m.referencedBy()) + hint);
            ObjectNode fb = AnalyzeModel.COMPACT_JSON.createObjectNode();
            fb.put("severity", "medium");
            fb.put("on", productName);
            fb.put("says", "Unanalyzed product repository '" + m.name() + "' referenced by " + String.join(", ", m.referencedBy()));
            fb.put("because", String.join("; ", m.reasons().subList(0, Math.min(3, m.reasons().size()))) + hint);
            allNotes.add(new AnalyzeModel.AnalysisNote(
                    "finding:missing_" + (i + 1), "finding", null, fb, List.of(), m.confidence(), "static+topology", null));
        }

        String wsName = (productName != null && !productName.isBlank()) ? productName
                : allRepos.get(0).name() + " + " + (allRepos.size() - 1) + " more";
        String wsId = AnalysisStore.workspaceIdFor(allRepos);
        String snapId = AnalysisStore.newSnapshotId(nowMs);

        int totalLoc = allModules.stream().mapToInt(AnalyzeModel.StaticModule::lines).sum();
        ObjectNode briefBody = AnalyzeModel.COMPACT_JSON.createObjectNode();
        briefBody.put("text", String.format(Locale.ROOT,
                "Stitched Product '%s' combining %d previously analyzed repositories (%d modules, %,d LOC, %d cross-repo link(s), %.1f%% combined DSM, %d cycle(s)%s) at $0 incremental cost.",
                wsName, allRepos.size(), allModules.size(), totalLoc, anatomy.crossRepoEdgeCount(),
                anatomy.dsmPropagationCost() * 100.0, anatomy.cycleCount(),
                activeMissing.isEmpty() ? "" : ", " + activeMissing.size() + " missing sibling repo(s) detected"));
        allNotes.add(0, new AnalyzeModel.AnalysisNote("brief:stitch", "brief", null, briefBody, List.of(), "high", "static+stitch", null));

        ObjectNode bandBody = AnalyzeModel.COMPACT_JSON.createObjectNode();
        bandBody.put("text", wsName + " · " + allRepos.size() + " repos stitched · " + allModules.size() + " modules · "
                + anatomy.crossRepoEdgeCount() + " cross-repo edges");
        allNotes.add(1, new AnalyzeModel.AnalysisNote("band:stitch", "band", null, bandBody, List.of(), "high", "static+stitch", null));

        allLimits.add(String.format(Locale.ROOT,
                "Stitched at $0 from existing repository snapshots (prior combined read cost: $%.2f). Run `codezaiku analyze --focus \"<topic>\"` on this product to layer a cross-repo Focus Lens.",
                priorCostSum));

        int hiddenNoStatic = (int) allHidden.stream().filter(c -> !c.hasStaticEdge()).count();
        AnalyzeModel.ProductAnalytics analytics = new AnalyzeModel.ProductAnalytics(
                anatomy.dsmPropagationCost(),
                anatomy.cycleCount(),
                anatomy.cycles(),
                anatomy.crossRepoEdgeCount(),
                tfAtRisk,
                hiddenNoStatic,
                activeBursts,
                null, "insufficient_data", null,
                null, null, null,
                totalSatd, totalSatd == 0 ? 0.0 : GraphAnatomy.round6((double) totalFossils / totalSatd),
                List.of(),
                stitchedMetrics,
                allHidden,
                totalGitCommits,
                anyGit,
                anatomy.betweennessMode()
        );

        int findingCount = (int) allNotes.stream().filter(n -> "finding".equals(n.type())).count();
        List<String> lensSlugs = allLenses.stream().map(AnalyzeModel.FocusLens::slug).toList();
        AnalyzeModel.SnapshotManifest manifest = new AnalyzeModel.SnapshotManifest(
                snapId, wsId, wsName, nowMs,
                highestDepth, optUsed, deepModel, fastModel,
                0.0, 1L, allRepos, allNotes.size(), findingCount, lensSlugs, AnalyzeModel.PROMPT_VERSION);

        AnalyzeModel.AnalysisSnapshot stitchedSnap = new AnalyzeModel.AnalysisSnapshot(
                manifest, allRepos, allDeps, allDoors, allTables, allOps,
                allModules, allEdges, analytics, allNotes, allLenses, null, allLimits);
        AnalyzeModel.WorkspaceConfig ws = new AnalyzeModel.WorkspaceConfig(
                wsId, wsName, allRepos, List.of(), snapId, nowMs);

        return new StitchResult(ws, stitchedSnap, effectiveLinks, activeMissing);
    }

    private static AnalyzeModel.AnalysisSnapshot loadBestSnapshotForRepo(AnalyzeModel.RepoFingerprint fp) {
        if (fp.workspaceId() != null && !fp.workspaceId().isBlank() && fp.snapshotId() != null && !fp.snapshotId().isBlank()) {
            AnalyzeModel.AnalysisSnapshot direct = AnalysisStore.loadSnapshot(fp.workspaceId(), fp.snapshotId());
            if (direct != null) return direct;
        }
        if (fp.rootPath() != null && !fp.rootPath().isBlank()) {
            AnalyzeModel.WorkspaceConfig ws = AnalysisStore.findForProjectPathOnly(fp.rootPath());
            if (ws != null && ws.latestSnapshotId() != null) {
                return AnalysisStore.loadSnapshot(ws.workspaceId(), ws.latestSnapshotId());
            }
        }
        return null;
    }

    private static AnalyzeModel.RepoRef findMatchingRepoRef(AnalyzeModel.RepoFingerprint fp, AnalyzeModel.AnalysisSnapshot snap) {
        if (snap.repos() != null) {
            for (AnalyzeModel.RepoRef r : snap.repos()) {
                if (ProductTopology.repoKeyFor(r).equals(fp.repoKey()) || r.name().equalsIgnoreCase(fp.name())) return r;
            }
            if (!snap.repos().isEmpty()) return snap.repos().get(0);
        }
        return new AnalyzeModel.RepoRef(fp.repoId(), fp.name(), fp.rootPath(), fp.remoteUrl(), fp.headCommitSha(), fp.rootCommitSha(), false);
    }

    private static String uniqueId(String base, Set<String> seen) {
        String id = base == null || base.isBlank() ? "repo" : base;
        if (seen.add(id)) return id;
        int n = 2;
        while (!seen.add(id + "-" + n)) n++;
        return id + "-" + n;
    }

    private static String qualifyFile(String repoId, String f) {
        if (f == null || f.isBlank()) return f;
        return f.contains(":") ? f : repoId + ":" + f;
    }

    private static void remapBodyField(ObjectNode body, String field, Map<String, String> map) {
        if (body.has(field) && body.get(field).isTextual()) {
            String cur = body.get(field).asText("");
            String mapped = map.get(cur);
            if (mapped != null) body.put(field, mapped);
        }
    }
}
