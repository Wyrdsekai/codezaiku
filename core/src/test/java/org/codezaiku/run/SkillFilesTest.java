package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.ask.AnswerTool;
import org.codezaiku.review.DiffAnchor;
import org.codezaiku.review.ReviewReport;
import org.codezaiku.review.WorkingTreeChange;
import org.codezaiku.mcp.McpServer;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 6: the skill and its plugin are held to the program. Every option the skill names is one the program takes (for run and review, the
 * table their parsers read, {@link RunVerb.Args#takes}; for another verb, that verb's own parser), every verb it names is one the
 * program's usage text offers, every document field it names (in backticks) is one a document of the program writes, its frontmatter is
 * plain {@code key: value} lines with {@code name} and {@code description}, and the plugin's version is the program's.
 */
class SkillFilesTest {

    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final Path SKILL = ROOT.resolve("plugins/codezaiku/skills/codezaiku/SKILL.md");
    static final Path PLUGIN = ROOT.resolve("plugins/codezaiku/.claude-plugin/plugin.json");
    static final Path MARKETPLACE = ROOT.resolve(".claude-plugin/marketplace.json");

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** The skill's text after its frontmatter. */
    static String body() throws Exception {
        String s = Files.readString(SKILL);
        int end = s.indexOf("\n---", 4);
        String b = s.substring(end + 4);
        int mcp = b.indexOf(MCP_HEADING);   // the section on the MCP tools names tools and their arguments, held to those below
        return mcp < 0 ? b : b.substring(0, mcp) + b.substring(b.indexOf("\n## ", mcp + 1));
    }

    static final String MCP_HEADING = "\n## Without a shell: the MCP tools";

    /** The section on the MCP tools, alone. */
    static String mcpSection() throws Exception {
        String s = Files.readString(SKILL);
        int at = s.indexOf(MCP_HEADING);
        assertTrue(at > 0, "the skill has its section for an assistant with the MCP tools");
        return s.substring(at, s.indexOf("\n## ", at + 1));
    }

    /** Every name the MCP section gives in backticks is a tool of the server or an argument of code, review, ask or job_status. */
    @Test void theMcpSectionNamesToolsAndTheirArguments() throws Exception {
        Set<String> known = new TreeSet<>();
        JsonNode tools = McpServer.answer(RecordingModel.J.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).path("result").path("tools");
        Set<String> toolNames = new TreeSet<>();
        for (JsonNode t : tools) {
            toolNames.add(t.path("name").asText());
            if (List.of("code", "review", "ask", "job_status").contains(t.path("name").asText()))
                t.path("inputSchema").path("properties").fieldNames().forEachRemaining(known::add);
        }
        known.addAll(toolNames);
        List<String> unknown = new ArrayList<>();
        Matcher m = Pattern.compile("`([^`]+)`").matcher(mcpSection());
        while (m.find()) {
            String w = m.group(1);
            if (w.startsWith("codezaiku ")) { assertTrue(w.equals("codezaiku mcp") || w.matches("codezaiku (run|review|ask)"), w); continue; }
            if (!known.contains(w)) unknown.add(w);
        }
        assertEquals(List.of(), unknown, "every tool and argument the section names is the server's; known: " + known);
        for (String t : List.of("code", "review", "ask", "job_status")) assertTrue(mcpSection().contains("`" + t + "`"), t);
    }

    @Test void theFrontmatterIsPlainKeyValueLinesWithNameAndDescription() throws Exception {
        String s = Files.readString(SKILL);
        assertTrue(s.startsWith("---\n"), "the frontmatter opens the file");
        int end = s.indexOf("\n---", 4);
        Set<String> keys = new LinkedHashSet<>();
        for (String line : s.substring(4, end).split("\n")) {
            Matcher m = Pattern.compile("^([a-z][a-z-]*): (\\S.*)$").matcher(line);
            assertTrue(m.matches(), "a plain key: value line: " + line);
            keys.add(m.group(1));
        }
        assertTrue(keys.contains("name") && keys.contains("description"), keys.toString());
        assertTrue(s.contains("\nname: codezaiku\n"), "the skill's name is the plugin's");
    }

    @Test void thePluginsVersionIsTheProgramsAndTheMarketplaceNamesIt() throws Exception {
        JsonNode plugin = RecordingModel.J.readTree(Files.readString(PLUGIN));
        assertEquals(FamiliarMain.VERSION, plugin.path("version").asText(), "the plugin's version is the program's");
        assertEquals("codezaiku", plugin.path("name").asText());
        JsonNode market = RecordingModel.J.readTree(Files.readString(MARKETPLACE));
        String source = market.path("plugins").get(0).path("source").asText();
        assertTrue(Files.isRegularFile(ROOT.resolve(source).resolve(".claude-plugin/plugin.json")), source);
    }

    @Test void everyOptionAndVerbTheSkillNamesIsOneTheProgramTakes() throws Exception {
        String usage = FamiliarMain.usageText();
        String models = Files.readString(Path.of("src/main/java/org/codezaiku/Models.java"));
        Set<String> run = RunVerb.Args.takes("run"), review = RunVerb.Args.takes("review"), ask = RunVerb.Args.takes("ask");
        List<String> wrong = new ArrayList<>();
        Pattern verb = Pattern.compile("codezaiku (\\w+)");
        Pattern option = Pattern.compile("(?<![\\w-])(--[a-z][a-z-]*|-q|-C)(?![\\w-])");
        Set<String> verbs = new TreeSet<>();
        for (String line : body().split("\n")) {
            // each option belongs to the nearest `codezaiku <verb>` before it on its line; with none before it, to run or review
            List<int[]> at = new ArrayList<>();
            List<String> named = new ArrayList<>();
            Matcher v = verb.matcher(line);
            while (v.find()) { at.add(new int[]{v.start()}); named.add(v.group(1)); verbs.add(v.group(1)); }
            Matcher o = option.matcher(line);
            while (o.find()) {
                String opt = o.group(1);
                String lineVerb = null;
                for (int k = 0; k < at.size(); k++) if (at.get(k)[0] < o.start()) lineVerb = named.get(k);
                boolean ok;
                if (lineVerb == null) ok = run.contains(opt) || review.contains(opt);
                else if (lineVerb.equals("run")) ok = run.contains(opt);
                else if (lineVerb.equals("review")) ok = review.contains(opt);
                else if (lineVerb.equals("ask")) ok = ask.contains(opt);
                else if (lineVerb.equals("model")) ok = models.contains("opt(rest, \"" + opt + "\")");
                else ok = false;
                if (!ok) wrong.add((lineVerb == null ? "" : lineVerb + " ") + opt + "  in: " + line.strip());
            }
        }
        // a verb's own line in the usage text the program prints: the verb first, after the indent of the commands
        for (String vb : verbs) if (!Pattern.compile("(?m)^ {2}" + Pattern.quote(vb) + "\\b").matcher(usage).find()) wrong.add("the verb " + vb);
        assertEquals(List.of(), wrong, "every option and verb the skill names is one the program takes");
        assertTrue(verbs.containsAll(List.of("run", "review")), verbs.toString());
    }

    @Test void everyFieldTheSkillNamesIsOneADocumentWrites() throws Exception {
        Set<String> written = new TreeSet<>();
        for (JsonNode d : documents()) keys(d, written);
        List<String> unknown = new ArrayList<>();
        Matcher m = Pattern.compile("`([a-z][A-Za-z]*)`").matcher(body());
        while (m.find()) if (!written.contains(m.group(1))) unknown.add(m.group(1));
        assertEquals(List.of(), unknown, "every field the skill names is written by a document of the program; written: " + written);
    }

    static void keys(JsonNode n, Set<String> into) {
        if (n.isObject()) n.fields().forEachRemaining(e -> { into.add(e.getKey()); keys(e.getValue(), into); });
        else if (n.isArray()) for (JsonNode e : n) keys(e, into);
    }

    /**
     * Documents of the program with every field an option adds: a run with the check, the hand-back, rules, stand-ins, no commit, a
     * ceiling and a kept job; a plan; a refusal with its error; a run ended by a signal; the put-back before it ran; and a review with a
     * finding placed and one not.
     */
    List<JsonNode> documents() throws Exception {
        List<JsonNode> docs = new ArrayList<>();
        Path proj = RunPins.project(tmp.resolve("a"));
        RunPins.gitInit(proj);
        try (RecordingModel m = new RecordingModel(req -> {
            if (RecordingModel.toolNames(req).equals(List.of("hand_back"))) {
                ObjectNode a = RecordingModel.J.createObjectNode();
                a.putArray("assumed").add("numbers only");
                a.putArray("not_done");
                a.putArray("questions").add("strings too?");
                return RecordingModel.calls("hand_back", a);
            }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            docs.add(RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "true", "--report", "--rules", "Rule one.",
                    "--without", "netfunnel", "--no-commit", "--max-usd", "1", "--keep", "--task-id", "s-1").doc());
            docs.add(RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "nope").doc());
        }
        Path plan = RunPins.project(tmp.resolve("b"));
        RunPins.gitInit(plan);
        try (RecordingModel m = RunPlanTest.planner(null)) {
            docs.add(RunPins.run(plan, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan").doc());
            docs.add(RunPins.run(plan, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan", "--check", "python3 -c pass").doc());   // checkUsed
        }
        RunVerb.State killed = new RunVerb.State(RunVerb.Args.parse(new String[]{"--text", "t"}), proj, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        docs.add(killed.document("failed", null, true));
        docs.add(JobRefs.begin(proj).document());
        RunVerb.State review = new RunVerb.State(RunVerb.Args.parseReview(new String[]{proj.toString(), "--uncommitted", "--output-format", "json"}), proj,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        review.found = List.of(new ReviewReport.Finding("high", "calc.py", "    return a * b", "add multiplies", Optional.of(new DiffAnchor.Anchor(6, 6, DiffAnchor.Side.NEW))),
                new ReviewReport.Finding("low", "calc.py", "nothing()", "nowhere", Optional.empty()));
        docs.add(ReviewVerb.document(review, "reviewed", true));
        review.reviewed = new FamiliarMain.Reviewed(null, review.found, 1, "the working tree against HEAD, new files included", List.of("calc.py"), 4, 0, "cut",
                612, 612, List.of(new WorkingTreeChange.LeftOut("data.csv", WorkingTreeChange.TOO_LARGE)), List.of(), List.of(), null);
        docs.add(ReviewVerb.document(review, "reviewed", false));   // a review that read its change: reviewed.leftOut
        // round 3: an ask's document, a job's status file, and a document with its place in line
        RunVerb.State ask = new RunVerb.State(RunVerb.Args.parseAsk(new String[]{proj.toString(), "--text", "where?"}), proj,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        ask.answer = new AnswerTool.Answer("add adds [1] and logs [2 (not found)].",
                List.of(new AnswerTool.Citation(1, "calc.py", 2, 2, "    return a + b", true, List.of())),
                List.of(new AnswerTool.Unplaced(2, "calc.py", "log(a)", "the quote is not in calc.py")));
        docs.add(AskVerb.document(ask, "answered", false, false));
        Path status = tmp.resolve("status.json");
        Path lined = RunPins.project(tmp.resolve("c"));
        RunPins.gitInit(lined);
        Config.set("CODEZAIKU_JOBS_AT_ONCE", "2");
        try (RecordingModel m = new RecordingModel(req -> !RunPins.called(req, "write_file") ? RunPins.writesCalc()
                : RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            docs.add(RunPins.run(lined, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--status-file", status.toString()).doc());   // line
        } finally { Config.unset("CODEZAIKU_JOBS_AT_ONCE"); }
        docs.add(RecordingModel.J.readTree(Files.readString(status)));   // state, turn, lastStep, written, everySeconds, pid
        // round 5: a run in a linked worktree (worktreeBranch; the suite has no sandbox, so its note), and the end's two outcomes, read
        // from real git: the job's commits put on the branch, and a branch someone else moved (why, byHand)
        Path repo = RunNoCommitTest.repo(tmp.resolve("d"), "main");
        RunNoCommitTest.git(repo, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        Path wt = tmp.resolve("wt");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            docs.add(RunPins.run(wt, RunPins.TASK, "--drive", m.url(), "--model", "stand-in").doc());
        }
        String began = RunNoCommitTest.git(wt, "rev-parse", "HEAD");
        Path gitDir = Path.of(RunNoCommitTest.git(wt, "rev-parse", "--absolute-git-dir"));
        RunNoCommitTest.git(wt, "checkout", "-q", "--detach");
        RunNoCommitTest.git(wt, "commit", "-q", "--allow-empty", "-m", "the job's");
        docs.add(WorktreeBranch.settle(wt, gitDir, "refs/heads/work", began, Long.MAX_VALUE, "test", false));   // moved, commits
        RunNoCommitTest.git(wt, "checkout", "-q", "--detach");
        RunNoCommitTest.git(wt, "commit", "-q", "--allow-empty", "-m", "the job's again");
        RunNoCommitTest.git(repo, "update-ref", "refs/heads/work", began);
        docs.add(WorktreeBranch.settle(wt, gitDir, "refs/heads/work", RunNoCommitTest.git(wt, "rev-parse", "HEAD~1"), Long.MAX_VALUE, "test", false));   // why, byHand
        return docs;
    }
}
