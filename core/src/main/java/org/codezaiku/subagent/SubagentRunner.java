package org.codezaiku.subagent;

import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.analyze.AnalysisAwareness;
import org.codezaiku.drive.Auto;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.ModelTiers;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.exec.Descent;
import org.codezaiku.library.Library;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.ImpactOfTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.QueryRepoMapTool;
import org.codezaiku.tools.ReadImageTool;
import org.codezaiku.tools.ToolRegistry;
import org.codezaiku.tools.UiInspectTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Shared execution engine for CodeZaiku subagents across {@code chat}, {@code web}, {@code run},
 * {@code analyze}, and {@code analyze build}.
 *
 * <p>Enforces the non-negotiable guardrails:
 * <ul>
 *   <li><b>Depth cap ({@code MAX_DEPTH = 1}):</b> child loops never receive {@code subagent} or
 *       {@code delegate} tools, preventing recursive agent trees.</li>
 *   <li><b>Shared spend ceiling:</b> every child {@link DriveClient} attaches the parent's atomic
 *       {@link Ceiling} instance and checks {@link Spend#capReached} before starting.</li>
 *   <li><b>Privacy &amp; key checks:</b> respects {@code .codezaiku/private} and API key checks
 *       uniformly across default, saved, and {@code auto} models.</li>
 *   <li><b>Concurrency caps:</b> defaults to 2 concurrent subagents on local drives and 4 on hosted
 *       drives, plus a per-workspace lock for shared-tree {@link SubagentMode#CODE} runs.</li>
 *   <li><b>Worktree isolation:</b> {@link SubagentMode#WORKER} runs inside its own {@link WorktreePool}
 *       checkout on branch {@code cz/subagent-<id>}, returning changed files and diff stats for clean
 *       review/merge.</li>
 * </ul>
 */
public final class SubagentRunner {

    private static final Logger log = LoggerFactory.getLogger(SubagentRunner.class);

    public static final int MAX_DEPTH = 1;
    public static final int MAX_TURNS = 100;
    public static final int DEFAULT_LOCAL_PARALLEL = 2;
    public static final int DEFAULT_HOSTED_PARALLEL = 4;

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final AtomicInteger SEQ = new AtomicInteger(0);
    private static final Map<String, ReentrantLock> WORKSPACE_WRITE_LOCKS = new ConcurrentHashMap<>();

    /** Specification for a single subagent run. */
    public record Request(
            Path projectRoot,
            String task,
            SubagentMode mode,
            String skill,
            String label,
            String requestedModel,
            int maxTurns,
            String defaultDriveUrl,
            String defaultModel,
            Ceiling ceiling,
            boolean autoCleanupWorktree
    ) { }

    /** Outcome of a single subagent run. */
    public record Result(
            String id,
            String label,
            SubagentMode mode,
            String skill,
            String model,
            String driveUrl,
            boolean ok,
            int turns,
            double costUsd,
            long durationMs,
            String summary,
            String branch,
            Path worktreePath,
            List<String> changedFiles,
            String diffStat,
            Path logPath,
            String error
    ) {
        /** Compact digest returned to the parent model or printed in CLI/Web UI. */
        public String digest() {
            StringBuilder sb = new StringBuilder();
            sb.append('[').append(id).append(" · ").append(mode.id());
            if (skill != null && !skill.isBlank()) sb.append(" · skill=").append(skill);
            sb.append(" · ").append(model == null ? "default" : model);
            sb.append(" · ").append(ok ? "ok" : "failed");
            if (turns > 0) sb.append(" · ").append(turns).append(" turns");
            if (costUsd > 0) sb.append(String.format(Locale.ROOT, " · $%.3f", costUsd));
            sb.append("]\n");
            if (error != null && !error.isBlank()) {
                sb.append("ERROR: ").append(error).append('\n');
            }
            if (branch != null && !branch.isBlank()) {
                sb.append("Branch: ").append(branch);
                if (!changedFiles.isEmpty()) {
                    sb.append(" (").append(changedFiles.size()).append(" file(s): ")
                            .append(String.join(", ", changedFiles.size() <= 8 ? changedFiles : changedFiles.subList(0, 8)))
                            .append(changedFiles.size() > 8 ? ", ..." : "").append(')');
                }
                sb.append('\n');
                if (diffStat != null && !diffStat.isBlank()) {
                    sb.append(diffStat).append('\n');
                }
            }
            if (summary != null && !summary.isBlank()) {
                sb.append(summary);
            }
            return sb.toString().strip();
        }
    }

    /** Live/historical record tracked per runner for {@code /agents} and Web UI inspection. */
    public record AgentRecord(
            String id,
            String label,
            SubagentMode mode,
            String skill,
            String model,
            String status,
            Instant startedAt,
            Instant finishedAt,
            Result result,
            WorktreePool.Handle worktree
    ) { }

    /** Seam for executing one resolved subagent loop (injectable for Tier-1 hermetic unit tests). */
    @FunctionalInterface
    public interface LoopExecutor {
        LoopOutcome execute(ExecutionContext ctx) throws Exception;
    }

    public record ExecutionContext(
            String id,
            Path workspace,
            Path projectRoot,
            SubagentMode mode,
            Skill skill,
            String fullTask,
            String driveUrl,
            String model,
            String effort,
            int maxTurns,
            Ceiling ceiling,
            double[] ceilingPrices
    ) { }

    public record LoopOutcome(boolean done, int turns, String summary, double costUsd) { }

    private final LoopExecutor executor;
    private final Map<String, AgentRecord> records = new ConcurrentHashMap<>();
    private final List<String> order = Collections.synchronizedList(new ArrayList<>());
    private final Map<Boolean, Semaphore> concurrency = new ConcurrentHashMap<>();

    public SubagentRunner() {
        this(SubagentRunner::defaultExecute);
    }

    /** Package/test constructor accepting a custom {@link LoopExecutor} for fast hermetic tests. */
    public SubagentRunner(LoopExecutor executor) {
        this.executor = executor == null ? SubagentRunner::defaultExecute : executor;
    }

    /** Whether the current thread is already running inside a subagent (enforces {@code MAX_DEPTH = 1}). */
    public static boolean inSubagent() {
        return DEPTH.get() >= MAX_DEPTH;
    }

    /**
     * Whether the {@code subagent} tool should be offered automatically for a drive/model.
     * Small local models ({@code <= 14B}) lose accuracy juggling delegation, so auto-exposure stays
     * off for them unless {@code CODEZAIKU_SUBAGENTS=on} is explicitly set.
     */
    public static boolean enabledForModel(String driveUrl, String model) {
        String setting = Config.get("CODEZAIKU_SUBAGENTS", "").strip().toLowerCase(Locale.ROOT);
        if (setting.equals("off") || setting.equals("false") || setting.equals("0")) return false;
        if (setting.equals("on") || setting.equals("true") || setting.equals("1")) return true;
        if (inSubagent()) return false;
        if (driveUrl != null && !Ceiling.ownNetwork(driveUrl)) return true; // hosted drives always enabled
        return !"C".equals(ModelTiers.of(model));
    }

    /** Runs one subagent synchronously under depth, policy, spend, and concurrency guards. */
    public Result run(Request req) {
        String id = "agent-" + SEQ.incrementAndGet();
        long startedMs = System.currentTimeMillis();
        Instant startedAt = Instant.now();
        String label = (req.label() == null || req.label().isBlank()) ? trimLabel(req.task()) : req.label().strip();

        if (inSubagent()) {
            return failedResult(id, label, req.mode(), req.skill(), req.defaultModel(), req.defaultDriveUrl(),
                    startedMs, "Subagent nesting depth limit (" + MAX_DEPTH + ") reached — subagents cannot spawn child subagents.");
        }
        if (req.task() == null || req.task().isBlank()) {
            return failedResult(id, label, req.mode(), req.skill(), req.defaultModel(), req.defaultDriveUrl(),
                    startedMs, "Subagent task cannot be empty.");
        }

        Path projectRoot = req.projectRoot().toAbsolutePath().normalize();

        // Resolve optional skill
        Skill resolvedSkill = null;
        if (req.skill() != null && !req.skill().isBlank()) {
            Optional<Skill> found = SkillRegistry.find(projectRoot, req.skill());
            if (found.isEmpty()) {
                List<String> names = SkillRegistry.list(projectRoot).stream().map(Skill::name).toList();
                return failedResult(id, label, req.mode(), req.skill(), req.defaultModel(), req.defaultDriveUrl(),
                        startedMs, "Unknown skill '" + req.skill() + "'. Available skills: " + String.join(", ", names));
            }
            resolvedSkill = found.get();
        }
        SubagentMode mode = req.mode() != null ? req.mode()
                : (resolvedSkill != null ? SubagentMode.parse(resolvedSkill.defaultMode(), SubagentMode.WORKER) : SubagentMode.EXPLORE);
        int maxTurns = Math.max(1, Math.min(MAX_TURNS, req.maxTurns() > 0 ? req.maxTurns() : mode.defaultTurns()));

        // Resolve drive, model, privacy, keys, monthly cap, and shared session Ceiling
        ResolvedDrive target;
        try {
            target = resolveDrive(projectRoot, mode, req.requestedModel(),
                    resolvedSkill != null ? resolvedSkill.modelHint() : "",
                    req.defaultDriveUrl(), req.defaultModel(), req.ceiling());
        } catch (PolicyViolation e) {
            return failedResult(id, label, mode, resolvedSkill != null ? resolvedSkill.name() : null,
                    req.defaultModel(), req.defaultDriveUrl(), startedMs, e.getMessage());
        }

        boolean hosted = !Ceiling.ownNetwork(target.driveUrl());
        Semaphore gate = semaphoreFor(hosted);
        WorktreePool.Handle worktree = null;
        ReentrantLock writeLock = null;
        Path runWorkspace = projectRoot;

        putRecord(new AgentRecord(id, label, mode, resolvedSkill != null ? resolvedSkill.name() : null,
                target.model(), "running", startedAt, null, null, null));

        boolean acquired = false;
        try {
            gate.acquire();
            acquired = true;

            if (mode == SubagentMode.WORKER) {
                if (WorktreePool.isGitRepoWithHead(projectRoot)) {
                    worktree = WorktreePool.create(projectRoot, id);
                    runWorkspace = worktree.worktreePath();
                } else {
                    // Non-git folder: serialize cleanly rather than letting concurrent workers stomp files.
                    writeLock = WORKSPACE_WRITE_LOCKS.computeIfAbsent(projectRoot.toString(), k -> new ReentrantLock());
                    writeLock.lock();
                }
            } else if (mode == SubagentMode.CODE) {
                writeLock = WORKSPACE_WRITE_LOCKS.computeIfAbsent(projectRoot.toString(), k -> new ReentrantLock());
                writeLock.lock();
            }

            String fullTask = composeTask(req.task(), mode, resolvedSkill, worktree != null, target.visionFallbackNote());
            ExecutionContext ctx = new ExecutionContext(
                    id, runWorkspace, projectRoot, mode, resolvedSkill, fullTask,
                    target.driveUrl(), target.model(), target.effort(), maxTurns,
                    req.ceiling(), target.ceilingPrices());

            DEPTH.set(DEPTH.get() + 1);
            LoopOutcome outcome;
            try {
                outcome = executor.execute(ctx);
            } finally {
                DEPTH.set(Math.max(0, DEPTH.get() - 1));
            }

            List<String> changedFiles = List.of();
            String diffStat = "";
            String branch = null;
            Path worktreePath = null;
            if (worktree != null) {
                WorktreePool.commitWorktreeChanges(worktree, "subagent(" + id + "): " + label);
                changedFiles = WorktreePool.changedFiles(worktree);
                diffStat = WorktreePool.diffStat(worktree);
                branch = worktree.branch();
                worktreePath = worktree.worktreePath();
                if (req.autoCleanupWorktree() && changedFiles.isEmpty()) {
                    WorktreePool.remove(projectRoot, worktree, true);
                    worktree = null;
                    branch = null;
                    worktreePath = null;
                }
            }

            Path logPath = projectRoot.resolve(".codezaiku").resolve("subagent-" + id + ".log");
            Result res = new Result(
                    id, label, mode, resolvedSkill != null ? resolvedSkill.name() : null,
                    target.model(), target.driveUrl(), outcome.done(), outcome.turns(),
                    outcome.costUsd(), System.currentTimeMillis() - startedMs,
                    outcome.summary() == null ? "" : outcome.summary(),
                    branch, worktreePath, changedFiles, diffStat, logPath, null);
            Descent.writeNoLinkIn(projectRoot, logPath, (res.digest() + "\n").getBytes(StandardCharsets.UTF_8));
            putRecord(new AgentRecord(id, label, mode, res.skill(), target.model(),
                    res.ok() ? "done" : "incomplete", startedAt, Instant.now(), res, worktree));
            return res;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (worktree != null) WorktreePool.remove(projectRoot, worktree, true);
            Result res = failedResult(id, label, mode, resolvedSkill != null ? resolvedSkill.name() : null,
                    target.model(), target.driveUrl(), startedMs, "Subagent interrupted.");
            putRecord(new AgentRecord(id, label, mode, res.skill(), target.model(),
                    "cancelled", startedAt, Instant.now(), res, null));
            return res;
        } catch (Exception e) {
            if (worktree != null) WorktreePool.remove(projectRoot, worktree, true);
            Result res = failedResult(id, label, mode, resolvedSkill != null ? resolvedSkill.name() : null,
                    target.model(), target.driveUrl(), startedMs,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            putRecord(new AgentRecord(id, label, mode, res.skill(), target.model(),
                    "failed", startedAt, Instant.now(), res, null));
            return res;
        } finally {
            if (writeLock != null) writeLock.unlock();
            if (acquired) gate.release();
        }
    }

    /** Executes a batch of independent subagent requests in parallel (bounded by drive concurrency caps). */
    public List<Result> runAll(List<Request> requests) {
        if (requests == null || requests.isEmpty()) return List.of();
        if (requests.size() == 1) return List.of(run(requests.get(0)));
        int poolSize = Math.min(requests.size(), 6);
        ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "cz-subagent-batch");
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<Result>> futures = new ArrayList<>(requests.size());
            for (Request req : requests) {
                futures.add(CompletableFuture.supplyAsync(() -> run(req), pool));
            }
            List<Result> results = new ArrayList<>(requests.size());
            for (CompletableFuture<Result> f : futures) {
                results.add(f.join());
            }
            return List.copyOf(results);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Lists tracked subagent records in chronological order. */
    public List<AgentRecord> listRecords() {
        List<AgentRecord> out = new ArrayList<>();
        synchronized (order) {
            for (String id : order) {
                AgentRecord rec = records.get(id);
                if (rec != null) out.add(rec);
            }
        }
        return List.copyOf(out);
    }

    /** Finds a tracked subagent record by id. */
    public Optional<AgentRecord> findRecord(String id) {
        if (id == null) return Optional.empty();
        return Optional.ofNullable(records.get(id.strip()));
    }

    /** Merges a completed worktree subagent's branch into {@code projectRoot} and cleans up its worktree. */
    public WorktreePool.MergeResult mergeAgent(Path projectRoot, String id) {
        AgentRecord rec = records.get(id == null ? "" : id.strip());
        if (rec == null) return new WorktreePool.MergeResult(false, false, "No subagent found with id '" + id + "'.");
        if (rec.worktree() == null) return new WorktreePool.MergeResult(false, false, "Subagent '" + id + "' has no isolated worktree branch to merge.");
        WorktreePool.MergeResult merged = WorktreePool.mergeInto(projectRoot, rec.worktree().branch());
        if (merged.ok()) {
            WorktreePool.remove(projectRoot, rec.worktree(), true);
            putRecord(new AgentRecord(rec.id(), rec.label(), rec.mode(), rec.skill(), rec.model(),
                    "merged", rec.startedAt(), rec.finishedAt(), rec.result(), null));
        }
        return merged;
    }

    /** Discards a completed worktree subagent's checkout and branch cleanly. */
    public boolean discardAgent(Path projectRoot, String id) {
        AgentRecord rec = records.get(id == null ? "" : id.strip());
        if (rec == null || rec.worktree() == null) return false;
        WorktreePool.remove(projectRoot, rec.worktree(), true);
        putRecord(new AgentRecord(rec.id(), rec.label(), rec.mode(), rec.skill(), rec.model(),
                "discarded", rec.startedAt(), rec.finishedAt(), rec.result(), null));
        return true;
    }

    private void putRecord(AgentRecord rec) {
        if (!records.containsKey(rec.id())) {
            synchronized (order) {
                if (!order.contains(rec.id())) order.add(rec.id());
            }
        }
        records.put(rec.id(), rec);
    }

    private Semaphore semaphoreFor(boolean hosted) {
        return concurrency.computeIfAbsent(hosted, h -> new Semaphore(maxParallel(h)));
    }

    static int maxParallel(boolean hosted) {
        String env = Config.get("CODEZAIKU_SUBAGENT_MAX_PARALLEL", "").strip();
        if (!env.isEmpty()) {
            try {
                int v = Integer.parseInt(env);
                if (v >= 1 && v <= 8) return v;
            } catch (NumberFormatException ignored) { }
        }
        return hosted ? DEFAULT_HOSTED_PARALLEL : DEFAULT_LOCAL_PARALLEL;
    }

    private static String composeTask(String rawTask, SubagentMode mode, Skill skill, boolean inWorktree, String visionFallbackNote) {
        StringBuilder sb = new StringBuilder();
        if (skill != null) {
            sb.append(skill.toPromptBlock()).append('\n');
        }
        if (visionFallbackNote != null && !visionFallbackNote.isBlank()) {
            sb.append("NOTE: ").append(visionFallbackNote).append("\n\n");
        }
        if (mode == SubagentMode.EXPLORE) {
            sb.append("You are a read-only codebase exploration subagent. Inspect files and symbols, cite exact file:line evidence, and return a concise, directly actionable answer via task_done. Do not attempt to edit files.\n\n");
        } else if (mode == SubagentMode.WORKER && inWorktree) {
            sb.append("You are an isolated worker subagent running in a dedicated git worktree branch. Implement the requested change completely, run relevant tests/builds to verify, and summarize your exact changes and test results via task_done.\n\n");
        }
        sb.append(rawTask.strip());
        sb.append("\n\nIf you discover something that CONTRADICTS this task's premise or clearly matters beyond it, begin your final summary with 'WORTH NOTING: <it>' before the result.");
        return sb.toString();
    }

    private static boolean isUiSkill(Skill skill) {
        if (skill == null) return false;
        String n = skill.name();
        if ("ui-designer".equals(n) || "ui-critic".equals(n)) return true;
        for (String tag : skill.tags()) {
            String t = tag.toLowerCase(Locale.ROOT);
            if ("ui".equals(t) || "visual".equals(t) || "design".equals(t)) return true;
        }
        return false;
    }

    private static LoopOutcome defaultExecute(ExecutionContext ctx) throws Exception {
        long[] usage = new long[4];
        long startedAt = System.currentTimeMillis();
        DriveClient.countInto(usage);
        SavedModels.Entry ledgerEntry = SavedModels.choose(ctx.driveUrl(), ctx.model()).entry();
        boolean ok = false;
        try {
            DriveClient drive = new DriveClient(ctx.driveUrl(), ctx.model()).effort(ctx.effort());
            if (ctx.ceiling() != null) drive.ceiling(ctx.ceiling(), ctx.ceilingPrices());
            FamiliarLoop.Result r;
            if (ctx.mode() == SubagentMode.RESEARCH) {
                r = FamiliarMain.research(
                        ctx.fullTask() + "\n\nEnd with the URLs of the sources you actually used.",
                        "depth", drive, ctx.maxTurns(), null, ctx.workspace());
            } else {
                ToolRegistry tools = ctx.mode().readOnly()
                        ? ToolRegistry.readOnly(new PathScope(ctx.workspace()), null)
                        : ToolRegistry.standard(ctx.workspace());
                // Expose UI inspection and screenshot reading tools for UI designer / critic subagents
                if (isUiSkill(ctx.skill())) {
                    PathScope uiScope = tools.scope() != null ? tools.scope() : new PathScope(ctx.workspace());
                    tools.add(new ReadImageTool(uiScope))
                            .add(new UiInspectTool(ctx.workspace()));
                }
                // Expose read-only architectural map tools if an analysis exists for the project
                if (AnalysisAwareness.detect(ctx.projectRoot()) != null) {
                    tools.add(new QueryRepoMapTool(ctx.projectRoot()))
                            .add(new ImpactOfTool(ctx.projectRoot()));
                }
                r = new FamiliarLoop(drive, tools, ctx.workspace(), ctx.fullTask(), ctx.maxTurns(), new Library()).run();
            }
            ok = r.done();
            DriveClient.Tally tally = DriveClient.take(usage);
            double cost = ledgerEntry != null ? ledgerEntry.cost(usage) : 0.0;
            if (usage[0] + usage[3] > 0 || tally.unreported() > 0) {
                try {
                    Spend.record("subagent", ctx.projectRoot(), ledgerEntry, usage.clone(), cost,
                            (System.currentTimeMillis() - startedAt) / 1000, ok ? "done" : "failed",
                            null, ctx.model(), null,
                            tally.servedBy() == null ? Map.of() : tally.servedBy(), tally.unreported());
                } catch (IOException ignored) { }
            }
            String summary = (ok ? "done in " + r.turns() + " turns: " : "INCOMPLETE after " + r.turns() + " turns: ")
                    + (r.summary() == null ? "" : r.summary());
            return new LoopOutcome(ok, r.turns(), summary, cost);
        } finally {
            DriveClient.stopCounting();
        }
    }

    private record ResolvedDrive(String driveUrl, String model, String effort, double[] ceilingPrices, String visionFallbackNote) { }

    private static final class PolicyViolation extends Exception {
        PolicyViolation(String msg) { super(msg); }
    }

    private static ResolvedDrive resolveDrive(
            Path projectRoot,
            SubagentMode mode,
            String requestedModel,
            String skillModelHint,
            String defaultDriveUrl,
            String defaultModel,
            Ceiling ceiling
    ) throws PolicyViolation {
        String driveUrl = Config.get("CODEZAIKU_DELEGATE_DRIVE", defaultDriveUrl);
        String model = Config.get("CODEZAIKU_DELEGATE_MODEL", defaultModel);
        String effort = null;
        String visionFallbackNote = null;
        SavedModels.Entry chosen;
        String want = requestedModel != null && !requestedModel.isBlank() ? requestedModel.strip()
                : (skillModelHint != null && !skillModelHint.isBlank() ? skillModelHint.strip() : "");
        Config.invalidate();
        if (!want.isEmpty()) {
            if (want.equalsIgnoreCase("vision")) {
                SavedModels.Entry eyes = SavedModels.seeing(Auto.isPrivate(projectRoot));
                if (eyes != null) {
                    chosen = eyes;
                    driveUrl = eyes.drive();
                    model = eyes.model();
                } else {
                    chosen = SavedModels.choose(driveUrl, model).entry();
                    visionFallbackNote = "No dedicated vision-capable model was found (" + SavedModels.noEyesGuidance()
                            + "). Proceed using deterministic DOM/contrast findings and any readable audit metrics, and state clearly if screenshots could not be visually inspected.";
                }
            } else if (want.equalsIgnoreCase(Auto.NAME)) {
                SavedModels.Choice pick = SavedModels.choose(Auto.Job.of(
                        mode == SubagentMode.RESEARCH ? "research" : "code", "B", false, projectRoot));
                chosen = pick.entry();
                driveUrl = pick.drive();
                model = pick.model();
            } else {
                chosen = SavedModels.nameOk(want).isEmpty() ? SavedModels.get(want) : null;
                if (chosen == null) {
                    throw new PolicyViolation("No saved model named '" + want + "' — call inspect_models to list saved models.");
                }
                driveUrl = chosen.drive();
                model = chosen.model();
            }
            effort = chosen == null ? null : chosen.effort();
        } else {
            chosen = SavedModels.choose(driveUrl, model).entry();
            effort = chosen == null ? null : chosen.effort();
        }

        boolean external = SavedModels.hosted(driveUrl) || (!Bedrock.is(driveUrl) && !Ceiling.ownNetwork(driveUrl));
        if (Auto.isPrivate(projectRoot) && external) {
            throw new PolicyViolation("Project is marked private (.codezaiku/private) — cannot delegate to external/hosted model "
                    + model + " @ " + driveUrl + ".");
        }
        if (SavedModels.hosted(driveUrl) && !Bedrock.is(driveUrl) && DriveClient.keyFor(driveUrl) == null) {
            String host = DriveClient.hostOf(driveUrl);
            throw new PolicyViolation("No API key saved for " + (host == null ? driveUrl : host)
                    + " (codezaiku model key " + (host == null ? driveUrl : host) + " --file <path>).");
        }
        if (chosen != null) {
            String capWhy = Spend.capReached(chosen);
            if (capWhy != null) throw new PolicyViolation(capWhy);
        }
        double[] ceilingPrices = null;
        if (ceiling != null) {
            if (ceiling.stopped()) throw new PolicyViolation("Session budget ceiling has already been reached.");
            try {
                ceilingPrices = Ceiling.pricesFor(chosen, model, driveUrl);
            } catch (Ceiling.Unpriced e) {
                throw new PolicyViolation(e.getMessage() + " Set prices or run /budget off first.");
            }
        }
        return new ResolvedDrive(driveUrl, model, effort, ceilingPrices, visionFallbackNote);
    }

    private static Result failedResult(String id, String label, SubagentMode mode, String skill,
                                       String model, String driveUrl, long startedMs, String error) {
        return new Result(id, label, mode == null ? SubagentMode.EXPLORE : mode, skill, model, driveUrl,
                false, 0, 0.0, System.currentTimeMillis() - startedMs, "", null, null, List.of(), "", null, error);
    }

    private static String trimLabel(String task) {
        if (task == null) return "subagent";
        String s = task.strip().replaceAll("\\s+", " ");
        return s.length() > 40 ? s.substring(0, 37) + "..." : s;
    }
}
