package org.codezaiku.run;

import org.codezaiku.AutoUpdate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.ask.AnswerTool;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.JobLine;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.exec.Without;
import org.codezaiku.drive.HttpSettings;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.codezaiku.AtEnd;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.mcp.McpJobs;
import org.codezaiku.redact.Redactor;
import org.codezaiku.review.ReviewReport;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.WebLedger;
import org.codezaiku.verify.ProjectTests;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Supplier;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.ToIntFunction;

/**
 * The {@code run} verb: one coding task, one machine-readable result, for a host driving CodeZaiku as
 * a subprocess.
 *
 * <p>The shape is set by the calling contract rather than by our other verbs:
 *
 * <pre>
 *   codezaiku run --text &lt;TASK|@FILE|-&gt; --output-format json --no-session -q [--provider p] [--model m]
 * </pre>
 *
 * <p>Three properties the caller depends on, each of which needed deliberate work:
 *
 * <ul>
 *   <li><b>stdout carries exactly one JSON document.</b> The coding path narrates to stdout
 *       (task mode, conventions, library size). Under {@code --output-format json} stdout is swapped
 *       to stderr for the duration of the run, so narration stays visible to a human tailing stderr
 *       without corrupting the document a parser is reading.
 *   <li><b>A kill still reports.</b> The caller hard-kills at its own wallclock limit. A run that dies
 *       having written five files must not report nothing, so a shutdown hook emits the same document
 *       with whatever the ledger holds, and kills descendant processes so nothing is orphaned.
 *   <li><b>{@code files} does not silently under-report.</b> The write ledger is exact for tool
 *       writes; the shell is unscoped. Where the workspace is a git repo the two are reconciled (see
 *       {@link WorkspaceFiles}) and {@code filesComplete} says whether the result is authoritative.
 * </ul>
 *
 * <p>What another coding agent sets when it hands work over, each optional and each with its own field after every field a run
 * without it has: the check the work is held to ({@code --check}, {@code --check-timeout}), a hand-back it can review
 * ({@code --report}), standing rules ({@code --rules}) and programs the job is without ({@code --without}), a ceiling on spend
 * ({@code --max-usd}), and a follow-up to the same job ({@code --keep}, then {@code --continue <id>}).
 */
public final class RunVerb {

    private static final ObjectMapper J = new ObjectMapper();

    public static void main(String[] args) {
        HttpSettings.apply();
        Args a;
        try {
            a = Args.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("codezaiku run: " + e.getMessage());
            System.exit(2);
            return;
        }
        start(a, RunVerb::execute);
    }

    /**
     * A job of this program's that ends in one document (a run, a review): its kill path in place first, the workspace read, narration
     * moved off stdout under {@code --output-format json}, the job, and its exit code. The same for every such job: what differs is
     * {@code job}, the work between the start and the document (the document itself is the state's, by the kind of job).
     */
    static void start(Args a, ToIntFunction<State> job) {
        Path workspace = a.workspace.toAbsolutePath().normalize();
        // The real stdout, captured before any redirection, so the document always lands on fd 1.
        PrintStream stdout = System.out;

        // The caller kills at its wallclock limit. Report what happened rather than dying silently,
        // and take child processes down with us — an orphaned build daemon outlives the run otherwise.
        //
        // Registered BEFORE the git baseline below, because that baseline shells out twice and a kill
        // arriving during it would otherwise find no hook installed and emit nothing at all. Measured:
        // a SIGTERM ~3s in produced zero bytes on stdout, which a parser reads as a crashed backend.
        var state = new State(a, workspace, stdout);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // One budget for the whole way from the signal to the document on stdout (run.kill_budget, 8 s, so that a 10-second grace
            // holds): every step is held to what is left of it, and the document keeps the last part for itself
            long by = System.currentTimeMillis() + killBudgetMs();
            AtEnd.programEnds();
            state.doing("ending");
            WorkspaceFiles.ENDS_BY = by - PRINT_RESERVE_MS;   // every git call of ours, on any thread, ends in time for the document
            within(by - DOCUMENT_RESERVE_MS, () -> { try { JobGroup.endAll(); } catch (RuntimeException ignored) { } });   // each job's group first
            killDescendants();
            long steps = by - DOCUMENT_RESERVE_MS;
            // what a command wrote into the repository's own git settings is put back before the document is written, so the document's
            // gitPutBack names it; nothing is printed (stdout is the document)
            within(steps, () -> { try { GitDirGuard.endAll(); } catch (RuntimeException ignored) { } });
            state.putRefsBackEnding(steps);   // --no-commit: within its budget and what is left, before the document that names it
            within(steps, AtEnd::runAll);     // the job's spend on the ledger as "stopped" (it prints nothing here)
            state.emitAtEnd(by);
            state.statusEnds(by);             // the status file's last write, within what is left; the document did not wait for it
            state.endJob();
        }, "codezaiku-run-shutdown"));
        McpJobs.endWithServer();   // a job an MCP server started for a call that waits for it ends with that server

        // Baseline for the file delta, so pre-existing uncommitted work is never attributed to us.
        state.baseline();

        if (a.json) {
            // Narration must not share the channel with the document. Sending it to stderr keeps it
            // for a human without a parser ever seeing it.
            System.setOut(a.quiet ? new PrintStream(PrintStream.nullOutputStream(), true, StandardCharsets.UTF_8)
                                  : new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        }

        int exit = job.applyAsInt(state);
        if (AtEnd.ending()) return;   // ended by a signal: the shutdown hook writes the document and the program ends with it
        System.exit(exit);
    }

    /**
     * Why a follow-up to job {@code id} in {@code workspace} is refused, in a sentence, before anything runs: no such job kept, past its
     * days, or done in another workspace; null when it may go on (whether another run holds it is known only when the job is taken).
     */
    static String continueRefusal(String id, Path workspace) {
        KeptJobs.Kept k = KeptJobs.load(id);
        if (k == null) return "No job " + id + " is kept here. A job is kept when its run had --keep (or the setting run.keep is on), for "
                + KeptJobs.days() + " days after its last round.";
        if (KeptJobs.expired(k)) return "Job " + id + " is past the " + KeptJobs.days() + " days a job is kept (its last round ended "
                + k.keptAt().toString().substring(0, 10) + "), so it cannot be continued.";
        Path was = Path.of(k.workspace());
        if (!WorkspaceFiles.sameFolder(was, workspace))
            return "Job " + id + " was done in " + k.workspace() + ", and this run is in " + workspace + ". Run the follow-up in " + k.workspace() + ".";
        return null;
    }

    /**
     * Why the command {@code codezaiku <verb> <argv…>} would be refused before any model call, in its own sentence: an option it does not
     * take, a value it refuses, a status file it cannot have, a follow-up to no job kept here, a ceiling on a model with no prices; null
     * when it would start. The same parsers and checks the command makes: for a caller that starts the command as a process of its own
     * and says a refusal at once (the MCP server).
     */
    public static String refusal(String verb, String[] argv) {
        Args a;
        try { a = verb.equals("review") ? Args.parseReview(argv) : verb.equals("ask") ? Args.parseAsk(argv) : Args.parse(argv); }
        catch (IllegalArgumentException e) { return e.getMessage(); }
        Path workspace = a.workspace.toAbsolutePath().normalize();
        if (a.continueId != null) { String why = continueRefusal(a.continueId, workspace); if (why != null) return why; }
        if (a.skill != null && !a.skill.isBlank() && SkillRegistry.find(workspace, a.skill).isEmpty()) {
            return "Unknown skill '" + a.skill + "'. Available skills: "
                    + String.join(", ", SkillRegistry.list(workspace).stream().map(Skill::name).toList());
        }
        if (a.maxUsd != null) return FamiliarMain.ceilingRefusal(verb.equals("run") ? "code" : "review", a.drive, a.model, workspace);   // an ask is priced as a review is
        return null;
    }

    /** The whole way from a signal to the document on stdout: run.kill_budget, 8 seconds (a 10-second grace holds with room). */
    static long killBudgetMs() { return Math.max(1, Config.getInt("CODEZAIKU_RUN_KILL_BUDGET", 8)) * 1000L; }
    /** Of that, what the steps before the document leave it: building it (git included) and printing it. */
    static final long DOCUMENT_RESERVE_MS = 1_500;
    /** Of that, what is kept for printing after the last git call has ended. */
    static final long PRINT_RESERVE_MS = 300;
    /** What the kill path keeps to write its own document, without git, when the main path took the document and has not printed it. */
    static final long OWN_DOCUMENT_RESERVE_MS = 700;

    /** {@code work} on a thread of its own, waited for until {@code deadline}; past it the way to the document goes on without it. */
    private static void within(long deadline, Runnable work) {
        Thread t = new Thread(work, "codezaiku-run-ending");
        t.setDaemon(true);
        t.start();
        try { t.join(Math.max(1, deadline - System.currentTimeMillis())); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /**
     * The job, from its options to its one document, in this process: what {@link #main} runs between its shutdown hook and its exit.
     * Returns the exit code, derived from the document's status.
     */
    static int execute(State state) {
        Args a = state.a;
        Path workspace = state.workspace;
        int exit;
        try {
            // A follow-up to a kept job: the same workspace, the earlier conversation. Refused in a sentence, before any model call.
            String why = a.continueId != null ? state.resume() : state.takeFresh();
            if (why != null) {
                state.error = why;
                state.emitIfFirst("failed", null, false);
                return 1;
            }
            String held = state.beginJob();
            if (held != null) {   // another job that is still running holds this worktree's branch: refused before any model call
                state.error = held;
                state.emitIfFirst("failed", null, false);
                return 1;
            }
            // Nobody waiting (--wait 0) lets best judgement take a model's free twin; the flag was read for the other verbs only,
            // and a host's batch job, the one job nobody waits for, could never say so (found 2026-10-17 by the free-twin check).
            FamiliarMain.waitFor(a.wait);   // given or not (-1): a program that runs several jobs keeps no earlier job's
            FamiliarMain.overseeWith(a.overseer);
            // Ask the project's own test suite what happened, or the check the caller named. Measured AFTER the loop, so it describes
            // the FINAL on-disk state — the loop's keep-best-green may restore an earlier snapshot at exit, and the document has to
            // describe the workspace the caller is about to sync, not an intermediate one. A plan only wrote nothing: nothing to check.
            // They run code the model wrote, so they are the job's commands too: inside the job's group, which ends after them, before
            // the end's own git (the loop's end runs this, JobGroup); a server a command left running for the tests is there for them,
            // and what they leave running is ended with the job and counted
            Throwable[] checkFailed = new Throwable[1];
            Runnable check = () -> {
                try {
                    if (!a.plan) state.doing("checking");
                    if (a.plan) {
                        state.verdict = null;
                    } else if (a.check != null) {
                        state.checkRan = ProjectTests.runCommand(workspace, a.check, a.checkTimeout);
                        state.verdict = state.checkRan.verdict();
                    } else if (a.report) {
                        ProjectTests.Run tests = ProjectTests.run(workspace);   // the same run as verdict(), with the command, for the hand-back
                        state.testsCommand = tests.command();
                        state.verdict = tests.verdict();
                    } else {
                        state.verdict = ProjectTests.verdict(workspace);
                    }
                    state.checked = true;
                } catch (RuntimeException | Error e) {
                    checkFailed[0] = e;
                }
            };
            FamiliarMain.Tracked t = FamiliarMain.runLoopTracked(
                    workspace, state.task(), a.drive, a.maxTurns, "none", state.mode(), a.model, null, state.terms().withBeforeEnd(check));
            // ended by a signal, the loop stops at once: the document is the shutdown hook's, as it always was, and no test suite runs now;
            // ended while the check or the tests ran: the document is the kill path's, and the round is not kept
            if (AtEnd.ending()) Thread.currentThread().join();
            state.tracked = t;
            if (checkFailed[0] instanceof RuntimeException re) throw re;
            if (checkFailed[0] instanceof Error er) throw er;
            if (!state.checked) throw new IllegalStateException("the job's check did not run before its end");
            // --no-commit: git as it was when the job began, the work in the working tree. The last thing before the document: the check and
            // the project's tests above run code the model wrote, so they are the job's commands too, and ran with the refs still closed
            state.doing("ending");
            state.putRefsBack();
            // ended by a signal while the put-back ran: the kill path writes the document (the put-back's account in it), and the round is not kept
            if (AtEnd.ending()) Thread.currentThread().join();
            String status = a.plan ? planStatus(t)
                    : a.check != null ? ResultDocument.statusForCheck(t.result().done(), state.verdict, state.checkRan != null && state.checkRan.timedOut(),
                            t.result().summary())
                    : ResultDocument.statusForRun(t.result().done(), state.verdict, t.result().summary());
            // Derived from the status so the exit code and the document can never contradict.
            exit = ResultDocument.exitFor(status);
            state.keep(t);
            state.emitIfFirst(status, t, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exit = 1;
        } catch (Ceiling.Unpriced | JobLine.NoPlace e) {
            // a ceiling asked for on a model with no prices, or no place in line within --wait: refused before anything was sent, in the
            // sentence that says so. Ended by a signal while it waited: the shutdown hook writes the document, which says so
            if (AtEnd.ending()) return 1;
            state.putRefsBack();
            state.error = e.getMessage();
            state.emitIfFirst("failed", state.tracked, false);
            exit = 1;
        } catch (RuntimeException | Error e) {
            // A crash must not look like a clean "nothing happened" — report it as a failure, with
            // whatever the run had already written still listed.
            if (AtEnd.ending()) return 1;   // the shutdown hook writes the document
            state.putRefsBack();
            state.error = e.toString();
            state.emitIfFirst("failed", state.tracked, false);
            exit = 1;
        } finally {
            if (!AtEnd.ending()) state.endJob();
        }
        return exit;
    }

    /**
     * The status of a plan-only job ({@code run --plan}): {@code planned} (exit 0) when a plan was handed over (or, when the hand-over
     * failed, the loop's own planning call made one); else {@code failed} when the model could not be reached, {@code incomplete} (exit 2)
     * otherwise, at the ceiling included.
     */
    static String planStatus(FamiliarMain.Tracked t) {
        FamiliarLoop.Plan p = t.end() == null ? null : t.end().plan();
        if (p != null && !p.steps().isEmpty()) return "planned";
        String summary = t.result().summary();
        if (summary != null && (summary.startsWith(ResultDocument.UNRECOVERABLE) || summary.startsWith(ResultDocument.DRIVE_UNAVAILABLE))) return "failed";
        return "incomplete";
    }

    /** Everything the document needs, reachable from both the normal path and the shutdown hook. */
    static final class State implements FamiliarLoop.Progress {
        final Args a;
        final Path workspace;
        final PrintStream out;
        /** Emitted once, by whichever of the normal path and the shutdown hook gets there first. */
        private final AtomicBoolean emitted = new AtomicBoolean(false);
        /** Counted down once the document is printed, by whichever path printed it. */
        private final CountDownLatch printed = new CountDownLatch(1);
        private final Object printLock = new Object();
        private boolean printedOnce, killPathPrints;   // under printLock
        /** Null until {@link #baseline()} runs, so a kill during startup degrades to "no git delta". */
        volatile WorkspaceFiles.Snapshot before;
        volatile FamiliarMain.Tracked tracked;
        volatile String error;
        volatile ProjectTests.Verdict verdict;
        /** When the run began: the network's refused tries are those of its commands from then on. */
        final long startedAt = System.currentTimeMillis();
        /** The caller's check as the verdict ran it (--check); null without one, or before it ran. */
        volatile ProjectTests.Ran checkRan;
        /** Whether the check or the project's tests ran, inside the job's group, at the loop's end (a plan: nothing to run). */
        volatile boolean checked;
        /** The project's own test command, when the verdict came from it and a hand-back was asked for. */
        volatile String testsCommand;
        /** The run's ceiling on spend (--max-usd, or on a follow-up the kept one); null without one. */
        volatile Ceiling ceiling;
        /** The job a later run may go on with: its id, its round, the earlier round's state, and whether this round was kept. */
        volatile String jobId;
        volatile KeptJobs.Kept earlier;
        volatile boolean kept;
        volatile String keptUntil;
        volatile Double totalCost;
        private volatile boolean marked;
        /** --no-commit: the repository as it was when the job began; null without the option, or before the job began. */
        volatile JobRefs refs;
        /** --no-commit in a folder that is no git repository: nothing to hold. */
        volatile boolean noRepository;
        /** A job that may commit, in a linked worktree: its branch held for it ({@link WorktreeBranch}); null where there is none. */
        volatile WorktreeBranch branch;
        /** A review: the findings reported so far (a kill still says them), and the review as it went once it ended. */
        volatile List<ReviewReport.Finding> found = List.of();
        volatile FamiliarMain.Reviewed reviewed;
        /** A review job's SARIF file, when the setting names one (CODEZAIKU_SARIF); null otherwise. */
        volatile FamiliarMain.SarifWritten sarif;
        /** A job that writes nothing (a review): the sandbox's sentence that the project was read-only to its commands; null where none. */
        volatile String readOnly;
        /** --status-file: what the job is doing, written while it runs; null without the option. */
        volatile StatusFile status;
        /** An ask: the answer as it was given (a kill still says what was placed), and the ask as it went once it ended. */
        volatile AnswerTool.Answer answer;
        volatile FamiliarMain.Asked asked;

        State(Args a, Path workspace, PrintStream out) {
            this.a = a;
            this.workspace = workspace;
            this.out = out;
            this.ceiling = a.maxUsd == null ? null : new Ceiling(a.maxUsd);
        }

        /**
         * Take the pre-run git reading. Separate from construction so the shutdown hook lands first. A job that writes nothing (a review,
         * a plan) is one before this, its first command: nothing is made for it in the project's environment folder, and its commands
         * are held to reading from the first.
         */
        void baseline() {
            if (a.review || a.plan || a.ask) readOnly = Sandbox.readOnly(workspace);
            if (a.statusFile != null && status == null) { status = new StatusFile(a.statusFile, this); status.begin(); }
            this.before = WorkspaceFiles.snapshot(workspace);
        }

        /** What the job is doing now, for its status file: waiting, checking, ending. Nothing without one; nothing is written here. */
        void doing(String what) { StatusFile s = status; if (s != null) s.state(what, null); }

        /** The program's end: the status file's last write waited for until {@code by}, and no longer; whether it was made (true without one). */
        boolean statusEnds(long by) { StatusFile s = status; return s == null || s.awaitEnded(by); }

        /**
         * The document so far, for the status file: by the builder that writes the document, as the kill path's is, without the readings
         * that take time (git's reading of the workspace is taken when the job ends; the files are the ledger's so far).
         */
        ObjectNode documentSoFar() {
            if (a.review) return ReviewVerb.document(this, "running", false, true);
            if (a.ask) return AskVerb.document(this, "running", false, true);
            return document("running", null, false, true);
        }

        /** The task of the job: this run's, or on a follow-up the first round's (the follow-up comes as the next message). */
        String task() { return earlier != null ? earlier.task() : a.text; }

        /** The mode: given, or on a follow-up the one the job ran in. */
        String mode() { return a.mode != null || earlier == null ? a.mode : earlier.mode(); }

        /** What the caller set for the job, for the loop. */
        FamiliarMain.JobTerms terms() {
            String follow = null;
            FamiliarLoop.Carried carried = null;
            if (earlier != null) {
                carried = earlier.carried();
                List<String> changed = KeptJobs.changed(earlier.files(), KeptJobs.fingerprints(workspace));
                boolean planned = earlier.options() != null && earlier.options().path("planned").asBoolean(false);
                String heading = !planned ? "FOLLOW-UP from whoever gave the task:\n"
                        : a.plan ? "FOLLOW-UP from whoever gave the task, on the plan you handed over. Plan again with these corrections, reading what you need:\n"
                        : "FOLLOW-UP from whoever gave the task, on the plan you handed over. Work that plan now, step by step, as corrected here:\n";
                follow = heading + a.text.strip() + "\n\n" + (changed.isEmpty()
                        ? "No file of the workspace changed since the earlier round ended."
                        : "These files of the workspace changed since the earlier round ended: " + String.join(", ", changed)
                          + ". Read each one before you change it: it holds what is on disk now, which may differ from what you wrote.");
            }
            WorktreeBranch wb = branch;
            String effectiveRules = a.rules;
            if (a.skill != null && !a.skill.isBlank()) {
                Skill s = SkillRegistry.find(workspace, a.skill).orElse(null);
                if (s != null) {
                    effectiveRules = (effectiveRules == null || effectiveRules.isBlank())
                            ? s.toPromptBlock()
                            : s.toPromptBlock() + "\n" + effectiveRules;
                }
            }
            return new FamiliarMain.JobTerms(a.check, a.checkTimeout, effectiveRules, a.without, a.report && !a.plan, ceiling, carried, follow, a.noCommit, a.plan, a.noWeb,
                    this, true, wb == null ? null : wb.kickoff(), null, a.skill);
        }

        /**
         * A follow-up to a kept job: the job read, and refused in a sentence when it is unknown, past its days, running now, or was done
         * in another workspace; the kept options hold where this run gives none. Null when the job goes on.
         */
        String resume() {
            String id = a.continueId;
            String why = continueRefusal(id, workspace);
            if (why != null) return why;
            KeptJobs.Kept k = KeptJobs.load(id);
            KeptJobs.Took took = KeptJobs.take(id);
            if (!took.taken()) return took.noLock() != null ? cannotLock(id, took) : "Job " + id + " is running now; continue it when that run has ended.";
            marked = true;
            a.adopt(k.options());
            if (ceiling == null && a.maxUsd != null) ceiling = new Ceiling(a.maxUsd);   // the kept amount, as this round's
            earlier = k;
            jobId = id;
            return null;
        }

        /**
         * A fresh job to keep (--keep, not a follow-up): taken to run in one atomic step, before any model call. Its id already kept for
         * the same workspace and not running: replaced (a host retries with the same id). Kept for another workspace, or running now:
         * refused in a sentence, returned. Null when the job goes on.
         */
        String takeFresh() {
            if (a.skill != null && !a.skill.isBlank() && SkillRegistry.find(workspace, a.skill).isEmpty()) {
                return "Unknown skill '" + a.skill + "'. Available skills: "
                        + String.join(", ", SkillRegistry.list(workspace).stream().map(Skill::name).toList());
            }
            if (!a.keep || earlier != null) return null;
            KeptJobs.prune();
            String id = a.taskId != null && !a.taskId.isBlank() ? a.taskId : KeptJobs.madeId();
            KeptJobs.Kept k = KeptJobs.load(id);
            if (k != null && !KeptJobs.expired(k) && !WorkspaceFiles.sameFolder(Path.of(k.workspace()), workspace))
                return "Job " + id + " is kept for " + k.workspace() + ", and this run is in " + workspace + ". Give this run another --task-id, "
                        + "or run it in " + k.workspace() + ".";
            KeptJobs.Took took = KeptJobs.take(id);
            if (!took.taken()) return took.noLock() != null ? cannotLock(id, took)
                    : "Job " + id + " is running now; start this one when that run has ended, or give it another --task-id.";
            jobId = id;
            marked = true;
            return null;
        }

        /**
         * The job's start: nothing asked of the web yet, its stand-ins on the PATH, and the repository read for --no-commit. Returns why the
         * job may not begin (another job still running holds this worktree's branch), or null.
         */
        String beginJob() {
            WebLedger.reset();
            if (a.noCommit) {
                // a job that cannot write (a review, a plan) reads the repository only to say what somebody else moved: it puts nothing back
                try { refs = a.review || a.plan ? JobRefs.beginReadsOnly(workspace) : JobRefs.begin(workspace); noRepository = refs == null; }
                catch (IOException e) { throw new IllegalStateException("--no-commit: the repository could not be read: " + e.getMessage(), e); }
            } else if (!a.review && !a.plan && !a.ask) {
                // a job that may commit, in a linked worktree: it commits on a detached HEAD with the repository's refs closed, and its
                // commits go on the worktree's branch at its end (the owner's decision; --open-refs or run.open_refs: as before)
                WorktreeBranch wb = WorktreeBranch.begin(workspace, "run" + (a.taskId != null ? " " + a.taskId : jobId != null ? " " + jobId : ""),
                        a.openRefs || WorktreeBranch.openBySetting());
                if (wb != null && wb.refusal() != null) return wb.refusal();
                branch = wb;
            }
            if (!a.without.isEmpty()) {
                try { Without.begin(workspace, a.without); }
                catch (IOException e) { throw new IllegalStateException("--without: the stand-ins could not be set up: " + e.getMessage(), e); }
            }
            return null;
        }

        /** --no-commit: what only this job can have moved put back, once, on whichever way the job ends first. */
        void putRefsBack() {
            WorktreeBranch wb = branch;
            if (wb != null) {
                try { wb.end(10 * 60_000L); } catch (RuntimeException e) { System.err.println("codezaiku run: the worktree's branch: " + e.getMessage()); }
            }
            JobRefs r = refs;
            if (r == null) return;
            try { r.end(10 * 60_000L); } catch (RuntimeException e) { System.err.println("codezaiku run: --no-commit: " + e.getMessage()); }
        }

        /**
         * The program is ending: the put-back within its budget ({@link JobRefs#killBudgetMs}, a pass under way waited for within it) and
         * within what is left before {@code until}. When it did not finish, the kill path has given up on it: no git of ours starts any
         * more, on any thread, and every one running is ended with what it started ({@link WorkspaceFiles#stopAll}); what was not put
         * back is in the document with the commands that do it by hand.
         */
        void putRefsBackEnding(long until) {
            WorktreeBranch wb = branch;
            if (wb != null) {
                long budget = Math.min(JobRefs.killBudgetMs(), until - System.currentTimeMillis());
                try { if (budget > 0) wb.end(budget); } catch (RuntimeException e) { /* the document says the end did not run */ }
                if (!wb.finished()) WorkspaceFiles.stopAll();
            }
            JobRefs r = refs;
            if (r == null) return;
            long budget = Math.min(JobRefs.killBudgetMs(), until - System.currentTimeMillis());
            try { if (budget > 0) r.end(budget); } catch (RuntimeException e) { /* the document says what was not put back */ }
            if (!r.finished()) WorkspaceFiles.stopAll();
        }

        /** The refusal when the home's file system takes no lock: said as that, never as a run that holds the job. */
        private static String cannotLock(String id, KeptJobs.Took took) {
            return "Job " + id + " cannot be kept or continued here: the file system of CodeZaiku's home did not take the lock that makes one run "
                    + "hold a job (" + took.noLock() + "), so whether another run holds it cannot be known. Run without --keep and --continue, "
                    + "or with a home on a local disk.";
        }

        /** The job's end, however it ended: its mark taken away; its commands find the programs again. */
        void endJob() {
            if (marked && jobId != null) KeptJobs.unmark(jobId);
            marked = false;
            Without.end(workspace);
            Sandbox.writable(workspace);
        }

        /** This round written down for a later one, when the job is kept; the document then says it can be continued. */
        void keep(FamiliarMain.Tracked t) {
            if (!(a.keep || earlier != null) || jobId == null) return;
            double round = roundCost(t);
            if (earlier != null && earlier.totalCost() != null) totalCost = earlier.totalCost() + round;
            else if (priced(t)) totalCost = round;
            if (t.end() == null || t.end().carried() == null) return;
            try {
                KeptJobs.Kept k = new KeptJobs.Kept(jobId, workspace.toString(), task(), Instant.now(), earlier == null ? 1 : earlier.round() + 1,
                        totalCost, a.keptOptions(), t.end().carried(), KeptJobs.fingerprints(workspace), t.end().mode());
                KeptJobs.save(k);
                kept = true;
                keptUntil = k.keptUntil();
            } catch (IOException | RuntimeException e) {
                System.err.println("codezaiku run: the job could not be kept for a follow-up: " + e.getMessage());
            }
        }

        private static boolean priced(FamiliarMain.Tracked t) { return t != null && t.run() != null && t.run().priced(); }

        /** What this round cost at the saved prices: the working model's and the overseer's. */
        private static double roundCost(FamiliarMain.Tracked t) {
            if (t == null) return 0;
            double c = t.run() != null && t.run().priced() ? t.run().cost() : 0;
            if (t.overseer() != null && t.overseer().priced()) c += t.overseer().cost();
            return c;
        }

        /** The document, by the main path and its error paths: built and printed by whichever of them takes it first. */
        void emitIfFirst(String status, FamiliarMain.Tracked t, boolean interrupted) {
            if (!emitted.compareAndSet(false, true)) return;
            print(build(status, t, interrupted), false);
        }

        /**
         * The kill path's document, by {@code by}. Not taken yet: the kill path builds it (its git held to what is left) and prints it.
         * Taken by the main path: its printing is waited for while time is left, and then the kill path writes its own without git, so
         * there is always one document and never two. No git of ours runs while it is printed.
         */
        void emitAtEnd(long by) {
            if (emitted.compareAndSet(false, true)) {
                ObjectNode d = build("failed", null, true);
                WorkspaceFiles.stopAll();
                print(d, true);
                return;
            }
            try { printed.await(Math.max(0, by - OWN_DOCUMENT_RESERVE_MS - System.currentTimeMillis()), TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            synchronized (printLock) {
                if (printedOnce) return;
                killPathPrints = true;   // from here the main path's document is not printed: the kill path's is
            }
            WorkspaceFiles.stopAll();   // the main path's git ends with it: what the document says of git is that it could not be read
            print(build("failed", null, true), true);
        }

        /** The document, or one that says it could not be built: a parser never reads silence. */
        private ObjectNode build(String status, FamiliarMain.Tracked t, boolean interrupted) {
            try { return document(status, t, interrupted); }
            catch (RuntimeException e) { return J.createObjectNode().put("status", "failed").put("error", "could not build the result document: " + e); }
        }

        /** Prints a document once: the first to get here prints, a later one prints nothing; once the kill path took it, only the kill path. */
        private void print(ObjectNode d, boolean killPath) {
            synchronized (printLock) {
                if (printedOnce || (killPathPrints && !killPath)) return;
                try {
                    out.println(J.writerWithDefaultPrettyPrinter().writeValueAsString(d));
                } catch (Exception e) {
                    out.println("{\"status\":\"failed\",\"error\":\"could not serialize result\"}");
                }
                out.flush();
                printedOnce = true;
                printed.countDown();
            }
            StatusFile s = status;
            if (s != null) s.ended(d);   // the status file's last write: "ended", with this document whole
        }

        /** Build the result document. Separate from emitting so the contract can be asserted directly. */
        ObjectNode document(String status, FamiliarMain.Tracked t, boolean interrupted) { return document(status, t, interrupted, false); }

        /** {@code soFar}: the document while the job runs (its status file), the files the ledger's so far and git not read. */
        ObjectNode document(String status, FamiliarMain.Tracked t, boolean interrupted, boolean soFar) {
            if (a.review) return ReviewVerb.document(this, status, interrupted, soFar);
            if (a.ask) return AskVerb.document(this, status, interrupted, soFar);
            if (t == null) t = tracked;
            StatusFile sf = this.status;
            List<String> ledger = t == null ? (soFar && sf != null ? sf.files() : List.of()) : t.files();
            boolean ledgerComplete = t != null && t.filesComplete();

            // Reconcile with git where we can. The ledger misses shell writes; the git delta misses
            // nothing but is only available in a repo — and not at all if we died before the baseline.
            var base = soFar ? null : before;
            List<String> fromGit = base == null ? List.of() : WorkspaceFiles.changedSinceOrNull(workspace, base);
            String why = base == null ? null : WorkspaceFiles.notRead();   // a git that did not answer within its limit now, and why
            boolean gitAvailable = base != null && base.available();
            // git was there at the start and could not be read now: the list is the ledger's, and the document says why; git that did not
            // answer at the start (a named pipe a job left where git reads, perhaps) is said too, never taken for a folder with no repository
            String gitUnread = soFar ? "so far: the files the job's own tools wrote; git's reading of the workspace is taken when the job ends"
                    : base != null && base.unread() != null ? base.unread() + " when the job began, so its files are the ones its own tools wrote"
                    : gitAvailable && fromGit == null
                    ? (AtEnd.ending() ? "git could not be read before the document was due: the program was being ended"
                    : why != null ? why + " at the end of the run, so its files are the ones its own tools wrote" : "git could not be read at the end of the run")
                    : null;
            if (fromGit == null) fromGit = List.of();
            List<String> files = WorkspaceFiles.merge(ledger, fromGit);

            // Built through ResultDocument, which the ACP surface also uses, so the two cannot drift.
            ResultDocument doc = ResultDocument.of(workspace, status)
                    .taskId(a.taskId)
                    .files(files)
                    .filesExcluded(WorkspaceFiles.lastExcludedCount())
                .fileProvenance(ledgerComplete, gitAvailable)
                    .filesUnread(gitUnread, ledgerComplete)
                    .turns(t == null ? null : t.result().turns())
                    .summary(t == null ? null : t.result().summary())
                    .interrupted(interrupted)
                    .error(errorNow(interrupted))
                    .model(t != null && t.run() != null ? t.run().model() : a.model == null ? Config.get("CODEZAIKU_MODEL", "local-model") : a.model)
                    .overseer(t != null && t.overseer() != null ? t.overseer().model() : null)
                    .provider(a.provider)
                    .savedModel(t != null && t.run() != null ? t.run().name() : null)
                    .host(t != null && t.run() != null ? t.run().host() : null)
                    .usage(t != null && t.run() != null ? t.run().usage() : null)
                    .cost(t != null && t.run() != null && t.run().priced() ? t.run().cost() : null)
                    .servedBy(t != null && t.run() != null ? t.run().servedBy() : null)
                    .networkRefused(ResultDocument.refusedSince(workspace, startedAt))
                    .git(ResultDocument.gitSince(workspace, startedAt))
                    .gitPutBack(ResultDocument.putBackSince(workspace, startedAt))
                    .verdict(verdict);
            // A job that ran its whole length on an assumed context window, no server having reported one: added after every field above.
            if (t != null && t.end() != null && t.end().assumedWindow() > 0) {
                ObjectNode w = J.createObjectNode();
                w.put("tokens", t.end().assumedWindow()).put("assumed", true).put("note", "no model server reported its context window during "
                        + "this job, so it ran on an assumed " + t.end().assumedWindow() + " tokens; set CODEZAIKU_CTX to the model's window");
                doc.add("contextWindow", w);
            }
            // What a copy of the loop's own could not do (a checkpoint not whole, the keep-best artifact not kept or not put back): added
            // after the fields above, present only when there is something to say.
            if (t != null && t.end() != null && !t.end().copies().isEmpty()) doc.add("copies", J.valueToTree(t.end().copies()));
            // The fields of the options the caller gave, each present only with its option, after every field above.
            if (a.check != null) doc.add("check", checkField());
            ObjectNode rules = rulesField();
            if (a.plan) doc.add("plan", planField(t, interrupted));
            else if (a.report) doc.add("report", reportField(t, interrupted, rules));
            if (a.plan) doc.add("readOnly", J.getNodeFactory().textNode(readOnly != null ? readOnly : Sandbox.noneForAReadingJob("plan")));
            doc.add("rules", rules);
            if (ceiling != null) doc.add("ceiling", ceilingField());
            // a .git naming a folder not the project's own: left closed, said once; so far, from what the job settled, never settling it here
            String gitFolder = soFar ? GitFolders.saidSoFar(workspace) : GitFolders.said(workspace);
            if (gitFolder != null) doc.add("gitFolder", J.getNodeFactory().textNode(gitFolder));
            List<String> sandboxPaths = Sandbox.found().on() ? RulePaths.said(workspace) : List.of();   // links met where rules are made: once each
            if (!sandboxPaths.isEmpty()) doc.add("sandboxPaths", J.valueToTree(sandboxPaths));
            String unguarded = GitDirGuard.unguarded(workspace);   // present only when the git guard could not run, or ran only in part: why
            if (unguarded != null) doc.add("gitGuard", J.getNodeFactory().textNode(unguarded));
            if (a.noCommit) doc.add("noCommit", noCommitField());
            WorktreeBranch wb = branch;
            if (wb != null) doc.add("worktreeBranch", wb.document());   // beside noCommit's: what the job's branch in a worktree came to
            if (jobId != null) doc.add("job", KeptJobs.document(jobId, earlier == null ? 1 : earlier.round() + 1, kept, keptUntil, totalCost));
            doc.add("line", lineField(soFar));   // where the job's place in line was; absent when nobody asked for one
            // round 7's field, so after every field that was there before it (web, every job's, stays last of all): present when anything
            // ran for the job; how many processes were still running at its end and were ended with it, and their names. The job's end
            // alone ends them: the document so far (its status file, written from the job's start) ends nothing, and has no such field
            // (round 13: its first write ended the job's group before any command, so nothing a command left was ended or counted)
            JobGroup.Ended left = soFar ? null : JobGroup.end(workspace);
            if (left != null) {
                ObjectNode l = J.createObjectNode();
                l.put("count", left.count());
                l.set("names", J.valueToTree(left.names()));
                l.put("grouped", left.grouped());
                String note = JobGroup.note(left);   // where it had no group; or where its group was ended from outside (round 12)
                if (note != null) l.put("note", note);
                if (left.failed() != null) l.put("failed", left.failed());   // round 8c: a look that could read none of what it found, said
                doc.add("leftRunning", l);
            }
            // round 10's, after every field before it: present only when the git guard could not make its last look at the job's end (or
            // its first, the job's commands running unguarded): what it put back without reading, what it could not, what the next job does
            ObjectNode guardEnd = soFar ? null : GitDirGuard.endField(workspace);
            if (guardEnd != null) doc.add("gitGuardEnd", guardEnd);
            // round 11's, after it: the files of the workspace that the repository's own settings send git to (a hooks folder, an included
            // settings file, a program a setting names) that the job's commands changed: told, not put back
            ArrayNode told = soFar ? null : GitDirGuard.toldField(workspace);
            if (told != null) doc.add("gitTold", told);
            doc.add("web", webField());   // every job's, after every other field: what it asked of the web, zeros when nothing
            return doc.build();
        }

        /**
         * The command that gave the verdict and how it ended: {command, exit, seconds, timedOut}; {command, ran: false} before it ran. A check
         * that ran out of time has a {@code note} after them, which says so and what it made of the job (round 13).
         */
        ObjectNode checkField() {
            ObjectNode c = J.createObjectNode();
            c.put("command", a.check);
            ProjectTests.Ran r = checkRan;
            if (r == null) { c.put("ran", false); return c; }
            c.put("exit", r.exit()).put("seconds", r.seconds()).put("timedOut", r.timedOut());
            if (r.timedOut()) c.put("note", timedOutNote(a.checkTimeout));
            return c;
        }

        /** What a check that did not finish within its limit made of the job, in words. */
        static String timedOutNote(int seconds) {
            int s = Math.max(1, seconds);
            return "the check did not finish within its limit of " + s + " second" + (s == 1 ? "" : "s") + ", so the job is reported as failed";
        }

        /** What was asked of the job beyond the task, and what happened: the standing rules, the programs it was without. Null when none. */
        ObjectNode rulesField() {
            if ((a.rules == null || a.rules.isBlank()) && a.without.isEmpty()) return null;
            ObjectNode o = J.createObjectNode();
            if (a.rules != null && !a.rules.isBlank()) o.putObject("standing").put("given", true).put("chars", a.rules.strip().length())
                    .put("where", "the system prompt, on every turn, after the project's conventions");
            if (!a.without.isEmpty()) {
                ObjectNode w = o.putObject("without");
                ArrayNode names = w.putArray("programs");
                a.without.forEach(names::add);
                ObjectNode called = w.putObject("called");
                Without.calls(workspace).forEach(called::put);
            }
            return o;
        }

        /**
         * The hand-back: the model's three lists (or why there are none), and beside them what the machine knows: whether the turn limit
         * was reached, which check ran last and how it ended, and the job's rules as they stood.
         */
        ObjectNode reportField(FamiliarMain.Tracked t, boolean interrupted, ObjectNode rules) {
            ObjectNode r = J.createObjectNode();
            FamiliarLoop.HandBack h = t == null || t.end() == null ? null : t.end().handBack();
            if (h == null) r.put("unavailable", interrupted ? "the job was ended before the hand-back" : "the job ended before the hand-back");
            else if (h.unavailable() != null) r.put("unavailable", h.unavailable());
            else {
                r.set("assumed", J.valueToTree(h.assumed()));
                r.set("notDone", J.valueToTree(h.notDone()));
                r.set("questions", J.valueToTree(h.questions()));
            }
            if (t != null) r.put("turnLimitReached", t.result().turns() >= a.maxTurns);
            ObjectNode last = J.createObjectNode();
            if (a.check != null) {
                last.put("command", a.check);
                ProjectTests.Ran c = checkRan;
                if (c == null) last.put("ran", false);
                else last.put("ran", !c.timedOut()).put("passed", !c.timedOut() && c.exit() == 0).put("exit", c.exit()).put("timedOut", c.timedOut());
            } else {
                if (testsCommand != null && !testsCommand.isBlank()) last.put("command", testsCommand);
                ProjectTests.Verdict v = verdict;
                last.put("ran", v != null && v.ran());
                if (v != null && v.ran()) last.put("passed", v.passed());
            }
            r.set("lastCheck", last);
            if (rules != null) r.set("rules", rules);
            return r;
        }

        /**
         * The plan a plan-only job handed over: {@code steps} (each {@code step}, a short sentence, and the {@code files} it touches), the
         * {@code check} it would run, the {@code unknowns} it would assume; {@code unavailable} says why there is none, and
         * {@code fromLoop} that the steps are the loop's own planning call's because the hand-over failed. Where another check stands
         * beside the plan's ({@code loopCheck}, the loop's own planning call's; or the one given with --check), {@code checkUsed} is the
         * one the next round is held to unless it is given its own.
         */
        ObjectNode planField(FamiliarMain.Tracked t, boolean interrupted) {
            ObjectNode o = J.createObjectNode();
            FamiliarLoop.Plan p = t == null || t.end() == null ? null : t.end().plan();
            ArrayNode steps = o.putArray("steps");
            if (p != null) for (FamiliarLoop.PlanStep st : p.steps()) {
                ObjectNode e = steps.addObject().put("step", st.step());
                ArrayNode f = e.putArray("files");
                st.files().forEach(f::add);
            }
            if (p != null && p.check() != null) o.put("check", p.check()); else o.putNull("check");
            ArrayNode u = o.putArray("unknowns");
            if (p != null) p.unknowns().forEach(u::add);
            if (p == null) o.put("unavailable", interrupted ? "the job was ended before the plan was handed over" : "the job ended before the plan was handed over");
            else if (p.unavailable() != null) o.put("unavailable", p.unavailable());
            if (p != null && p.fromLoop()) o.put("fromLoop", true);
            // Two checks: the one the loop's own planning call declared, or the one given with --check, beside the plan's. Both are said,
            // and checkUsed is the one the next round is held to when it is not given a --check of its own: the given one (a later round
            // keeps it), else the plan's (null: none). The loop's own is never used in the plan's place.
            String loopCheck = p == null ? null : p.loopCheck();
            boolean other = a.check != null && !a.check.equals(p == null ? null : p.check()) || loopCheck != null && !loopCheck.equals(p.check());
            if (p != null && other) {
                if (loopCheck != null && !loopCheck.equals(p.check())) o.put("loopCheck", loopCheck);
                String used = a.check != null ? a.check : p.check();
                if (used == null) o.putNull("checkUsed"); else o.put("checkUsed", used);
            }
            return o;
        }

        /**
         * What the job asked of the web by the harness's own doing: {@code allowed} (false with --no-web), {@code searches} and their
         * {@code queries} as asked, {@code pages} and their {@code addresses} as asked, {@code requests}: every request that left, and
         * {@code sent}: each one's host ({@code to}) and what it carried ({@code what}), the {@code library}'s questions, the
         * {@code seconds} spent asking, and {@code notCounted}: what this account does not hold. Every text in it is redacted. A job that
         * asked nothing says so with zeros.
         */
        ObjectNode webField() { return webField(WebLedger.asked(), !a.noWeb); }

        static ObjectNode webField(WebLedger.Asked w, boolean allowed) {
            ObjectNode o = J.createObjectNode();
            o.put("allowed", allowed);
            o.put("searches", w.queries().size());
            ArrayNode q = o.putArray("queries");
            w.queries().forEach(x -> q.add(Redactor.scrub(x)));
            o.put("pages", w.addresses().size());
            ArrayNode ad = o.putArray("addresses");
            w.addresses().forEach(x -> ad.add(Redactor.scrub(WebLedger.withoutQueries(x))));
            o.put("requests", w.sent().size());
            ArrayNode sent = o.putArray("sent");
            for (WebLedger.Sent s : w.sent()) sent.addObject().put("to", s.to()).put("what", Redactor.scrub(s.addresses() ? WebLedger.withoutQueries(s.what()) : s.what()));
            ArrayNode lib = o.putArray("library");
            w.library().forEach(x -> lib.add(Redactor.scrub(x)));
            o.put("seconds", Math.round(w.seconds() * 10) / 10.0);
            o.put("notCounted", WEB_NOT_COUNTED);
            return o;
        }

        /** What the web account does not hold, said in every document. */
        static final String WEB_NOT_COUNTED = "the downloads of a build tool the harness starts (a Gradle distribution, say) and whatever the "
                + "job's own commands send: they do not pass through the harness's web tools";

        /** The places the job holds in line; empty when no limit applied to it. */
        volatile List<JobLine.Place> places = List.of();
        /** What the job waits for in line, from the moment it begins to wait until it holds its places; null otherwise. */
        volatile JobLine.Waiting lineWait;

        // what the loop says as it goes: kept here, and told to the status file when there is one
        @Override public void turn(int turn, int maxTurns) { StatusFile s = status; if (s != null) s.turn(turn, maxTurns); }
        @Override public void step(String tool, JsonNode args) { StatusFile s = status; if (s != null) s.step(tool, args); }
        @Override public void check(String report) { StatusFile s = status; if (s != null) s.check(report); }
        @Override public void state(String state, String detail) { StatusFile s = status; if (s != null) s.state(state, detail); }
        @Override public void ledger(Supplier<List<String>> written) { StatusFile s = status; if (s != null) s.ledger(written); }
        @Override public void line(List<JobLine.Place> held) { places = held == null ? List.of() : List.copyOf(held); lineWait = null; }
        @Override public void lineWaiting(JobLine.Waiting w) { lineWait = w; }   // null: the wait is over, and it is not said as a wait
        @Override public void lineLearning(boolean learning) { lineLearning = learning; }

        /** True while the job holds every place of a server alone and its model loads there. */
        volatile boolean lineLearning;

        /**
         * The document's error: the one the job ended with, or, for a job that was ended while it waited for a place in line, the sentence
         * that says so (what it waited for, and how long).
         */
        String errorNow(boolean interrupted) {
            String e = error;
            if (e != null || !interrupted) return e;
            List<JobLine.Place> held = places;
            JobLine.Place alone = held.stream().filter(p -> p.counted() && p.jobsAtOnce() == 0).findFirst().orElse(null);
            if (lineLearning && alone != null) return "the job was ended while it held every place on " + alone.server()
                    + " alone and its model was loading there, for the server to say how many jobs it takes at once";
            JobLine.Waiting w = lineWait;
            if (held.isEmpty() && w != null) return w.ended();
            return null;
        }

        /**
         * Where the job stood in line: {@code server}, {@code model} (when the number is the model's own), {@code asked} (the number, or
         * auto), {@code jobsAtOnce} (the number gone by), {@code place}, {@code waitedSeconds}, and a {@code note} where the job ran
         * alone, or {@code counted} false where no count could be kept; {@code also} for its overseer's count when that is another. A
         * job that waits, or ended waiting, has {@code place} null and how long it waited ({@code waiting} true while it waits, in its
         * status file). Null when nobody asked for a place.
         */
        ObjectNode lineField(boolean soFar) {
            List<JobLine.Place> held = places;
            if (held.isEmpty()) {
                JobLine.Waiting w = lineWait;
                if (w == null) return null;
                ObjectNode o = J.createObjectNode().put("server", w.server());
                if (w.model() != null) o.put("model", w.model());
                o.put("asked", w.asked());
                if (w.jobsAtOnce() != null) o.put("jobsAtOnce", w.jobsAtOnce()); else o.putNull("jobsAtOnce");
                o.putNull("place").put("waitedSeconds", w.seconds());
                if (soFar) o.put("waiting", true);
                return o;
            }
            ObjectNode o = placeOf(held.get(0));
            if (held.size() > 1) {
                ArrayNode also = o.putArray("also");
                for (JobLine.Place p : held.subList(1, held.size())) also.add(placeOf(p));
            }
            return o;
        }

        ObjectNode lineField() { return lineField(false); }

        private static ObjectNode placeOf(JobLine.Place p) {
            ObjectNode o = J.createObjectNode().put("server", p.server());
            if (p.model() != null) o.put("model", p.model());
            o.put("asked", p.asked());
            if (!p.counted()) return o.put("counted", false).put("note", p.note());
            if (p.jobsAtOnce() == 0) o.putNull("jobsAtOnce"); else o.put("jobsAtOnce", p.jobsAtOnce());
            o.put("place", p.place()).put("waitedSeconds", p.waitedSeconds());
            if (p.note() != null) o.put("note", p.note());
            else if (p.jobsAtOnce() == 0) o.put("note", "it held every place on the server while its model loaded, for the server to say how many "
                    + "jobs it takes at once");
            return o;
        }

        /** What --no-commit did: the refs put back, from what to what, with the commits the job made; what else moved; a stash. */
        ObjectNode noCommitField() {
            JobRefs r = refs;
            if (r != null) return r.document();   // reading the document starts nothing
            ObjectNode o = J.createObjectNode();
            o.put("repository", !noRepository);
            if (noRepository) o.put("note", "the workspace is in no git repository: there is nothing to commit to");
            else o.put("note", "the job ended before it began: nothing was read or put back");
            return o;
        }

        /**
         * {amount, spent, assumed, stopped}: the ceiling; what the run spent against it; of that, what was taken as calls' worst cases
         * because their cost never came back; whether the job's work was stopped by it (a hand-back that did not fit says so in report).
         */
        ObjectNode ceilingField() {
            ObjectNode c = J.createObjectNode();
            c.put("amount", ceiling.amount()).put("spent", Math.round(ceiling.spent() * 10000) / 10000.0)
                    .put("assumed", Math.round(ceiling.assumed() * 10000) / 10000.0).put("stopped", ceiling.stopped());
            return c;
        }
    }

    /**
     * Kill anything this process started, so a hard kill leaves no build or test daemon behind.
     *
     * <p>The descendant set is snapshotted ONCE and both passes act on that same list. Re-enumerating
     * after the polite pass loses processes rather than killing them: destroying an intermediate shell
     * reparents its own children to init, which takes them out of our descendant tree while they are
     * still running. Measured — a `sleep 240` under `bash -lc` survived SIGTERM until this was fixed.
     */
    private static void killDescendants() {
        try {
            // the put-back's own git (--no-commit) is left to finish, with what it started: the branch is put back before the document
            Set<Long> spare = new HashSet<>(WorkspaceFiles.SPARED);
            for (Long pid : WorkspaceFiles.SPARED) ProcessHandle.of(pid).ifPresent(h -> h.descendants().forEach(d -> spare.add(d.pid())));
            // an update this program started goes on after it: it installs beside the running version and touches nothing of the job
            spare.addAll(AutoUpdate.spared());
            List<ProcessHandle> kids = ProcessHandle.current().descendants().filter(h -> !spare.contains(h.pid())).toList();
            kids.forEach(ProcessHandle::destroy);
            Thread.sleep(200);                              // a moment to go down politely
            for (ProcessHandle h : kids) {
                if (h.isAlive()) h.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // Shutdown is best-effort; never throw out of a hook.
        }
    }

    /** The parsed command line. Unknown flags are tolerated so the caller can pass extras safely. */
    public static final class Args {
        String text;
        String taskId;
        String provider;
        String model;
        String mode;
        String drive = Config.get("CODEZAIKU_DRIVE", "http://localhost:8200");
        Path workspace = Path.of(".");
        int maxTurns = Config.getInt("CODEZAIKU_RUN_MAX_TURNS", 40);
        boolean json;
        boolean quiet;
        /** --wait <minutes>: how long somebody will wait for this job; 0 = nobody is, and best judgement may take a slower or free model. -1 = not given. */
        double wait = -1;
        /** --overseer <saved name>: the model that plans and reviews while --model does the work. */
        String overseer;
        /** --check <command>: the check of the job; null = the project's own tests, found by the harness, as before. */
        String check;
        /** --check-timeout <seconds>: the limit of each run of the check. */
        int checkTimeout = 180;
        /** --report: one call after the run for the model's hand-back. */
        boolean report;
        /** --rules <text|@FILE>: the caller's standing rules for the job. */
        String rules;
        /** --skill <name>: specialist skill (e.g. ui-designer, verifier) pinned into standing instructions. */
        String skill;
        /** --without <name>[,<name>…]: programs the job's commands do not have; the setting run.without gives the default. */
        List<String> without = Without.parse(Config.get("CODEZAIKU_RUN_WITHOUT", ""));
        /** --max-usd <amount>: the most the run may spend. */
        Double maxUsd;
        /** --keep: keep the job for a follow-up; the setting run.keep turns it on for every run. */
        boolean keep = KeptJobs.keepByDefault();
        /** --no-commit: at the job's end git is as it was when it began, and the work is in the working tree. */
        boolean noCommit;
        /** --open-refs: in a linked worktree, the repository's refs open to the job's commands as before (WorktreeBranch). */
        boolean openRefs;
        /** --continue <id>: a follow-up to a kept job; --text is the follow-up. */
        String continueId;
        /** The options this command line gave, by name: on a follow-up, the kept ones hold where these do not. */
        final Set<String> given = new LinkedHashSet<>();
        /** A review ({@code codezaiku review} as a job): its scope (a git ref or range, or {@code @patch}; null for the whole project). */
        boolean review;
        String scope;
        /** --uncommitted: a review of the working tree against HEAD, new files included. */
        boolean uncommitted;
        /** --plan: the job reads and hands over a plan; nothing is written. Never kept: a follow-up plans again only when it says so. */
        boolean plan;
        /** --no-web: the harness makes no web search, fetches no page and asks the library nothing for this job; the setting run.no_web gives the default. */
        boolean noWeb = Config.isOn("CODEZAIKU_RUN_NO_WEB", false);
        /** --brief <text|@FILE>: what the reviewer is asked to look for, in the caller's words. */
        String brief;
        /** --status-file <path>: where the harness writes what the job is doing while it runs; null without it. */
        Path statusFile;
        /** An ask ({@code codezaiku ask}): a question about the code, answered by reading; --text is the question. */
        boolean ask;

        /** One option of a job's command line: the value it takes, as the usage text names it (null: it takes none), and what it sets. */
        record Opt(String value, BiConsumer<Args, String> set) { }

        /**
         * The options every job of this program takes (a run, a review): the one table both parsers read, and the one the usage text and
         * the skill are held to (UsageListsEveryOptionTest, SkillFilesTest). Each sets its field; a value it refuses is said in a sentence.
         */
        static final Map<String, Opt> SHARED = new LinkedHashMap<>();
        /** Run's own options. A review refuses them in a sentence, rather than leave one unheard. */
        static final Map<String, Opt> RUN_OWN = new LinkedHashMap<>();
        /** An ask's own options, besides the shared ones: the question, and the project as a folder. */
        static final Map<String, Opt> ASK_OWN = new LinkedHashMap<>();
        /** A review's own options, besides the shared ones. */
        static final Map<String, Opt> REVIEW_OWN = new LinkedHashMap<>();
        static {
            SHARED.put("--task-id", new Opt("<id>", (a, v) -> a.taskId = v));
            SHARED.put("--provider", new Opt("<name>", (a, v) -> a.provider = v));
            SHARED.put("--model", new Opt("<saved name|id>", (a, v) -> a.model = v));
            SHARED.put("--drive", new Opt("<address>", (a, v) -> a.drive = v));
            SHARED.put("--max-turns", new Opt("<n>", (a, v) -> a.maxTurns = Integer.parseInt(v)));
            SHARED.put("--wait", new Opt("<minutes>", (a, v) -> a.wait = Double.parseDouble(v)));
            SHARED.put("--output-format", new Opt("json", (a, v) -> a.json = "json".equalsIgnoreCase(v)));
            SHARED.put("-q", new Opt(null, (a, v) -> a.quiet = true));
            SHARED.put("--quiet", new Opt(null, (a, v) -> a.quiet = true));
            SHARED.put("--no-session", new Opt(null, (a, v) -> { }));   // accepted and ignored: we hold no session state, so there is nothing to disable
            SHARED.put("--rules", new Opt("<text|@FILE>", (a, raw) -> {
                a.rules = raw.startsWith("@") && !raw.startsWith("@@") ? readFile(raw, "--rules") : raw.startsWith("@@") ? raw.substring(1) : raw;
                if (a.rules.isBlank()) throw new IllegalArgumentException("--rules " + raw + ": the rules are empty");
            }));
            SHARED.put("--without", new Opt("<name>[,<name>…]", (a, v) -> {
                a.without = Without.parse(v);
                for (String n : a.without) if (!Without.nameOk(n)) throw new IllegalArgumentException("--without " + n + ": a program's name, with no path");
            }));
            SHARED.put("--no-web", new Opt(null, (a, v) -> a.noWeb = true));
            SHARED.put("--status-file", new Opt("<path>", (a, v) -> a.statusFile = Path.of(v)));
            SHARED.put("--max-usd", new Opt("<amount>", (a, raw) -> {
                a.maxUsd = Double.parseDouble(raw.strip().replace("$", ""));
                if (!(a.maxUsd > 0) || a.maxUsd.isInfinite()) throw new IllegalArgumentException("--max-usd is an amount of dollars above 0, for example 0.50");
            }));

            RUN_OWN.put("--text", new Opt("<task|@FILE|->", (a, v) -> a.rawText = v));
            RUN_OWN.put("-t", new Opt("<task|@FILE|->", (a, v) -> a.rawText = v));
            RUN_OWN.put("--mode", new Opt("artifact", (a, v) -> a.mode = v));
            RUN_OWN.put("--workspace", new Opt("<folder>", (a, v) -> a.workspace = Path.of(v)));
            RUN_OWN.put("-C", new Opt("<folder>", (a, v) -> a.workspace = Path.of(v)));
            RUN_OWN.put("--overseer", new Opt("<saved name>", (a, v) -> a.overseer = v));
            RUN_OWN.put("--check", new Opt("<command>", (a, v) -> {
                a.check = v.strip();
                if (a.check.isEmpty()) throw new IllegalArgumentException("--check needs a command");
            }));
            RUN_OWN.put("--check-timeout", new Opt("<seconds>", (a, v) -> {
                a.checkTimeout = Integer.parseInt(v.strip());
                if (a.checkTimeout < 1) throw new IllegalArgumentException("--check-timeout is a number of seconds, 1 or more");
            }));
            RUN_OWN.put("--report", new Opt(null, (a, v) -> a.report = true));
            RUN_OWN.put("--plan", new Opt(null, (a, v) -> a.plan = true));
            RUN_OWN.put("--keep", new Opt(null, (a, v) -> a.keep = true));
            RUN_OWN.put("--no-commit", new Opt(null, (a, v) -> a.noCommit = true));
            RUN_OWN.put("--open-refs", new Opt(null, (a, v) -> a.openRefs = true));
            RUN_OWN.put("--skill", new Opt("<name>", (a, v) -> {
                a.skill = v.strip();
                if (a.skill.isEmpty()) throw new IllegalArgumentException("--skill needs a skill name");
            }));
            RUN_OWN.put("--continue", new Opt("<id>", (a, v) -> {
                a.continueId = v.strip();
                if (a.continueId.isEmpty()) throw new IllegalArgumentException("--continue needs a job id");
            }));

            ASK_OWN.put("--text", new Opt("<question|@FILE>", (a, v) -> a.rawText = v));
            ASK_OWN.put("-t", new Opt("<question|@FILE>", (a, v) -> a.rawText = v));
            ASK_OWN.put("-C", new Opt("<folder>", (a, v) -> a.workspace = Path.of(v)));
            ASK_OWN.put("--workspace", new Opt("<folder>", (a, v) -> a.workspace = Path.of(v)));
            REVIEW_OWN.put("--uncommitted", new Opt(null, (a, v) -> a.uncommitted = true));
            REVIEW_OWN.put("--no-commit", new Opt(null, (a, v) -> { }));   // in force for every review: a review never moves a ref
            REVIEW_OWN.put("--brief", new Opt("<text|@FILE>", (a, raw) -> {
                a.brief = raw.startsWith("@") && !raw.startsWith("@@") ? readFile(raw, "--brief") : raw.startsWith("@@") ? raw.substring(1) : raw;
                if (a.brief.isBlank()) throw new IllegalArgumentException("--brief " + raw + ": the brief is empty");
            }));
        }

        /** One option of the table as another surface reads it: its name, and the value it takes as the usage text names it (null: none). */
        public record Option(String name, String value) { }

        /** The options {@code verb} ({@code run}, {@code review} or {@code ask}) takes, in the table's order, with their values. */
        public static List<Option> options(String verb) {
            List<Option> out = new ArrayList<>();
            Map<String, Opt> own = verb.equals("review") ? REVIEW_OWN : verb.equals("ask") ? ASK_OWN : RUN_OWN;
            for (var e : SHARED.entrySet()) out.add(new Option(e.getKey(), e.getValue().value()));
            for (var e : own.entrySet()) out.add(new Option(e.getKey(), e.getValue().value()));
            return out;
        }

        /** The options {@code verb} ({@code run} or {@code review}) takes, from the table its parser reads. */
        static Set<String> takes(String verb) {
            Set<String> all = new LinkedHashSet<>(SHARED.keySet());
            all.addAll(verb.equals("review") ? REVIEW_OWN.keySet() : verb.equals("ask") ? ASK_OWN.keySet() : RUN_OWN.keySet());
            return all;
        }

        /** The task's words as given, before an {@code @file} or {@code -} is read. */
        private String rawText;

        /** {@code flag} from {@code table}, its value taken from what follows it: the index of the last word taken; -1 when the table has no such option. */
        private int take(Map<String, Opt> table, String[] argv, int i) {
            Opt o = table.get(argv[i]);
            if (o == null) return -1;
            String v = o.value() == null ? null : need(argv, ++i, argv[i - 1]);
            o.set().accept(this, v);
            return i;
        }

        static Args parse(String[] argv) {
            Args a = new Args();
            for (int i = 0; i < argv.length; i++) {
                String flag = argv[i];
                int at = a.take(SHARED, argv, i);
                if (at < 0) at = a.take(RUN_OWN, argv, i);
                if (at >= 0) i = at;
                // anything else is a word of the task, or an extra flag from a newer caller: ignoring it is kinder than failing a run over a
                // flag that does not change what we do
                else if (a.rawText == null && !flag.startsWith("-")) a.rawText = flag;
                if (flag.startsWith("--") || SHARED.containsKey(flag)) a.given.add(flag);
            }
            String rawText = a.rawText;
            if (rawText == null || rawText.isBlank()) {
                throw new IllegalArgumentException(a.continueId != null ? "--text <FOLLOW-UP|@FILE|-> is required with --continue" : "--text <TASK|@FILE|-> is required");
            }
            a.text = resolveText(rawText);
            if (a.text.isBlank()) {
                throw new IllegalArgumentException("--text " + rawText + ": the task is empty");
            }
            a.refuseStatusFile();
            return a;
        }

        /** A status file the job cannot have (its folder missing, a path inside the workspace) is refused before anything runs. */
        void refuseStatusFile() {
            if (statusFile == null) return;
            String why = StatusFile.refusal(statusFile, workspace);
            if (why != null) throw new IllegalArgumentException(why);
        }

        /**
         * {@code codezaiku review <project> [gitRef] [drive] [maxTurns]} with the options of a job: the positional form as it was, the
         * shared options, and its own ({@code --uncommitted}, {@code --brief}). A review never moves a ref: --no-commit's hold is in force
         * always (the option is taken, and changes nothing). An option of run alone is refused in a sentence.
         */
        static Args parseReview(String[] argv) {
            Args a = new Args();
            a.review = true;
            a.noCommit = true;
            a.keep = false;
            a.maxTurns = 30;
            List<String> positional = new ArrayList<>();
            for (int i = 0; i < argv.length; i++) {
                String flag = argv[i];
                int at = a.take(SHARED, argv, i);
                if (at < 0) at = a.take(REVIEW_OWN, argv, i);
                if (at >= 0) i = at;
                else if (RUN_OWN.containsKey(flag)) throw new IllegalArgumentException(flag + " is an option of run, not of review");
                // a review takes its scope, drive and turns by their place: an option it does not know is refused, never left to shift
                // its value into one of them
                else if (flag.startsWith("-")) throw new IllegalArgumentException(flag + " is not an option of review");
                else positional.add(flag);
                if (flag.startsWith("--") || SHARED.containsKey(flag)) a.given.add(flag);
            }
            if (positional.isEmpty()) throw new IllegalArgumentException("the project to review is required: codezaiku review <project> [gitRef] [drive]");
            a.workspace = Path.of(positional.get(0));
            if (positional.size() > 1 && !positional.get(1).isBlank()) a.scope = positional.get(1);
            if (positional.size() > 2 && !positional.get(2).isBlank()) a.drive = positional.get(2);   // as the positional form took it
            if (positional.size() > 3) a.maxTurns = Integer.parseInt(positional.get(3));
            if (a.uncommitted && a.scope != null) throw new IllegalArgumentException("--uncommitted and " + a.scope + " are two scopes: give one");
            a.text = "review";
            a.refuseStatusFile();
            return a;
        }

        /**
         * {@code codezaiku ask <project> --text <question|@FILE>}: the project by its place (or -C, or the folder the command runs in), the
         * question, the shared options. An option of run or review alone, or one ask does not know, is refused in a sentence.
         */
        static Args parseAsk(String[] argv) {
            Args a = new Args();
            a.ask = true;
            a.keep = false;
            a.noWeb = true;   // an ask uses no web: it has no web tool and no research pass
            a.maxTurns = 30;
            List<String> positional = new ArrayList<>();
            for (int i = 0; i < argv.length; i++) {
                String flag = argv[i];
                int at = a.take(SHARED, argv, i);
                if (at < 0) at = a.take(ASK_OWN, argv, i);
                if (at >= 0) i = at;
                else if (RUN_OWN.containsKey(flag)) throw new IllegalArgumentException(flag + " is an option of run, not of ask");
                else if (REVIEW_OWN.containsKey(flag)) throw new IllegalArgumentException(flag + " is an option of review, not of ask");
                else if (flag.startsWith("-")) throw new IllegalArgumentException(flag + " is not an option of ask");
                else positional.add(flag);
                if (flag.startsWith("--") || SHARED.containsKey(flag)) a.given.add(flag);
            }
            if (positional.size() > 1) throw new IllegalArgumentException("one project, then the options: codezaiku ask <project> --text <question|@FILE>");
            if (!positional.isEmpty()) a.workspace = Path.of(positional.get(0));
            if (a.rawText == null || a.rawText.isBlank()) throw new IllegalArgumentException("--text <QUESTION|@FILE> is required");
            a.text = resolveText(a.rawText);
            if (a.text.isBlank()) throw new IllegalArgumentException("--text " + a.rawText + ": the question is empty");
            a.refuseStatusFile();
            return a;
        }

        /** The options a later round of the job takes when it does not give them again. */
        ObjectNode keptOptions() {
            ObjectNode o = J.createObjectNode();
            if (check != null) o.put("check", check);
            o.put("checkTimeout", checkTimeout);
            if (rules != null) o.put("rules", rules);
            if (skill != null && !skill.isBlank()) o.put("skill", skill);
            ArrayNode w = o.putArray("without");
            without.forEach(w::add);
            o.put("report", report);
            o.put("noCommit", noCommit);
            if (openRefs) o.put("openRefs", true);   // only when given: a kept job of before reads as it did
            o.put("planned", plan);   // what the round was: a later round reads it, and plans again only with its own --plan
            o.put("noWeb", noWeb);
            if (maxUsd != null) o.put("maxUsd", maxUsd);
            o.put("maxTurns", maxTurns);
            if (model != null) o.put("model", model);
            if (overseer != null) o.put("overseer", overseer);
            o.put("drive", drive);
            if (provider != null) o.put("provider", provider);
            return o;
        }

        /** A follow-up: the kept options, where this command line does not give its own. */
        void adopt(ObjectNode kept) {
            if (kept == null) return;
            if (!given.contains("--check") && kept.has("check")) check = kept.path("check").asText();
            if (!given.contains("--check-timeout") && kept.has("checkTimeout")) checkTimeout = kept.path("checkTimeout").asInt(checkTimeout);
            if (!given.contains("--rules") && kept.has("rules")) rules = kept.path("rules").asText();
            if (!given.contains("--skill") && kept.has("skill")) skill = kept.path("skill").asText();
            if (!given.contains("--without") && kept.has("without")) { List<String> w = new ArrayList<>(); kept.path("without").forEach(n -> w.add(n.asText())); without = w; }
            if (!given.contains("--report") && kept.has("report")) report = kept.path("report").asBoolean(false);
            if (!given.contains("--no-commit") && kept.has("noCommit")) noCommit = kept.path("noCommit").asBoolean(false);
            if (!given.contains("--open-refs") && kept.has("openRefs")) openRefs = kept.path("openRefs").asBoolean(false);
            if (!given.contains("--no-web") && kept.has("noWeb")) noWeb = kept.path("noWeb").asBoolean(false);
            if (!given.contains("--max-usd") && kept.has("maxUsd")) maxUsd = kept.path("maxUsd").asDouble();
            if (!given.contains("--max-turns") && kept.has("maxTurns")) maxTurns = kept.path("maxTurns").asInt(maxTurns);
            if (!given.contains("--model") && kept.has("model")) model = kept.path("model").asText();
            if (!given.contains("--overseer") && kept.has("overseer")) overseer = kept.path("overseer").asText();
            if (!given.contains("--drive") && kept.has("drive")) drive = kept.path("drive").asText();
            if (!given.contains("--provider") && kept.has("provider")) provider = kept.path("provider").asText();
        }

        /**
         * The task, with the {@code @file} convention the rest of the surface already uses for goals,
         * plus {@code -} for stdin.
         *
         * <p>This exists for a hard platform ceiling, not for convenience. On Windows the launcher is
         * {@code bin\codezaiku.bat}, so every argument crosses cmd.exe, which refuses a command line
         * over 8,191 characters. A host's task preamble is bigger than that on its own, so <em>every</em>
         * real dispatch died with "The command line is too long" before this process started — reported
         * from a real Windows 11 run against the 0.1.0 tarball. {@code @file} and {@code -} lift the
         * ceiling entirely, and on POSIX they are simply the same spelling as {@code code}, {@code fix},
         * {@code research} and {@code decompose}.
         *
         * <p>An unreadable {@code @file} is FATAL here, unlike the interactive verbs, which warn and fall
         * back to the literal. A person can read that warning; a host cannot, and the fallback would hand
         * the model the string {@code @C:\...\task.md} as its entire task — a run that spends a full
         * budget and returns a confident document for a task nobody asked for. Failing the command line
         * is the only outcome the caller can tell apart from a real run.
         *
         * <p>{@code @@} escapes a task whose first character is genuinely an at-sign.
         */
        static String resolveText(String raw) {
            if (raw.equals("-")) {
                try {
                    return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalArgumentException("--text - : could not read the task from stdin: " + e);
                }
            }
            if (raw.startsWith("@@")) return raw.substring(1);
            if (raw.startsWith("@")) return readFile(raw, "--text");
            return raw;
        }

        /** An {@code @file} argument's text; an unreadable file is fatal, for the reason {@link #resolveText} gives. */
        private static String readFile(String raw, String flag) {
            try {
                return Files.readString(Path.of(raw.substring(1)), StandardCharsets.UTF_8);
            } catch (IOException | InvalidPathException e) {
                throw new IllegalArgumentException(flag + " " + raw + ": could not read the " + (flag.equals("--text") ? "task" : flag.equals("--brief") ? "brief" : "rules") + " file: " + e);
            }
        }

        private static String need(String[] argv, int i, String flag) {
            if (i >= argv.length) throw new IllegalArgumentException(flag + " needs a value");
            return argv[i];
        }
    }

    private RunVerb() { }
}
