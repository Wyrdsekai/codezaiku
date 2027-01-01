package org.codezaiku.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.analyze.AnalysisAwareness;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.drive.Auto;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.ModelTiers;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.library.Library;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.research.LibraryRegistry;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.ContactSheetTool;
import org.codezaiku.tools.FleetStatusTool;
import org.codezaiku.tools.ImpactOfTool;
import org.codezaiku.tools.LedgerTool;
import org.codezaiku.tools.ManageTaskTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.QueryRepoMapTool;
import org.codezaiku.tools.ReadDocumentTool;
import org.codezaiku.tools.ReadImageTool;
import org.codezaiku.tools.RemoteBackgroundTool;
import org.codezaiku.tools.RemoteExecTool;
import org.codezaiku.tools.RemoteReadImageTool;
import org.codezaiku.tools.RemoteReadTool;
import org.codezaiku.tools.RzTools;
import org.codezaiku.tools.ScheduleTool;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.ToolRegistry;
import org.codezaiku.tools.UiCritiqueTool;
import org.codezaiku.tools.UiInspectTool;
import org.codezaiku.tools.WebFetchTool;
import org.codezaiku.tools.WebSearchTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Shared execution engine for CodeZaiku subagents across {@code chat}, {@code web}, {@code run},
 * {@code analyze}, and {@code analyze build}.
 *
 * <p>Enforces the non-negotiable guardrails:
 * <ul>
 *   <li><b>Depth cap ({@code MAX_DEPTH = 1}):</b> child loops never receive {@code subagent},
 *       {@code subagent_message}, or {@code delegate} tools, preventing recursive agent trees.</li>
 *   <li><b>Declarative skill tool composition &amp; project trust boundary:</b> skills declare
 *       optional {@code tools} and {@code disallowed_tools} enforced at both schema and execution
 *       level; untrusted {@link Skill.Source#PROJECT} skills can never widen a read-only mode or
 *       unlock remote/fleet capabilities.</li>
 *   <li><b>Resumable follow-ups:</b> retains bounded {@link FamiliarLoop.Carried} state per
 *       completed subagent so the director can call {@code subagent_message} instead of starting
 *       from scratch.</li>
 *   <li><b>Shared spend ceiling, privacy, concurrency caps, and git worktree isolation.</b></li>
 * </ul>
 */
public final class SubagentRunner {

    private static final Logger log = LoggerFactory.getLogger(SubagentRunner.class);

    public static final int MAX_DEPTH = 1;
    public static final int MAX_TURNS = 100;
    public static final int DEFAULT_LOCAL_PARALLEL = 2;
    public static final int DEFAULT_HOSTED_PARALLEL = 4;
    private static final int MAX_RETAINED_SESSIONS = 24;

    private static final Set<String> MUTATING_TOOLS = Set.of(
            "write_file", "edit_file", "patch_file", "delete_file",
            "shell", "run_background", "remote_background", "remote_edit", "remote_write", "remote_transfer"
    );
    private static final Set<String> PRIVILEGED_CAPABILITIES = Set.of("remote", "fleet", "tasks", "schedule");

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final AtomicInteger SEQ = new AtomicInteger(0);
    private static final Map<String, ReentrantLock> WORKSPACE_WRITE_LOCKS = new ConcurrentHashMap<>();

    /** Optional parent-session handles forwarded to specialist subagents (RZ, tasks, remote hosts). */
    public record SessionContext(LibraryRegistry libraryRegistry, ChatTasks tasks) {
        public static final SessionContext EMPTY = new SessionContext(null, null);
    }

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
            double[] ceilingPrices,
            FamiliarLoop.Carried priorState,
            String followUpMessage,
            SessionContext sessionContext
    ) {
        /** Backwards-compatible 12-argument constructor for callers/tests without follow-up state. */
        public ExecutionContext(
                String id, Path workspace, Path projectRoot, SubagentMode mode, Skill skill,
                String fullTask, String driveUrl, String model, String effort,
                int maxTurns, Ceiling ceiling, double[] ceilingPrices
        ) {
            this(id, workspace, projectRoot, mode, skill, fullTask, driveUrl, model, effort,
                    maxTurns, ceiling, ceilingPrices, null, null, SessionContext.EMPTY);
        }
    }

    public record LoopOutcome(boolean done, int turns, String summary, double costUsd, FamiliarLoop.Carried carried) {
        public LoopOutcome(boolean done, int turns, String summary, double costUsd) {
            this(done, turns, summary, costUsd, null);
        }
    }

    private record RetainedSession(
            ExecutionContext lastCtx,
            FamiliarLoop.Carried carried
    ) { }

    private final LoopExecutor executor;
    private volatile SessionContext sessionContext = SessionContext.EMPTY;
    private volatile Consumer<String> progressSink;
    private final Map<String, AgentRecord> records = new ConcurrentHashMap<>();
    private final List<String> order = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, RetainedSession> retained = new ConcurrentHashMap<>();
    private final Deque<String> retainedOrder = new ArrayDeque<>();
    private final Map<Boolean, Semaphore> concurrency = new ConcurrentHashMap<>();

    public SubagentRunner() {
        this.executor = this::defaultExecute;
    }

    /** Package/test constructor accepting a custom {@link LoopExecutor} for fast hermetic tests. */
    public SubagentRunner(LoopExecutor executor) {
        this.executor = executor == null ? this::defaultExecute : executor;
    }

    /** Attaches parent session context (ResearchZosho registry, background task tracker) for specialist subagents. */
    public SubagentRunner sessionContext(SessionContext ctx) {
        this.sessionContext = ctx == null ? SessionContext.EMPTY : ctx;
        return this;
    }

    /** Registers a live line callback for subagent lifecycle and inner tool narration in CLI/Web UI. */
    public SubagentRunner onProgress(Consumer<String> sink) {
        this.progressSink = sink;
        return this;
    }

    private void emitProgress(String line) {
        Consumer<String> sink = progressSink;
        if (sink != null && line != null && !line.isBlank()) {
            try {
                sink.accept(line);
            } catch (RuntimeException ignored) { }
        }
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
                    req.ceiling(), target.ceilingPrices(), null, null, sessionContext);

            emitProgress("  ↳ [subagent " + id + " · " + mode.id()
                    + (resolvedSkill != null ? " · skill=" + resolvedSkill.name() : "")
                    + " · " + target.model() + "] " + label);

            DEPTH.set(DEPTH.get() + 1);
            LoopOutcome outcome;
            try {
                outcome = executor.execute(ctx);
            } finally {
                DEPTH.set(Math.max(0, DEPTH.get() - 1));
            }
            emitProgress("  ↳ [subagent " + id + " · " + (outcome.done() ? "done" : "incomplete")
                    + " · " + outcome.turns() + " turn(s) · " + ((System.currentTimeMillis() - startedMs) / 1000) + "s"
                    + (outcome.costUsd() > 0 ? String.format(Locale.ROOT, " · $%.3f", outcome.costUsd()) : "") + "]");

            retainSession(id, ctx, outcome.carried());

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

    /**
     * Sends a follow-up message to a previously completed subagent, resuming its retained
     * conversation state (and existing worktree checkout if still active) instead of starting fresh.
     */
    public Result message(String agentId, String followUp, int maxTurnsOverride) {
        long startedMs = System.currentTimeMillis();
        String id = agentId == null ? "" : agentId.strip();
        if (inSubagent()) {
            return failedResult(id, "follow-up", SubagentMode.EXPLORE, null, null, null, startedMs,
                    "Subagent nesting depth limit (" + MAX_DEPTH + ") reached.");
        }
        if (followUp == null || followUp.isBlank()) {
            return failedResult(id, "follow-up", SubagentMode.EXPLORE, null, null, null, startedMs,
                    "Follow-up message cannot be empty.");
        }
        AgentRecord rec = records.get(id);
        RetainedSession prev = retained.get(id);
        if (rec == null || prev == null) {
            return failedResult(id, "follow-up", SubagentMode.EXPLORE, null, null, null, startedMs,
                    "No resumable subagent found with id '" + id + "'.");
        }
        if ("merged".equals(rec.status()) || "discarded".equals(rec.status())) {
            return failedResult(id, rec.label(), rec.mode(), rec.skill(), rec.model(), prev.lastCtx().driveUrl(),
                    startedMs, "Subagent '" + id + "' worktree was already " + rec.status() + " and cannot be resumed.");
        }
        ExecutionContext prior = prev.lastCtx();
        // Follow-up messages resume an existing context, so default to a compact turn cap (10)
        // unless the caller passes an explicit max_turns override.
        int defaultFollowUpTurns = Math.min(10, prior.maxTurns());
        int turns = Math.max(1, Math.min(MAX_TURNS, maxTurnsOverride > 0 ? maxTurnsOverride : defaultFollowUpTurns));
        if (prior.ceiling() != null && prior.ceiling().stopped()) {
            return failedResult(id, rec.label(), rec.mode(), rec.skill(), rec.model(), prior.driveUrl(),
                    startedMs, "Session budget ceiling has already been reached.");
        }

        boolean hosted = !Ceiling.ownNetwork(prior.driveUrl());
        Semaphore gate = semaphoreFor(hosted);
        ReentrantLock writeLock = null;
        boolean acquired = false;
        try {
            gate.acquire();
            acquired = true;
            if (rec.mode() == SubagentMode.CODE || (rec.mode() == SubagentMode.WORKER && rec.worktree() == null)) {
                writeLock = WORKSPACE_WRITE_LOCKS.computeIfAbsent(prior.projectRoot().toString(), k -> new ReentrantLock());
                writeLock.lock();
            }

            String nextPrompt = followUp.strip();
            ExecutionContext nextCtx = new ExecutionContext(
                    id, prior.workspace(), prior.projectRoot(), prior.mode(), prior.skill(),
                    prior.fullTask() + "\n\nFollow-up instruction:\n" + nextPrompt,
                    prior.driveUrl(), prior.model(), prior.effort(), turns,
                    prior.ceiling(), prior.ceilingPrices(), prev.carried(), nextPrompt, sessionContext);

            emitProgress("  ↳ [subagent " + id + " · follow-up · " + prior.model() + "] " + trimLabel(nextPrompt));

            DEPTH.set(DEPTH.get() + 1);
            LoopOutcome outcome;
            try {
                outcome = executor.execute(nextCtx);
            } finally {
                DEPTH.set(Math.max(0, DEPTH.get() - 1));
            }
            emitProgress("  ↳ [subagent " + id + " · " + (outcome.done() ? "done" : "incomplete")
                    + " · " + outcome.turns() + " turn(s) · " + ((System.currentTimeMillis() - startedMs) / 1000) + "s"
                    + (outcome.costUsd() > 0 ? String.format(Locale.ROOT, " · $%.3f", outcome.costUsd()) : "") + "]");
            retainSession(id, nextCtx, outcome.carried() != null ? outcome.carried() : prev.carried());

            List<String> changedFiles = List.of();
            String diffStat = "";
            String branch = null;
            Path worktreePath = null;
            if (rec.worktree() != null) {
                WorktreePool.commitWorktreeChanges(rec.worktree(), "subagent(" + id + " follow-up): " + trimLabel(nextPrompt));
                changedFiles = WorktreePool.changedFiles(rec.worktree());
                diffStat = WorktreePool.diffStat(rec.worktree());
                branch = rec.worktree().branch();
                worktreePath = rec.worktree().worktreePath();
            }

            Path logPath = prior.projectRoot().resolve(".codezaiku").resolve("subagent-" + id + ".log");
            Result res = new Result(
                    id, rec.label(), rec.mode(), rec.skill(), rec.model(), prior.driveUrl(),
                    outcome.done(), outcome.turns(), outcome.costUsd(), System.currentTimeMillis() - startedMs,
                    outcome.summary() == null ? "" : outcome.summary(),
                    branch, worktreePath, changedFiles, diffStat, logPath, null);
            Descent.writeNoLinkIn(prior.projectRoot(), logPath, (res.digest() + "\n").getBytes(StandardCharsets.UTF_8));
            putRecord(new AgentRecord(id, rec.label(), rec.mode(), rec.skill(), rec.model(),
                    res.ok() ? "done" : "incomplete", rec.startedAt(), Instant.now(), res, rec.worktree()));
            return res;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failedResult(id, rec.label(), rec.mode(), rec.skill(), rec.model(), prior.driveUrl(),
                    startedMs, "Subagent follow-up interrupted.");
        } catch (Exception e) {
            return failedResult(id, rec.label(), rec.mode(), rec.skill(), rec.model(), prior.driveUrl(),
                    startedMs, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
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
            retained.remove(rec.id());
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
        retained.remove(rec.id());
        putRecord(new AgentRecord(rec.id(), rec.label(), rec.mode(), rec.skill(), rec.model(),
                "discarded", rec.startedAt(), rec.finishedAt(), rec.result(), null));
        return true;
    }

    private void retainSession(String id, ExecutionContext ctx, FamiliarLoop.Carried carried) {
        synchronized (retainedOrder) {
            retainedOrder.remove(id);
            retainedOrder.addLast(id);
            retained.put(id, new RetainedSession(ctx, carried));
            while (retainedOrder.size() > MAX_RETAINED_SESSIONS) {
                String oldest = retainedOrder.removeFirst();
                retained.remove(oldest);
            }
        }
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

    /**
     * Composes the subagent's {@link ToolRegistry} from its {@link SubagentMode}, declarative
     * {@link Skill#tools()}, and {@link Skill#disallowedTools()} denylist (enforced at both schema
     * advertisement and execution layers).
     *
     * <p>Trust boundary: a {@link Skill.Source#PROJECT} skill can narrow tools via
     * {@code disallowed_tools} or request safe workspace read/UI/ledger tools, but can NEVER unlock
     * privileged remote/fleet/task capabilities or mutating tools inside a read-only mode.
     */
    public static ToolRegistry composeTools(ExecutionContext ctx) {
        boolean readOnly = ctx.mode().readOnly();
        ToolRegistry tools = readOnly
                ? ToolRegistry.readOnly(new PathScope(ctx.workspace()), null)
                : ToolRegistry.standard(ctx.workspace());
        PathScope baseScope = tools.scope() != null ? tools.scope() : new PathScope(ctx.workspace());
        SessionContext sc = ctx.sessionContext() != null ? ctx.sessionContext() : SessionContext.EMPTY;
        Skill skill = ctx.skill();
        boolean projectSkill = skill != null && skill.source() == Skill.Source.PROJECT;

        Set<String> caps = new LinkedHashSet<>();
        if (skill != null) {
            caps.addAll(skill.tools());
            if (isUiSkill(skill)) {
                caps.add("read_image");
                caps.add("read_document");
                caps.add("ui_inspect");
                caps.add("ui_critique");
                if (!readOnly) caps.add("contact_sheet");
            }
        }
        if (ctx.mode() == SubagentMode.RESEARCH) {
            caps.add("web");
            caps.add("rz");
            caps.add("read_document");
        }

        for (String cap : caps) {
            if (projectSkill && PRIVILEGED_CAPABILITIES.contains(cap)) continue;
            switch (cap) {
                case "read_image" -> tools.add(new ReadImageTool(baseScope));
                case "read_document" -> tools.add(new ReadDocumentTool(baseScope));
                case "contact_sheet" -> {
                    if (!readOnly) tools.add(new ContactSheetTool(baseScope));
                }
                case "ui_inspect" -> tools.add(new UiInspectTool(ctx.workspace()));
                case "ui_critique" -> tools.add(new UiCritiqueTool(ctx.workspace(), baseScope));
                case "ledger" -> tools.add(new LedgerTool(ctx.projectRoot(), readOnly));
                case "web" -> tools.add(new WebSearchTool().focus(ctx.fullTask()))
                        .add(new WebFetchTool().focus(ctx.fullTask()));
                case "rz" -> {
                    LibraryRegistry reg = sc.libraryRegistry() != null ? sc.libraryRegistry() : new LibraryRegistry();
                    if (reg.hasAnyBackend() || (skill != null && "rz-researcher".equals(skill.name()))) {
                        List<Tool> rzTools = ctx.mode() == SubagentMode.EXPLORE
                                ? RzTools.shelfOnly(reg)
                                : RzTools.all(reg, sc.tasks());
                        for (Tool t : rzTools) tools.add(t);
                    }
                }
                case "fleet" -> {
                    if (RemoteOutside.hasAny(ctx.projectRoot())) {
                        tools.add(new FleetStatusTool(ctx.projectRoot()));
                    }
                }
                case "remote" -> {
                    if (RemoteOutside.hasAny(ctx.projectRoot())) {
                        tools.add(new FleetStatusTool(ctx.projectRoot()))
                                .add(new RemoteExecTool(ctx.projectRoot(), readOnly))
                                .add(new RemoteReadTool(ctx.projectRoot()))
                                .add(new RemoteReadImageTool(ctx.projectRoot()));
                        if (!readOnly && sc.tasks() != null) {
                            tools.add(new RemoteBackgroundTool(ctx.projectRoot(), sc.tasks()));
                        }
                    }
                }
                case "tasks" -> {
                    if (sc.tasks() != null) tools.add(new ManageTaskTool(sc.tasks(), readOnly));
                }
                case "schedule" -> {
                    if (!readOnly && sc.tasks() != null) tools.add(new ScheduleTool(sc.tasks(), baseScope));
                }
                default -> { /* exact tool names already present stay allowed; unknown names ignored cleanly */ }
            }
        }

        if (AnalysisAwareness.detect(ctx.projectRoot()) != null) {
            tools.add(new QueryRepoMapTool(ctx.projectRoot()))
                    .add(new ImpactOfTool(ctx.projectRoot()));
        }

        // Enforce disallowed_tools denylist AND read-only mode invariant at schema + execution layers
        if (skill != null) {
            for (String denied : skill.disallowedTools()) {
                tools.remove(denied);
            }
        }
        if (readOnly) {
            for (String m : MUTATING_TOOLS) tools.remove(m);
        }
        // Depth-cap invariant: a child subagent never receives delegation tools
        tools.remove(SubagentTool.NAME);
        tools.remove(SubagentMessageTool.NAME);
        tools.remove("delegate");
        return tools;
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

    private LoopOutcome defaultExecute(ExecutionContext ctx) throws Exception {
        long[] usage = new long[4];
        long startedAt = System.currentTimeMillis();
        // Save and restore any outer thread-local token counter (e.g. ChatRepl's chatUsage) so
        // synchronous subagents on the main thread never clear the parent session's /cost counter.
        long[] prevUsage = DriveClient.counting();
        DriveClient.countInto(usage);
        SavedModels.Entry ledgerEntry = SavedModels.choose(ctx.driveUrl(), ctx.model()).entry();
        boolean ok = false;
        // Isolate subagent streaming from any outer ChatRepl ThreadLocal onDelta/onThink callbacks
        // while keeping SSE active so long hosted reasoning turns do not idle-drop sockets.
        try (AutoCloseable ignored = DriveClient.silentStreaming()) {
            DriveClient drive = new DriveClient(ctx.driveUrl(), ctx.model()).effort(ctx.effort());
            if (ctx.ceiling() != null) drive.ceiling(ctx.ceiling(), ctx.ceilingPrices());
            FamiliarLoop.Result r;
            FamiliarLoop.Carried nextCarried = null;
            if (ctx.mode() == SubagentMode.RESEARCH
                    && (ctx.skill() == null || ctx.skill().tools().isEmpty())
                    && ctx.priorState() == null) {
                r = FamiliarMain.research(
                        ctx.fullTask() + "\n\nEnd with the URLs of the sources you actually used.",
                        "depth", drive, ctx.maxTurns(), null, ctx.workspace());
            } else {
                ToolRegistry tools = composeTools(ctx);
                if (progressSink != null) {
                    tools.listener(new ToolRegistry.Listener() {
                        @Override public void started(String callId, String tool, JsonNode args) {
                            String d = formatToolDetail(tool, args);
                            emitProgress("    [" + ctx.id() + "] · " + tool + (d.isEmpty() ? "" : "  " + d));
                        }
                        @Override public void finished(String callId, String tool, String result, boolean failed) {
                            if (failed) {
                                String first = result == null ? "" : result.strip().split("\\R", 2)[0];
                                if (first.length() > 90) first = first.substring(0, 87) + "...";
                                emitProgress("    [" + ctx.id() + "]   failed: " + first);
                            }
                        }
                    });
                }
                FamiliarLoop loop = new FamiliarLoop(drive, tools, ctx.workspace(), ctx.fullTask(), ctx.maxTurns(), new Library())
                        .subagent(ctx.mode().readOnly());
                if (ctx.priorState() != null && ctx.followUpMessage() != null && !ctx.followUpMessage().isBlank()) {
                    loop.carryOn(ctx.priorState(), ctx.followUpMessage());
                }
                r = loop.run();
                nextCarried = loop.carried();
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
                } catch (IOException ignored2) { }
            }
            String summary = (ok ? "done in " + r.turns() + " turns: " : "INCOMPLETE after " + r.turns() + " turns: ")
                    + (r.summary() == null ? "" : r.summary());
            return new LoopOutcome(ok, r.turns(), summary, cost, nextCarried);
        } finally {
            DriveClient.countInto(prevUsage);
        }
    }

    static String formatToolDetail(String tool, JsonNode args) {
        if (args == null || args.isMissingNode()) return "";
        String d;
        if ("search_code".equals(tool) && args.hasNonNull("pattern")) {
            String pat = args.get("pattern").asText("").strip();
            String p = args.hasNonNull("path") ? args.get("path").asText("").strip() : "";
            d = "\"" + pat + "\"" + (p.isEmpty() || ".".equals(p) ? "" : " in " + p);
        } else {
            d = args.hasNonNull("path") ? args.get("path").asText("")
                    : args.hasNonNull("command") ? args.get("command").asText("")
                    : args.hasNonNull("query") ? "\"" + args.get("query").asText("") + "\""
                    : args.hasNonNull("pattern") ? "\"" + args.get("pattern").asText("") + "\""
                    : args.hasNonNull("url") ? args.get("url").asText("") : "";
        }
        d = d.strip().replaceAll("\\s+", " ");
        return d.length() > 80 ? d.substring(0, 77) + "..." : d;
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
                SavedModels.Entry eyes = ModelRoles.resolve("vision", projectRoot);
                if (eyes != null) {
                    chosen = eyes;
                    driveUrl = eyes.drive();
                    model = eyes.model();
                } else {
                    chosen = SavedModels.choose(driveUrl, model).entry();
                    visionFallbackNote = "No dedicated vision-capable model was found (" + SavedModels.noEyesGuidance()
                            + "). Proceed using deterministic DOM/contrast findings and any readable audit metrics, and state clearly if screenshots could not be visually inspected.";
                }
            } else if (ModelRoles.isRole(want)) {
                SavedModels.Entry roleEntry = ModelRoles.resolve(want, projectRoot);
                if (roleEntry != null) {
                    chosen = roleEntry;
                    driveUrl = roleEntry.drive();
                    model = roleEntry.model();
                } else {
                    chosen = SavedModels.choose(driveUrl, model).entry();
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
        } else if (mode == SubagentMode.EXPLORE && !ModelRoles.configured("fast").isEmpty()) {
            // When the operator explicitly bound the 'fast' role (e.g. a local LAN server),
            // route unpinned read-only explore subagents to it automatically instead of keeping
            // them on the slower/paid director model.
            SavedModels.Entry roleEntry = ModelRoles.resolve("fast", projectRoot);
            if (roleEntry != null) {
                chosen = roleEntry;
                driveUrl = roleEntry.drive();
                model = roleEntry.model();
            } else {
                chosen = SavedModels.choose(driveUrl, model).entry();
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
