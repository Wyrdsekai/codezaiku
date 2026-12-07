package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8: {@code run --plan}: the job reads, hands over its plan through one tool, writes nothing; a kept plan is worked by its continuation. */
class RunPlanTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { Sandbox.forTests(null); RunPins.homeBack(realHome); }

    static final String STEP_ONE = "Add add(a, b) below sub in calc.py";

    /** Whether a request offers the tool named. */
    static boolean offers(JsonNode req, String tool) { return RecordingModel.toolNames(req).contains(tool); }

    /**
     * The model of a planning job: the loop's own planning call answered with a plan, the turns with a read of calc.py and then the end,
     * the hand-over call with the plan. A round that writes (a continuation without --plan) writes calc.py, then ends. {@code shell}: a
     * command the planning turns run first, or null.
     */
    static RecordingModel planner(String shell) throws Exception { return planner(shell, ""); }

    /** As {@link #planner(String)}, with {@code loopsOwn} after the loop's own planning reply: a {@code DONE CHECK} block it declares. */
    static RecordingModel planner(String shell, String loopsOwn) throws Exception { return new RecordingModel(plannerReply(shell, loopsOwn)); }

    /**
     * As {@link #planner(String, String)}, taking a moment and a half before its last planning turn, as a model does: a command the
     * harness started in the background at the first turn has the time to leave its mark before the run ends (the loop stops a check
     * still running when the run ends, and a stand-in that answers at once ended the plan before one could).
     */
    static RecordingModel slowPlanner(String loopsOwn) throws Exception {
        Function<JsonNode, ObjectNode> plan = plannerReply(null, loopsOwn);
        return new RecordingModel(req -> {
            if (offers(req, "read_file") && !offers(req, "hand_over_plan") && RunPins.called(req, "read_file")) {
                try { Thread.sleep(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return plan.apply(req);
        });
    }

    /** What {@link #planner(String, String)} answers. */
    static Function<JsonNode, ObjectNode> plannerReply(String shell, String loopsOwn) {
        return req -> {
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. " + STEP_ONE + "\n2. Run the tests" + loopsOwn);
            if (offers(req, "hand_over_plan")) {
                ObjectNode args = RecordingModel.J.createObjectNode();
                ObjectNode s1 = args.putArray("steps").addObject().put("step", STEP_ONE);
                s1.putArray("files").add("calc.py");
                args.withArray("steps").addObject().put("step", "Check that add(2, 3) is 5").putArray("files");
                args.put("check", "python3 -c \"import calc; assert calc.add(2, 3) == 5\"");
                args.putArray("unknowns").add("add takes numbers only");
                return RecordingModel.calls("hand_over_plan", args);
            }
            if (offers(req, "write_file")) {   // a round that writes
                if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
                return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
            }
            if (shell != null && !RunPins.called(req, "shell")) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", shell));
            if (!RunPins.called(req, "read_file")) return RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}");
            return RecordingModel.calls("task_done", "{\"summary\":\"Read what the plan needs.\"}");
        };
    }

    @Test void aPlanReadsAndHandsItOverAndWritesNothing() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        String before = Files.readString(proj.resolve("calc.py"));
        try (RecordingModel m = planner(null)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan");
            JsonNode d = r.doc();
            assertEquals("planned", d.path("status").asText(), d.toString());
            assertEquals(0, r.exit());
            JsonNode plan = d.path("plan");
            assertEquals(2, plan.path("steps").size(), plan.toString());
            assertEquals(STEP_ONE, plan.path("steps").get(0).path("step").asText());
            assertEquals("[\"calc.py\"]", plan.path("steps").get(0).path("files").toString());
            assertEquals("python3 -c \"import calc; assert calc.add(2, 3) == 5\"", plan.path("check").asText());
            assertEquals("[\"add takes numbers only\"]", plan.path("unknowns").toString());
            assertFalse(d.has("report"), "--report's three lists are not asked again");
            assertEquals("no sandbox for the plan's commands (it is switched off in the settings (sandbox = off)): they were held to reading by its "
                    + "read-only tools alone", d.path("readOnly").asText(), "the test task switches the sandbox off");
            assertEquals("[]", d.path("files").toString(), "nothing written, by git's reading: " + d);
            assertEquals(before, Files.readString(proj.resolve("calc.py")));
            for (JsonNode q : m.requests()) assertFalse(offers(q, "write_file") || offers(q, "edit_file"), "the planning turns offer no tool that writes");
            assertTrue(m.requests().stream().anyMatch(q -> RecordingModel.userText(q).contains("THIS JOB PLANS ONLY") || RecordingModel.systemText(q).contains("THIS JOB PLANS ONLY")));
            assertTrue(m.requests().stream().anyMatch(q -> (RecordingModel.userText(q) + RecordingModel.systemText(q)).contains(FamiliarLoop.READS)),
                    "the kickoff says the job reads");
        }
    }

    @Test void aKeptPlanIsWorkedByItsContinuationAndPlannedAgainWhenAsked() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = planner(null)) {
            RunPins.Ran planned = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan", "--keep", "--task-id", "p-1");
            assertEquals("planned", planned.doc().path("status").asText(), planned.doc().toString());
            assertTrue(planned.doc().path("job").path("canContinue").asBoolean(), planned.doc().toString());

            int was = m.requests().size();
            RunPins.Ran again = RunPins.run(proj, "Name the test file test_calc.py.", "--drive", m.url(), "--model", "stand-in", "--continue", "p-1", "--plan");
            assertEquals("planned", again.doc().path("status").asText(), "planned again, with the corrections: " + again.doc());
            assertTrue(RecordingModel.userText(m.requests().get(was)).contains("Plan again with these corrections"), RecordingModel.userText(m.requests().get(was)));

            was = m.requests().size();
            RunPins.Ran go = RunPins.run(proj, "Go ahead.", "--drive", m.url(), "--model", "stand-in", "--continue", "p-1");
            assertTrue(go.doc().path("files").toString().contains("\"calc.py\""), "without --plan the continuation writes: " + go.doc());
            assertTrue(go.doc().path("summary").asText().contains("import calc; assert calc.add(2, 3) == 5"), "the plan's check is the done check: " + go.doc());
            assertFalse(go.doc().has("plan"));
            StringBuilder seen = new StringBuilder();
            for (JsonNode q : m.requests().subList(was, m.requests().size())) seen.append(RecordingModel.userText(q)).append(RecordingModel.systemText(q));
            assertTrue(seen.toString().contains("Work that plan now"), "the follow-up says the plan is worked");
            assertTrue(seen.toString().contains(STEP_ONE), "the plan as handed over is the one worked: " + seen);
            assertTrue(Files.readString(proj.resolve("calc.py")).contains("def add(a, b):"));
        }
    }

    /** Nothing is written, and the machine shows it: a write the read-only shell's words do not catch fails where commands are sandboxed. */
    @Test void aPlansCommandsCannotWriteTheProject() throws Exception {
        // any sandbox: Landlock's, or macOS's (round 8: Linux alone before; a reading job's rules are the same on a Mac)
        Sandbox.Found machine = Sandbox.probe();
        Assumptions.assumeTrue(machine.on(), "a sandbox on this machine");
        Sandbox.forTests(machine);
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = planner("python3 -c \"open('w.txt', 'w').write('x')\"; echo rc=$?")) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan");
            assertFalse(Files.exists(proj.resolve("w.txt")), "the write failed");
            assertEquals("[]", r.doc().path("files").toString(), r.doc().toString());
            assertEquals("planned", r.doc().path("status").asText());
            assertEquals(ReadingJobTest.ALL_READ_ONLY, r.doc().path("readOnly").asText(), "the rule in force, said: " + r.doc());
        }
    }

    // ── 3 and 4: a plan job runs none of the loop's end-of-work checks, and the check the caller saw is the one used ──────────────

    /**
     * A larger task in several parts, the kind {@code --plan} is for: long enough that the loop makes its own planning call first, in
     * which it may declare a check.
     */
    static final String LARGER_TASK = """
            Extend calc.py into a small calculator module. Add add(a, b), returning a + b, below sub. Add mul(a, b) and div(a, b); div
            raises ZeroDivisionError with the message "division by zero" when b is 0, and returns a float otherwise. Add pow_int(a, n)
            for a whole number n of 0 or more, by repeated multiplication rather than the ** operator, so that it also works for the
            fraction type the callers use. Each function gets a one-line docstring that says what it returns. Keep sub exactly as it
            is: other modules import it. Put the tests for the new functions in test_add.py, one test function per new function, and
            a test for the division by zero. Nothing else in the project changes, and no new dependency is added.""";

    /** The loop's own planning call declares a check and its prepare, each a program of the project that leaves a mark when it runs. */
    static String loopsOwnCheck() {
        return "\n\nDONE CHECK:\nrun: python3 check_add.py\nprepare: python3 prep.py\npass: exit 0";
    }

    /** A program that leaves {@code mark} when it runs, and exits {@code exit}. */
    static String leavesMark(Path mark, int exit) {
        return "open(" + pyString(mark.toString()) + ", 'w').write('ran')\nraise SystemExit(" + exit + ")\n";
    }

    static String pyString(String s) { return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"; }

    /**
     * What the end-of-work checks say when they send a model back; none of them is in the conversation a plan's hand-over reads.
     * The named files ("Write it now"), the tests ("Not done yet"), the boot ("BOOT your app"), the done check and its prepare.
     */
    static final List<String> SENT_BACK = List.of("Write it now", "Not done yet", "BOOT your app", "DONE CHECK, run by the harness",
            "PREPARE, run by the harness", "call task_done again", "not written", "Still to write", "FINAL STRETCH", "HALF-TIME");

    /** The request that asked for the plan: the conversation the hand-over reads. */
    static JsonNode handOverRequest(RecordingModel m) {
        for (JsonNode q : m.requests()) if (offers(q, "hand_over_plan")) return q;
        return null;
    }

    /** No end-of-work check left its mark, and the hand-over's conversation holds none of their messages. */
    static void noCheckRan(RecordingModel m, Path marks, String... names) throws Exception {
        Thread.sleep(1500);   // a check the harness started in the background has had its time to leave its mark
        for (String n : names) assertFalse(Files.exists(marks.resolve(n)), "the harness ran " + n + " in a plan job");
        JsonNode q = handOverRequest(m);
        assertNotNull(q, "the plan was asked for");
        String said = RecordingModel.userText(q);
        for (String back : SENT_BACK) assertFalse(said.contains(back), "the hand-over reads a message that sends the model back (" + back + "):\n" + said);
    }

    /**
     * A project with tests (a test file, and a runner of the project's own that leaves a mark), a task that names a file not on disk,
     * and a planning call that declares a check and a prepare: a plan job runs none of them, and nothing sends the model back.
     */
    @Test void aPlanRunsNoTestsNoCheckAndNoPrepare() throws Exception {
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path proj = RunPins.project(tmp);
        Files.writeString(proj.resolve("test_calc.py"), "import calc\n\n\ndef test_sub():\n    assert calc.sub(3, 2) == 1\n");
        Files.createDirectories(proj.resolve("pytest"));   // `python3 -m pytest`, as the project's tests are run, runs this one
        Files.writeString(proj.resolve("pytest/__init__.py"), "");
        Files.writeString(proj.resolve("pytest/__main__.py"), leavesMark(marks.resolve("tests"), 1));
        Files.writeString(proj.resolve("check_add.py"), leavesMark(marks.resolve("check"), 0));
        Files.writeString(proj.resolve("prep.py"), leavesMark(marks.resolve("prepare"), 0));
        RunPins.gitInit(proj);
        try (RecordingModel m = slowPlanner(loopsOwnCheck())) {
            RunPins.Ran r = RunPins.run(proj, LARGER_TASK, "--drive", m.url(), "--model", "stand-in", "--plan");
            JsonNode d = r.doc();
            assertEquals("planned", d.path("status").asText(), d.toString());
            assertEquals("python3 check_add.py", d.path("plan").path("loopCheck").asText(), "the planning call declared its check: " + d.path("plan"));
            noCheckRan(m, marks, "tests", "check", "prepare");
            assertFalse(Files.exists(proj.resolve("test_add.py")));
            // 2c, 3: the plan's own instruction stands alone in its system prompt: no files to write, no check the harness runs
            for (JsonNode q : m.requests()) {
                if (q.path("tools").isEmpty()) continue;   // the planning call's own prompt asks for a check, as it always did
                String system = RecordingModel.systemText(q);
                assertFalse(system.contains("The work is complete when each one exists"), "the files block in a plan's prompt");
                assertFalse(system.contains("DONE CHECK ("), "the done-check block in a plan's prompt");
            }
        }
    }

    /**
     * An HTTP app (a Flask app; `python3 -m flask`, as the boot runs it, runs the project's own, which leaves a mark), and a planning
     * call that declares a check with no prepare: no boot, and no check run in the background.
     */
    @Test void aPlanDoesNotBootTheApp() throws Exception {
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path proj = RunPins.project(tmp);
        Files.writeString(proj.resolve("app.py"), "from flask import Flask\n\napp = Flask(__name__)\n");
        Files.createDirectories(proj.resolve("flask"));
        Files.writeString(proj.resolve("flask/__init__.py"), "class Flask:\n    def __init__(self, name):\n        self.name = name\n");
        Files.writeString(proj.resolve("flask/__main__.py"), leavesMark(marks.resolve("boot"), 1));
        Files.writeString(proj.resolve("check_add.py"), leavesMark(marks.resolve("check"), 0));
        RunPins.gitInit(proj);
        try (RecordingModel m = slowPlanner("\n\nDONE CHECK:\nrun: python3 check_add.py\npass: exit 0")) {
            RunPins.Ran r = RunPins.run(proj, "Add a GET /add endpoint and a GET /sub endpoint to app.py, served by the Flask app, using calc.py.",
                    "--drive", m.url(), "--model", "stand-in", "--plan");
            assertEquals("planned", r.doc().path("status").asText(), r.doc().toString());
            assertEquals("python3 check_add.py", r.doc().path("plan").path("loopCheck").asText(), r.doc().path("plan").toString());
            noCheckRan(m, marks, "boot", "check");
        }
    }

    /**
     * A plan whose last turn is a reply in words, on a drive that lets the model answer without a tool call: the run ends at that
     * deadline turn, where a coding run settles its check, and the harness runs no check on the way to the plan.
     */
    @Test void aPlanThatRunsOutOfTurnsRunsNoCheckEither() throws Exception {
        Config.set("CODEZAIKU_TOOL_CHOICE", "auto");   // the model's reply in words ends its turn, as on a drive that cannot force a call
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path proj = RunPins.project(tmp);
        Files.writeString(proj.resolve("check_add.py"), leavesMark(marks.resolve("check"), 0));
        RunPins.gitInit(proj);
        Function<JsonNode, ObjectNode> planning = plannerReply(null, "\n\nDONE CHECK:\nrun: python3 check_add.py\npass: exit 0");
        try (RecordingModel m = new RecordingModel(req -> {
            if (req.path("tools").isEmpty() || offers(req, "hand_over_plan")) return planning.apply(req);
            if (!RunPins.called(req, "read_file")) return RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}");
            return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "calc.py holds sub; add goes below it.");
        })) {
            RunPins.Ran r = RunPins.run(proj, LARGER_TASK, "--drive", m.url(), "--model", "stand-in", "--plan", "--max-turns", "4");
            assertEquals("python3 check_add.py", r.doc().path("plan").path("loopCheck").asText(), r.doc().toString());
            assertEquals(2, r.doc().path("plan").path("steps").size(), "the plan is handed over: " + r.doc());
            noCheckRan(m, marks, "check");
            assertTrue(RecordingModel.userText(handOverRequest(m)).contains(FamiliarLoop.PLAN_DEADLINE), "the last turn says the plan comes next");
        }
    }

    /**
     * The planning call declares its own check; the plan hands over another. The document says both and that the plan's is used, and
     * the next round is held to the plan's: the loop's own never runs.
     */
    @Test void theCheckTheCallerSawIsTheOneTheNextRoundUses() throws Exception {
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path proj = RunPins.project(tmp);
        Files.writeString(proj.resolve("check_add.py"), leavesMark(marks.resolve("check"), 0));
        Files.writeString(proj.resolve("prep.py"), leavesMark(marks.resolve("prepare"), 0));
        RunPins.gitInit(proj);
        String plans = "python3 -c \"import calc; assert calc.add(2, 3) == 5\"";
        try (RecordingModel m = planner(null, loopsOwnCheck())) {
            RunPins.Ran planned = RunPins.run(proj, LARGER_TASK, "--drive", m.url(), "--model", "stand-in", "--plan", "--keep", "--task-id", "p-2");
            JsonNode plan = planned.doc().path("plan");
            assertEquals(plans, plan.path("check").asText(), plan.toString());
            assertEquals("python3 check_add.py", plan.path("loopCheck").asText(), "both are said: " + plan);
            assertEquals(plans, plan.path("checkUsed").asText(), "and the plan's is the one used: " + plan);

            RunPins.Ran go = RunPins.run(proj, "Go ahead.", "--drive", m.url(), "--model", "stand-in", "--continue", "p-2");
            assertTrue(go.doc().path("files").toString().contains("\"calc.py\""), go.doc().toString());
            assertTrue(go.doc().path("summary").asText().contains("import calc; assert calc.add(2, 3) == 5"), "the plan's check is the done check: " + go.doc());
            Thread.sleep(1500);
            assertFalse(Files.exists(marks.resolve("check")), "the loop's own check was used in the plan's place");
            assertFalse(Files.exists(marks.resolve("prepare")), "the loop's own prepare was run");
        }
    }

    /** A plan job given --check: the next round keeps the given check, and the plan says so beside the plan's own. */
    @Test void aGivenCheckIsSaidAsTheOneUsed() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = planner(null)) {
            RunPins.Ran planned = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan", "--check", "python3 -c pass");
            JsonNode plan = planned.doc().path("plan");
            assertFalse(plan.has("loopCheck"), plan.toString());
            assertEquals("python3 -c pass", plan.path("checkUsed").asText(), plan.toString());
        }
    }

    /**
     * 2c, 3: with a fixture's grader set (benchmark fixtures only), a plan job runs none of the fixture's scripts and copies nothing into
     * the project, over the turns where a coding run would probe and keep its best artifact.
     */
    @Test void aPlanRunsNoFixtureScriptAndCopiesNothing() throws Exception {
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path fixture = Files.createDirectories(tmp.resolve("fixture"));
        Files.writeString(fixture.resolve("dev_answers.json"), "[]\n");
        Files.writeString(fixture.resolve("artifact_probe.py"), leavesMark(marks.resolve("probe"), 0));
        Files.writeString(fixture.resolve("artifact_score.py"), "open(" + pyString(marks.resolve("score").toString()) + ", 'w').write('ran')\nprint(0.9)\n");
        Config.set("CODEZAIKU_DEV_ANSWERS", fixture.resolve("dev_answers.json").toString());
        Path proj = RunPins.project(tmp);
        Path adapter = Files.createDirectories(proj.resolve("output/adapter"));
        Files.writeString(adapter.resolve("adapter_config.json"), "{}\n");
        Files.writeString(adapter.resolve("adapter_model.safetensors"), "weights\n");
        RunPins.gitInit(proj);
        Function<JsonNode, ObjectNode> plan = plannerReply(null, "");
        try (RecordingModel m = new RecordingModel(req -> {
            if (req.path("tools").isEmpty() || offers(req, "hand_over_plan")) return plan.apply(req);
            int reads = 0;
            for (JsonNode msg : req.path("messages")) for (JsonNode c : msg.path("tool_calls")) if ("read_file".equals(c.path("function").path("name").asText())) reads++;
            if (reads < 7) return RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}");
            return RecordingModel.calls("task_done", "{\"summary\":\"Read it.\"}");
        })) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--plan");
            assertEquals("planned", r.doc().path("status").asText(), r.doc().toString());
            assertTrue(r.doc().path("turns").asInt() >= 7, "past the turns where the probe and the keep-best run: " + r.doc().path("turns"));
            Thread.sleep(500);
            assertFalse(Files.exists(marks.resolve("probe")), "the fixture's probe ran in a plan job");
            assertFalse(Files.exists(marks.resolve("score")), "the fixture's scorer ran in a plan job");
            assertFalse(Files.exists(proj.resolve(".cp-best-artifact")), "a copy was made in the project");
        }
    }
}
