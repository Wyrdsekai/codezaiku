package org.codezaiku.analyze;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.codezaiku.Config;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Programs;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.subagent.SubagentMode;
import org.codezaiku.subagent.SubagentRunner;
import org.codezaiku.subagent.WorktreePool;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Stack-agnostic multi-milestone specification runner ({@code codezaiku analyze build}).
 *
 * <p>Resolves a dependency-ordered build plan from a {@code rebuild-spec.json} bundle or a plain
 * directory of milestone Markdown prompts ({@code M01-*.md}, {@code 01-*.md}, ...), sorts milestones
 * topologically while preserving declaration order among ready nodes, executes each milestone in an
 * isolated {@code codezaiku run --output-format json} child process with shared {@code --check} and
 * {@code --rules}, tracks real spend against per-milestone and total {@code --max-usd} ceilings,
 * persists resumable progress under {@code ~/.codezaiku/analysis/builds/}, and optionally commits
 * each passing milestone cleanly in the target workspace.
 */
public final class SpecBuildRunner {

    private SpecBuildRunner() { }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Pattern MILESTONE_NUM = Pattern.compile("(?i)^m?0*(\\d+)(?:[^0-9].*)?$");
    private static final double MIN_REMAINING_USD = 0.05;
    public static final int DEFAULT_MAX_TURNS = 85;
    public static final int DEFAULT_CHECK_TIMEOUT_SEC = 180;

    // ── Public Data Contracts ────────────────────────────────────────────────

    public record Options(
            Path specPath,
            Path workspace,
            String model,
            String drive,
            String check,
            int checkTimeoutSec,
            String rulesArg,
            Double maxUsd,
            Double perMilestoneUsd,
            int maxTurns,
            String fromId,
            String toId,
            List<String> onlyIds,
            boolean resume,
            boolean commit,
            boolean noWeb,
            boolean continueOnFail,
            boolean dryRun,
            boolean jsonOut,
            String skill,
            boolean autoSkills,
            int parallel,
            boolean verifyAgent
    ) {
        /** Backward-compatible constructor keeping defaults: autoSkills=true, parallel=1, verifyAgent=false. */
        public Options(
                Path specPath, Path workspace, String model, String drive, String check, int checkTimeoutSec,
                String rulesArg, Double maxUsd, Double perMilestoneUsd, int maxTurns, String fromId, String toId,
                List<String> onlyIds, boolean resume, boolean commit, boolean noWeb, boolean continueOnFail,
                boolean dryRun, boolean jsonOut) {
            this(specPath, workspace, model, drive, check, checkTimeoutSec, rulesArg, maxUsd, perMilestoneUsd,
                    maxTurns, fromId, toId, onlyIds, resume, commit, noWeb, continueOnFail, dryRun, jsonOut,
                    null, true, 1, false);
        }
    }

    public record MilestoneItem(
            String id,
            String normalizedId,
            String title,
            List<String> dependsOn,
            Path promptFile,
            long promptBytes
    ) { }

    public record BuildPlan(
            String specName,
            Path specRoot,
            List<MilestoneItem> ordered,
            List<String> warnings
    ) { }

    public record ExecutionRequest(
            MilestoneItem milestone,
            Path workspace,
            String model,
            String drive,
            String check,
            int checkTimeoutSec,
            String rulesArg,
            Double maxUsd,
            int maxTurns,
            boolean noWeb,
            String skill
    ) {
        /** Backward-compatible constructor without explicit skill. */
        public ExecutionRequest(
                MilestoneItem milestone, Path workspace, String model, String drive, String check,
                int checkTimeoutSec, String rulesArg, Double maxUsd, int maxTurns, boolean noWeb) {
            this(milestone, workspace, model, drive, check, checkTimeoutSec, rulesArg, maxUsd, maxTurns, noWeb, null);
        }
    }

    public record ExecutionResult(
            int exitCode,
            String status,
            double billedUsd,
            double listCostUsd,
            int turns,
            int testsPassed,
            int testsFailed,
            Integer checkExit,
            boolean checkTimedOut,
            boolean ceilingStopped,
            long elapsedSec,
            String summary,
            String warning,
            String error
    ) {
        public boolean passed(boolean checkGiven) {
            if (ceilingStopped) return false;
            if (checkGiven) return "success".equalsIgnoreCase(status) && checkExit != null && checkExit == 0 && !checkTimedOut;
            return exitCode == 0 && ("success".equalsIgnoreCase(status) || "untested".equalsIgnoreCase(status));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MilestoneRecord(
            String id,
            String title,
            String promptFile,
            String status,
            double billedUsd,
            double listCostUsd,
            int turns,
            int testsPassed,
            int testsFailed,
            Integer checkExit,
            long elapsedSec,
            String commitSha,
            String warning,
            String error,
            String updatedAt
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BuildLedger(
            String buildId,
            String specName,
            String specPath,
            String workspace,
            double totalBilledUsd,
            double totalListCostUsd,
            String updatedAt,
            Map<String, MilestoneRecord> milestones
    ) { }

    public record RunOutcome(
            int exitCode,
            BuildLedger ledger,
            double sessionBilledUsd,
            double sessionListCostUsd,
            int passedCount,
            int failedCount,
            int skippedCount,
            boolean stoppedByBudget,
            String stopReason
    ) { }

    @FunctionalInterface
    public interface MilestoneExecutor {
        ExecutionResult execute(ExecutionRequest request, PrintStream err) throws IOException;
    }

    @FunctionalInterface
    public interface MilestoneCommitter {
        String commit(Path workspace, MilestoneItem milestone, ExecutionResult result) throws IOException;
    }

    // ── ID Normalization & DAG Planning ──────────────────────────────────────

    /** Normalizes milestone IDs so {@code M1}, {@code M01}, {@code m1}, and {@code 1} compare equal. */
    public static String normalizeId(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip();
        Matcher m = MILESTONE_NUM.matcher(s);
        if (m.matches()) {
            return "M" + Integer.parseInt(m.group(1));
        }
        return s.toUpperCase(Locale.ROOT);
    }

    /** Loads and topologically sorts milestones from a spec directory, {@code rebuild-spec.json}, or markdown directory. */
    public static BuildPlan loadPlan(Path rawSpecPath, Path buildDir) throws IOException {
        if (rawSpecPath == null) throw new IllegalArgumentException("spec path is required");
        Path specPath = rawSpecPath.toAbsolutePath().normalize();
        if (!Files.exists(specPath)) {
            throw new IllegalArgumentException("Spec path does not exist: " + specPath);
        }

        Path specJson = null;
        Path specDir = null;
        if (Files.isRegularFile(specPath)) {
            if (specPath.getFileName().toString().endsWith(".json")) {
                specJson = specPath;
                specDir = specPath.getParent();
            } else {
                // Single markdown file -> single-milestone plan
                String stem = stripExtension(specPath.getFileName().toString());
                String norm = normalizeId(stem);
                if (norm.isEmpty()) norm = "M1";
                MilestoneItem one = new MilestoneItem(norm, norm, stem, List.of(), specPath, Files.size(specPath));
                return new BuildPlan(stem, specPath.getParent(), List.of(one), List.of());
            }
        } else if (Files.isDirectory(specPath)) {
            specDir = specPath;
            Path candidate = specPath.resolve("rebuild-spec.json");
            if (Files.isRegularFile(candidate)) specJson = candidate;
        }

        if (specJson != null) {
            return loadFromSpecJson(specJson, specDir, buildDir);
        }
        return loadFromMarkdownDir(specDir);
    }

    private static BuildPlan loadFromSpecJson(Path specJson, Path specDir, Path buildDir) throws IOException {
        RebuildSpec.SpecDocument doc = JSON.readValue(Files.readString(specJson, StandardCharsets.UTF_8), RebuildSpec.SpecDocument.class);
        if (doc.milestones() == null || doc.milestones().isEmpty()) {
            throw new IllegalArgumentException("Spec has no milestones: " + specJson);
        }
        Path existingMilestonesDir = specDir == null ? null : specDir.resolve("milestones");
        Map<String, String> rendered = null;
        Path promptsDir = null;

        List<MilestoneItem> raw = new ArrayList<>();
        for (int i = 0; i < doc.milestones().size(); i++) {
            RebuildSpec.BuildMilestone m = doc.milestones().get(i);
            String filename = RebuildSpec.milestoneFilename(i + 1, m);
            Path promptFile = existingMilestonesDir != null ? existingMilestonesDir.resolve(filename) : null;
            if (promptFile == null || !Files.isRegularFile(promptFile)) {
                if (rendered == null) rendered = RebuildSpec.renderMilestoneFiles(doc);
                if (promptsDir == null) {
                    promptsDir = buildDir.resolve("prompts");
                    Files.createDirectories(promptsDir);
                }
                promptFile = promptsDir.resolve(filename);
                String content = rendered.getOrDefault(filename, RebuildSpec.renderMilestoneMarkdown(doc, m, i + 1, doc.milestones().size()));
                Files.writeString(promptFile, content, StandardCharsets.UTF_8);
            }
            String id = (m.id() == null || m.id().isBlank()) ? ("M" + (i + 1)) : m.id().strip();
            String norm = normalizeId(id);
            String title = (m.title() == null || m.title().isBlank()) ? id : m.title().strip();
            List<String> deps = new ArrayList<>();
            if (m.dependsOn() != null) {
                for (String dep : m.dependsOn()) {
                    if (dep != null && !dep.isBlank()) deps.add(normalizeId(dep));
                }
            }
            raw.add(new MilestoneItem(id, norm, title, List.copyOf(deps), promptFile, Files.size(promptFile)));
        }
        List<String> warnings = new ArrayList<>();
        List<MilestoneItem> ordered = topologicalOrder(raw, warnings);
        String name = (doc.workspaceName() == null || doc.workspaceName().isBlank())
                ? (specDir != null && specDir.getFileName() != null ? specDir.getFileName().toString() : "spec")
                : doc.workspaceName().strip();
        return new BuildPlan(name, specDir, ordered, warnings);
    }

    private static BuildPlan loadFromMarkdownDir(Path dir) throws IOException {
        Path scanDir = Files.isDirectory(dir.resolve("milestones")) ? dir.resolve("milestones") : dir;
        List<Path> mdFiles = new ArrayList<>();
        try (Stream<Path> s = Files.list(scanDir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".md")) continue;
                if (name.equalsIgnoreCase("README.md") || name.equalsIgnoreCase("REBUILD_SPEC.md")) continue;
                mdFiles.add(p);
            }
        }
        if (mdFiles.isEmpty()) {
            throw new IllegalArgumentException("No rebuild-spec.json or milestone .md files found in: " + dir);
        }
        mdFiles.sort(Comparator.comparing(SpecBuildRunner::naturalSortKey));
        List<MilestoneItem> items = new ArrayList<>();
        for (int i = 0; i < mdFiles.size(); i++) {
            Path f = mdFiles.get(i);
            String stem = stripExtension(f.getFileName().toString());
            Matcher m = MILESTONE_NUM.matcher(stem);
            String id = m.matches() ? ("M" + Integer.parseInt(m.group(1))) : ("M" + (i + 1));
            String title = extractMarkdownTitle(f, stem);
            items.add(new MilestoneItem(id, normalizeId(id), title, List.of(), f, Files.size(f)));
        }
        String name = dir.getFileName() != null ? dir.getFileName().toString() : "milestones";
        return new BuildPlan(name, dir, items, List.of());
    }

    /** Kahn's topological sort preserving original declaration order among ready milestones. */
    static List<MilestoneItem> topologicalOrder(List<MilestoneItem> items, List<String> warnings) {
        Map<String, Integer> indexByNorm = new LinkedHashMap<>();
        for (int i = 0; i < items.size(); i++) {
            String norm = items.get(i).normalizedId();
            if (indexByNorm.putIfAbsent(norm, i) != null) {
                throw new IllegalArgumentException("Duplicate milestone id: " + items.get(i).id());
            }
        }
        int n = items.size();
        int[] inDegree = new int[n];
        List<List<Integer>> adj = new ArrayList<>(n);
        for (int i = 0; i < n; i++) adj.add(new ArrayList<>());

        for (int i = 0; i < n; i++) {
            Set<Integer> seenDeps = new LinkedHashSet<>();
            for (String depNorm : items.get(i).dependsOn()) {
                Integer depIdx = indexByNorm.get(depNorm);
                if (depIdx == null) {
                    warnings.add("Milestone " + items.get(i).id() + " references unknown dependency " + depNorm + " (ignored)");
                    continue;
                }
                if (depIdx == i) {
                    throw new IllegalArgumentException("Milestone dependency cycle: " + items.get(i).id() + " depends on itself");
                }
                if (seenDeps.add(depIdx)) {
                    adj.get(depIdx).add(i);
                    inDegree[i]++;
                }
            }
        }

        PriorityQueue<Integer> ready = new PriorityQueue<>();
        for (int i = 0; i < n; i++) if (inDegree[i] == 0) ready.add(i);
        List<MilestoneItem> out = new ArrayList<>(n);
        while (!ready.isEmpty()) {
            int cur = ready.poll();
            out.add(items.get(cur));
            for (int next : adj.get(cur)) {
                inDegree[next]--;
                if (inDegree[next] == 0) ready.add(next);
            }
        }
        if (out.size() != n) {
            List<String> stuck = new ArrayList<>();
            for (int i = 0; i < n; i++) if (inDegree[i] > 0) stuck.add(items.get(i).id());
            throw new IllegalArgumentException("Milestone dependency cycle involving: " + String.join(", ", stuck));
        }
        return out;
    }

    /** Applies {@code --only}, {@code --from}, and {@code --to} filters while keeping topological order. */
    static List<MilestoneItem> selectMilestones(List<MilestoneItem> ordered, String fromId, String toId, List<String> onlyIds) {
        if (onlyIds != null && !onlyIds.isEmpty()) {
            Set<String> want = new LinkedHashSet<>();
            for (String s : onlyIds) {
                if (s != null && !s.isBlank()) want.add(normalizeId(s));
            }
            List<MilestoneItem> filtered = new ArrayList<>();
            Set<String> found = new LinkedHashSet<>();
            for (MilestoneItem item : ordered) {
                if (want.contains(item.normalizedId())) {
                    filtered.add(item);
                    found.add(item.normalizedId());
                }
            }
            for (String w : want) {
                if (!found.contains(w)) throw new IllegalArgumentException("Unknown milestone in --only: " + w);
            }
            return filtered;
        }
        int start = 0;
        int end = ordered.size() - 1;
        if (fromId != null && !fromId.isBlank()) {
            String want = normalizeId(fromId);
            start = -1;
            for (int i = 0; i < ordered.size(); i++) {
                if (ordered.get(i).normalizedId().equals(want)) { start = i; break; }
            }
            if (start < 0) throw new IllegalArgumentException("Unknown milestone in --from: " + fromId);
        }
        if (toId != null && !toId.isBlank()) {
            String want = normalizeId(toId);
            end = -1;
            for (int i = 0; i < ordered.size(); i++) {
                if (ordered.get(i).normalizedId().equals(want)) { end = i; break; }
            }
            if (end < 0) throw new IllegalArgumentException("Unknown milestone in --to: " + toId);
        }
        if (start > end) {
            throw new IllegalArgumentException("--from " + fromId + " comes after --to " + toId + " in topological order");
        }
        return List.copyOf(ordered.subList(start, end + 1));
    }

    // ── Build Orchestration ──────────────────────────────────────────────────

    public static RunOutcome run(Options opts, PrintStream out, PrintStream err) throws IOException {
        return run(opts, out, err, SpecBuildRunner::executeSubprocess, SpecBuildRunner::commitInSandbox);
    }

    /** Testable entrypoint accepting injected {@link MilestoneExecutor} and {@link MilestoneCommitter}. */
    public static RunOutcome run(
            Options opts,
            PrintStream out,
            PrintStream err,
            MilestoneExecutor executor,
            MilestoneCommitter committer) throws IOException {

        Path workspace = opts.workspace().toAbsolutePath().normalize();
        Path specAbs = opts.specPath().toAbsolutePath().normalize();
        String buildId = buildIdFor(specAbs, workspace);
        Path buildDir = buildsRoot().resolve(buildId);
        BuildPlan plan = loadPlan(specAbs, buildDir);
        List<MilestoneItem> selected = selectMilestones(plan.ordered(), opts.fromId(), opts.toId(), opts.onlyIds());

        BuildLedger ledger = loadLedger(buildDir, buildId, plan.specName(), specAbs, workspace);
        Map<String, MilestoneRecord> records = new LinkedHashMap<>(ledger.milestones());

        PrintStream logOut = opts.jsonOut() ? err : out;
        for (String w : plan.warnings()) logOut.println("analyze build: warning: " + w);

        if (opts.dryRun()) {
            printDryRun(logOut, plan, selected, records, opts);
            if (opts.jsonOut()) {
                out.println(JSON.writeValueAsString(dryRunJson(plan, selected, records, opts)));
            }
            return new RunOutcome(0, ledger, 0.0, 0.0, 0, 0, selected.size(), false, null);
        }

        if (!Files.exists(workspace)) {
            Files.createDirectories(workspace);
        } else if (!Files.isDirectory(workspace)) {
            throw new IllegalArgumentException("Workspace is not a directory: " + workspace);
        }

        double sessionBilled = 0.0;
        double sessionList = 0.0;
        double totalBilled = ledger.totalBilledUsd();
        double totalList = ledger.totalListCostUsd();
        int passed = 0;
        int failed = 0;
        int skipped = 0;
        boolean stoppedByBudget = false;
        String stopReason = null;

        int maxParallel = Math.max(1, Math.min(4, opts.parallel() <= 0 ? 1 : opts.parallel()));
        logOut.printf(Locale.ROOT, "analyze build: %s -> %s (%d milestone%s%s)%n",
                plan.specName(), workspace, selected.size(), selected.size() == 1 ? "" : "s",
                maxParallel > 1 ? ", parallel=" + maxParallel : "");
        if (opts.maxUsd() != null) {
            logOut.printf(Locale.ROOT, "  budget: total ceiling $%.2f%s%n",
                    opts.maxUsd(), opts.perMilestoneUsd() != null ? String.format(Locale.ROOT, " (per-milestone cap $%.2f)", opts.perMilestoneUsd()) : "");
        }

        List<List<MilestoneItem>> waves = maxParallel > 1 ? groupReadyWaves(selected) : selected.stream().map(List::of).toList();
        int indexCounter = 0;
        boolean stopAll = false;
        for (List<MilestoneItem> wave : waves) {
            if (stopAll) break;
            List<MilestoneItem> runnable = new ArrayList<>();
            for (MilestoneItem item : wave) {
                indexCounter++;
                MilestoneRecord prev = records.get(item.normalizedId());
                if (opts.resume() && prev != null && "passed".equals(prev.status())) {
                    skipped++;
                    logOut.printf(Locale.ROOT, "[%d/%d] %s (%s): already passed — skipping (--resume)%n",
                            indexCounter, selected.size(), item.id(), item.title());
                    continue;
                }
                runnable.add(item);
            }
            if (runnable.isEmpty()) continue;

            boolean runWaveInParallel = maxParallel > 1 && runnable.size() > 1 && WorktreePool.isGitRepoWithHead(workspace);
            if (runWaveInParallel) {
                Double waveBudget = computeMilestoneBudget(opts.maxUsd(), null, sessionBilled);
                if (opts.maxUsd() != null && (waveBudget == null || waveBudget < MIN_REMAINING_USD * runnable.size())) {
                    stoppedByBudget = true;
                    stopReason = String.format(Locale.ROOT, "total budget ceiling reached ($%.2f spent of $%.2f)", sessionBilled, opts.maxUsd());
                    logOut.println("analyze build: stopping before parallel wave — " + stopReason);
                    break;
                }
                Double perBranchCap = waveBudget == null ? opts.perMilestoneUsd()
                        : round4(opts.perMilestoneUsd() == null ? waveBudget / runnable.size()
                        : Math.min(opts.perMilestoneUsd(), waveBudget / runnable.size()));

                logOut.printf(Locale.ROOT, "%n[parallel wave] Running %d independent milestone(s) in isolated git worktrees: %s%n",
                        runnable.size(), String.join(", ", runnable.stream().map(MilestoneItem::id).toList()));

                Map<String, WorktreePool.Handle> handles = new LinkedHashMap<>();
                for (MilestoneItem item : runnable) {
                    handles.put(item.normalizedId(), WorktreePool.create(workspace, "ms-" + item.normalizedId().toLowerCase(Locale.ROOT)));
                }
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(maxParallel, runnable.size()));
                Map<String, ExecutionResult> waveResults = new LinkedHashMap<>();
                try {
                    List<CompletableFuture<Map.Entry<MilestoneItem, ExecutionResult>>> futures = new ArrayList<>();
                    for (MilestoneItem item : runnable) {
                        WorktreePool.Handle handle = handles.get(item.normalizedId());
                        String milestoneSkill = resolveMilestoneSkill(workspace, opts, item);
                        ExecutionRequest req = new ExecutionRequest(
                                item, handle.worktreePath(), opts.model(), opts.drive(), opts.check(),
                                opts.checkTimeoutSec() > 0 ? opts.checkTimeoutSec() : DEFAULT_CHECK_TIMEOUT_SEC,
                                opts.rulesArg(), perBranchCap,
                                opts.maxTurns() > 0 ? opts.maxTurns() : DEFAULT_MAX_TURNS,
                                opts.noWeb(), milestoneSkill);
                        futures.add(CompletableFuture.supplyAsync(() -> {
                            try {
                                return Map.entry(item, executor.execute(req, err));
                            } catch (IOException e) {
                                return Map.entry(item, new ExecutionResult(1, "failed", 0, 0, 0, 0, 0, null, false, false, 0, "", null, e.getMessage()));
                            }
                        }, pool));
                    }
                    for (var f : futures) {
                        var entry = f.join();
                        waveResults.put(entry.getKey().normalizedId(), entry.getValue());
                    }
                } finally {
                    pool.shutdownNow();
                }

                for (MilestoneItem item : runnable) {
                    WorktreePool.Handle handle = handles.get(item.normalizedId());
                    ExecutionResult res = waveResults.get(item.normalizedId());
                    sessionBilled += res.billedUsd();
                    sessionList += res.listCostUsd();
                    totalBilled += res.billedUsd();
                    totalList += res.listCostUsd();
                    boolean ok = res.passed(opts.check() != null && !opts.check().isBlank());
                    String commitSha = null;
                    String errMsg = res.error();

                    if (ok) {
                        WorktreePool.commitWorktreeChanges(handle, "feat(" + item.id().toLowerCase(Locale.ROOT) + "): " + item.title());
                        WorktreePool.MergeResult mr = WorktreePool.mergeInto(workspace, handle.branch());
                        if (mr.ok()) {
                            commitSha = handle.branch();
                            WorktreePool.remove(workspace, handle, true);
                        } else {
                            ok = false;
                            errMsg = mr.message();
                            WorktreePool.remove(workspace, handle, false);
                        }
                    } else {
                        WorktreePool.remove(workspace, handle, true);
                    }

                    MilestoneRecord rec = new MilestoneRecord(
                            item.id(), item.title(), item.promptFile().toString(),
                            ok ? "passed" : "failed",
                            round4(res.billedUsd()), round4(res.listCostUsd()),
                            res.turns(), res.testsPassed(), res.testsFailed(),
                            res.checkExit(), res.elapsedSec(), commitSha,
                            res.warning(), errMsg, Instant.now().toString());
                    records.put(item.normalizedId(), rec);
                    ledger = new BuildLedger(buildId, plan.specName(), specAbs.toString(), workspace.toString(),
                            round4(totalBilled), round4(totalList), Instant.now().toString(), records);
                    saveLedger(buildDir, ledger);

                    if (ok) {
                        passed++;
                        logOut.printf(Locale.ROOT, "  %s PASSED & merged — %d tests, %d turns, %ds, $%.2f billed%n",
                                item.id(), res.testsPassed(), res.turns(), res.elapsedSec(), res.billedUsd());
                    } else {
                        failed++;
                        logOut.printf(Locale.ROOT, "  %s FAILED — %s%n", item.id(), errMsg == null ? res.status() : errMsg);
                        if (res.ceilingStopped()) {
                            stoppedByBudget = true;
                            stopReason = "milestone " + item.id() + " stopped at spend ceiling";
                        } else {
                            stopReason = "milestone " + item.id() + " failed (status=" + res.status() + ")";
                        }
                        if (!opts.continueOnFail()) stopAll = true;
                    }
                }
                continue;
            }

            for (MilestoneItem item : runnable) {
                Double milestoneCap = computeMilestoneBudget(opts.maxUsd(), opts.perMilestoneUsd(), sessionBilled);
                if (opts.maxUsd() != null && (milestoneCap == null || milestoneCap < MIN_REMAINING_USD)) {
                    stoppedByBudget = true;
                    stopReason = String.format(Locale.ROOT, "total budget ceiling reached ($%.2f spent of $%.2f)", sessionBilled, opts.maxUsd());
                    logOut.println("analyze build: stopping before " + item.id() + " — " + stopReason);
                    stopAll = true;
                    break;
                }

                String milestoneSkill = resolveMilestoneSkill(workspace, opts, item);
                logOut.printf(Locale.ROOT, "%n[%d/%d] Running %s: %s (prompt %.1f KB%s%s)%n",
                        indexCounter, selected.size(), item.id(), item.title(), item.promptBytes() / 1024.0,
                        milestoneSkill != null ? ", skill=" + milestoneSkill : "",
                        milestoneCap != null ? String.format(Locale.ROOT, ", cap $%.2f", milestoneCap) : "");

                ExecutionRequest req = new ExecutionRequest(
                        item, workspace, opts.model(), opts.drive(), opts.check(),
                        opts.checkTimeoutSec() > 0 ? opts.checkTimeoutSec() : DEFAULT_CHECK_TIMEOUT_SEC,
                        opts.rulesArg(), milestoneCap,
                        opts.maxTurns() > 0 ? opts.maxTurns() : DEFAULT_MAX_TURNS,
                        opts.noWeb(), milestoneSkill);

                ExecutionResult res = executor.execute(req, err);
                sessionBilled += res.billedUsd();
                sessionList += res.listCostUsd();
                totalBilled += res.billedUsd();
                totalList += res.listCostUsd();

                boolean ok = res.passed(opts.check() != null && !opts.check().isBlank());
                String commitSha = null;
                String errMsg = res.error();

                if (ok && opts.commit()) {
                    try {
                        commitSha = committer.commit(workspace, item, res);
                    } catch (IOException e) {
                        ok = false;
                        errMsg = "git commit failed: " + e.getMessage();
                    }
                }

                MilestoneRecord rec = new MilestoneRecord(
                        item.id(), item.title(), item.promptFile().toString(),
                        ok ? "passed" : "failed",
                        round4(res.billedUsd()), round4(res.listCostUsd()),
                        res.turns(), res.testsPassed(), res.testsFailed(),
                        res.checkExit(), res.elapsedSec(), commitSha,
                        res.warning(), errMsg, Instant.now().toString());
                records.put(item.normalizedId(), rec);

                ledger = new BuildLedger(buildId, plan.specName(), specAbs.toString(), workspace.toString(),
                        round4(totalBilled), round4(totalList), Instant.now().toString(), records);
                saveLedger(buildDir, ledger);

                if (ok) {
                    passed++;
                    logOut.printf(Locale.ROOT, "[%d/%d] %s PASSED — %d tests, %d turns, %ds, $%.2f billed%s%n",
                            indexCounter, selected.size(), item.id(), res.testsPassed(), res.turns(), res.elapsedSec(),
                            res.billedUsd(), commitSha != null && !commitSha.isBlank() ? " (commit " + commitSha + ")" : "");
                    if (res.warning() != null && !res.warning().isBlank()) {
                        logOut.println("  warning: " + res.warning());
                    }
                } else {
                    failed++;
                    logOut.printf(Locale.ROOT, "[%d/%d] %s FAILED — status=%s, checkExit=%s, %d turns, $%.2f billed%n",
                            indexCounter, selected.size(), item.id(), res.status(), res.checkExit(), res.turns(), res.billedUsd());
                    if (errMsg != null && !errMsg.isBlank()) logOut.println("  error: " + errMsg);
                    if (res.warning() != null && !res.warning().isBlank()) logOut.println("  warning: " + res.warning());
                    if (res.ceilingStopped()) {
                        stoppedByBudget = true;
                        stopReason = "milestone " + item.id() + " stopped at spend ceiling";
                    } else {
                        stopReason = "milestone " + item.id() + " failed (status=" + res.status() + ")";
                    }
                    if (!opts.continueOnFail()) {
                        logOut.println("analyze build: stopping — fix or re-run with --resume after inspecting " + workspace);
                        stopAll = true;
                        break;
                    }
                }
            }
        }

        if (opts.verifyAgent() && failed == 0 && !stoppedByBudget) {
            Double verifyBudget = computeMilestoneBudget(opts.maxUsd(), 1.0, sessionBilled);
            if (opts.maxUsd() == null || (verifyBudget != null && verifyBudget >= MIN_REMAINING_USD)) {
                logOut.println("\nanalyze build: running independent verifier subagent...");
                String driveUrl = opts.drive() != null && !opts.drive().isBlank() ? opts.drive()
                        : Config.get("CODEZAIKU_DRIVE", "http://localhost:8200");
                Ceiling verifyCeiling = verifyBudget != null && verifyBudget > 0 ? new Ceiling(verifyBudget) : null;
                SubagentRunner verifier = new SubagentRunner();
                SubagentRunner.Result vr = verifier.run(new SubagentRunner.Request(
                        workspace,
                        "Audit this built project from a fresh cold-start perspective: check build output paths, "
                                + "runtime entrypoints, healthchecks, duplicate handler/route registrations, empty-database "
                                + "bootstrapping, and frontend-to-backend route/payload alignment. Report exact file:line findings.",
                        SubagentMode.EXPLORE, "verifier", "build-verify", opts.model(), 12,
                        driveUrl, opts.model(), verifyCeiling, true));
                sessionBilled += vr.costUsd();
                logOut.println(vr.digest());
            }
        }

        int exit = (failed == 0 && !stoppedByBudget) ? 0 : 1;
        RunOutcome outcome = new RunOutcome(exit, ledger, round4(sessionBilled), round4(sessionList),
                passed, failed, skipped, stoppedByBudget, stopReason);

        logOut.printf(Locale.ROOT, "%nanalyze build complete: %d passed, %d failed, %d skipped · session billed $%.2f (total $%.2f) · ledger %s%n",
                passed, failed, skipped, outcome.sessionBilledUsd(), ledger.totalBilledUsd(), buildDir.resolve("ledger.json"));
        if (opts.jsonOut()) {
            out.println(JSON.writeValueAsString(outcomeJson(outcome)));
        }
        return outcome;
    }

    static Double computeMilestoneBudget(Double totalMaxUsd, Double perMilestoneUsd, double sessionBilled) {
        if (totalMaxUsd == null) return perMilestoneUsd;
        double remaining = totalMaxUsd - sessionBilled;
        if (remaining <= 0) return 0.0;
        if (perMilestoneUsd == null) return round4(remaining);
        return round4(Math.min(perMilestoneUsd, remaining));
    }

    /** Partitions topologically ordered milestones into parallel-ready DAG waves. */
    static List<List<MilestoneItem>> groupReadyWaves(List<MilestoneItem> ordered) {
        List<List<MilestoneItem>> waves = new ArrayList<>();
        Set<String> inSet = new LinkedHashSet<>();
        for (MilestoneItem m : ordered) inSet.add(normalizeId(m.normalizedId()));
        Set<String> done = new LinkedHashSet<>();
        List<MilestoneItem> remaining = new ArrayList<>(ordered);
        while (!remaining.isEmpty()) {
            List<MilestoneItem> ready = new ArrayList<>();
            for (MilestoneItem m : remaining) {
                boolean depsSatisfied = true;
                for (String dep : m.dependsOn()) {
                    String norm = normalizeId(dep);
                    if (inSet.contains(norm) && !done.contains(norm)) { depsSatisfied = false; break; }
                }
                if (depsSatisfied) ready.add(m);
            }
            if (ready.isEmpty()) ready.add(remaining.get(0));
            waves.add(List.copyOf(ready));
            for (MilestoneItem m : ready) done.add(normalizeId(m.normalizedId()));
            remaining.removeAll(ready);
        }
        return waves;
    }

    /** Resolves explicit or auto-matched specialist skill (e.g. {@code ui-designer} on UI milestones). */
    static String resolveMilestoneSkill(Path workspace, Options opts, MilestoneItem item) {
        if (opts.skill() != null && !opts.skill().isBlank()) return Skill.normalizeName(opts.skill());
        if (!opts.autoSkills()) return null;
        String body = "";
        try {
            if (item.promptFile() != null && Files.isRegularFile(item.promptFile())) {
                String raw = Files.readString(item.promptFile(), StandardCharsets.UTF_8);
                body = raw.length() > 4000 ? raw.substring(0, 4000) : raw;
            }
        } catch (IOException ignored) { }
        return SkillRegistry.matchForMilestone(workspace, item.title(), body).map(Skill::name).orElse(null);
    }

    // ── Subprocess Execution & Sandbox Git Commit ────────────────────────────

    static ExecutionResult executeSubprocess(ExecutionRequest req, PrintStream err) throws IOException {
        List<String> argv = buildRunArgv(req);
        List<String> cmd = selfJvmCommand("run", argv);
        long t0 = System.currentTimeMillis();
        ProcessBuilder pb = Programs.builderForThisProgram(null, cmd);
        Process p = pb.start();
        p.getOutputStream().close();

        AtomicReference<Process> active = new AtomicReference<>(p);
        Thread hook = new Thread(() -> {
            Process running = active.get();
            if (running != null && running.isAlive()) running.destroy();
        }, "codezaiku-analyze-build-shutdown");
        try { Runtime.getRuntime().addShutdownHook(hook); } catch (IllegalStateException ignored) { }

        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        Thread outThread = new Thread(() -> copyStream(p.getInputStream(), stdoutBuf), "analyze-build-stdout");
        Thread errThread = new Thread(() -> copyStream(p.getErrorStream(), err), "analyze-build-stderr");
        outThread.setDaemon(true);
        errThread.setDaemon(true);
        outThread.start();
        errThread.start();

        int exit;
        try {
            exit = p.waitFor();
            outThread.join(10_000);
            errThread.join(10_000);
        } catch (InterruptedException e) {
            p.destroy();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while running milestone " + req.milestone().id());
        } finally {
            active.set(null);
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) { }
        }
        long elapsedSec = Math.max(0, (System.currentTimeMillis() - t0) / 1000L);
        return parseResultDocument(stdoutBuf.toString(StandardCharsets.UTF_8), exit, elapsedSec);
    }

    static List<String> buildRunArgv(ExecutionRequest req) {
        List<String> argv = new ArrayList<>();
        argv.add("-C");
        argv.add(req.workspace().toString());
        argv.add("--output-format");
        argv.add("json");
        argv.add("--no-commit");
        argv.add("--max-turns");
        argv.add(String.valueOf(req.maxTurns()));
        if (req.model() != null && !req.model().isBlank()) { argv.add("--model"); argv.add(req.model()); }
        if (req.drive() != null && !req.drive().isBlank()) { argv.add("--drive"); argv.add(req.drive()); }
        if (req.check() != null && !req.check().isBlank()) {
            argv.add("--check");
            argv.add(req.check());
            argv.add("--check-timeout");
            argv.add(String.valueOf(req.checkTimeoutSec()));
        }
        if (req.rulesArg() != null && !req.rulesArg().isBlank()) { argv.add("--rules"); argv.add(req.rulesArg()); }
        if (req.skill() != null && !req.skill().isBlank()) { argv.add("--skill"); argv.add(req.skill()); }
        if (req.maxUsd() != null && req.maxUsd() > 0) {
            argv.add("--max-usd");
            argv.add(String.format(Locale.ROOT, "%.4f", req.maxUsd()));
        }
        if (req.noWeb()) argv.add("--no-web");
        argv.add("--text");
        argv.add("@" + req.milestone().promptFile().toAbsolutePath().normalize());
        return argv;
    }

    static ExecutionResult parseResultDocument(String rawStdout, int exitCode, long elapsedSec) {
        String trimmed = rawStdout == null ? "" : rawStdout.strip();
        JsonNode doc = null;
        if (!trimmed.isEmpty()) {
            try {
                doc = JSON.readTree(trimmed);
            } catch (Exception e) {
                int brace = trimmed.indexOf('{');
                if (brace >= 0) {
                    try { doc = JSON.readTree(trimmed.substring(brace)); } catch (Exception ignored) { }
                }
            }
        }
        if (doc == null || !doc.isObject()) {
            return new ExecutionResult(exitCode, "failed", 0.0, 0.0, 0, 0, 0, null, false, false,
                    elapsedSec, "", null, "run produced no JSON result document (exit " + exitCode + ")");
        }
        String status = doc.path("status").asText("failed");
        double listCost = doc.path("cost").asDouble(0.0);
        JsonNode ceiling = doc.path("ceiling");
        double ceilingSpent = ceiling.isObject() ? ceiling.path("spent").asDouble(0.0) : 0.0;
        boolean ceilingStopped = ceiling.isObject() && ceiling.path("stopped").asBoolean(false);
        double billed = ceilingSpent > 0.0 ? ceilingSpent : listCost;
        int turns = doc.path("turns").asInt(0);
        int testsPassed = doc.path("testsPassed").asInt(0);
        int testsFailed = doc.path("testsFailed").asInt(0);
        JsonNode check = doc.path("check");
        Integer checkExit = check.isObject() && check.has("exit") && !check.get("exit").isNull() ? check.get("exit").asInt() : null;
        boolean checkTimedOut = check.isObject() && check.path("timedOut").asBoolean(false);
        String summary = doc.path("summary").asText("");
        String warning = doc.has("warning") && !doc.get("warning").isNull() ? doc.get("warning").asText() : null;
        String error = doc.has("error") && !doc.get("error").isNull() ? doc.get("error").asText() : null;
        return new ExecutionResult(exitCode, status, billed, listCost, turns, testsPassed, testsFailed,
                checkExit, checkTimedOut, ceilingStopped, elapsedSec, summary, warning, error);
    }

    private static List<String> selfJvmCommand(String verb, List<String> argv) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (a.startsWith("--add-opens") || a.startsWith("--enable-native-access")
                    || a.startsWith("-Xmx") || a.startsWith("-Xms") || a.startsWith("-Dfile.encoding=")
                    || a.startsWith("-Dhttp.") || a.startsWith("-Dhttps.") || a.startsWith("-Djavax.net.ssl.trustStore")) {
                cmd.add(a);
            }
        }
        cmd.add("-Duser.home=" + System.getProperty("user.home"));
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("org.codezaiku.FamiliarMain");
        cmd.add(verb);
        cmd.addAll(argv);
        return cmd;
    }

    private static String commitInSandbox(Path workspace, MilestoneItem milestone, ExecutionResult result) throws IOException {
        RulePaths.jobBegins(workspace);
        try {
            runSandboxGit(workspace, List.of("git", "add", "-A"));
            String statusOut = runSandboxGit(workspace, List.of("git", "status", "--porcelain"));
            if (statusOut.isBlank()) return "";
            String msg = String.format(Locale.ROOT, "feat(%s): %s (%d tests passing)",
                    milestone.normalizedId().toLowerCase(Locale.ROOT), milestone.title(), result.testsPassed());
            runSandboxGit(workspace, List.of("git", "commit", "-m", msg));
            return runSandboxGit(workspace, List.of("git", "rev-parse", "--short", "HEAD")).strip();
        } finally {
            RulePaths.jobEnds(workspace);
        }
    }

    private static String runSandboxGit(Path workspace, List<String> cmd) throws IOException {
        Process p = Sandbox.in(workspace).fixed().named("git (analyze build)").command(cmd).redirectErrorStream(true).start();
        ProgramOutput.Read r = ProgramOutput.within(p, 60_000L);
        String out = new String(r.out(), StandardCharsets.UTF_8);
        if (r.cutOff()) {
            throw new IOException(String.join(" ", cmd) + " timed out");
        }
        if (r.exit() != 0) {
            throw new IOException(String.join(" ", cmd) + " failed (exit " + r.exit() + "): " + out.strip());
        }
        return out;
    }

    // ── Ledger Storage (under ~/.codezaiku/analysis/builds/) ─────────────────

    static Path buildsRoot() {
        return Config.home().resolve("analysis").resolve("builds");
    }

    static String buildIdFor(Path specPath, Path workspace) {
        String raw = specPath.toAbsolutePath().normalize() + "\n" + workspace.toAbsolutePath().normalize();
        String base = workspace.getFileName() != null ? AnalysisStore.slugify(workspace.getFileName().toString()) : "build";
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return base + "-" + HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            return base + "-" + Integer.toHexString(raw.hashCode());
        }
    }

    static BuildLedger loadLedger(Path buildDir, String buildId, String specName, Path specPath, Path workspace) {
        Path file = buildDir.resolve("ledger.json");
        if (Files.isRegularFile(file)) {
            try {
                BuildLedger loaded = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), BuildLedger.class);
                if (loaded != null && loaded.milestones() != null) return loaded;
            } catch (IOException ignored) { }
        }
        return new BuildLedger(buildId, specName, specPath.toString(), workspace.toString(),
                0.0, 0.0, Instant.now().toString(), new LinkedHashMap<>());
    }

    static void saveLedger(Path buildDir, BuildLedger ledger) throws IOException {
        Files.createDirectories(buildDir);
        try {
            if (buildDir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(buildDir, PosixFilePermissions.fromString("rwx------"));
            }
        } catch (IOException | UnsupportedOperationException ignored) { }
        Path target = buildDir.resolve("ledger.json");
        Path tmp = buildDir.resolve("ledger.json.tmp");
        Files.writeString(tmp, JSON.writeValueAsString(ledger) + "\n", StandardCharsets.UTF_8);
        try {
            if (tmp.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (IOException | UnsupportedOperationException ignored) { }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ── Formatting & Helpers ─────────────────────────────────────────────────

    private static void printDryRun(
            PrintStream out,
            BuildPlan plan,
            List<MilestoneItem> selected,
            Map<String, MilestoneRecord> records,
            Options opts) {
        out.printf(Locale.ROOT, "analyze build --dry-run ($0): %s (%d milestone%s)%n",
                plan.specName(), selected.size(), selected.size() == 1 ? "" : "s");
        out.println("  workspace: " + opts.workspace().toAbsolutePath().normalize());
        if (opts.model() != null && !opts.model().isBlank()) out.println("  model:     " + opts.model());
        if (opts.check() != null && !opts.check().isBlank()) {
            out.println("  check:     " + opts.check() + " (timeout " + opts.checkTimeoutSec() + "s)");
        }
        if (opts.maxUsd() != null) {
            out.printf(Locale.ROOT, "  budget:    $%.2f total%s%n",
                    opts.maxUsd(), opts.perMilestoneUsd() != null ? String.format(Locale.ROOT, ", $%.2f per milestone", opts.perMilestoneUsd()) : "");
        }
        out.println("  maxTurns:  " + opts.maxTurns() + " · commit: " + (opts.commit() ? "on" : "off") + " · resume: " + (opts.resume() ? "on" : "off"));
        out.println();
        for (int i = 0; i < selected.size(); i++) {
            MilestoneItem m = selected.get(i);
            MilestoneRecord prev = records.get(m.normalizedId());
            String state = prev == null ? "pending"
                    : (opts.resume() && "passed".equals(prev.status()) ? "passed (skip on --resume)" : prev.status());
            String deps = m.dependsOn().isEmpty() ? "none" : String.join(", ", m.dependsOn());
            String sk = resolveMilestoneSkill(opts.workspace(), opts, m);
            String skNote = sk == null ? "" : "  skill=" + sk;
            out.printf(Locale.ROOT, "  %2d. %-4s %-48s deps=[%s]  %.1f KB%s  [%s]%n",
                    i + 1, m.id(), truncate(m.title(), 48), deps, m.promptBytes() / 1024.0, skNote, state);
        }
    }

    private static Map<String, Object> dryRunJson(
            BuildPlan plan, List<MilestoneItem> selected, Map<String, MilestoneRecord> records, Options opts) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dryRun", true);
        m.put("specName", plan.specName());
        m.put("workspace", opts.workspace().toAbsolutePath().normalize().toString());
        m.put("count", selected.size());
        m.put("maxUsd", opts.maxUsd());
        m.put("perMilestoneUsd", opts.perMilestoneUsd());
        m.put("maxTurns", opts.maxTurns());
        List<Map<String, Object>> items = new ArrayList<>();
        for (MilestoneItem item : selected) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.id());
            row.put("title", item.title());
            row.put("dependsOn", item.dependsOn());
            row.put("promptFile", item.promptFile().toString());
            row.put("promptBytes", item.promptBytes());
            MilestoneRecord prev = records.get(item.normalizedId());
            row.put("ledgerStatus", prev == null ? "pending" : prev.status());
            items.add(row);
        }
        m.put("milestones", items);
        return m;
    }

    private static Map<String, Object> outcomeJson(RunOutcome o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("exitCode", o.exitCode());
        m.put("passed", o.passedCount());
        m.put("failed", o.failedCount());
        m.put("skipped", o.skippedCount());
        m.put("sessionBilledUsd", o.sessionBilledUsd());
        m.put("sessionListCostUsd", o.sessionListCostUsd());
        m.put("stoppedByBudget", o.stoppedByBudget());
        if (o.stopReason() != null) m.put("stopReason", o.stopReason());
        m.put("ledger", o.ledger());
        return m;
    }

    private static void copyStream(InputStream in, OutputStream out) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        } catch (IOException ignored) { }
    }

    private static String extractMarkdownTitle(Path file, String fallback) {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (int i = 0; i < 10; i++) {
                String line = r.readLine();
                if (line == null) break;
                String s = line.strip();
                if (s.startsWith("# ")) return s.substring(2).strip();
            }
        } catch (IOException ignored) { }
        return fallback;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String naturalSortKey(Path p) {
        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("\\d+").matcher(name);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, String.format(Locale.ROOT, "%08d", Integer.parseInt(m.group())));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
