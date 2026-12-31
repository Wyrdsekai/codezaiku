package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.SavedModels;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CLI entrypoint for {@code codezaiku analyze} and its subcommands ({@code status}, {@code diff},
 * {@code serve}, {@code export}, {@code lens}, {@code ask}).
 *
 * <p>Always runs the deterministic {@code $0} scan and preflight estimator before making any model call,
 * giving the user full visibility into repo size, shard counts, model routing, and estimated cost/time —
 * plus interactive controls to add/drop repos, exclude noisy directories, change depth or optimization
 * profile, add a Focus Lens, set a {@code --max-usd} ceiling, or abort at {@code $0}.
 */
public final class AnalyzeCli {

    private AnalyzeCli() { }

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    public static int run(String[] args) {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        boolean interactive = System.console() != null;
        return run(args, in, System.out, System.err, interactive, null);
    }

    /** Testable entrypoint allowing injected I/O and optional test {@link ModelRouter}. */
    public static int run(
            String[] args,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            boolean interactive,
            ModelRouter overrideRouter) {
        return run(args, in, out, err, interactive, overrideRouter, null);
    }

    /** Entrypoint that can also share an active session {@link Ceiling} (e.g., from {@code ChatRepl}). */
    public static int run(
            String[] args,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            boolean interactive,
            ModelRouter overrideRouter,
            Ceiling sharedCeiling) {

        if (args.length > 0 && (args[0].equals("--help") || args[0].equals("-h") || args[0].equals("help"))) {
            out.println(usageText());
            return 0;
        }

        String sub = args.length > 0 ? args[0] : "";
        try {
            return switch (sub) {
                case "status" -> cmdStatus(slice(args, 1), out, err);
                case "diff" -> cmdDiff(slice(args, 1), out, err);
                case "export" -> cmdExport(slice(args, 1), out, err);
                case "lens", "lenses" -> cmdLenses(slice(args, 1), out, err);
                case "ask", "query" -> cmdAsk(slice(args, 1), out, err);
                case "serve", "ui" -> cmdServe(slice(args, 1), out, err);
                case "products", "product", "topology" -> cmdProducts(slice(args, 1), out, err);
                case "stitch" -> cmdStitch(slice(args, 1), out, err);
                case "spec", "rebuild-spec" -> cmdSpec(slice(args, 1), in, out, err, interactive, overrideRouter, sharedCeiling);
                case "build", "build-spec" -> cmdBuild(slice(args, 1), out, err);
                default -> cmdAnalyze(args, in, out, err, interactive, overrideRouter, sharedCeiling);
            };
        } catch (IllegalArgumentException e) {
            err.println("analyze: " + e.getMessage());
            return 2;
        } catch (Exception e) {
            String msg = e.getMessage();
            err.println("analyze: " + (msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg));
            return 1;
        }
    }

    // ── Primary `codezaiku analyze [path_or_url...]` ─────────────────────────

    private static int cmdAnalyze(
            String[] args,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            boolean interactive,
            ModelRouter overrideRouter,
            Ceiling sharedCeiling) throws IOException {

        List<String> targets = new ArrayList<>();
        List<String> excludes = new ArrayList<>();
        AnalyzeModel.Depth depth = AnalyzeModel.Depth.STANDARD;
        AnalyzeModel.Optimize optimize = AnalyzeModel.Optimize.BALANCED;
        String deepModel = null;
        String fastModel = null;
        String focus = null;
        String lensName = null;
        String fromLens = null;
        Double maxUsd = null;
        String outFile = null;
        String format = "html";
        boolean exportContext = false;
        boolean catchUp = false;
        boolean fresh = false;
        boolean resume = false;
        boolean yes = false;
        boolean dryRun = false;
        boolean jsonOut = false;
        String skill = null;
        boolean autoSkills = true;
        int parallel = 1;
        boolean verifyAgent = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--depth" -> depth = AnalyzeModel.Depth.parse(nextArg(args, ++i, "--depth"));
                case "--optimize" -> optimize = AnalyzeModel.Optimize.parse(nextArg(args, ++i, "--optimize"));
                case "--model" -> deepModel = nextArg(args, ++i, "--model");
                case "--fast-model" -> fastModel = nextArg(args, ++i, "--fast-model");
                case "--focus" -> focus = nextArg(args, ++i, "--focus");
                case "--lens-name", "--lens" -> lensName = nextArg(args, ++i, a);
                case "--from-lens" -> fromLens = nextArg(args, ++i, "--from-lens");
                case "--max-usd" -> maxUsd = parsePositiveDouble(nextArg(args, ++i, "--max-usd"), "--max-usd");
                case "--exclude" -> excludes.add(nextArg(args, ++i, "--exclude"));
                case "--out", "-o" -> outFile = nextArg(args, ++i, a);
                case "--format" -> format = nextArg(args, ++i, "--format").toLowerCase(Locale.ROOT);
                case "--export-context" -> exportContext = true;
                case "--catch-up" -> catchUp = true;
                case "--fresh", "--force" -> fresh = true;
                case "--resume" -> resume = true;
                case "--yes", "-y" -> yes = true;
                case "--dry-run" -> dryRun = true;
                case "--json" -> jsonOut = true;
                case "--skill" -> skill = nextArg(args, ++i, "--skill");
                case "--no-auto-skills" -> autoSkills = false;
                case "--parallel" -> {
                    parallel = Integer.parseInt(nextArg(args, ++i, "--parallel").strip());
                    if (parallel < 1 || parallel > 4) throw new IllegalArgumentException("--parallel must be between 1 and 4");
                }
                case "--verify-agent" -> verifyAgent = true;
                default -> {
                    if (a.startsWith("-")) throw new IllegalArgumentException("Unknown option: " + a);
                    targets.add(a);
                }
            }
        }
        if (targets.isEmpty()) targets.add(".");

        // Fast-path: Focus Lens on an existing Base snapshot (reuses Base at $0 — single OR multi-repo workspaces)
        if (focus != null && !fresh && !catchUp) {
            AnalyzeModel.WorkspaceConfig existingWs = findExistingWorkspaceForTargets(targets);
            if (existingWs != null && existingWs.latestSnapshotId() != null) {
                AnalyzeModel.AnalysisSnapshot baseSnap = AnalysisStore.loadSnapshot(existingWs.workspaceId(), existingWs.latestSnapshotId());
                if (baseSnap != null) {
                    return runFocusLensOnExisting(baseSnap, focus, lensName, fromLens, optimize, deepModel, fastModel,
                            maxUsd, sharedCeiling, outFile, format, yes, dryRun, jsonOut, interactive, in, out, err, overrideRouter);
                }
            }
        }

        // Fast-path: Incremental --catch-up on existing workspace (single OR multi-repo)
        if (catchUp) {
            AnalyzeModel.WorkspaceConfig existingWs = findExistingWorkspaceForTargets(targets);
            if (existingWs != null && existingWs.latestSnapshotId() != null) {
                AnalyzeModel.AnalysisSnapshot prev = AnalysisStore.loadSnapshot(existingWs.workspaceId(), existingWs.latestSnapshotId());
                if (prev != null) {
                    return runCatchUp(existingWs, prev, depth, optimize, deepModel, fastModel, maxUsd, sharedCeiling,
                            outFile, format, exportContext, yes, dryRun, jsonOut, interactive, in, out, err, overrideRouter);
                }
            }
            err.println("analyze: no saved analysis found for " + AnalyzeGit.sanitizeUrl(targets.get(0)) + " — running a full analysis instead.");
        }

        // 1. Resolve all target paths & remote git URLs
        List<ResolvedTarget> resolved = new ArrayList<>();
        for (String t : targets) {
            resolved.add(resolveTarget(t, err));
        }

        // 2. Deterministic $0 scan + related repo discovery + preflight loop
        Map<String, SavedModels.Entry> savedPool = SavedModels.all();
        List<RepoScanner.ScanOutput> scans;
        List<AnalyzeModel.GitCommitEvent> allGitEvents;
        Map<String, List<AnalyzeModel.GitCommitEvent>> gitEventsByRepo;
        StaticExtractor.StaticResult stat;
        AnalyzeModel.AnalysisSnapshot staticSnap;
        PreflightEstimator.PreflightPlan plan;

        while (true) {
            long t0 = System.currentTimeMillis();
            scans = new ArrayList<>();
            allGitEvents = new ArrayList<>();
            gitEventsByRepo = new LinkedHashMap<>();
            boolean multi = resolved.size() > 1;
            Set<String> seenIds = new LinkedHashSet<>();

            for (ResolvedTarget rt : resolved) {
                String baseId = AnalysisStore.slugify(rt.name());
                String repoId = baseId;
                int n = 2;
                while (!seenIds.add(repoId)) repoId = baseId + "-" + n++;
                RepoScanner.ScanOutput so = RepoScanner.scanRepo(
                        rt.root(), repoId, rt.name(), rt.remoteUrl(), rt.cloned(), excludes, true);
                scans.add(so);
                List<AnalyzeModel.GitCommitEvent> evs = AnalyzeGit.readHistory(rt.root(), 365);
                gitEventsByRepo.put(repoId, evs);
                if (multi) {
                    final String rid = repoId;
                    for (AnalyzeModel.GitCommitEvent ev : evs) {
                        List<String> pref = ev.files().stream().map(f -> rid + ":" + f).toList();
                        allGitEvents.add(new AnalyzeModel.GitCommitEvent(
                                ev.commitSha(), ev.commitMs(), ev.authorKey(), ev.revert(), pref, ev.linesAdded(), ev.linesDeleted()));
                    }
                } else {
                    allGitEvents.addAll(evs);
                }
            }

            // Interactive discovery of related sibling repos referenced in manifests/compose
            if (interactive && !yes && !dryRun && !jsonOut) {
                List<AnalyzeModel.DiscoveredRepo> novel = collectNovelRelatedRepos(scans, resolved);
                if (!novel.isEmpty()) {
                    err.println("\nDiscovered related local repository reference(s):");
                    for (int i = 0; i < novel.size(); i++) {
                        AnalyzeModel.DiscoveredRepo dr = novel.get(i);
                        err.printf(Locale.ROOT, "  [%d] %s (%s) — %s%n", i + 1, dr.name(), dr.path(), dr.reason());
                    }
                    err.print("Include any related repo(s)? Enter numbers (e.g. 1,2), 'all', or Enter to skip: ");
                    err.flush();
                    String ans = in.readLine();
                    if (ans != null && !ans.isBlank()) {
                        String trimmed = ans.strip().toLowerCase(Locale.ROOT);
                        boolean added = false;
                        if (trimmed.equals("all") || trimmed.equals("a")) {
                            for (AnalyzeModel.DiscoveredRepo dr : novel) {
                                resolved.add(resolveTarget(dr.path(), err));
                                added = true;
                            }
                        } else {
                            for (String tok : trimmed.split("[,\\s]+")) {
                                try {
                                    int idx = Integer.parseInt(tok) - 1;
                                    if (idx >= 0 && idx < novel.size()) {
                                        resolved.add(resolveTarget(novel.get(idx).path(), err));
                                        added = true;
                                    }
                                } catch (NumberFormatException ignored) { }
                            }
                        }
                        if (added) continue; // re-scan with the newly added repo(s)
                    }
                }
            }

            long nowMs = System.currentTimeMillis();
            stat = StaticExtractor.extract(scans, true, nowMs);
            List<AnalyzeModel.RepoRef> repoRefs = scans.stream().map(RepoScanner.ScanOutput::repo).toList();
            String wsId = AnalysisStore.workspaceIdFor(repoRefs);
            String wsName = repoRefs.size() == 1 ? repoRefs.get(0).name()
                    : repoRefs.get(0).name() + " + " + (repoRefs.size() - 1) + " more";
            List<AnalyzeModel.AnalysisSnapshot> history = AnalysisStore.loadAllSnapshots(wsId);
            AnalyzeModel.AnalysisSnapshot prev = history.isEmpty() ? null : history.get(history.size() - 1);
            String snapId = AnalysisStore.newSnapshotId(nowMs);
            long dur = Math.max(1L, (System.currentTimeMillis() - t0) / 1000L);

            staticSnap = StaticExtractor.buildStaticSnapshot(
                    wsId, wsName, snapId, scans, stat, allGitEvents, prev, history, nowMs, dur);

            PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(
                    savedPool, deepModel, fastModel, optimize);
            List<AnalyzeModel.ScannedFile> allFiles = new ArrayList<>();
            for (RepoScanner.ScanOutput s : scans) allFiles.addAll(s.files());
            int hotspots = staticSnap.analytics() == null ? 0
                    : (int) staticSnap.analytics().components().stream()
                            .filter(c -> "hotspot_high".equals(c.hotspotQuadrant())).count();

            plan = PreflightEstimator.buildPlan(
                    repoRefs, allFiles,
                    staticSnap.staticModules().size(),
                    staticSnap.staticEdges().size(),
                    staticSnap.analytics() == null ? 0 : staticSnap.analytics().cycleCount(),
                    staticSnap.doors().size(),
                    staticSnap.analytics() == null ? 0 : staticSnap.analytics().hiddenCouplingCount(),
                    hotspots,
                    depth, optimize, assign, savedPool);

            // Cross-repo product topology check ($0): surface when passed repos split into separate products,
            // link to previously analyzed repos, or reference missing sibling repos like E.
            List<AnalyzeModel.RepoFingerprint> candidateFps = new ArrayList<>();
            for (RepoScanner.ScanOutput so : scans) {
                candidateFps.add(ProductTopology.extractFingerprint(
                        so, staticSnap, gitEventsByRepo.getOrDefault(so.repo().id(), List.of())));
            }
            AnalyzeModel.TopologyRegistry regBefore = AnalysisStore.loadRegistry();
            Map<String, AnalyzeModel.RepoFingerprint> combinedFps = new LinkedHashMap<>(regBefore.repos() == null ? Map.of() : regBefore.repos());
            for (AnalyzeModel.RepoFingerprint cfp : candidateFps) combinedFps.put(cfp.repoKey(), cfp);
            ProductTopology.TopologyReport preTopo = ProductTopology.analyze(
                    combinedFps.values(), regBefore.overrides(), regBefore.ignoredMissing(), Map.of());
            List<String> topoHints = buildTopologyPreflightHints(candidateFps, regBefore, preTopo);

            // Same-commit repeat guard (same workspace OR another saved checkout/worktree/clone at exact same commit!)
            String repeatWarn = null;
            if (!fresh && depth != AnalyzeModel.Depth.STATIC) {
                repeatWarn = prev != null ? sameCommitRepeatWarning(prev, repoRefs, depth) : null;
                if (repeatWarn == null) {
                    AnalyzeModel.SnapshotManifest crossMatch = AnalysisStore.findMatchingSnapshotByCommit(repoRefs, depth);
                    if (crossMatch != null) {
                        repeatWarn = "Existing snapshot " + crossMatch.snapshotId() + " in workspace '"
                                + crossMatch.workspaceName() + "' (" + crossMatch.workspaceId() + ") already covers this exact commit at depth '"
                                + crossMatch.depth() + "' ($0 to reuse). Use --focus \"<topic>\" on that workspace or pass --force to re-read.";
                    }
                }
            }
            if (repeatWarn != null || !topoHints.isEmpty()) {
                List<String> w = new ArrayList<>(plan.warnings());
                if (repeatWarn != null) w.add(0, repeatWarn);
                w.addAll(topoHints);
                plan = new PreflightEstimator.PreflightPlan(
                        plan.repoCount(), plan.codeFiles(), plan.testFiles(), plan.docFiles(), plan.infraFiles(),
                        plan.excludedFiles(), plan.totalLines(), plan.codeAndDocBytes(), plan.estimatedTokens(),
                        plan.staticModuleCount(), plan.staticEdgeCount(), plan.staticCycleCount(),
                        plan.staticDoorCount(), plan.hiddenCouplingCount(), plan.hotspotCount(),
                        plan.assignment(), plan.selected(), plan.alternatives(), w);
            }

            if (dryRun) {
                if (jsonOut) {
                    out.println(AnalyzeModel.JSON.writeValueAsString(plan));
                } else {
                    out.println(PreflightEstimator.formatTerminalSummary(plan, wsName, focus, maxUsd == null ? 0.0 : maxUsd));
                    out.println("\nDry run complete ($0 spent). Re-run without --dry-run (or add --yes) to proceed.");
                }
                return 0;
            }

            if (depth == AnalyzeModel.Depth.STATIC || yes) {
                break;
            }

            if (!interactive) {
                err.println(PreflightEstimator.formatTerminalSummary(plan, wsName, focus, maxUsd == null ? 0.0 : maxUsd));
                err.println("\nNon-interactive terminal: refusing to spend tokens without --yes.");
                err.println("Re-run with --yes to approve, --depth static for $0 deterministic analysis, or --dry-run to inspect estimates.");
                return 2;
            }

            // Mandatory Interactive $0 Preflight Menu
            err.println(PreflightEstimator.formatTerminalSummary(plan, wsName, focus, maxUsd == null ? 0.0 : maxUsd));
            err.println("\nOptions: [Enter/y] Proceed  [1] static ($0)  [2] quick  [3] standard  [4] deep");
            err.println("         [o] optimize profile  [+] add repo  [e] exclude path  [f] focus  [m] max-usd  [q] cancel ($0)");
            err.print("Choice > ");
            err.flush();
            String choice = in.readLine();
            if (choice == null) return 1;
            String c = choice.strip().toLowerCase(Locale.ROOT);
            if (c.isEmpty() || c.equals("y") || c.equals("yes") || c.equals("go")) {
                break;
            } else if (c.equals("q") || c.equals("quit") || c.equals("n") || c.equals("no") || c.equals("abort")) {
                err.println("Cancelled at preflight ($0 spent).");
                return 0;
            } else if (c.equals("1") || c.equals("static")) {
                depth = AnalyzeModel.Depth.STATIC;
                break;
            } else if (c.equals("2") || c.equals("quick")) {
                depth = AnalyzeModel.Depth.QUICK;
            } else if (c.equals("3") || c.equals("standard")) {
                depth = AnalyzeModel.Depth.STANDARD;
            } else if (c.equals("4") || c.equals("deep")) {
                depth = AnalyzeModel.Depth.DEEP;
            } else if (c.equals("o")) {
                err.print("Optimize profile (local-only | hybrid | cost | balanced | speed | quality): ");
                err.flush();
                String oLine = in.readLine();
                if (oLine != null && !oLine.isBlank()) optimize = AnalyzeModel.Optimize.parse(oLine);
            } else if (c.equals("+")) {
                err.print("Additional local path or git URL: ");
                err.flush();
                String extra = in.readLine();
                if (extra != null && !extra.isBlank()) resolved.add(resolveTarget(extra.strip(), err));
            } else if (c.equals("e")) {
                err.print("Exclude path/glob (e.g. generated/ or vendor/): ");
                err.flush();
                String ex = in.readLine();
                if (ex != null && !ex.isBlank()) excludes.add(ex.strip());
            } else if (c.equals("f")) {
                err.print("Focus prompt or preset (" + String.join(", ", QuestionCatalog.presets().keySet()) + "): ");
                err.flush();
                String fLine = in.readLine();
                if (fLine != null && !fLine.isBlank()) focus = fLine.strip();
            } else if (c.equals("m")) {
                err.print("Spend cap in USD (e.g. 2.50): ");
                err.flush();
                String mLine = in.readLine();
                if (mLine != null && !mLine.isBlank()) maxUsd = parsePositiveDouble(mLine.strip(), "--max-usd");
            }
        }

        // 3. Execute Grounded Analysis (or keep $0 static snapshot)
        Map<String, Path> repoRoots = new LinkedHashMap<>();
        for (AnalyzeModel.RepoRef r : staticSnap.repos()) {
            repoRoots.put(r.id(), Path.of(r.rootPath()));
        }

        final boolean quietProgress = jsonOut;
        AnalyzeModel.AnalysisSnapshot finalSnap = staticSnap;
        ModelRouter router = null;
        Ceiling effectiveCeiling = mergeCeiling(sharedCeiling, maxUsd);
        if (depth != AnalyzeModel.Depth.STATIC) {
            router = overrideRouter != null ? overrideRouter : ModelRouter.live(plan.assignment(), effectiveCeiling, optimize);
            String runId = staticSnap.manifest().snapshotId();
            if (resume) {
                String prevRunId = AnalysisStore.latestRunId(staticSnap.manifest().workspaceId());
                if (prevRunId != null && !prevRunId.isBlank()) {
                    runId = prevRunId;
                    if (!quietProgress) err.println("  Resuming from saved checkpoints in run " + runId + "...");
                }
            }
            AnalysisReader.ReadOptions readOpts = new AnalysisReader.ReadOptions(
                    depth, optimize, runId, resume, Set.of(),
                    msg -> { if (!quietProgress) err.println("  " + msg); });
            finalSnap = AnalysisReader.enrich(staticSnap, repoRoots, scans, router, readOpts);
        }

        // 4. Optional initial Focus Lens layered directly onto the new snapshot
        String createdLensSlug = null;
        if (focus != null && !focus.isBlank()) {
            if (depth == AnalyzeModel.Depth.STATIC) {
                if (!jsonOut) err.println("  note: --focus requires an LLM call; skipped under --depth static. Re-run with --focus once ready.");
            } else {
                if (router == null) router = overrideRouter != null ? overrideRouter : ModelRouter.live(plan.assignment(), effectiveCeiling, optimize);
                AnalyzeModel.FocusLens lens = FocusLensRunner.run(
                        finalSnap, repoRoots, focus, lensName, fromLens, router, false,
                        msg -> { if (!quietProgress) err.println("  " + msg); });
                createdLensSlug = lens.slug();
                List<AnalyzeModel.FocusLens> allLenses = new ArrayList<>(finalSnap.lenses() == null ? List.of() : finalSnap.lenses());
                allLenses.add(lens);
                finalSnap = finalSnap.withLenses(allLenses);
            }
        }

        // 5. Persist immutable snapshot + default exports under ~/.codezaiku/analysis/
        AnalyzeModel.WorkspaceConfig ws = new AnalyzeModel.WorkspaceConfig(
                finalSnap.manifest().workspaceId(),
                finalSnap.manifest().workspaceName(),
                finalSnap.repos(),
                excludes,
                finalSnap.manifest().snapshotId(),
                finalSnap.manifest().createdMs());
        AnalysisStore.saveSnapshot(ws, finalSnap);

        // Register deterministic $0 fingerprints into ~/.codezaiku/analysis/registry.json so future
        // analyses (even days later) automatically discover cross-repo products & missing siblings.
        List<AnalyzeModel.RepoFingerprint> savedFps = new ArrayList<>();
        for (RepoScanner.ScanOutput so : scans) {
            savedFps.add(ProductTopology.extractFingerprint(
                    so, finalSnap, gitEventsByRepo.getOrDefault(so.repo().id(), List.of())));
        }
        AnalysisStore.upsertFingerprints(savedFps);
        ProductTopology.TopologyReport postTopo = AnalysisStore.evaluateTopology();
        List<String> postTopoHints = buildTopologyPreflightHints(savedFps, AnalysisStore.loadRegistry(), postTopo);

        String html = BriefingRenderer.renderHtml(finalSnap, null);
        String md = BriefingRenderer.renderMarkdown(finalSnap, null);
        Path savedHtml = AnalysisStore.saveExport(ws.workspaceId(), finalSnap.manifest().snapshotId(), "briefing.html", html);
        AnalysisStore.saveExport(ws.workspaceId(), finalSnap.manifest().snapshotId(), "briefing.md", md);
        AnalysisStore.saveExport(ws.workspaceId(), finalSnap.manifest().snapshotId(), "briefing.json",
                AnalyzeModel.JSON.writeValueAsString(finalSnap));

        // Optional --out <file>
        if (outFile != null && !outFile.isBlank()) {
            String exportLensSlug = createdLensSlug != null ? createdLensSlug
                    : (lensName != null && !lensName.isBlank() ? AnalysisStore.slugify(lensName) : null);
            String rendered = renderByFormat(finalSnap, format, exportLensSlug);
            AnalysisStore.writeUserExport(Path.of(outFile), rendered);
        }

        // Optional --export-context (writes living ARCHITECTURE.md + AGENTS.md into first repo root)
        if (exportContext && !finalSnap.repos().isEmpty()) {
            Path firstRoot = Path.of(finalSnap.repos().get(0).rootPath());
            AnalysisStore.writeProjectExport(firstRoot, "ARCHITECTURE.md", BriefingRenderer.renderArchitectureDoc(finalSnap));
            AnalysisStore.writeProjectExport(firstRoot, "AGENTS.md", BriefingRenderer.renderAgentsDoc(finalSnap));
        }

        if (jsonOut) {
            out.println(AnalyzeModel.JSON.writeValueAsString(finalSnap.manifest()));
            return 0;
        }

        printCompletionSummary(out, finalSnap, savedHtml, outFile, exportContext);
        if (!postTopoHints.isEmpty()) {
            out.println("\nCross-repo product topology ($0):");
            for (String h : postTopoHints) out.println("  • " + h);
            out.println("  Run `codezaiku analyze products` to inspect all detected products and missing repos.");
        }
        return 0;
    }

    // ── Focus Lens on Existing Base Snapshot ($0 Base Reuse) ─────────────────

    private static int runFocusLensOnExisting(
            AnalyzeModel.AnalysisSnapshot baseSnap,
            String focus,
            String lensName,
            String fromLens,
            AnalyzeModel.Optimize optimize,
            String deepModel,
            String fastModel,
            Double maxUsd,
            Ceiling sharedCeiling,
            String outFile,
            String format,
            boolean yes,
            boolean dryRun,
            boolean jsonOut,
            boolean interactive,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            ModelRouter overrideRouter) throws IOException {

        QuestionCatalog.ResolvedFocus resolved = QuestionCatalog.resolveFocus(focus, lensName);
        Map<String, SavedModels.Entry> pool = SavedModels.all();
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(pool, deepModel, fastModel, optimize);
        List<AnalyzeModel.StaticModule> targets = FocusLensRunner.selectTargetModules(baseSnap, resolved, null);
        long targetLines = targets.stream().mapToLong(AnalyzeModel.StaticModule::lines).sum();
        long estBytes = Math.max(6_000L, targetLines * 42L);
        PreflightEstimator.DepthOption est = PreflightEstimator.estimateFocusLens(estBytes, targets.size(), assign);

        if (dryRun) {
            if (jsonOut) {
                out.println(AnalyzeModel.JSON.writeValueAsString(est));
            } else {
                out.printf(Locale.ROOT, "Focus Lens preflight: \"%s\" (slug: %s)%n", resolved.title(), resolved.slug());
                out.printf(Locale.ROOT, "Reusing Base snapshot %s at $0; inspecting %d targeted component(s): %s%n",
                        baseSnap.manifest().snapshotId(), targets.size(),
                        targets.stream().map(AnalyzeModel.StaticModule::name).toList());
                out.printf(Locale.ROOT, "Model: %s · est. cost $%.2f-$%.2f · est. %.1f-%.1f min%n",
                        assign.deepEntry().model(), est.costLowUsd(), est.costHighUsd(), est.minutesLow(), est.minutesHigh());
            }
            return 0;
        }

        if (!yes && (assign.deepEntry().hosted() || assign.fastEntry().hosted())) {
            if (!interactive) {
                err.println("Non-interactive terminal: refusing paid Focus Lens without --yes (or pass --dry-run / --optimize local-only).");
                return 2;
            }
            err.printf(Locale.ROOT, "%nFocus Lens \"%s\" reusing Base %s ($0 base).%n", resolved.title(), baseSnap.manifest().snapshotId());
            err.printf(Locale.ROOT, "Target components (%d): %s%n", targets.size(),
                    targets.stream().map(AnalyzeModel.StaticModule::name).toList());
            err.printf(Locale.ROOT, "Model: %s · est. $%.2f-$%.2f · est. %.1f-%.1f min%n",
                    assign.deepEntry().model(), est.costLowUsd(), est.costHighUsd(), est.minutesLow(), est.minutesHigh());
            err.print("Proceed? [Y/n] > ");
            err.flush();
            String ans = in.readLine();
            if (ans == null || ans.strip().equalsIgnoreCase("n") || ans.strip().equalsIgnoreCase("no") || ans.strip().equalsIgnoreCase("q")) {
                err.println("Cancelled ($0 spent).");
                return 0;
            }
        }

        Map<String, Path> repoRoots = new LinkedHashMap<>();
        for (AnalyzeModel.RepoRef r : baseSnap.repos()) repoRoots.put(r.id(), Path.of(r.rootPath()));

        ModelRouter router = overrideRouter != null ? overrideRouter : ModelRouter.live(assign, mergeCeiling(sharedCeiling, maxUsd), optimize);
        AnalyzeModel.FocusLens lens = FocusLensRunner.run(
                baseSnap, repoRoots, focus, lensName, fromLens, router, true,
                msg -> { if (!jsonOut) err.println("  " + msg); });

        AnalyzeModel.AnalysisSnapshot updated = AnalysisStore.loadSnapshot(
                baseSnap.manifest().workspaceId(), baseSnap.manifest().snapshotId());
        if (updated == null) updated = baseSnap.withLenses(List.of(lens));

        Path savedHtml = AnalysisStore.saveExport(
                updated.manifest().workspaceId(), updated.manifest().snapshotId(),
                "briefing.html", BriefingRenderer.renderHtml(updated, null));
        AnalysisStore.saveExport(
                updated.manifest().workspaceId(), updated.manifest().snapshotId(),
                "lens-" + lens.slug() + ".html", BriefingRenderer.renderHtml(updated, lens.slug()));

        if (outFile != null && !outFile.isBlank()) {
            AnalysisStore.writeUserExport(Path.of(outFile), renderByFormat(updated, format, lens.slug()));
        }

        if (jsonOut) {
            out.println(AnalyzeModel.JSON.writeValueAsString(lens));
            return 0;
        }
        out.println("\nFocus Lens saved: " + lens.title() + " (" + lens.slug() + ")");
        out.println(AnalysisSearch.lensDetail(updated, lens.slug()));
        out.println("Updated offline briefing: " + savedHtml);
        return 0;
    }

    // ── Incremental Catch-Up ─────────────────────────────────────────────────

    private static int runCatchUp(
            AnalyzeModel.WorkspaceConfig ws,
            AnalyzeModel.AnalysisSnapshot prev,
            AnalyzeModel.Depth depth,
            AnalyzeModel.Optimize optimize,
            String deepModel,
            String fastModel,
            Double maxUsd,
            Ceiling sharedCeiling,
            String outFile,
            String format,
            boolean exportContext,
            boolean yes,
            boolean dryRun,
            boolean jsonOut,
            boolean interactive,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            ModelRouter overrideRouter) throws IOException {

        Map<String, SavedModels.Entry> pool = SavedModels.all();
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(pool, deepModel, fastModel, optimize);
        if (dryRun) {
            AnalysisAwareness.Context ctx = AnalysisAwareness.detect(Path.of(prev.repos().get(0).rootPath()));
            out.println("Catch-up preview for " + ws.name() + ": " + (ctx == null ? "unknown" : ctx.freshnessBadge())
                    + " (" + (ctx == null ? 0 : ctx.staleFiles().size()) + " touched file entry/entries).");
            return 0;
        }
        if (depth != AnalyzeModel.Depth.STATIC && !yes && (assign.deepEntry().hosted() || assign.fastEntry().hosted())) {
            if (!interactive) {
                err.println("Non-interactive terminal: refusing paid --catch-up without --yes (or pass --depth static).");
                return 2;
            }
            err.print("Run incremental catch-up on changed modules using " + assign.fastEntry().model() + "? [Y/n] > ");
            err.flush();
            String ans = in.readLine();
            if (ans == null || ans.strip().toLowerCase(Locale.ROOT).startsWith("n") || ans.strip().equalsIgnoreCase("q")) return 0;
        }

        ModelRouter router = depth == AnalyzeModel.Depth.STATIC ? null
                : (overrideRouter != null ? overrideRouter : ModelRouter.live(assign, mergeCeiling(sharedCeiling, maxUsd), optimize));
        CatchUpRunner.CatchUpResult res = CatchUpRunner.catchUp(
                ws, prev, depth, optimize, router, false, true,
                msg -> { if (!jsonOut) err.println("  " + msg); });

        if (res.upToDate()) {
            if (jsonOut) out.println(AnalyzeModel.JSON.writeValueAsString(prev.manifest()));
            else out.println("Analysis snapshot " + prev.manifest().snapshotId() + " is already up to date with HEAD.");
            return 0;
        }

        AnalyzeModel.AnalysisSnapshot snap = res.snapshot();
        Path savedHtml = AnalysisStore.saveExport(ws.workspaceId(), snap.manifest().snapshotId(),
                "briefing.html", BriefingRenderer.renderHtml(snap, null));
        AnalysisStore.saveExport(ws.workspaceId(), snap.manifest().snapshotId(),
                "briefing.md", BriefingRenderer.renderMarkdown(snap, null));
        if (outFile != null && !outFile.isBlank()) {
            AnalysisStore.writeUserExport(Path.of(outFile), renderByFormat(snap, format, null));
        }
        if (exportContext && !snap.repos().isEmpty()) {
            Path firstRoot = Path.of(snap.repos().get(0).rootPath());
            AnalysisStore.writeProjectExport(firstRoot, "ARCHITECTURE.md", BriefingRenderer.renderArchitectureDoc(snap));
            AnalysisStore.writeProjectExport(firstRoot, "AGENTS.md", BriefingRenderer.renderAgentsDoc(snap));
        }

        if (jsonOut) {
            out.println(AnalyzeModel.JSON.writeValueAsString(snap.diff()));
            return 0;
        }
        out.println("Incremental catch-up complete -> snapshot " + snap.manifest().snapshotId());
        if (snap.diff() != null) out.println(SnapshotDiff.formatDiff(snap.diff()));
        if (!res.staleLenses().isEmpty()) {
            out.println("Stale Focus Lenses (cited files changed): " + String.join(", ", res.staleLenses()));
            out.println("Refresh one with: codezaiku analyze --focus <slug>");
        }
        out.println("Briefing: " + savedHtml);
        return 0;
    }

    // ── Subcommands: status, diff, export, lens, ask, serve ──────────────────

    private static int cmdStatus(String[] args, PrintStream out, PrintStream err) throws IOException {
        boolean json = false;
        String target = ".";
        for (String a : args) {
            if ("--json".equals(a)) json = true;
            else if (!a.startsWith("-")) target = a;
        }
        Path p = Path.of(target).toAbsolutePath().normalize();
        AnalysisAwareness.Context ctx = AnalysisAwareness.detect(p);
        if (ctx == null) {
            List<AnalyzeModel.WorkspaceConfig> all = AnalysisStore.listWorkspaces();
            if (json) {
                ObjectNode o = AnalyzeModel.JSON.createObjectNode();
                o.put("found", false);
                o.put("savedWorkspaces", all.size());
                out.println(AnalyzeModel.JSON.writeValueAsString(o));
            } else {
                out.println("No saved analysis found for " + p + ".");
                if (!all.isEmpty()) {
                    out.println("\nOther saved workspaces (" + all.size() + "):");
                    for (AnalyzeModel.WorkspaceConfig ws : all) {
                        out.println("  - " + ws.name() + " (" + ws.workspaceId() + ") · latest: " + ws.latestSnapshotId());
                    }
                }
                out.println("\nRun: codezaiku analyze " + target);
            }
            return 0;
        }

        AnalyzeModel.AnalysisSnapshot snap = ctx.snapshot();
        if (json) {
            ObjectNode o = AnalyzeModel.JSON.createObjectNode();
            o.put("found", true);
            o.put("freshness", ctx.freshnessBadge());
            o.put("commitsBehind", ctx.commitsBehind());
            o.put("dirty", ctx.dirty());
            o.set("manifest", AnalyzeModel.JSON.valueToTree(snap.manifest()));
            ArrayNode ls = o.putArray("lenses");
            if (snap.lenses() != null) {
                for (AnalyzeModel.FocusLens l : snap.lenses()) {
                    ls.addObject().put("slug", l.slug()).put("title", l.title()).put("stale", l.stale());
                }
            }
            out.println(AnalyzeModel.JSON.writeValueAsString(o));
            return 0;
        }

        out.println("Workspace:  " + snap.manifest().workspaceName() + " (" + snap.manifest().workspaceId() + ")");
        out.println("Snapshot:   " + snap.manifest().snapshotId() + " (" + TS_FMT.format(Instant.ofEpochMilli(snap.manifest().createdMs())) + ")");
        out.println("Depth:      " + snap.manifest().depth() + " (" + snap.manifest().optimize() + ")");
        out.println("Freshness:  " + ctx.freshnessBadge());
        int modCount = snap.staticModules() == null ? 0 : snap.staticModules().size();
        int fileCount = snap.staticModules() == null ? 0 : snap.staticModules().stream().mapToInt(m -> m.files().size()).sum();
        int locCount = snap.staticModules() == null ? 0 : snap.staticModules().stream().mapToInt(AnalyzeModel.StaticModule::lines).sum();
        out.printf(Locale.ROOT, "Modules:    %d (%d files, %,d LOC)%n", modCount, fileCount, locCount);
        out.println("Notes:      " + snap.manifest().noteCount() + " (" + snap.manifest().findingCount() + " findings)");
        if (snap.lenses() != null && !snap.lenses().isEmpty()) {
            out.println("Lenses:     " + snap.lenses().stream().map(l -> l.slug() + (l.stale() ? "[stale]" : "")).toList());
        }
        out.println("Exports:    " + AnalysisStore.snapshotDir(snap.manifest().workspaceId(), snap.manifest().snapshotId()).resolve("exports"));
        return 0;
    }

    private static int cmdDiff(String[] args, PrintStream out, PrintStream err) throws IOException {
        String target = ".";
        String fromId = null;
        String toId = null;
        boolean json = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--from" -> fromId = nextArg(args, ++i, "--from");
                case "--to" -> toId = nextArg(args, ++i, "--to");
                case "--json" -> json = true;
                default -> { if (!args[i].startsWith("-")) target = args[i]; }
            }
        }
        AnalyzeModel.WorkspaceConfig ws = AnalysisStore.findForProject(Path.of(target).toAbsolutePath().normalize());
        if (ws == null) { err.println("analyze diff: no saved analysis for " + target); return 1; }
        List<AnalyzeModel.AnalysisSnapshot> snaps = AnalysisStore.loadAllSnapshots(ws.workspaceId());
        if (snaps.size() < 2) { out.println("Only " + snaps.size() + " snapshot saved for " + ws.name() + " — need at least 2 to diff."); return 0; }
        AnalyzeModel.AnalysisSnapshot prev = fromId != null ? AnalysisStore.loadSnapshot(ws.workspaceId(), fromId) : snaps.get(snaps.size() - 2);
        AnalyzeModel.AnalysisSnapshot curr = toId != null ? AnalysisStore.loadSnapshot(ws.workspaceId(), toId) : snaps.get(snaps.size() - 1);
        if (prev == null || curr == null) { err.println("analyze diff: named snapshot not found."); return 1; }
        AnalyzeModel.SnapshotDiffData diff = SnapshotDiff.compare(prev, curr, Set.of());
        if (json) out.println(AnalyzeModel.JSON.writeValueAsString(diff));
        else out.println(SnapshotDiff.formatDiff(diff));
        return 0;
    }

    private static int cmdExport(String[] args, PrintStream out, PrintStream err) throws IOException {
        String target = ".";
        String format = "html";
        String outFile = null;
        String lensSlug = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--format", "-f" -> format = nextArg(args, ++i, args[i]).toLowerCase(Locale.ROOT);
                case "--out", "-o" -> outFile = nextArg(args, ++i, args[i]);
                case "--lens" -> lensSlug = nextArg(args, ++i, "--lens");
                default -> { if (!args[i].startsWith("-")) target = args[i]; }
            }
        }
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.latestForProject(Path.of(target).toAbsolutePath().normalize());
        if (snap == null) { err.println("analyze export: no saved analysis for " + target); return 1; }
        String content = renderByFormat(snap, format, lensSlug);
        if (outFile != null && !outFile.isBlank()) {
            AnalysisStore.writeUserExport(Path.of(outFile), content);
            out.println("Wrote " + format + " export to " + Path.of(outFile).toAbsolutePath().normalize());
        } else {
            out.print(content);
        }
        return 0;
    }

    private static int cmdLenses(String[] args, PrintStream out, PrintStream err) {
        String target = ".";
        String slug = null;
        for (int i = 0; i < args.length; i++) {
            if ("--lens".equals(args[i]) && i + 1 < args.length) slug = args[++i];
            else if (!args[i].startsWith("-")) {
                if (target.equals(".") && isSafeExistingDir(args[i])) target = args[i];
                else slug = args[i];
            }
        }
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.latestForProject(Path.of(target).toAbsolutePath().normalize());
        if (snap == null) {
            out.println("Available Focus Presets:");
            for (QuestionCatalog.FocusPreset fp : QuestionCatalog.presets().values()) {
                out.printf(Locale.ROOT, "  %-14s %s%n", fp.slug(), fp.title());
            }
            return 0;
        }
        out.println(AnalysisSearch.lensDetail(snap, slug));
        return 0;
    }

    private static int cmdAsk(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println("usage: codezaiku analyze ask [path] \"<question>\"");
            return 2;
        }
        String target = ".";
        StringBuilder q = new StringBuilder();
        int idx = 0;
        if (args.length >= 2 && isSafeExistingDir(args[0])) {
            target = args[0];
            idx = 1;
        }
        for (int i = idx; i < args.length; i++) {
            if (!q.isEmpty()) q.append(' ');
            q.append(args[i]);
        }
        AnalysisAwareness.Context ctx = AnalysisAwareness.detect(Path.of(target).toAbsolutePath().normalize());
        if (ctx == null) { err.println("analyze ask: no saved analysis for " + target + ". Run `codezaiku analyze` first."); return 1; }
        List<AnalysisSearch.SearchHit> hits = AnalysisSearch.search(ctx.snapshot(), q.toString(), ctx.staleFiles(), 8);
        out.println(AnalysisSearch.formatHits(hits, q.toString()));
        return 0;
    }

    private static boolean isSafeExistingDir(String candidate) {
        if (candidate == null || candidate.isBlank()) return false;
        try {
            return AnalysisStore.isExistingDir(Path.of(candidate));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    static AnalyzeModel.WorkspaceConfig findExistingWorkspaceForTargets(List<String> targets) {
        if (targets == null || targets.isEmpty()) return null;
        if (targets.size() == 1) return findExistingWorkspaceForTarget(targets.get(0));
        List<String> normPaths = new ArrayList<>(targets.size());
        List<String> urlSlugs = new ArrayList<>(targets.size());
        for (String t : targets) {
            if (AnalyzeGit.isGitUrl(t)) {
                normPaths.add(null);
                urlSlugs.add(AnalyzeGit.canonicalUrlSlug(t));
            } else {
                try {
                    normPaths.add(Path.of(t).toAbsolutePath().normalize().toString());
                    urlSlugs.add(null);
                } catch (InvalidPathException e) {
                    return null;
                }
            }
        }
        for (AnalyzeModel.WorkspaceConfig ws : AnalysisStore.listWorkspaces()) {
            if (ws.repos() == null || ws.repos().size() != targets.size()) continue;
            boolean[] matchedRepo = new boolean[ws.repos().size()];
            boolean allMatched = true;
            for (int i = 0; i < targets.size(); i++) {
                boolean hit = false;
                String np = normPaths.get(i);
                String us = urlSlugs.get(i);
                for (int j = 0; j < ws.repos().size(); j++) {
                    if (matchedRepo[j]) continue;
                    AnalyzeModel.RepoRef r = ws.repos().get(j);
                    boolean same = (np != null && AnalysisStore.samePath(np, r.rootPath()))
                            || (us != null && r.remoteUrl() != null && AnalyzeGit.canonicalUrlSlug(r.remoteUrl()).equals(us));
                    if (same) {
                        matchedRepo[j] = true;
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    allMatched = false;
                    break;
                }
            }
            if (allMatched) return ws;
        }
        return null;
    }

    private static AnalyzeModel.WorkspaceConfig findExistingWorkspaceForTarget(String target) {
        if (AnalyzeGit.isGitUrl(target)) {
            String slug = AnalyzeGit.canonicalUrlSlug(target);
            for (AnalyzeModel.WorkspaceConfig ws : AnalysisStore.listWorkspaces()) {
                if (ws.repos() == null) continue;
                for (AnalyzeModel.RepoRef r : ws.repos()) {
                    if (r.remoteUrl() != null && AnalyzeGit.canonicalUrlSlug(r.remoteUrl()).equals(slug)) return ws;
                }
            }
            return null;
        }
        try {
            return AnalysisStore.findForProject(Path.of(target).toAbsolutePath().normalize());
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static Ceiling mergeCeiling(Ceiling shared, Double maxUsd) {
        if (shared != null) return shared;
        return (maxUsd != null && maxUsd > 0) ? new Ceiling(maxUsd) : null;
    }

    // ── Subcommand: spec (Clean-Room Rebuild & Porting Specification) ────────

    private static int cmdSpec(
            String[] args,
            BufferedReader in,
            PrintStream out,
            PrintStream err,
            boolean interactive,
            ModelRouter overrideRouter,
            Ceiling sharedCeiling) throws IOException {

        List<String> targets = new ArrayList<>();
        String targetStack = null;
        String scope = null;
        boolean fixFindings = true;
        AnalyzeModel.Depth depth = AnalyzeModel.Depth.STANDARD;
        AnalyzeModel.Optimize optimize = AnalyzeModel.Optimize.BALANCED;
        String deepModel = null;
        String fastModel = null;
        Double maxUsd = null;
        String outFile = null;
        String format = "md";
        boolean yes = false;
        boolean dryRun = false;
        boolean jsonOut = false;
        String skill = null;
        boolean autoSkills = true;
        int parallel = 1;
        boolean verifyAgent = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--target-stack", "--stack" -> targetStack = nextArg(args, ++i, a);
                case "--scope" -> scope = nextArg(args, ++i, "--scope");
                case "--no-fix-findings" -> fixFindings = false;
                case "--fix-findings" -> fixFindings = true;
                case "--depth" -> depth = AnalyzeModel.Depth.parse(nextArg(args, ++i, "--depth"));
                case "--optimize" -> optimize = AnalyzeModel.Optimize.parse(nextArg(args, ++i, "--optimize"));
                case "--model" -> deepModel = nextArg(args, ++i, "--model");
                case "--fast-model" -> fastModel = nextArg(args, ++i, "--fast-model");
                case "--max-usd" -> maxUsd = parsePositiveDouble(nextArg(args, ++i, "--max-usd"), "--max-usd");
                case "--out", "-o" -> outFile = nextArg(args, ++i, a);
                case "--format", "-f" -> format = nextArg(args, ++i, a).toLowerCase(Locale.ROOT);
                case "--yes", "-y" -> yes = true;
                case "--dry-run" -> dryRun = true;
                case "--json" -> jsonOut = true;
                case "--skill" -> skill = nextArg(args, ++i, "--skill");
                case "--no-auto-skills" -> autoSkills = false;
                case "--parallel" -> {
                    parallel = Integer.parseInt(nextArg(args, ++i, "--parallel").strip());
                    if (parallel < 1 || parallel > 4) throw new IllegalArgumentException("--parallel must be between 1 and 4");
                }
                case "--verify-agent" -> verifyAgent = true;
                default -> {
                    if (a.startsWith("-")) throw new IllegalArgumentException("Unknown option for analyze spec: " + a);
                    targets.add(a);
                }
            }
        }
        if (targets.isEmpty()) targets.add(".");

        // Reuse an existing saved Base snapshot (+ saved Focus Lenses) at $0 base cost whenever present
        AnalyzeModel.AnalysisSnapshot baseSnap = null;
        AnalyzeModel.WorkspaceConfig existingWs = findExistingWorkspaceForTargets(targets);
        if (existingWs != null && existingWs.latestSnapshotId() != null) {
            baseSnap = AnalysisStore.loadSnapshot(existingWs.workspaceId(), existingWs.latestSnapshotId());
        }

        // If no saved snapshot exists yet, run a fast $0 static scan so `analyze spec` works out of the box
        if (baseSnap == null) {
            List<ResolvedTarget> resolved = new ArrayList<>();
            for (String t : targets) resolved.add(resolveTarget(t, err));
            long t0 = System.currentTimeMillis();
            List<RepoScanner.ScanOutput> scans = new ArrayList<>();
            Set<String> seenIds = new LinkedHashSet<>();
            for (ResolvedTarget rt : resolved) {
                String baseId = AnalysisStore.slugify(rt.name());
                String repoId = baseId;
                int n = 2;
                while (!seenIds.add(repoId)) repoId = baseId + "-" + n++;
                scans.add(RepoScanner.scanRepo(rt.root(), repoId, rt.name(), rt.remoteUrl(), rt.cloned(), List.of(), true));
            }
            long nowMs = System.currentTimeMillis();
            StaticExtractor.StaticResult stat = StaticExtractor.extract(scans, false, nowMs);
            List<AnalyzeModel.RepoRef> repoRefs = scans.stream().map(RepoScanner.ScanOutput::repo).toList();
            String wsId = AnalysisStore.workspaceIdFor(repoRefs);
            String wsName = repoRefs.size() == 1 ? repoRefs.get(0).name()
                    : repoRefs.get(0).name() + " + " + (repoRefs.size() - 1) + " more";
            String snapId = AnalysisStore.newSnapshotId(nowMs);
            baseSnap = StaticExtractor.buildStaticSnapshot(
                    wsId, wsName, snapId, scans, stat, List.of(), null, List.of(), nowMs,
                    Math.max(1L, (System.currentTimeMillis() - t0) / 1000L));
            AnalyzeModel.WorkspaceConfig ws = new AnalyzeModel.WorkspaceConfig(wsId, wsName, repoRefs, List.of(), snapId, nowMs);
            AnalysisStore.saveSnapshot(ws, baseSnap);
        }

        Map<String, Path> repoRoots = new LinkedHashMap<>();
        for (AnalyzeModel.RepoRef r : baseSnap.repos()) {
            repoRoots.put(r.id(), Path.of(r.rootPath()));
        }

        boolean staticOnly = (depth == AnalyzeModel.Depth.STATIC);
        Map<String, SavedModels.Entry> pool = SavedModels.all();
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(pool, deepModel, fastModel, optimize);
        RebuildSpec.DeterministicSurface previewSurface = RebuildContractExtractor.extract(baseSnap, repoRoots);
        PreflightEstimator.DepthOption est = PreflightEstimator.estimateRebuildSpec(
                previewSurface.endpoints().size(), previewSurface.schemas().size(), staticOnly, assign);

        String stackDesc = (targetStack == null || targetStack.isBlank()) ? "Preserve original stack (modernized)" : targetStack.strip();
        String lensSummary = (baseSnap.lenses() == null || baseSnap.lenses().isEmpty())
                ? "none"
                : String.join(", ", baseSnap.lenses().stream().map(AnalyzeModel.FocusLens::slug).toList());

        if (dryRun) {
            if (jsonOut) {
                ObjectNode o = AnalyzeModel.JSON.createObjectNode();
                o.put("workspaceId", baseSnap.manifest().workspaceId());
                o.put("baseSnapshotId", baseSnap.manifest().snapshotId());
                o.put("mode", staticOnly ? "static-deterministic" : "llm-grounded");
                o.put("targetStack", stackDesc);
                o.put("fixFindings", fixFindings);
                o.put("resolvedEndpoints", previewSurface.endpoints().size());
                o.put("extractedSchemas", previewSurface.schemas().size());
                o.put("cliCommands", previewSurface.cliCommands().size());
                o.put("templates", previewSurface.templates().size());
                o.put("envVars", previewSurface.envVars().size());
                o.set("estimate", AnalyzeModel.JSON.valueToTree(est));
                out.println(AnalyzeModel.JSON.writeValueAsString(o));
            } else {
                out.println("Rebuild Spec preflight for " + baseSnap.manifest().workspaceName()
                        + " (reusing Base snapshot " + baseSnap.manifest().snapshotId() + " at $0)");
                out.printf(Locale.ROOT, "  Extracted surface ($0): %d resolved route(s), %d schema(s), %d CLI cmd(s), %d template(s), %d env var(s)%n",
                        previewSurface.endpoints().size(), previewSurface.schemas().size(),
                        previewSurface.cliCommands().size(), previewSurface.templates().size(), previewSurface.envVars().size());
                out.println("  Target stack: " + stackDesc + " · Fix findings: " + (fixFindings ? "yes" : "no") + " · Lenses folded in: " + lensSummary);
                if (scope != null && !scope.isBlank()) out.println("  Scope:        " + scope);
                out.printf(Locale.ROOT, "  Plan:         %s · est. $%.2f-$%.2f · est. %.1f-%.1f min%n",
                        staticOnly ? "static ($0)" : assign.deepEntry().model(),
                        est.costLowUsd(), est.costHighUsd(), est.minutesLow(), est.minutesHigh());
                out.println("\nDry run complete ($0 spent). Re-run without --dry-run (or add --yes) to generate REBUILD_SPEC.md + milestones.");
            }
            return 0;
        }

        if (!staticOnly && !yes) {
            if (!interactive) {
                err.println("Rebuild Spec preflight: " + est.summary());
                err.printf(Locale.ROOT, "  Model: %s · est. $%.2f-$%.2f · est. %.1f-%.1f min%n",
                        assign.deepEntry().model(), est.costLowUsd(), est.costHighUsd(), est.minutesLow(), est.minutesHigh());
                err.println("Non-interactive terminal: refusing paid spec run without --yes (use --depth static for $0 or --dry-run).");
                return 2;
            }
            err.println("Rebuild Spec preflight for " + baseSnap.manifest().workspaceName()
                    + " (reusing Base snapshot " + baseSnap.manifest().snapshotId() + " at $0)");
            err.printf(Locale.ROOT, "  Extracted surface: %d routes, %d schemas, %d CLI cmds, %d templates, %d env vars%n",
                    previewSurface.endpoints().size(), previewSurface.schemas().size(),
                    previewSurface.cliCommands().size(), previewSurface.templates().size(), previewSurface.envVars().size());
            err.printf(Locale.ROOT, "  Model: %s · est. $%.2f-$%.2f · est. %.1f-%.1f min%n",
                    assign.deepEntry().model(), est.costLowUsd(), est.costHighUsd(), est.minutesLow(), est.minutesHigh());
            err.print("Proceed? [Enter/y] Proceed  [s] static ($0)  [q] cancel > ");
            err.flush();
            String ans = in.readLine();
            if (ans == null) return 1;
            String c = ans.strip().toLowerCase(Locale.ROOT);
            if (c.equals("q") || c.equals("n") || c.equals("no")) {
                err.println("Cancelled at preflight ($0 spent).");
                return 0;
            }
            if (c.equals("s") || c.equals("static")) staticOnly = true;
        }

        final boolean quiet = jsonOut;
        ModelRouter router = staticOnly ? null
                : (overrideRouter != null ? overrideRouter : ModelRouter.live(assign, mergeCeiling(sharedCeiling, maxUsd), optimize));
        RebuildSpecRunner.SpecOptions specOpts = new RebuildSpecRunner.SpecOptions(
                targetStack, scope, fixFindings, staticOnly, true,
                msg -> { if (!quiet) err.println("  " + msg); });

        RebuildSpec.SpecDocument doc = RebuildSpecRunner.generate(baseSnap, repoRoots, router, specOpts);

        Path savedMd = AnalysisStore.snapshotDir(baseSnap.manifest().workspaceId(), baseSnap.manifest().snapshotId())
                .resolve("exports").resolve("REBUILD_SPEC.md");
        Path savedMilestones = AnalysisStore.snapshotDir(baseSnap.manifest().workspaceId(), baseSnap.manifest().snapshotId())
                .resolve("exports").resolve("milestones");

        Path userOut = null;
        if (outFile != null && !outFile.isBlank()) {
            userOut = RebuildSpecRunner.writeUserOutput(Path.of(outFile), format, doc);
        }

        if (jsonOut) {
            out.println(AnalyzeModel.JSON.writeValueAsString(doc));
            return 0;
        }

        out.println("\nRebuild Spec complete: " + doc.workspaceName() + " (" + doc.baseSnapshotId() + ")");
        out.printf(Locale.ROOT, "  Mode: %s · Target stack: %s · Cost: $%.2f · Time: %ds%n",
                doc.mode(), doc.targetStack(), doc.costUsd(), doc.durationSecs());
        out.printf(Locale.ROOT, "  Contracts: %d API (%d resolved routes), %d CLI, %d UI, %d models, %d hardening fixes, %d milestones%n",
                doc.apiContracts().size(), doc.extractedSurface().endpoints().size(),
                doc.cliContracts().size(), doc.uiSurfaces().size(),
                doc.persistenceModels().size(), doc.hardeningFixes().size(), doc.milestones().size());
        if (doc.totalGrounds() > 0) {
            out.printf(Locale.ROOT, "  Citations: %d/%d verbatim quotes verified%n", doc.verifiedGrounds(), doc.totalGrounds());
        }
        out.println("  Master spec:    " + savedMd);
        out.println("  Milestone pack: " + savedMilestones + " (" + doc.milestones().size() + " files)");
        if (userOut != null) out.println("  Custom export:  " + userOut.toAbsolutePath().normalize());
        if (!doc.milestones().isEmpty()) {
            String firstMs = RebuildSpec.milestoneFilename(1, doc.milestones().get(0));
            out.println("\nNext step (clean-room build):");
            out.println("  codezaiku analyze build " + savedMd.getParent() + " -C <new-project-dir> --check \"<test-cmd>\" --max-usd <N> --commit");
            out.println("  # or run one milestone directly: codezaiku run -C <new-project-dir> --text @" + savedMilestones.resolve(firstMs));
        }
        return 0;
    }

    // ── Subcommand: `codezaiku analyze build` (multi-milestone spec runner) ──

    private static int cmdBuild(String[] args, PrintStream out, PrintStream err) throws IOException {
        return cmdBuild(args, out, err, null, null);
    }

    static int cmdBuild(
            String[] args,
            PrintStream out,
            PrintStream err,
            SpecBuildRunner.MilestoneExecutor executor,
            SpecBuildRunner.MilestoneCommitter committer) throws IOException {
        String specArg = null;
        Path workspace = null;
        String model = null;
        String drive = null;
        String check = null;
        int checkTimeoutSec = SpecBuildRunner.DEFAULT_CHECK_TIMEOUT_SEC;
        String rulesArg = null;
        Double maxUsd = null;
        Double perMilestoneUsd = null;
        int maxTurns = SpecBuildRunner.DEFAULT_MAX_TURNS;
        String fromId = null;
        String toId = null;
        List<String> onlyIds = new ArrayList<>();
        boolean resume = false;
        boolean commit = false;
        boolean noWeb = false;
        boolean continueOnFail = false;
        boolean dryRun = false;
        boolean jsonOut = false;
        String skill = null;
        boolean autoSkills = true;
        int parallel = 1;
        boolean verifyAgent = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "-C", "--workspace" -> workspace = Path.of(nextArg(args, ++i, a));
                case "--model" -> model = nextArg(args, ++i, "--model");
                case "--drive" -> drive = nextArg(args, ++i, "--drive");
                case "--check" -> check = nextArg(args, ++i, "--check");
                case "--check-timeout" -> {
                    checkTimeoutSec = Integer.parseInt(nextArg(args, ++i, "--check-timeout").strip());
                    if (checkTimeoutSec < 1) throw new IllegalArgumentException("--check-timeout must be >= 1");
                }
                case "--rules" -> rulesArg = nextArg(args, ++i, "--rules");
                case "--max-usd" -> maxUsd = parsePositiveDouble(nextArg(args, ++i, "--max-usd"), "--max-usd");
                case "--per-milestone-usd" -> perMilestoneUsd = parsePositiveDouble(nextArg(args, ++i, "--per-milestone-usd"), "--per-milestone-usd");
                case "--max-turns" -> {
                    maxTurns = Integer.parseInt(nextArg(args, ++i, "--max-turns").strip());
                    if (maxTurns < 1) throw new IllegalArgumentException("--max-turns must be >= 1");
                }
                case "--from" -> fromId = nextArg(args, ++i, "--from");
                case "--to" -> toId = nextArg(args, ++i, "--to");
                case "--only" -> {
                    for (String part : nextArg(args, ++i, "--only").split(",")) {
                        if (!part.isBlank()) onlyIds.add(part.strip());
                    }
                }
                case "--resume" -> resume = true;
                case "--commit" -> commit = true;
                case "--no-web" -> noWeb = true;
                case "--continue-on-fail" -> continueOnFail = true;
                case "--dry-run" -> dryRun = true;
                case "--json" -> jsonOut = true;
                case "--skill" -> skill = nextArg(args, ++i, "--skill");
                case "--no-auto-skills" -> autoSkills = false;
                case "--parallel" -> {
                    parallel = Integer.parseInt(nextArg(args, ++i, "--parallel").strip());
                    if (parallel < 1 || parallel > 4) throw new IllegalArgumentException("--parallel must be between 1 and 4");
                }
                case "--verify-agent" -> verifyAgent = true;
                default -> {
                    if (a.startsWith("-")) throw new IllegalArgumentException("Unknown option for analyze build: " + a);
                    if (specArg == null) specArg = a;
                    else throw new IllegalArgumentException("Unexpected extra argument for analyze build: " + a);
                }
            }
        }
        if (specArg == null || specArg.isBlank()) {
            throw new IllegalArgumentException("usage: codezaiku analyze build <spec-dir-or-json> -C <target-dir> [--model <name>] [--check \"<cmd>\"] [--max-usd <N>] [--commit] [--resume] [--dry-run]");
        }
        if (workspace == null) {
            throw new IllegalArgumentException("analyze build requires -C <target-dir> (the target build workspace)");
        }
        SpecBuildRunner.Options opts = new SpecBuildRunner.Options(
                Path.of(specArg), workspace, model, drive, check, checkTimeoutSec, rulesArg,
                maxUsd, perMilestoneUsd, maxTurns, fromId, toId, List.copyOf(onlyIds),
                resume, commit, noWeb, continueOnFail, dryRun, jsonOut,
                skill, autoSkills, parallel, verifyAgent);
        SpecBuildRunner.RunOutcome outcome = (executor != null && committer != null)
                ? SpecBuildRunner.run(opts, out, err, executor, committer)
                : SpecBuildRunner.run(opts, out, err);
        return outcome.exitCode();
    }

    // ── Subcommands: products & stitch (cross-repo product topology) ─────────

    private static int cmdProducts(String[] args, PrintStream out, PrintStream err) throws IOException {
        if (args.length > 0) {
            String action = args[0].toLowerCase(Locale.ROOT);
            if ("link".equals(action)) {
                if (args.length < 3) {
                    err.println("usage: codezaiku analyze products link <repoA> <repoB> [--name <product>]");
                    return 2;
                }
                String name = null;
                for (int i = 3; i < args.length; i++) {
                    if ("--name".equals(args[i]) && i + 1 < args.length) name = args[++i];
                }
                AnalysisStore.addProductOverride("link", args[1], args[2], name);
                out.println("Linked " + args[1] + " <-> " + args[2] + (name != null ? " as product '" + name + "'" : "") + ".");
                out.println(ProductTopology.formatProductsReport(AnalysisStore.evaluateTopology()));
                return 0;
            }
            if ("unlink".equals(action)) {
                if (args.length < 3) {
                    err.println("usage: codezaiku analyze products unlink <repoA> <repoB>");
                    return 2;
                }
                AnalysisStore.addProductOverride("unlink", args[1], args[2], null);
                out.println("Unlinked " + args[1] + " and " + args[2] + ".");
                out.println(ProductTopology.formatProductsReport(AnalysisStore.evaluateTopology()));
                return 0;
            }
            if ("ignore-missing".equals(action) || "ignore".equals(action)) {
                if (args.length < 2) {
                    err.println("usage: codezaiku analyze products ignore-missing <repo-name>");
                    return 2;
                }
                AnalysisStore.ignoreMissingRepo(args[1]);
                out.println("Marked missing-repo candidate '" + args[1] + "' as ignored.");
                return 0;
            }
        }
        boolean json = false;
        for (String a : args) if ("--json".equals(a)) json = true;
        ProductTopology.TopologyReport report = AnalysisStore.evaluateTopology();
        if (json) {
            out.println(AnalyzeModel.JSON.writeValueAsString(report));
        } else {
            out.print(ProductTopology.formatProductsReport(report));
        }
        return 0;
    }

    private static int cmdStitch(String[] args, PrintStream out, PrintStream err) throws IOException {
        List<String> repoTokens = new ArrayList<>();
        String productName = null;
        String outFile = null;
        String format = "html";
        boolean json = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--name" -> productName = nextArg(args, ++i, "--name");
                case "--out", "-o" -> outFile = nextArg(args, ++i, args[i]);
                case "--format" -> format = nextArg(args, ++i, "--format").toLowerCase(Locale.ROOT);
                case "--json" -> json = true;
                default -> { if (!args[i].startsWith("-")) repoTokens.add(args[i]); }
            }
        }

        ProductTopology.TopologyReport report = AnalysisStore.evaluateTopology();
        List<AnalyzeModel.RepoFingerprint> members = new ArrayList<>();
        List<AnalyzeModel.RepoLink> links = new ArrayList<>();
        List<AnalyzeModel.MissingRepoCandidate> missing = new ArrayList<>();

        if (repoTokens.size() == 1) {
            // Allow stitching by productId (e.g. `codezaiku analyze stitch prod-abc123`)
            String pid = repoTokens.get(0);
            AnalyzeModel.ProductCluster found = null;
            for (AnalyzeModel.ProductCluster pc : report.products()) {
                if (pc.productId().equalsIgnoreCase(pid) || pc.name().equalsIgnoreCase(pid)) {
                    found = pc;
                    break;
                }
            }
            if (found == null || found.repoKeys().size() < 2) {
                err.println("analyze stitch: pass at least 2 repo names/paths, or a multi-repo product ID from `codezaiku analyze products`.");
                return 2;
            }
            if (productName == null) productName = found.name();
            for (String k : found.repoKeys()) {
                if (report.repos().containsKey(k)) members.add(report.repos().get(k));
            }
            links = found.links();
            missing = found.missingRepos();
        } else if (repoTokens.size() >= 2) {
            Set<String> keys = new LinkedHashSet<>();
            for (String tok : repoTokens) {
                String k = ProductTopology.resolveRepoKey(tok, report.repos());
                if (k == null) {
                    err.println("analyze stitch: no saved analysis registered for '" + tok + "'. Run `codezaiku analyze " + tok + "` first.");
                    return 1;
                }
                if (keys.add(k)) members.add(report.repos().get(k));
            }
            for (AnalyzeModel.RepoLink lk : report.allLinks()) {
                if (keys.contains(lk.fromRepoKey()) && keys.contains(lk.toRepoKey())) links.add(lk);
            }
            // Pull missing repos detected for these members
            ProductTopology.TopologyReport sub = ProductTopology.analyze(members, AnalysisStore.loadRegistry().overrides(),
                    AnalysisStore.loadRegistry().ignoredMissing(), Map.of());
            for (AnalyzeModel.ProductCluster pc : sub.products()) {
                missing.addAll(pc.missingRepos());
            }
            if (productName == null) {
                productName = members.stream().map(AnalyzeModel.RepoFingerprint::name).reduce((a, b) -> a + " + " + b).orElse("Product");
            }
        } else {
            err.println("usage: codezaiku analyze stitch <repo1> <repo2> [...] [--name <product>] [--out <file>]");
            return 2;
        }

        ProductStitcher.StitchResult res = ProductStitcher.stitchAndSave(productName, members, links, missing);
        if (outFile != null && !outFile.isBlank()) {
            AnalysisStore.writeUserExport(Path.of(outFile), renderByFormat(res.snapshot(), format, null));
        }
        if (json) {
            out.println(AnalyzeModel.JSON.writeValueAsString(res.snapshot().manifest()));
            return 0;
        }
        Path savedHtml = AnalysisStore.snapshotDir(res.workspace().workspaceId(), res.snapshot().manifest().snapshotId())
                .resolve("exports").resolve("briefing.html");
        out.println("Stitched Product '" + res.workspace().name() + "' at $0 (" + res.workspace().workspaceId() + "):");
        out.printf(Locale.ROOT, "  Repos: %d · Modules: %d · Cross-repo edges: %d · Combined DSM: %.1f%% · Notes reused: %d%n",
                res.snapshot().repos().size(), res.snapshot().staticModules().size(),
                res.snapshot().analytics().crossRepoEdgeCount(),
                res.snapshot().analytics().dsmPropagationCost() * 100.0,
                res.snapshot().manifest().noteCount());
        if (!res.missingRepos().isEmpty()) {
            out.println("  Missing sibling repo(s): " + res.missingRepos().stream().map(AnalyzeModel.MissingRepoCandidate::name).toList());
        }
        out.println("  Offline HTML briefing: " + savedHtml);
        return 0;
    }

    static List<String> buildTopologyPreflightHints(
            List<AnalyzeModel.RepoFingerprint> currentFps,
            AnalyzeModel.TopologyRegistry reg,
            ProductTopology.TopologyReport topo) {
        List<String> hints = new ArrayList<>();
        if (currentFps == null || currentFps.isEmpty() || topo == null) return hints;
        Set<String> curKeys = new LinkedHashSet<>();
        for (AnalyzeModel.RepoFingerprint fp : currentFps) curKeys.add(fp.repoKey());

        // 1. If user passed >=2 repos at once that fall into SEPARATE product clusters, warn loudly!
        Set<String> distinctProducts = new LinkedHashSet<>();
        for (String k : curKeys) {
            AnalyzeModel.ProductCluster pc = topo.productForRepo(k);
            if (pc != null) distinctProducts.add(pc.productId());
        }
        if (curKeys.size() >= 2 && distinctProducts.size() >= 2) {
            List<String> groupLabels = new ArrayList<>();
            for (String pid : distinctProducts) {
                for (AnalyzeModel.ProductCluster pc : topo.products()) {
                    if (pc.productId().equals(pid)) {
                        List<String> names = pc.repoKeys().stream()
                                .map(k -> topo.repos().containsKey(k) ? topo.repos().get(k).name() : k).toList();
                        groupLabels.add(pc.name() + " (" + String.join(" + ", names) + ")");
                    }
                }
            }
            hints.add("Passed repositories appear to belong to " + distinctProducts.size()
                    + " separate products: " + String.join("  |  ", groupLabels)
                    + ". Consider analyzing each product separately or stitching with `codezaiku analyze stitch`.");
        }

        // 2. Check links to previously analyzed repos (days apart!) & missing sibling repos (E)
        Set<String> seenProducts = new LinkedHashSet<>();
        for (String k : curKeys) {
            AnalyzeModel.ProductCluster pc = topo.productForRepo(k);
            if (pc == null || !seenProducts.add(pc.productId())) continue;
            List<String> earlier = new ArrayList<>();
            for (String mk : pc.repoKeys()) {
                if (!curKeys.contains(mk) && topo.repos().containsKey(mk)) {
                    earlier.add(topo.repos().get(mk).name());
                }
            }
            if (!earlier.isEmpty()) {
                List<String> curInCluster = pc.repoKeys().stream().filter(curKeys::contains)
                        .map(mk -> topo.repos().containsKey(mk) ? topo.repos().get(mk).name() : mk).toList();
                hints.add("Links to previously analyzed repo(s): " + String.join(", ", curInCluster)
                        + " connects to " + String.join(", ", earlier) + " (Product: " + pc.name()
                        + "). Stitch at $0 with: codezaiku analyze stitch " + pc.productId());
            }
            for (AnalyzeModel.MissingRepoCandidate m : pc.missingRepos()) {
                if (m.ignored()) continue;
                String where = m.localPathCandidate() != null ? " — found locally at " + m.localPathCandidate()
                        : (m.remoteUrlCandidate() != null ? " — remote: " + m.remoteUrlCandidate() : "");
                hints.add("Missing product repo '" + m.name() + "' [" + m.confidence() + "] referenced by "
                        + String.join(", ", m.referencedBy()) + where);
            }
        }
        return hints;
    }

    private static int cmdServe(String[] args, PrintStream out, PrintStream err) throws Exception {
        String target = ".";
        String host = "127.0.0.1";
        int port = 0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--host" -> host = nextArg(args, ++i, "--host");
                case "--port", "-p" -> port = Integer.parseInt(nextArg(args, ++i, args[i]));
                default -> { if (!args[i].startsWith("-")) target = args[i]; }
            }
        }
        Path p = Path.of(target).toAbsolutePath().normalize();
        AnalyzeModel.WorkspaceConfig ws = AnalysisStore.findForProject(p);
        String wsParam = ws != null ? "?workspace=" + ws.workspaceId() : "";
        WebAnalyze server = new WebAnalyze(null);
        server.startStandalone(host, port);
        String url = "http://" + host + ":" + server.port() + "/analyze" + wsParam;
        out.println("CodeZaiku Analysis Explorer listening at " + url);
        out.println("Press Ctrl+C to stop.");
        Thread.currentThread().join();
        return 0;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private record ResolvedTarget(Path root, String name, String remoteUrl, boolean cloned) { }

    private static ResolvedTarget resolveTarget(String raw, PrintStream err) throws IOException {
        if (AnalyzeGit.isGitUrl(raw)) {
            String safeUrl = AnalyzeGit.sanitizeUrl(raw);
            err.println("Cloning/updating remote repository safely (hooks & symlinks disabled): " + safeUrl);
            Path cloned = AnalyzeGit.cloneOrFetch(raw);
            return new ResolvedTarget(cloned, AnalyzeGit.repoDisplayName(safeUrl), safeUrl, true);
        }
        Path p = Path.of(raw).toAbsolutePath().normalize();
        if (!AnalysisStore.isExistingDir(p)) {
            throw new IllegalArgumentException("Target directory does not exist: " + raw);
        }
        return new ResolvedTarget(p, AnalyzeGit.repoDisplayName(p.toString()), null, false);
    }

    private static List<AnalyzeModel.DiscoveredRepo> collectNovelRelatedRepos(
            List<RepoScanner.ScanOutput> scans,
            List<ResolvedTarget> existing) {
        Set<String> already = new LinkedHashSet<>();
        for (ResolvedTarget rt : existing) already.add(rt.root().toString());
        List<AnalyzeModel.DiscoveredRepo> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RepoScanner.ScanOutput so : scans) {
            if (so.relatedRepos() == null) continue;
            for (AnalyzeModel.DiscoveredRepo dr : so.relatedRepos()) {
                if (!already.contains(dr.path()) && seen.add(dr.path())) out.add(dr);
            }
        }
        return out;
    }

    private static String renderByFormat(AnalyzeModel.AnalysisSnapshot snap, String format, String lensSlug) throws IOException {
        return switch (format) {
            case "md", "markdown" -> BriefingRenderer.renderMarkdown(snap, lensSlug);
            case "json" -> AnalyzeModel.JSON.writeValueAsString(snap);
            case "architecture", "arch" -> BriefingRenderer.renderArchitectureDoc(snap);
            case "agents" -> BriefingRenderer.renderAgentsDoc(snap);
            case "spec", "rebuild-spec" -> RebuildSpec.renderMarkdown(loadOrBuildDeterministicSpec(snap));
            case "spec-json" -> AnalyzeModel.JSON.writeValueAsString(loadOrBuildDeterministicSpec(snap));
            default -> BriefingRenderer.renderHtml(snap, lensSlug);
        };
    }

    private static RebuildSpec.SpecDocument loadOrBuildDeterministicSpec(AnalyzeModel.AnalysisSnapshot snap) {
        RebuildSpec.SpecDocument saved = AnalysisStore.loadRebuildSpec(
                snap.manifest().workspaceId(), snap.manifest().snapshotId());
        if (saved != null) return saved;
        Map<String, Path> repoRoots = new LinkedHashMap<>();
        if (snap.repos() != null) {
            for (AnalyzeModel.RepoRef r : snap.repos()) {
                if (r.rootPath() != null && !r.rootPath().isBlank()) repoRoots.put(r.id(), Path.of(r.rootPath()));
            }
        }
        RebuildSpec.DeterministicSurface surface = RebuildContractExtractor.extract(snap, repoRoots);
        List<String> lenses = snap.lenses() == null ? List.of()
                : snap.lenses().stream().map(AnalyzeModel.FocusLens::slug).toList();
        return RebuildSpecRunner.buildDeterministicSpec(
                snap, surface, "Preserve original stack (modernized)", "", true, lenses, List.of(), 1L);
    }

    private static void printCompletionSummary(
            PrintStream out,
            AnalyzeModel.AnalysisSnapshot snap,
            Path savedHtml,
            String outFile,
            boolean exportContext) {
        AnalyzeModel.SnapshotManifest m = snap.manifest();
        out.println("\nAnalysis complete: " + m.workspaceName() + " (" + m.snapshotId() + ")");
        out.printf(Locale.ROOT, "  Depth: %s · Optimize: %s · Notes: %d (%d findings) · Cost: $%.2f · Time: %ds%n",
                m.depth(), m.optimize(), m.noteCount(), m.findingCount(), m.costUsd(), m.durationSecs());
        if (snap.analytics() != null) {
            AnalyzeModel.ProductAnalytics a = snap.analytics();
            out.printf(Locale.ROOT, "  Signals: DSM %.1f%% · %d cycle(s) · %d hidden coupling(s) · %d burst(s) · %d TF=1%n",
                    a.dsmPropagationCost() * 100.0, a.cycleCount(), a.hiddenCouplingCount(),
                    a.activeBurstCount(), a.truckFactorAtRiskCount());
        }
        out.println("  Offline HTML briefing: " + savedHtml);
        if (outFile != null && !outFile.isBlank()) {
            out.println("  Custom export written: " + Path.of(outFile).toAbsolutePath().normalize());
        }
        if (exportContext && !snap.repos().isEmpty()) {
            out.println("  Living context exported: ARCHITECTURE.md & AGENTS.md");
        }
        out.println("\nNext steps:");
        out.println("  codezaiku analyze serve                    # open interactive Visual Map & Explorer");
        out.println("  codezaiku analyze --focus \"<topic>\"        # layer a targeted Focus Lens ($0 base reuse)");
        out.println("  codezaiku analyze --catch-up               # incrementally update after commits");
        out.println("  codezaiku analyze ask \"<question>\"         # instant $0 query over saved notes");
    }

    static String sameCommitRepeatWarning(
            AnalyzeModel.AnalysisSnapshot prev,
            List<AnalyzeModel.RepoRef> currentRepos,
            AnalyzeModel.Depth requestedDepth) {
        if (prev == null || prev.repos() == null || currentRepos == null || prev.repos().size() != currentRepos.size()) {
            return null;
        }
        AnalyzeModel.Depth prevDepth = AnalyzeModel.Depth.parse(prev.manifest().depth());
        if (prevDepth.ordinal() < requestedDepth.ordinal()) return null;
        for (int i = 0; i < currentRepos.size(); i++) {
            String curSha = currentRepos.get(i).commitSha();
            String oldSha = prev.repos().get(i).commitSha();
            if (curSha == null || curSha.isBlank() || !curSha.equals(oldSha)) return null;
        }
        return "Snapshot " + prev.manifest().snapshotId() + " already covers this exact commit at depth '"
                + prevDepth.wire() + "' ($0 to reuse). Use --focus \"<topic>\" to layer a Focus Lens, "
                + "--catch-up after new commits, or --force to re-read from scratch.";
    }

    private static String nextArg(String[] args, int i, String flag) {
        if (i >= args.length) throw new IllegalArgumentException(flag + " requires a value");
        return args[i];
    }

    private static double parsePositiveDouble(String raw, String flag) {
        try {
            double v = Double.parseDouble(raw);
            if (!Double.isFinite(v) || v <= 0) throw new IllegalArgumentException(flag + " must be positive");
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " must be a number: " + raw);
        }
    }

    private static String[] slice(String[] args, int from) {
        if (from >= args.length) return new String[0];
        String[] res = new String[args.length - from];
        System.arraycopy(args, from, res, 0, res.length);
        return res;
    }

    public static String usageText() {
        return """
                usage:
                  codezaiku analyze [path_or_url ...] [options]
                  codezaiku analyze status [path] [--json]
                  codezaiku analyze diff [path] [--from <snap>] [--to <snap>] [--json]
                  codezaiku analyze serve [path] [--host 127.0.0.1] [--port <port>]
                  codezaiku analyze export [path] [--format html|md|json|architecture|agents|spec|spec-json] [--lens <slug>] [--out <file>]
                  codezaiku analyze spec [path_or_url ...] [--target-stack "<stack>"] [--scope "<subsystem>"] [--no-fix-findings] [--depth static|standard] [--model <name>] [--max-usd <N>] [--out <file_or_dir>] [--dry-run] [--yes]
                  codezaiku analyze build <spec-dir-or-json> -C <target-dir> [--model <name>] [--check "<cmd>"] [--check-timeout <sec>] [--rules <text|@FILE>] [--skill <name> | --no-auto-skills] [--parallel <1-4>] [--verify-agent] [--max-usd <N>] [--per-milestone-usd <N>] [--max-turns <N>] [--from <M>] [--to <M>] [--only <M1,M2>] [--resume] [--commit] [--no-web] [--dry-run] [--json]
                  codezaiku analyze lens [path] [slug]
                  codezaiku analyze ask [path] "<question>"
                  codezaiku analyze products [--json | link <A> <B> | unlink <A> <B> | ignore-missing <name>]
                  codezaiku analyze stitch <repo1> <repo2> [...] [--name <product>] [--out <file>]

                options:
                  --depth static|quick|standard|deep             analysis depth (default: standard; static is $0)
                  --optimize local-only|hybrid|cost|balanced|speed|quality
                                                                 model routing profile (default: balanced)
                  --model <name>                                 deep analysis model (saved name or id)
                  --fast-model <name>                            bulk Wave-2 / shard model (for hybrid routing)
                  --focus "<prompt or preset>"                   layer a Focus Lens (presets: scaling, security,
                                                                 reliability, onboarding, migration, performance, ai-readiness, rebuild)
                  --lens-name <slug>                             custom slug for the Focus Lens
                  --from-lens <slug>                             chain a new Focus Lens from an existing lens
                  --catch-up                                     incrementally update only modules changed since last snapshot
                  --fresh                                        force a fresh Base Reading instead of reusing existing
                  --resume                                       resume an interrupted LLM run from saved wave checkpoints
                  --exclude <glob>                               exclude additional path/glob (repeatable)
                  --max-usd <dollars>                            hard spend ceiling across all model calls
                  --out <file>                                   write custom briefing export (--format html|md|json|architecture|agents|spec|spec-json)
                  --export-context                               write ARCHITECTURE.md and AGENTS.md to the project root
                  --dry-run                                      show $0 preflight estimate and exit without calling models
                  --yes, -y                                      approve preflight non-interactively
                  --json                                         emit structured JSON on stdout
                """;
    }
}
