package org.codezaiku.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.AtEnd;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.HttpSettings;
import org.codezaiku.drive.JobLine;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.review.ReviewReport;
import org.codezaiku.review.WorkingTreeChange;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * {@code codezaiku review} as a job with a document: the review a person runs ({@code review <project> [gitRef] [drive] [maxTurns]}),
 * given the options a directing agent sends with a second read of work it has not committed: {@code --output-format json} (one
 * document on stdout, narration on stderr, {@code -q} to silence it, a kill still reports what was found so far), the scope
 * {@code --uncommitted}, what to look for ({@code --brief}), and the options a run takes, by the same code ({@link RunVerb.Args#shared},
 * {@link RunVerb#start}): {@code --rules}, {@code --max-usd}, {@code --model}, {@code --task-id}, {@code --max-turns}, {@code --without}.
 * A review writes nothing: its tools are the read-only set, its commands may only read the project where they are sandboxed, git's
 * reading of the workspace before and after says what changed (nothing), and no ref of the repository moves (--no-commit's hold).
 *
 * <p>Its statuses: {@code reviewed} (exit 0): the review finished; finished is not verified, and its findings are the model's, each
 * placed by the harness or set apart. {@code incomplete} (exit 2): it ran out of turns or reached its ceiling before it finished; what it
 * found so far is in the document. {@code failed} (exit 1): it could not run (the model did not answer, a ceiling on a model with no
 * prices, an error), with {@code error}.
 */
public final class ReviewVerb {

    private static final ObjectMapper J = new ObjectMapper();

    private ReviewVerb() { }

    private static final Set<String> TAKEN_BEFORE = Set.of("--model", "--wait", "--overseer");

    /** The options that make {@code review} a job with a document; without any of them the review is the one a person runs, as before. */
    public static boolean isJob(String[] args) {
        for (int i = 1; i < args.length; i++) {
            String w = args[i];
            // any option of a job's table, but those the program takes off the command line before it dispatches (--model, which the plain
            // review takes as before, --wait and --overseer): the question has one answer before and after that
            if (TAKEN_BEFORE.contains(w)) continue;
            if (RunVerb.Args.SHARED.containsKey(w) || RunVerb.Args.REVIEW_OWN.containsKey(w) || RunVerb.Args.RUN_OWN.containsKey(w)) return true;
        }
        return false;
    }

    /** {@code args}: the words after {@code review}; {@code model}: a --model the program took off the command line before, or null. */
    public static void main(String[] args, String model) {
        HttpSettings.apply();
        RunVerb.Args a;
        try {
            a = RunVerb.Args.parseReview(args);
            if (a.model == null) a.model = model;
        } catch (IllegalArgumentException e) {
            System.err.println("codezaiku review: " + e.getMessage());
            System.exit(2);
            return;
        }
        RunVerb.start(a, ReviewVerb::execute);
    }

    /** The review, from its options to its document, in this process. */
    static int execute(RunVerb.State state) {
        RunVerb.Args a = state.a;
        Path workspace = state.workspace;
        int exit;
        try {
            state.beginJob();   // a review writes nothing: its rule was set before its first command (RunVerb.start)
            FamiliarMain.JobTerms terms = new FamiliarMain.JobTerms(null, 180, a.rules, a.without, false, state.ceiling, null, null, false, false, a.noWeb,
                    state, true, null, null);
            FamiliarMain.ReviewTerms rt = new FamiliarMain.ReviewTerms(a.uncommitted, a.brief, terms, found -> state.found = found, true);
            FamiliarMain.Reviewed r = FamiliarMain.reviewTracked(workspace, a.scope, a.drive, a.maxTurns, a.model, rt);
            if (AtEnd.ending()) Thread.currentThread().join();   // the kill path writes the document, with what was found so far
            state.doing("ending");
            state.reviewed = r;
            state.found = r.findings();
            state.sarif = FamiliarMain.sarifWritten(r.findings());   // the SARIF file, when the setting names one, as the plain review writes it
            state.putRefsBack();
            if (AtEnd.ending()) Thread.currentThread().join();
            String status = status(r);
            exit = ResultDocument.exitFor(status);
            if (!a.json) printed(r);
            state.emitIfFirst(status, null, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exit = 1;
        } catch (Ceiling.Unpriced | JobLine.NoPlace | FamiliarMain.DiffUnreadable e) {
            if (AtEnd.ending()) return 1;   // ended by a signal while it waited for a place: the shutdown hook writes the document
            state.putRefsBack();
            state.error = e.getMessage();
            if (!a.json) System.err.println("codezaiku review: " + e.getMessage());
            state.emitIfFirst("failed", null, false);
            exit = 1;
        } catch (RuntimeException | Error e) {
            if (AtEnd.ending()) return 1;
            state.putRefsBack();
            state.error = e.toString();
            if (!a.json) System.err.println("codezaiku review: " + e);
            state.emitIfFirst("failed", null, false);
            exit = 1;
        } finally {
            if (!AtEnd.ending()) state.endJob();
        }
        return exit;
    }

    /**
     * The status of a review in bundles: from all of them. {@code reviewed} when every bundle was; {@code failed} when none was and
     * none could run (each one's result says so as a review of one loop's would); else {@code incomplete}: a bundle that ran out of
     * turns, met a model that was away, was stopped at the ceiling, or was not run after it. A review of one loop: its loop's.
     */
    static String status(FamiliarMain.Reviewed r) {
        if (r.bundles().isEmpty()) return status(r.last());
        boolean all = true, none = true, failedEach = true;
        for (FamiliarMain.BundleRun b : r.bundles()) {
            String one = status(b.result());
            all &= one.equals("reviewed");
            none &= !one.equals("reviewed");
            failedEach &= one.equals("failed") && b.result() != null;
        }
        if (all) return "reviewed";
        return none && failedEach ? "failed" : "incomplete";
    }

    /** How a bundle's run ended, in a few words, for the document. */
    static String ended(FamiliarLoop.Result r) {
        if (r == null) return "not run: the review stopped before it (the ceiling, or the program ending)";
        if (r.done()) return "reviewed";
        String s = r.summary() == null ? "" : r.summary();
        if (s.startsWith(ResultDocument.CEILING_REACHED)) return "stopped at the ceiling";
        if (s.startsWith(ResultDocument.DRIVE_UNAVAILABLE)) return "the model was away";
        if (s.startsWith(ResultDocument.UNRECOVERABLE)) return "failed: " + s;
        return "ran out of turns";
    }

    /** The SARIF file the job wrote, as a path of the workspace when it lies in it; null otherwise. */
    private static String sarifWithin(RunVerb.State s) {
        if (s.sarif == null || s.sarif.error() != null) return null;
        Path p = Path.of(s.sarif.path()).toAbsolutePath().normalize(), w = s.workspace.toAbsolutePath().normalize();
        return p.startsWith(w) ? w.relativize(p).toString().replace('\\', '/') : null;
    }

    /** The status of a review that ran: finished, out of turns or at its ceiling, or not able to run at all. */
    static String status(FamiliarLoop.Result last) {
        if (last == null) return "failed";
        String summary = last.summary();
        if (!last.done() && summary != null && summary.startsWith(ResultDocument.CEILING_REACHED)) return "incomplete";
        if (!last.done() && summary != null && (summary.startsWith(ResultDocument.UNRECOVERABLE) || summary.startsWith(ResultDocument.DRIVE_UNAVAILABLE))) return "failed";
        return last.done() ? "reviewed" : "incomplete";
    }

    /** The printed form, for a person, from the same findings the document holds ({@link ReviewReport#render}). */
    private static void printed(FamiliarMain.Reviewed r) {
        String text = r.findings().isEmpty() ? (r.last() == null ? "" : r.last().summary()) : ReviewReport.render(r.findings());
        System.out.println("\n=== REVIEW ===\n" + text);
    }

    /**
     * The review's document: {@code taskId}, {@code workspacePath}, {@code status}; {@code findings} and {@code unplaced}
     * ({@link ReviewReport#json}, the same split the printed form makes); {@code reviewed}: the scope in words, the files of the change,
     * its lines added and removed, how it was shown ({@code whole}, {@code cut} with {@code shownChars} of {@code diffChars}, or
     * {@code bundles}), the generated files left out, whether a brief was given; {@code passes}, {@code turns}, {@code summary};
     * {@code interrupted}, {@code error}; the model's ({@code model}, {@code savedModel}, {@code host}, {@code usage}, {@code cost});
     * {@code files}: what the job's commands changed in the workspace by git's reading (a review changes nothing) and
     * {@code readOnly}; and the fields of the options given, as a run's ({@code rules}, {@code ceiling}, {@code noCommit}).
     */
    static ObjectNode document(RunVerb.State s, String status, boolean interrupted) { return document(s, status, interrupted, false); }

    /** {@code soFar}: the document while the review runs (its status file): git's reading of the workspace is not taken. */
    static ObjectNode document(RunVerb.State s, String status, boolean interrupted, boolean soFar) {
        RunVerb.Args a = s.a;
        FamiliarMain.Reviewed r = s.reviewed;
        ObjectNode d = J.createObjectNode();
        if (a.taskId != null) d.put("taskId", a.taskId);
        d.put("workspacePath", s.workspace.toString());
        d.put("status", status);
        List<ReviewReport.Finding> found = r != null ? r.findings() : s.found;
        ObjectNode lists = ReviewReport.json(found == null ? List.of() : found);
        d.set("findings", lists.get("findings"));
        d.set("unplaced", lists.get("unplaced"));
        ObjectNode rev = d.putObject("reviewed");
        rev.put("scope", a.uncommitted ? "the working tree against HEAD, new files included" : a.scope == null ? "the whole project" : a.scope.startsWith("@") ? "the patch " + a.scope.substring(1) : "git diff " + a.scope);
        if (r != null) {
            ArrayNode files = rev.putArray("changedFiles");
            r.files().forEach(files::add);
            rev.put("linesAdded", r.linesAdded()).put("linesRemoved", r.linesRemoved());
            rev.put("shown", r.shown()).put("diffChars", r.diffChars()).put("shownChars", r.shownChars());
            ArrayNode left = rev.putArray("leftOut");
            for (WorkingTreeChange.LeftOut l : r.leftOut()) left.addObject().put("file", l.file()).put("reason", l.reason());
            ArrayNode cut = rev.putArray("cut");
            for (FamiliarMain.CutFile c : r.cut()) cut.addObject().put("file", c.file()).put("chars", c.chars()).put("shownChars", c.shownChars());
            if (a.uncommitted) {
                WorkingTreeChange.Limits l = WorkingTreeChange.Limits.fromSettings();
                rev.putObject("limits").put("fileKb", l.fileBytes() / 1024).put("newFiles", l.newFiles()).put("wholeKb", l.totalChars() / 1024);
            }
            if (!r.bundles().isEmpty()) {
                ArrayNode bundles = rev.putArray("bundles");
                for (FamiliarMain.BundleRun b : r.bundles()) {
                    ObjectNode e = bundles.addObject();
                    ArrayNode bf = e.putArray("files");
                    b.files().forEach(bf::add);
                    e.put("ended", ended(b.result()));
                    e.put("turns", b.result() == null ? 0 : b.result().turns());
                }
            }
        } else rev.put("shown", "the review was ended before its change was read");
        rev.put("brief", a.brief != null && !a.brief.isBlank());
        if (r != null) d.put("passes", r.passes());
        if (r != null && r.last() != null) { d.put("turns", r.turns()); d.put("summary", r.last().summary()); }
        if (interrupted) d.put("interrupted", true);
        String error = s.errorNow(interrupted);
        if (error != null) d.put("error", error);
        FamiliarMain.ModelRun run = r == null ? null : r.run();
        d.put("model", run != null ? run.model() : a.model == null ? Config.get("CODEZAIKU_MODEL", "local-model") : a.model);
        if (run != null && run.name() != null && !run.name().isBlank()) d.put("savedModel", run.name());
        if (run != null) d.put("host", run.host());
        if (run != null && run.usage() != null) {
            long[] u = run.usage();
            d.putObject("usage").put("prompt", u[0]).put("cached", u[1]).put("written", u[2]).put("completion", u[3]);
        }
        if (run != null && run.priced()) d.put("cost", Math.round(run.cost() * 10000) / 10000.0);
        // what the review's commands changed in the workspace, by git's reading before and after: nothing, which is the finding
        var base = soFar ? null : s.before;
        List<String> changed = base == null || !base.available() ? null : WorkspaceFiles.changedSinceOrNull(s.workspace, base);
        String ownSarif = sarifWithin(s);
        if (changed != null && ownSarif != null) changed = changed.stream().filter(f -> !f.equals(ownSarif)).toList();   // the job's own report: in sarif
        ArrayNode files = d.putArray("files");
        if (changed != null) changed.forEach(files::add);
        d.put("filesSource", soFar ? "so far: git's reading of the workspace is taken when the review ends"
                : changed == null ? "no git reading of the workspace" : "git's reading of the workspace before and after");
        if (s.sarif != null) {
            ObjectNode sarif = d.putObject("sarif").put("path", s.sarif.path()).put("written", s.sarif.error() == null);
            if (s.sarif.error() != null) sarif.put("error", s.sarif.error());
        }
        if (s.readOnly != null) d.put("readOnly", s.readOnly);
        else d.put("readOnly", Sandbox.noneForAReadingJob("review"));
        ObjectNode rules = s.rulesField();
        if (rules != null) d.set("rules", rules);
        if (s.ceiling != null) d.set("ceiling", s.ceilingField());
        d.set("noCommit", s.noCommitField());
        ObjectNode line = s.lineField(soFar);
        if (line != null) d.set("line", line);
        d.set("web", s.webField());
        return d;
    }
}
