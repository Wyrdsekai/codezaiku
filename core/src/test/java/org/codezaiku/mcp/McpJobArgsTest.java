package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.run.RunVerb;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.codezaiku.mcp.McpKit.modern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2: code, review and ask take the options of {@code codezaiku run}, {@code review} and {@code ask} as their arguments, made from the
 * one table the command line reads; a refusal the command line makes before any model call is the tool's error, in its sentence; and a
 * call of code that gives none of the new arguments is answered as before.
 */
class McpJobArgsTest {

    @TempDir Path tmp;

    static JsonNode tool(String name) {
        for (JsonNode t : McpServer.answer(legacy(1, "tools/list", null)).path("result").path("tools")) if (t.path("name").asText().equals(name)) return t;
        throw new AssertionError("no tool " + name);
    }

    /** What a tool takes that is not an option of the table: the project (in -C's place), review's scope, and async. */
    static Set<String> own(String tool) {
        return tool.equals("review") ? Set.of("project", "scope", "async") : Set.of("project", "async");
    }

    @Test
    void everyOptionOfTheTableIsAnArgumentAndNothingElseIs() {
        for (String t : List.of("code", "review", "ask")) {
            JsonNode props = tool(t).path("inputSchema").path("properties");
            Set<String> args = new LinkedHashSet<>();
            props.fieldNames().forEachRemaining(args::add);
            Set<String> fromTable = new HashSet<>();
            for (RunVerb.Args.Option o : RunVerb.Args.options(JobArgs.verbOf(t))) {
                String arg = JobArgs.argumentOf(t, o.name());
                if (JobArgs.NOT_ARGUMENTS.contains(o.name())) { assertEquals(null, arg, o.name()); continue; }
                assertNotNull(arg, o.name());
                assertTrue(args.contains(arg), t + " takes " + o.name() + " as " + arg + ": " + args);
                fromTable.add(arg);
                assertEquals(o.value() == null ? "boolean" : JobArgs.type(o), props.path(arg).path("type").asText(), t + " " + arg);
                assertFalse(props.path(arg).path("description").asText().isBlank(), t + " " + arg + " says what it is");
                assertEquals(o.name().equals("-t") ? "--text" : o.name(), JobArgs.optionOf(t, arg), "the argument is the option, back: " + arg);
            }
            Set<String> rest = new LinkedHashSet<>(args);
            rest.removeAll(fromTable);
            assertEquals(own(t), rest, t + ": nothing else is an argument");
        }
        // what a tool call cannot mean, and only that: the output's form, the folder (project takes its place), the status file and --no-session
        assertEquals(Set.of("-q", "--quiet", "--output-format", "-C", "--workspace", "--status-file", "--no-session"), JobArgs.NOT_ARGUMENTS);
        Set<String> inTable = new HashSet<>();
        for (String v : List.of("run", "review", "ask")) for (RunVerb.Args.Option o : RunVerb.Args.options(v)) inTable.add(o.name());
        assertTrue(inTable.containsAll(JobArgs.NOT_ARGUMENTS), "each is an option of the table: " + inTable);
    }

    @Test
    void codeKeepsItsArgumentsWithTheirMeaning() {
        JsonNode schema = tool("code").path("inputSchema");
        assertEquals("[\"project\",\"goal\"]", schema.path("required").toString());
        for (String[] kept : new String[][]{{"goal", "--text"}, {"mode", "--mode"}, {"maxTurns", "--max-turns"}, {"drive", "--drive"}, {"model", "--model"}})
            assertEquals(kept[1], JobArgs.optionOf("code", kept[0]), kept[0]);
        assertEquals("question", JobArgs.argumentOf("ask", "--text"));
        assertEquals("[\"project\",\"question\"]", tool("ask").path("inputSchema").path("required").toString());
        assertEquals("[\"project\"]", tool("review").path("inputSchema").path("required").toString());
    }

    @Test
    void theArgumentsAreTheCommandLineAndATextIsReadAsWritten() throws Exception {
        String was = McpKit.homeAt(tmp.resolve("mcp-test-home"));
        try {
            McpJobs.Job job = McpJobs.create("run", List.of(), "/p");
            String goal = "@not-a-file\n-- a task whose words look like options: --check rm -rf /\n";
            ObjectNode args = J.createObjectNode().put("project", "/p").put("goal", goal).put("check", "pytest -q").put("maxUsd", 1.5)
                    .put("noCommit", true).put("keep", false).put("maxTurns", 12).put("rules", "Rule one.");
            args.putArray("without").add("deploytool").add("netfunnel");
            List<String> argv = JobArgs.argv("code", args, job, "my-task");
            Path goalFile = job.dir().resolve("goal.txt"), rulesFile = job.dir().resolve("rules.txt");
            assertEquals(List.of("-C", "/p", "--text", "@" + goalFile, "--check", "pytest -q", "--max-usd", "1.5", "--no-commit", "--max-turns", "12",
                    "--rules", "@" + rulesFile, "--without", "deploytool,netfunnel",
                    "--task-id", "my-task", "--status-file", job.dir().resolve("status.json").toString(), "--output-format", "json", "-q"), argv);
            assertEquals(goal, Files.readString(goalFile, StandardCharsets.UTF_8), "the task as written, through a file of the job's own");
            assertEquals(null, RunVerb.refusal("run", argv.toArray(new String[0])), "the command line takes it");
            List<String> review = JobArgs.argv("review", J.createObjectNode().put("project", "/p").put("scope", "main..HEAD").put("brief", "Look at the parser.")
                    .put("uncommitted", true), job, "r");
            assertEquals(List.of("/p", "main..HEAD", "--brief", "@" + job.dir().resolve("brief.txt"), "--uncommitted"), review.subList(0, 5));
            List<String> ask = JobArgs.argv("ask", J.createObjectNode().put("project", "/p").put("question", "Where is the parser?").put("noWeb", true), job, "a");
            assertEquals(List.of("/p", "--text", "@" + job.dir().resolve("question.txt"), "--no-web"), ask.subList(0, 4));
        } finally { McpKit.homeBack(was); }
    }

    /** A refused call starts nothing and leaves no folder. */
    static void nothingStarted(Path home) throws Exception {
        Path root = home.resolve(".codezaiku/mcp-jobs");
        if (!Files.isDirectory(root)) return;
        try (Stream<Path> s = Files.list(root)) { assertEquals(List.of(), s.filter(p -> !p.getFileName().toString().equals(".count.lock")).toList(), "no job's folder is left"); }
    }

    static JsonNode refused(JsonNode env) {
        JsonNode r = env.path("result");
        assertTrue(r.path("isError").asBoolean(false), "the tool's error: " + env);
        assertFalse(env.has("error"), "not a protocol error: " + env);
        return r;
    }

    @Test
    void aRefusalBeforeAnyModelCallIsTheToolsErrorInItsSentence() throws Exception {
        Path home = tmp.resolve("mcp-test-home");
        String was = McpKit.homeAt(home);
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp);
            // a status file inside the workspace: the project is the home, which the job's folder is under
            String text = refused(McpServer.answer(legacy(2, "tools/call", call("code", J.createObjectNode().put("project", home.toString())
                    .put("goal", McpKit.TASK).put("drive", m.url()).put("model", "stand-in").put("noCommit", true))))).path("content").path(0).path("text").asText();
            assertTrue(text.contains("lies inside the workspace"), text);
            nothingStarted(home);
            // an unknown job to continue
            text = refused(McpServer.answer(legacy(3, "tools/call", call("code", J.createObjectNode().put("project", proj.toString())
                    .put("goal", "Look again.").put("continue", "no-such-job").put("drive", m.url()).put("model", "stand-in"))))).path("content").path(0).path("text").asText();
            assertEquals(RunVerb.refusal("run", new String[]{"--continue", "no-such-job", "--text", "x", "-C", proj.toString()}), text);
            assertTrue(text.startsWith("No job no-such-job is kept here."), text);
            // a ceiling on a model with no prices (a public address nothing answers at: no server is asked anything)
            text = refused(McpServer.answer(modern(4, "tools/call", call("code", J.createObjectNode().put("project", proj.toString())
                    .put("goal", McpKit.TASK).put("drive", "http://203.0.113.7:8080").put("model", "some-model").put("maxUsd", 1)), true))).path("content").path(0).path("text").asText();
            assertTrue(text.startsWith("A ceiling on what the run may spend (--max-usd) needs the prices of the model it runs on"), text);
            // an option the verb does not take, from a client of the revision (from an earlier client it is ignored, as it always was)
            text = refused(McpServer.answer(modern(5, "tools/call", call("review", J.createObjectNode().put("project", proj.toString()).put("check", "true")
                    .put("drive", m.url())), false))).path("content").path(0).path("text").asText();
            assertEquals("check is not an argument of review; tools/list has the tool's arguments.", text);
            // a value of the wrong type, and one the option itself refuses
            // (every call here names the stand-in as its drive: a call that went the old way would otherwise go to the old default address)
            text = refused(McpServer.answer(legacy(6, "tools/call", call("code", J.createObjectNode().put("project", proj.toString()).put("goal", McpKit.TASK)
                    .put("maxTurns", "lots").put("noCommit", true).put("drive", m.url()))))).path("content").path(0).path("text").asText();
            assertTrue(text.startsWith("maxTurns takes an integer, and it was given \"lots\""), text);
            text = refused(McpServer.answer(legacy(7, "tools/call", call("code", J.createObjectNode().put("project", proj.toString()).put("goal", McpKit.TASK)
                    .put("maxUsd", 0).put("drive", m.url()))))).path("content").path(0).path("text").asText();
            assertEquals("--max-usd is an amount of dollars above 0, for example 0.50", text);
            // ask without its question
            text = refused(McpServer.answer(legacy(8, "tools/call", call("ask", J.createObjectNode().put("project", proj.toString()).put("drive", m.url()))))).path("content").path(0).path("text").asText();
            assertEquals("missing required argument: question. Call ask again with it; tools/list has the tool's arguments.", text);
            nothingStarted(home);
            assertEquals(List.of(), m.requests(), "no model was called");
            assertEquals(List.of(), McpKit.under(home), "no process was started");
        } finally { McpKit.homeBack(was); }
    }

    /**
     * A call of code with no argument of the option table it did not have before, from a client of the era before, is answered as
     * before: the loop in this process, its three lines, no document and no job's folder; an argument nobody knows changes nothing.
     */
    @Test
    void aLegacyCallWithNoNewArgumentIsAnsweredAsBefore() throws Exception {
        Path home = tmp.resolve("mcp-test-home");
        String was = McpKit.homeAt(home);
        try (RecordingModel m = new RecordingModel(McpKit::writesThenDone)) {
            Path proj = McpKit.project(tmp);
            // and an argument the tool never took, which the option table does not hold either: ignored, as it always was
            JsonNode env = McpServer.answer(legacy(9, "tools/call", call("code", J.createObjectNode().put("project", proj.toString()).put("goal", McpKit.TASK)
                    .put("drive", m.url()).put("model", "stand-in").put("maxTurns", 6).put("colour", "blue"))));
            JsonNode r = env.path("result");
            assertEquals(Set.of("content", "isError"), fields(r), "the result as before: " + r);
            String text = r.path("content").path(0).path("text").asText();
            assertTrue(text.startsWith("status: completed (task_done)\nturns: "), text);
            assertTrue(text.contains("\n\n"), text);
            assertFalse(r.path("isError").asBoolean(true));
            assertTrue(Files.readString(proj.resolve("calc.py")).contains("def add(a, b)"), "the loop ran here");
            assertFalse(Files.exists(home.resolve(".codezaiku/mcp-jobs")), "no job's folder: the call ran in this process, as before");
        } finally { McpKit.homeBack(was); }
    }

    /**
     * The same older call in a linked worktree, where commands are sandboxed: the branch is held as code holds it. The model is told,
     * its commit goes on the worktree's branch at the end, and the lines code prints about it follow the three lines.
     */
    @Test
    void aLegacyCallInALinkedWorktreeHoldsTheBranchAsCodeDoes() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        Assumptions.assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Path home = tmp.resolve("mcp-test-home");
        String was = McpKit.homeAt(home);
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        try {
            Path main = McpKit.project(tmp.resolve("main-repo"));
            git(main, "init", "-q", "-b", "main");
            git(main, "config", "user.name", "t");
            git(main, "config", "user.email", "t@example.test");
            git(main, "add", "-A");
            git(main, "commit", "-qm", "start");
            Path wt = tmp.resolve("wt");
            git(main, "worktree", "add", "-q", "-b", "work", wt.toString());
            String start = git(main, "rev-parse", "refs/heads/work");
            try (RecordingModel m = new RecordingModel(req -> McpKit.called(req, "shell") ? McpKit.done()
                    : RecordingModel.calls("shell", J.createObjectNode().put("command", "printf 'def add(a, b):\\n    return a + b\\n' >> calc.py && git commit -qam add")))) {
                JsonNode env = McpServer.answer(legacy(10, "tools/call", call("code", J.createObjectNode().put("project", wt.toString()).put("goal", McpKit.TASK)
                        .put("drive", m.url()).put("model", "stand-in").put("maxTurns", 6))));
                JsonNode r = env.path("result");
                assertEquals(Set.of("content", "isError"), fields(r), "the result as before: " + r);
                String text = r.path("content").path(0).path("text").asText();
                String made = git(main, "rev-parse", "refs/heads/work");
                assertTrue(text.startsWith("status: completed (task_done)\nturns: "), text);
                assertTrue(text.endsWith("\n\nworktree: 1 commit of the job put on work (it is at " + made + ")"), text);
                assertTrue(RecordingModel.userText(m.requests().get(0)).contains("This job works in a git worktree on a detached HEAD at the commit branch work is at"),
                        "the model is told");
                assertEquals(start, git(main, "rev-parse", made + "^"));
                assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
                assertFalse(r.path("isError").asBoolean(true));
            }
        } finally {
            Sandbox.forTests(null);
            Sandbox.loginForTests(null);
            McpKit.homeBack(was);
        }
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
        return out;
    }

    static Set<String> fields(JsonNode n) {
        Set<String> out = new HashSet<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
