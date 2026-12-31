package org.codezaiku.analyze;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Incremental catch-up runner for {@code codezaiku analyze --catch-up}.
 *
 * <p>Checks {@link AnalyzeGit#freshness} across every repository in the saved workspace:
 * <ul>
 *   <li>If nothing changed (0 commits behind, clean tree) and not forced, returns immediately at {@code $0}.</li>
 *   <li>Otherwise, recomputes deterministic Phase-1 static + git analytics fresh across the workspace,
 *       identifies ONLY the modules whose files changed since the previous snapshot, preserves untouched
 *       component notes from the previous snapshot at {@code $0}, re-reads only changed modules with the
 *       configured {@link ModelRouter} (when depth is not {@code static}), computes {@link SnapshotDiff},
 *       carries forward saved Focus Lenses with accurate {@code stale}/{@code staleFiles} flags, and saves
 *       the new immutable snapshot.</li>
 * </ul>
 */
public final class CatchUpRunner {

    private CatchUpRunner() { }

    public record CatchUpResult(
            boolean upToDate,
            AnalyzeModel.AnalysisSnapshot snapshot,
            Set<String> changedFiles,
            Set<String> changedModules,
            List<String> staleLenses
    ) { }

    public static CatchUpResult catchUp(
            AnalyzeModel.WorkspaceConfig workspace,
            AnalyzeModel.AnalysisSnapshot previous,
            AnalyzeModel.Depth depth,
            AnalyzeModel.Optimize optimize,
            ModelRouter router,
            boolean force,
            boolean persist,
            Consumer<String> progress) throws IOException {

        Consumer<String> logOut = progress != null ? progress : s -> { };
        long t0 = System.currentTimeMillis();

        // 1. Check git freshness across all workspace repos
        Set<String> allChangedFiles = new LinkedHashSet<>();
        Map<String, Path> repoRoots = new LinkedHashMap<>();
        boolean anyChanged = false;

        for (AnalyzeModel.RepoRef r : previous.repos()) {
            Path root = Path.of(r.rootPath()).toAbsolutePath().normalize();
            if (r.cloned() && r.remoteUrl() != null && AnalyzeGit.isGitUrl(r.remoteUrl())) {
                try {
                    root = AnalyzeGit.cloneOrFetch(r.remoteUrl());
                } catch (IOException ignored) { }
            }
            repoRoots.put(r.id(), root);
            AnalyzeGit.Freshness fr = AnalyzeGit.freshness(root, r.commitSha());
            if (!fr.current()) {
                anyChanged = true;
                for (String f : fr.allTouched()) {
                    allChangedFiles.add(r.id() + ":" + f);
                    allChangedFiles.add(f);
                }
            }
        }

        if (!anyChanged && !force) {
            logOut.accept("Analysis is already up to date with HEAD.");
            return new CatchUpResult(true, previous, Set.of(), Set.of(), List.of());
        }

        // 2. Refresh deterministic Phase-1 scan, static graph, and git behavioral history
        logOut.accept("Refreshing static graph and git metrics across " + repoRoots.size() + " repo(s)...");
        List<RepoScanner.ScanOutput> scans = new ArrayList<>();
        List<AnalyzeModel.GitCommitEvent> allGitEvents = new ArrayList<>();
        List<String> excludes = workspace.excludes() == null ? List.of() : workspace.excludes();

        boolean multiRepo = previous.repos().size() > 1;
        for (AnalyzeModel.RepoRef r : previous.repos()) {
            Path root = repoRoots.get(r.id());
            RepoScanner.ScanOutput so = RepoScanner.scanRepo(root, r.id(), r.name(), r.remoteUrl(), r.cloned(), excludes, true);
            scans.add(so);
            List<AnalyzeModel.GitCommitEvent> evs = AnalyzeGit.readHistory(root, 365);
            if (multiRepo) {
                for (AnalyzeModel.GitCommitEvent ev : evs) {
                    List<String> pref = ev.files().stream().map(f -> r.id() + ":" + f).toList();
                    allGitEvents.add(new AnalyzeModel.GitCommitEvent(
                            ev.commitSha(), ev.commitMs(), ev.authorKey(), ev.revert(), pref, ev.linesAdded(), ev.linesDeleted()));
                }
            } else {
                allGitEvents.addAll(evs);
            }
        }

        long nowMs = System.currentTimeMillis();
        StaticExtractor.StaticResult stat = StaticExtractor.extract(scans, true, nowMs);
        List<AnalyzeModel.AnalysisSnapshot> history = AnalysisStore.loadAllSnapshots(workspace.workspaceId());
        String newSnapId = AnalysisStore.newSnapshotId(nowMs);
        long staticDurSecs = Math.max(1L, (System.currentTimeMillis() - t0) / 1000L);

        AnalyzeModel.AnalysisSnapshot freshStatic = StaticExtractor.buildStaticSnapshot(
                workspace.workspaceId(), workspace.name(), newSnapId,
                scans, stat, allGitEvents, previous, history, nowMs, staticDurSecs);

        // 3. Determine which modules actually changed
        Set<String> changedModIds = new LinkedHashSet<>();
        Set<String> changedModNames = new LinkedHashSet<>();
        for (AnalyzeModel.StaticModule m : freshStatic.staticModules()) {
            if (m.outside()) continue;
            boolean touched = false;
            for (String f : m.files()) {
                if (matchesAnyChanged(f, allChangedFiles)) { touched = true; break; }
            }
            if (!touched) {
                for (String tf : m.testFiles()) {
                    if (matchesAnyChanged(tf, allChangedFiles)) { touched = true; break; }
                }
            }
            if (touched) {
                changedModIds.add(m.id());
                changedModNames.add(m.name());
            }
        }
        // Also detect newly added modules not present in previous snapshot
        Set<String> prevModIds = new LinkedHashSet<>();
        if (previous.staticModules() != null) {
            for (AnalyzeModel.StaticModule pm : previous.staticModules()) prevModIds.add(pm.id());
        }
        for (AnalyzeModel.StaticModule m : freshStatic.staticModules()) {
            if (!m.outside() && !prevModIds.contains(m.id())) {
                changedModIds.add(m.id());
                changedModNames.add(m.name());
            }
        }

        // 4. Preserve unchanged LLM notes from previous snapshot at $0, then re-read ONLY changed modules
        AnalyzeModel.AnalysisSnapshot updated = freshStatic;
        if (depth != AnalyzeModel.Depth.STATIC && router != null && !changedModIds.isEmpty()) {
            logOut.accept("Incrementally re-reading " + changedModNames.size() + " changed module(s): " + changedModNames);
            AnalysisReader.ReadOptions opts = new AnalysisReader.ReadOptions(
                    depth, optimize, newSnapId, false, changedModIds, progress);
            updated = AnalysisReader.enrich(freshStatic, repoRoots, scans, router, opts);
        }

        List<AnalyzeModel.AnalysisNote> carriedNotes = carryForwardUntouchedNotes(
                previous.notes(), updated.notes(), changedModNames, allChangedFiles);
        AnalyzeModel.ProductAnalytics refreshedAnalytics = AnalysisReader.updateFindingCounts(updated.analytics(), carriedNotes);

        // 5. Carry forward saved Focus Lenses and mark staleness accurately
        List<AnalyzeModel.FocusLens> carriedLenses = new ArrayList<>();
        List<String> staleLenses = new ArrayList<>();
        if (previous.lenses() != null) {
            for (AnalyzeModel.FocusLens lens : previous.lenses()) {
                List<String> touchedFiles = new ArrayList<>();
                if (lens.citedFiles() != null) {
                    for (String cf : lens.citedFiles()) {
                        if (matchesAnyChanged(cf, allChangedFiles)) touchedFiles.add(cf);
                    }
                }
                boolean touchedTarget = false;
                if (lens.targetComponents() != null) {
                    for (String tc : lens.targetComponents()) {
                        if (changedModNames.contains(tc)) { touchedTarget = true; break; }
                    }
                }
                boolean isStale = !touchedFiles.isEmpty() || touchedTarget;
                if (isStale) staleLenses.add(lens.slug());
                carriedLenses.add(lens.withStaleness(isStale, touchedFiles));
            }
        }

        // 6. Compute SnapshotDiff between previous and updated
        AnalyzeModel.SnapshotManifest m = updated.manifest();
        int findingCount = (int) carriedNotes.stream().filter(n -> "finding".equals(n.type())).count();
        List<String> lensSlugs = carriedLenses.stream().map(AnalyzeModel.FocusLens::slug).toList();
        AnalyzeModel.SnapshotManifest finalManifest = new AnalyzeModel.SnapshotManifest(
                m.snapshotId(), m.workspaceId(), m.workspaceName(), m.createdMs(),
                m.depth(), m.optimize(), m.deepModel(), m.fastModel(),
                m.costUsd(), m.durationSecs(), m.repos(),
                carriedNotes.size(), findingCount, lensSlugs, m.promptVersion());

        AnalyzeModel.AnalysisSnapshot preDiff = new AnalyzeModel.AnalysisSnapshot(
                finalManifest, updated.repos(), updated.pinnedDeps(), updated.doors(),
                updated.tables(), updated.opsSignals(), updated.staticModules(), updated.staticEdges(),
                refreshedAnalytics, carriedNotes, carriedLenses, null, updated.limits());

        AnalyzeModel.SnapshotDiffData diff = SnapshotDiff.compare(previous, preDiff, allChangedFiles);

        AnalyzeModel.AnalysisSnapshot finalSnap = new AnalyzeModel.AnalysisSnapshot(
                finalManifest, preDiff.repos(), preDiff.pinnedDeps(), preDiff.doors(),
                preDiff.tables(), preDiff.opsSignals(), preDiff.staticModules(), preDiff.staticEdges(),
                preDiff.analytics(), preDiff.notes(), preDiff.lenses(), diff, preDiff.limits());

        if (persist) {
            AnalysisStore.saveSnapshot(workspace, finalSnap);
        }
        return new CatchUpResult(false, finalSnap, allChangedFiles, changedModNames, staleLenses);
    }

    /** Preserves prior LLM notes for untouched modules/files while letting refreshed notes win for changed modules. */
    static List<AnalyzeModel.AnalysisNote> carryForwardUntouchedNotes(
            List<AnalyzeModel.AnalysisNote> previousNotes,
            List<AnalyzeModel.AnalysisNote> freshNotes,
            Set<String> changedModNames,
            Set<String> changedFiles) {

        List<AnalyzeModel.AnalysisNote> out = new ArrayList<>();
        Set<String> presentIds = new LinkedHashSet<>();
        Map<String, AnalyzeModel.AnalysisNote> freshByKey = new LinkedHashMap<>();

        if (freshNotes != null) {
            for (AnalyzeModel.AnalysisNote n : freshNotes) {
                out.add(n);
                presentIds.add(n.id());
                if ("component".equals(n.type())) freshByKey.put("component:" + n.field("name"), n);
            }
        }
        if (previousNotes == null) return out;

        boolean hasFreshLlmBrief = out.stream().anyMatch(n -> "brief".equals(n.type()) && "llm".equals(n.how()));
        boolean hasFreshLlmStory = out.stream().anyMatch(n -> "story".equals(n.type()) && "llm".equals(n.how()));
        boolean hasFreshFlow = out.stream().anyMatch(n -> "flow".equals(n.type()));

        for (AnalyzeModel.AnalysisNote prev : previousNotes) {
            if (!"llm".equals(prev.how()) && !"static+llm".equals(prev.how())) continue;
            if (presentIds.contains(prev.id())) continue;

            // Carry forward enriched prose on unchanged component notes
            if ("component".equals(prev.type())) {
                String cname = prev.field("name");
                if (!changedModNames.contains(cname) && freshByKey.containsKey("component:" + cname)) {
                    AnalyzeModel.AnalysisNote freshComp = freshByKey.get("component:" + cname);
                    int idx = out.indexOf(freshComp);
                    if (idx >= 0) {
                        var mergedBody = freshComp.body().deepCopy();
                        for (String field : List.of("kind", "plain", "for", "how")) {
                            if (!prev.field(field).isBlank()) mergedBody.put(field, prev.field(field));
                        }
                        out.set(idx, new AnalyzeModel.AnalysisNote(
                                freshComp.id(), freshComp.type(), freshComp.repoId(), mergedBody,
                                freshComp.grounds(), "high", "static+llm", null));
                    }
                }
                continue;
            }

            if ("brief".equals(prev.type()) && hasFreshLlmBrief) continue;
            if ("story".equals(prev.type()) && hasFreshLlmStory) continue;
            if (Set.of("flow", "stage", "card", "ask").contains(prev.type()) && hasFreshFlow) continue;

            // Skip previous notes anchored directly to a changed module or changed file
            String on = prev.field("on");
            if (!on.isBlank() && changedModNames.contains(on)) continue;

            boolean groundTouched = false;
            if (prev.grounds() != null) {
                for (AnalyzeModel.Ground g : prev.grounds()) {
                    if (g.file() != null && matchesAnyChanged(g.file(), changedFiles)) {
                        groundTouched = true;
                        break;
                    }
                }
            }
            if (groundTouched) continue;

            out.add(prev);
            presentIds.add(prev.id());
        }
        // If we carried forward an LLM brief/story, drop duplicate static-only brief/story
        boolean hasLlmBrief = out.stream().anyMatch(n -> "brief".equals(n.type()) && "llm".equals(n.how()));
        boolean hasLlmStory = out.stream().anyMatch(n -> "story".equals(n.type()) && "llm".equals(n.how()));
        if (hasLlmBrief || hasLlmStory) {
            out.removeIf(n -> (hasLlmBrief && "brief".equals(n.type()) && !"llm".equals(n.how()))
                    || (hasLlmStory && "story".equals(n.type()) && !"llm".equals(n.how())));
        }
        return out;
    }

    private static boolean matchesAnyChanged(String path, Set<String> changed) {
        if (path == null || path.isBlank() || changed == null || changed.isEmpty()) return false;
        if (changed.contains(path)) return true;
        int colon = path.indexOf(':');
        if (colon > 0 && changed.contains(path.substring(colon + 1))) return true;
        return false;
    }
}
