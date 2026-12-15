package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.GitOutside;
import org.codezaiku.exec.NetProxy;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.verify.ProjectTests;

/**
 * The single result shape both surfaces emit — the CLI's stdout document and the ACP prompt
 * response's {@code _meta} — so the calling host parses one thing rather than two that drift.
 *
 * <p>Everything a host depends on is decided here, including the two rules agreed with them:
 *
 * <ul>
 *   <li>{@code status} follows {@link RunVerb#statusFor}: {@code success} only behind a real oracle.
 *   <li>{@code gitRef} is never written. The harness authors no commit, so there is no ref of ours to
 *       report. (This is NOT a claim that no commit can happen — a task may ask the model to commit
 *       through the shell, which is correct for standalone use. See docs/public/DEPLOYING_AS_A_BACKEND.md.)
 * </ul>
 */
public final class ResultDocument {

    private static final ObjectMapper J = new ObjectMapper();

    /**
     * The three-way status rule, agreed with the calling host and deliberately not flattering to us.
     *
     * <p>{@code success} requires that a real test oracle RAN and passed, with genuine counts.
     * {@code untested} means the agent finished and nothing verified its claim — the model asserting
     * "all 5 tests pass" in its summary is a claim, not a verification, and promoting it would launder
     * an unverified assertion onto the caller's board. {@code failed} means the oracle failed, or the
     * run did.
     *
     * <p>The oracle is the project's own test command, run after the loop, or the caller's {@code --check}
     * ({@link RunVerb}); the rule is written out in full because that is the half a later change would get wrong.
     *
     * @param passed / {@code failed} null when no oracle ran — NOT zero, which would be
     *                indistinguishable from an oracle that ran and found nothing.
     */
    public static String statusFor(boolean done, Integer passed, Integer failed) {
        boolean oracleRan = passed != null && failed != null;
        if (!done) return oracleRan && failed > 0 ? "failed" : "incomplete";
        if (!oracleRan) return "untested";
        if (failed > 0) return "failed";
        return passed > 0 ? "success" : "untested";     // an oracle that ran zero tests verified nothing
    }

    /**
     * The status for a real oracle verdict, which knows things a pair of counts cannot express.
     *
     * <p>The distinction that matters: a suite that RAN AND PASSED but whose output we could not parse
     * is still verified — reporting it as {@code untested} because the numbers are missing would
     * understate a green suite, which is the failure this whole path exists to fix. Counts are a
     * detail of the report; whether an oracle ran and passed is the finding.
     */
    /** Marker a loop puts at the front of its summary when the run could not proceed at all. */
    public static final String UNRECOVERABLE = "context overflow:";
    /** The same, when the model server failed call after call: too slow, not answering, or refusing the requests. */
    public static final String DRIVE_UNAVAILABLE = "model server unavailable:";
    /** Marker a loop puts at the front of its summary when the next call could have taken the run past its ceiling (run --max-usd). */
    public static final String CEILING_REACHED = "stopped at the ceiling:";

    /**
     * As {@link #statusFor(boolean, ProjectTests.Verdict)}, but a summary naming an unrecoverable
     * setup problem reports {@code failed}. Named rather than overloaded: a third parameter would
     * make {@code statusFor(done, null, null)} ambiguous against the counts form, and the compiler
     * would only say so at the call sites, not here.
     *
     * <p>{@code incomplete} means "ran out of room with real work in {@code files[]}" — a caller may
     * reasonably keep what it got. A request that never fit the model's context window produced
     * nothing and will not on a retry either; calling that {@code incomplete} would invite exactly
     * the wrong response.
     */
    public static String statusForRun(boolean done, ProjectTests.Verdict v, String summary) {
        // stopped by the ceiling the caller set: the run ran out of money as another runs out of turns, with its files kept
        if (!done && summary != null && summary.startsWith(CEILING_REACHED)) return "incomplete";
        if (!done && summary != null && (summary.startsWith(UNRECOVERABLE) || summary.startsWith(DRIVE_UNAVAILABLE))) return "failed";
        return statusFor(done, v);
    }

    /**
     * The status when the verdict is the caller's own check ({@code run --check}): judged by its exit code alone, so a check that exits
     * 0 is a pass whatever its output counts. The rule that a suite which ran no test verified nothing is for the command the harness
     * detects; the caller said what verifies the work.
     */
    public static String statusForCheck(boolean done, ProjectTests.Verdict v, String summary) { return statusForCheck(done, v, false, summary); }

    /**
     * As above, with whether the check ran out of time ({@code timedOut}): the caller's own check that did not finish within its limit is
     * not a success, and it is {@code failed} (exit 1) wherever a red check is; it gives no verdict, so the counts stay those of none
     * (round 13: it was {@code untested}, exit 0, so a caller that reads the exit code saw success for a check that never finished).
     */
    public static String statusForCheck(boolean done, ProjectTests.Verdict v, boolean timedOut, String summary) {
        // stopped at the ceiling: the work was not finished, whatever the check says at that moment (exit 2, as documented for --max-usd)
        if (!done && summary != null && summary.startsWith(CEILING_REACHED)) return "incomplete";
        String marked = statusForRun(done, null, summary);
        if (!done && !"incomplete".equals(marked)) return marked;    // a run that could not proceed, as for any run
        boolean red = timedOut || v != null && v.ran() && !v.passed();
        if (!done) return red ? "failed" : "incomplete";
        if (red) return "failed";
        if (v == null || !v.ran()) return "untested";
        return "success";
    }

    public static String statusFor(boolean done, ProjectTests.Verdict v) {
        // A run that stopped because it ran out of TURNS is not a run that failed. It may have
        // produced exactly what was asked and then kept looking for more to do; `files[]` still
        // describes real work. Reporting that as `failed` made a caller ignore the document and read
        // the disk instead — which is the contract failing at its one job. `incomplete` says what
        // actually happened, and only a genuinely red oracle still says `failed`.
        if (!done) return v != null && v.ran() && !v.passed() ? "failed" : "incomplete";
        if (v == null || !v.ran()) return "untested";
        if (!v.passed()) return "failed";
        if (!v.counted()) return "success";             // green, just not countable
        return v.passedCount() != null && v.passedCount() > 0 ? "success" : "untested";
    }

    /**
     * The process exit code for a status, so the two can never disagree.
     *
     * <p>It used to be computed from the loop's {@code done} flag independently of the document, so a
     * run could report work in {@code files[]} and exit 1 at the same time. A caller reasonably reads
     * the exit code as the verdict on the run, and it was reporting the verdict on the loop.
     *
     * <ul>
     *   <li>{@code 0} — {@code success} or {@code untested}: the agent finished; the difference is
     *       only whether an oracle verified it. A review that finished is {@code reviewed} and a plan handed over is {@code planned}:
     *       finished, and nothing verified either.
     *   <li>{@code 2} — {@code incomplete}: stopped on its turn budget. Distinct on purpose, so a
     *       caller can tell "ran out of room" from "went wrong" without parsing anything.
     *   <li>{@code 1} — {@code failed}, and any error that produced no document at all.
     * </ul>
     */
    public static int exitFor(String status) {
        return switch (status == null ? "failed" : status) {
            case "success", "untested", "reviewed", "planned", "answered" -> 0;
            case "incomplete" -> 2;
            default -> 1;
        };
    }


    private String taskId;
    private Path workspace;
    private List<String> files = List.of();
    private boolean filesComplete;
    private String filesSource = "ledger";
    private String filesNote;
    private int filesExcluded;
    private String status = "failed";
    private Integer turns;
    private String summary;
    private boolean interrupted;
    private String error;
    private String model;
    /** The overseer's model id when a stronger model planned and reviewed the work, else absent. */
    private String overseer;
    private String provider;
    private String savedModel;
    private String host;
    private long[] usage;
    private Double cost;
    /** Through a router, who served the run's requests: provider → requests, as the router named them. Empty: no answer named one. */
    private Map<String, Integer> servedBy = Map.of();
    private List<NetProxy.Try> networkRefused = List.of();
    private List<GitOutside.Act> git = List.of();
    private List<GitDirGuard.PutBack> gitPutBack = List.of();
    private ProjectTests.Verdict verdict;
    /** Fields of the options a caller gave (run --check, --report, --rules, --max-usd, --keep): after every other field, in the order added. */
    private final Map<String, JsonNode> added = new LinkedHashMap<>();

    public static ResultDocument of(Path workspace, String status) {
        var r = new ResultDocument();
        r.workspace = workspace;
        r.status = status;
        return r;
    }

    public ResultDocument taskId(String v) { this.taskId = v; return this; }
    public ResultDocument files(List<String> v) { this.files = v == null ? List.of() : v; return this; }
    public ResultDocument filesComplete(boolean v) { this.filesComplete = v; return this; }
    public ResultDocument filesSource(String v) { this.filesSource = v; return this; }

    /** How many installed-dependency paths were held back, so a pruned list never reads as whole. */
    public ResultDocument filesExcluded(int n) { this.filesExcluded = n; return this; }
    public ResultDocument turns(Integer v) { this.turns = v; return this; }
    public ResultDocument summary(String v) { this.summary = v; return this; }
    public ResultDocument interrupted(boolean v) { this.interrupted = v; return this; }
    public ResultDocument error(String v) { this.error = v; return this; }
    public ResultDocument model(String v) { this.model = v; return this; }
    public ResultDocument overseer(String v) { this.overseer = v; return this; }
    public ResultDocument provider(String v) { this.provider = v; return this; }
    /** The saved model the run used, by name, when it was chosen by one. */
    public ResultDocument savedModel(String v) { this.savedModel = v == null || v.isBlank() ? null : v; return this; }
    /** The host the model answered from. */
    public ResultDocument host(String v) { this.host = v == null || v.isBlank() ? null : v; return this; }
    /** The run's tokens: prompt, read from the cache, written to it, completion. Null when no server reported any. */
    public ResultDocument usage(long[] v) { this.usage = v != null && v[0] + v[3] > 0 ? v : null; return this; }
    /** What the run cost at the saved model's prices; null when none are saved. */
    public ResultDocument cost(Double v) { this.cost = v; return this; }
    /** Who served the run's requests through a router, provider → requests; null or empty when no answer named one. */
    public ResultDocument servedBy(Map<String, Integer> v) { this.servedBy = v == null ? Map.of() : v; return this; }

    /** The connections the run's commands tried that the closed network refused, oldest first; none when nothing was. */
    public ResultDocument networkRefused(List<NetProxy.Try> tries) {
        List<NetProxy.Try> out = new ArrayList<>();
        if (tries != null) for (NetProxy.Try t : tries) if (!t.let()) out.add(t);
        this.networkRefused = out;
        return this;
    }

    /** What CodeZaiku pushed and the pull requests it opened for the run, outside the sandbox; none when nothing. */
    public ResultDocument git(List<GitOutside.Act> acts) { this.git = acts == null ? List.of() : acts; return this; }

    /** What CodeZaiku put back in the repository's own git settings, hooks and info after the run's commands; none when nothing. */
    public ResultDocument gitPutBack(List<GitDirGuard.PutBack> v) { this.gitPutBack = v == null ? List.of() : v; return this; }

    /** What was put back in a workspace since {@code sinceMillis}: what {@link #gitPutBack} is given. */
    public static List<GitDirGuard.PutBack> putBackSince(Path workspace, long sinceMillis) { return GitDirGuard.since(workspace, sinceMillis); }

    /** The pushes and pull requests of a workspace since {@code sinceMillis}: what {@link #git} is given. */
    public static List<GitOutside.Act> gitSince(Path workspace, long sinceMillis) { return GitOutside.doneSince(workspace, sinceMillis); }

    /** The refused tries of a workspace's commands since {@code sinceMillis}: what {@link #networkRefused} is given. */
    public static List<NetProxy.Try> refusedSince(Path workspace, long sinceMillis) { return NetProxy.tries(workspace, sinceMillis); }

    /** A field of an option the caller gave, placed after every field a run without options has; null adds nothing. */
    public ResultDocument add(String key, JsonNode value) { if (value != null) added.put(key, value); return this; }

    /** The test-oracle verdict, which decides {@code status} and fills the counts. */
    public ResultDocument verdict(ProjectTests.Verdict v) { this.verdict = v; return this; }

    /** Describe which mechanisms produced the file list, so a host knows how far to trust it. */
    public ResultDocument fileProvenance(boolean ledgerComplete, boolean gitAvailable) {
        this.filesComplete = ledgerComplete || gitAvailable;
        this.filesSource = gitAvailable
                ? (ledgerComplete ? "ledger+git" : "ledger+git (shell ran)")
                : (ledgerComplete ? "ledger" : "ledger (shell ran; no git to reconcile)");
        return this;
    }

    /**
     * Git was there when the run began and could not be read at its end ({@code why}, null when it was read): the list is the ledger's,
     * complete only when the ledger is, and {@code filesNote} says why.
     */
    public ResultDocument filesUnread(String why, boolean ledgerComplete) {
        if (why == null) return this;
        this.filesComplete = ledgerComplete;
        this.filesSource = ledgerComplete ? "ledger" : "ledger (shell ran)";
        this.filesNote = why;
        return this;
    }

    public ObjectNode build() {
        ObjectNode d = J.createObjectNode();
        if (taskId != null) d.put("taskId", taskId);
        d.put("workspacePath", workspace == null ? "" : workspace.toString());
        ArrayNode arr = d.putArray("files");
        for (String f : files) arr.add(f);
        d.put("status", status);
        // Counts come from the oracle, never from the model's claim that it finished. `testsCounted`
        // keeps a zero honest: without it a caller cannot tell "no tests ran" from "the runner's output
        // did not report a total", and a host deciding outcomes from test results needs those apart.
        boolean ran = verdict != null && verdict.ran();
        d.put("testsPassed", ran && verdict.passedCount() != null ? verdict.passedCount() : 0);
        d.put("testsFailed", ran && verdict.failedCount() != null ? verdict.failedCount() : 0);
        d.put("testsRan", ran);
        d.put("testsCounted", ran && verdict.counted());

        // gitRef is deliberately absent — see the class note. The host treats its absence as normal.

        d.put("filesComplete", filesComplete);
        d.put("filesSource", filesSource);
        if (filesNote != null) d.put("filesNote", filesNote);
        // Present only when something was actually held back. A caller that never installs anything
        // sees the document it saw before; one that did is told, rather than handed a short list that
        // looks complete. Silence here would be the same defect as an unreported cap anywhere else.
        if (filesExcluded > 0) d.put("filesExcluded", filesExcluded);
        if (turns != null) d.put("turns", turns);
        if (summary != null) d.put("summary", summary);
        // Done on the last turn with the check passing: a success a host may want to know came at the limit (open-code-review
        // reads the same case as completed with a warning). The status values are unchanged; this field is added.
        if (summary != null && summary.startsWith(FamiliarLoop.DEADLINE_DONE_REPORT)) d.put("warning", "turn limit: the model declared done on its last turn, and the check passed");
        if (interrupted) d.put("interrupted", true);
        if (error != null) d.put("error", error);
        if (model != null) d.put("model", model);
        if (overseer != null) d.put("overseer", overseer);
        if (provider != null) d.put("provider", provider);
        if (savedModel != null) d.put("savedModel", savedModel);
        if (host != null) d.put("host", host);
        if (usage != null) {
            ObjectNode u = d.putObject("usage");
            u.put("prompt", usage[0]); u.put("cached", usage[1]); u.put("written", usage[2]); u.put("completion", usage[3]);
        }
        if (cost != null) d.put("cost", Math.round(cost * 10000) / 10000.0);
        // Through a router, who served the run's requests: a field added beside the others, present only when the router named somebody
        // (any other host, or an answer that names nobody, adds nothing), so every key a host already reads keeps its shape
        if (!servedBy.isEmpty()) { ObjectNode s = d.putObject("servedBy"); servedBy.forEach(s::put); }
        // Present only when a command of the run was refused a connection by the sandbox's closed network: added, nothing before it changed.
        if (!networkRefused.isEmpty()) {
            ArrayNode refused = d.putArray("networkRefused");
            for (NetProxy.Try t : networkRefused) {
                ObjectNode o = refused.addObject();
                o.put("host", t.host()); o.put("port", t.port()); o.put("command", t.command()); o.put("rule", t.rule());
            }
        }
        // Present only when CodeZaiku pushed a branch or opened a pull request for the run, outside the sandbox: added after every other field.
        ObjectNode pushed = GitOutside.document(git);
        if (pushed != null) d.set("git", pushed);
        // Present only when a command of the run changed the repository's own settings, hooks or info and CodeZaiku put it back: added last.
        var putBack = GitDirGuard.document(gitPutBack);
        if (putBack != null) d.set("gitPutBack", putBack);
        // The fields of the options the caller gave, after all of the above: a run without them has none of these.
        added.forEach(d::set);
        return d;
    }
}
