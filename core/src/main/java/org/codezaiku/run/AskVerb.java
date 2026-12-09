package org.codezaiku.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.AtEnd;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.ask.AnswerTool;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.HttpSettings;
import org.codezaiku.drive.JobLine;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.tools.WebLedger;

import java.nio.file.Path;
import java.util.List;

/**
 * {@code codezaiku ask <project> --text <question|@FILE>}: a question about the code, answered by reading. A reading job, as a review and
 * a plan are (the read-only tools, the read-only sandbox, nothing written, nothing of git put back, no environment made), whose model
 * answers through one tool: the answer in plain sentences, and for each claim the file and the code it rests on, quoted; the harness
 * places each quote and writes its lines ({@link AnswerTool}). The web is not used by an ask at all.
 *
 * <p>Its statuses: {@code answered} (exit 0): an answer was given; its citations are placed or listed apart, and it is not verified.
 * {@code incomplete} (exit 2): no answer was given (out of turns, at the ceiling, or finished without one). {@code failed} (exit 1): it
 * could not run, with {@code error}.
 */
public final class AskVerb {

    private static final ObjectMapper J = new ObjectMapper();

    private AskVerb() { }

    /** The words that make up an ask web field's note. */
    static final String NO_WEB = "an ask uses no web: it has no web tool and makes no research pass";

    /** {@code args}: the words after {@code ask}; {@code model}: a --model the program took off the command line before, or null. */
    public static void main(String[] args, String model) {
        HttpSettings.apply();
        RunVerb.Args a;
        try {
            a = RunVerb.Args.parseAsk(args);
            if (a.model == null) a.model = model;
        } catch (IllegalArgumentException e) {
            System.err.println("codezaiku ask: " + e.getMessage());
            System.exit(2);
            return;
        }
        RunVerb.start(a, AskVerb::execute);
    }

    /** The ask, from its options to its document, in this process. */
    static int execute(RunVerb.State state) {
        RunVerb.Args a = state.a;
        Path workspace = state.workspace;
        int exit;
        try {
            state.beginJob();
            FamiliarMain.JobTerms terms = new FamiliarMain.JobTerms(null, 180, a.rules, a.without, false, state.ceiling, null, null, false, false,
                    true, state, true, null, null);
            FamiliarMain.AskTerms at = new FamiliarMain.AskTerms(terms, answer -> state.answer = answer);
            FamiliarMain.Asked r = FamiliarMain.askTracked(workspace, a.text, a.drive, a.maxTurns, a.model, at);
            if (AtEnd.ending()) Thread.currentThread().join();   // the kill path writes the document, with what was placed so far
            state.doing("ending");
            state.asked = r;
            if (r.answer() != null) state.answer = r.answer();
            String status = status(r);
            exit = ResultDocument.exitFor(status);
            if (!a.json) printed(r);
            state.emitIfFirst(status, null, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exit = 1;
        } catch (Ceiling.Unpriced | JobLine.NoPlace e) {
            if (AtEnd.ending()) return 1;   // ended by a signal while it waited for a place: the shutdown hook writes the document
            state.error = e.getMessage();
            if (!a.json) System.err.println("codezaiku ask: " + e.getMessage());
            state.emitIfFirst("failed", null, false);
            exit = 1;
        } catch (RuntimeException | Error e) {
            if (AtEnd.ending()) return 1;
            state.error = e.toString();
            if (!a.json) System.err.println("codezaiku ask: " + state.error);
            state.emitIfFirst("failed", null, false);
            exit = 1;
        } finally {
            if (!AtEnd.ending()) state.endJob();
        }
        return exit;
    }

    /** An answer given is "answered"; none, "incomplete"; a job that could not reach its model, "failed". */
    static String status(FamiliarMain.Asked r) {
        if (r.answer() != null) return "answered";
        FamiliarLoop.Result last = r.last();
        if (last == null) return "failed";
        String summary = last.summary();
        if (!last.done() && summary != null && (summary.startsWith(ResultDocument.UNRECOVERABLE) || summary.startsWith(ResultDocument.DRIVE_UNAVAILABLE))) return "failed";
        return "incomplete";
    }

    /** The printed form, for a person: the answer, and each citation as file:line. */
    private static void printed(FamiliarMain.Asked r) {
        AnswerTool.Answer ans = r.answer();
        if (ans == null) { System.out.println("\n=== NO ANSWER ===\n" + (r.last() == null ? "" : r.last().summary())); return; }
        StringBuilder sb = new StringBuilder("\n=== ANSWER ===\n").append(ans.text()).append("\n");
        if (!ans.citations().isEmpty()) {
            sb.append("\nCITATIONS\n");
            for (AnswerTool.Citation c : ans.citations())
                sb.append("  [").append(c.n()).append("] ").append(c.file()).append(':').append(c.startLine())
                        .append(c.endLine() > c.startLine() ? "-" + c.endLine() : "").append('\n');
        }
        if (!ans.unplaced().isEmpty()) {
            sb.append("\nNOT PLACED (the code quoted is not where the answer says)\n");
            for (AnswerTool.Unplaced u : ans.unplaced()) sb.append("  [").append(u.n()).append("] ").append(u.file()).append(": ").append(u.why()).append('\n');
        }
        System.out.print(sb);
    }

    /**
     * The ask's document: {@code taskId}, {@code workspacePath}, {@code status}; {@code answer} (the text, each sentence that cites
     * carrying its citations' numbers, those not placed marked), {@code citations} (each {@code n}, {@code file}, {@code startLine},
     * {@code endLine}, {@code snippet} as the file has it, {@code tracked}, and {@code alsoAt}: the other places the same code is),
     * {@code unplaced} (each {@code n}, {@code file}, {@code quote}, {@code why}); {@code turns}, {@code summary}; {@code interrupted},
     * {@code error}; the model's; {@code files} (git's reading before and after: nothing) and {@code readOnly}; {@code rules},
     * {@code ceiling}, {@code line}, and {@code web}, which says an ask uses none.
     */
    static ObjectNode document(RunVerb.State s, String status, boolean interrupted, boolean soFar) {
        RunVerb.Args a = s.a;
        FamiliarMain.Asked r = s.asked;
        AnswerTool.Answer ans = r != null && r.answer() != null ? r.answer() : s.answer;
        ObjectNode d = J.createObjectNode();
        if (a.taskId != null) d.put("taskId", a.taskId);
        d.put("workspacePath", s.workspace.toString());
        d.put("status", status);
        if (ans == null) d.putNull("answer"); else d.put("answer", ans.text());
        ArrayNode cites = d.putArray("citations");
        ArrayNode unplaced = d.putArray("unplaced");
        if (ans != null) {
            for (AnswerTool.Citation c : ans.citations()) {
                ObjectNode o = cites.addObject().put("n", c.n()).put("file", c.file()).put("startLine", c.startLine()).put("endLine", c.endLine())
                        .put("snippet", c.snippet()).put("tracked", c.tracked());
                ArrayNode also = o.putArray("alsoAt");
                c.alsoAt().forEach(also::add);
            }
            for (AnswerTool.Unplaced u : ans.unplaced()) unplaced.addObject().put("n", u.n()).put("file", u.file()).put("quote", u.quote()).put("why", u.why());
        }
        if (r != null && r.last() != null) { d.put("turns", r.last().turns()); d.put("summary", r.last().summary()); }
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
        var base = soFar ? null : s.before;
        List<String> changed = base == null || !base.available() ? null : WorkspaceFiles.changedSinceOrNull(s.workspace, base);
        String why = changed == null && base != null && base.available() ? WorkspaceFiles.notRead() : null;
        ArrayNode files = d.putArray("files");
        if (changed != null) changed.forEach(files::add);
        // git that did not answer within its limit (a named pipe a job left where git reads, perhaps) is said, never taken for no repository
        d.put("filesSource", soFar ? "so far: git's reading of the workspace is taken when the ask ends"
                : base != null && base.unread() != null ? "no git reading of the workspace: " + base.unread() + " when the ask began"
                : why != null ? "no git reading of the workspace: " + why + " when the ask ended"
                : changed == null ? "no git reading of the workspace" : "git's reading of the workspace before and after");
        d.put("readOnly", s.readOnly != null ? s.readOnly : Sandbox.noneForAReadingJob("ask"));
        ObjectNode rules = s.rulesField();
        if (rules != null) d.set("rules", rules);
        if (s.ceiling != null) d.set("ceiling", s.ceilingField());
        ObjectNode line = s.lineField(soFar);
        if (line != null) d.set("line", line);
        ObjectNode web = RunVerb.State.webField(WebLedger.asked(), false);
        web.put("note", NO_WEB);
        d.set("web", web);
        return d;
    }
}
