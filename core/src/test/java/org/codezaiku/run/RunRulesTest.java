package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.exec.Without;
import org.codezaiku.library.Library;
import org.codezaiku.library.ProjectConventions;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.tools.ToolRegistry;
import org.codezaiku.tools.ProjectEnv;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code run --rules <text|@FILE>}: the caller's standing rules are in the system prompt of every request, labelled as theirs, after the
 * project's own conventions. {@code run --without <names>}: each program is found on the job's PATH as a stand-in that says it is not
 * available and exits 127; the model is told at the start; the document says which were called and how often.
 */
class RunRulesTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    static final String RULES = "Never commit. Run only the tests named in the task. Leave notes.md as it is.";

    @Test void theRulesAreInEveryRequestsSystemPromptAfterTheProjectsConventions() throws Exception {
        Path proj = RunPins.project(tmp);
        ProjectConventions.record(proj, "use four spaces", "correct");
        Path rulesFile = tmp.resolve("rules.md");
        Files.writeString(rulesFile, RULES + "\n");
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--rules", "@" + rulesFile);
            assertTrue(m.requests().size() >= 2);
            for (JsonNode req : m.requests()) {
                String system = RecordingModel.systemText(req);
                int conventions = system.indexOf("PROJECT CONVENTIONS"), rules = system.indexOf("RULES OF WHOEVER GAVE THE TASK (they hold for the whole job):\n" + RULES),
                        task = system.indexOf("TASK:\n" + RunPins.TASK);
                assertTrue(conventions >= 0 && rules > conventions && task > rules, "conventions, then the rules, then the task: " + conventions + " " + rules + " " + task);
            }
            assertFalse(m.requests().stream().anyMatch(q -> q.toString().contains("notes.md`, not written")), "a file a rule names is not a file to write");
            JsonNode standing = r.doc().path("rules").path("standing");
            assertTrue(standing.path("given").asBoolean(), r.doc().toString());
            assertEquals(RULES.length(), standing.path("chars").asInt());
        }
    }

    @Test void theProgramsTheJobIsWithoutAreStandInsOnItsPathAndTheDocumentCountsTheirCalls() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        ProjectEnv.forceOnForTests(true);   // the test task switches the project environment off; it is on as shipped
        try { withoutCase(proj); } finally { ProjectEnv.forceOnForTests(false); }
    }

    /** With the project's environment on, which puts its own bins (a venv's python3 and pip among them) first on the command's PATH. */
    @Test void theProjectsOwnPythonAndPipDoNotPassOverTheStandIns() throws Exception {
        Path proj = RunPins.project(tmp);
        ProjectEnv.forceOnForTests(true);
        try (RecordingModel m = new RecordingModel(req -> !RunPins.called(req, "shell")
                ? RecordingModel.calls("shell", "{\"command\":\"pip --version; echo rc=$?; python3 -c 'print(42)'; echo rc=$?\"}")
                : RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--without", "pip,python3");
            String seen = "";
            for (JsonNode msg : m.requests().get(1).path("messages")) if ("tool".equals(msg.path("role").asText())) seen = msg.path("content").asText();
            assertTrue(seen.contains("pip: not available in this job") && seen.contains("python3: not available in this job"), seen);
            assertFalse(seen.lines().anyMatch(l -> l.strip().equals("42")), "the project's python3 did not run: " + seen);
            assertEquals("{\"pip\":1,\"python3\":1}", r.doc().path("rules").path("without").path("called").toString());
        } finally { ProjectEnv.forceOnForTests(false); }
    }

    /** A "real" netfunnel where the project environment puts its own programs first: it leaves a mark if it ever runs. The program is made up: no such program is on any machine, so a test whose stand-ins failed cannot run a real network tool. */
    Path realNetfunnel(Path proj) throws Exception {
        Path bin = Files.createDirectories(ProjectEnv.dirFor(proj).resolve("npm/bin")), mark = tmp.resolve("real-netfunnel-ran");
        Path t = Files.writeString(bin.resolve("netfunnel"), "#!/bin/sh\necho \"$@\" >> '" + mark + "'\n");
        assertTrue(t.toFile().setExecutable(true));
        return mark;
    }

    /** Every command the harness runs in the job's name finds the stand-in first: the done check, its prepare, the project's tests, the caller's check. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"the caller's check", "the project's tests", "the model's done check and its prepare"})
    void theCommandsTheHarnessRunsInTheJobsNameFindTheStandInsFirst(String kind) throws Exception {
        Path proj = RunPins.project(tmp);
        Path mark = realNetfunnel(proj);
        ProjectEnv.forceOnForTests(true);
        try {
            RecordingModel m;
            String task = RunPins.TASK;
            List<String> extra = new ArrayList<>(List.of("--without", "netfunnel"));
            switch (kind) {
                case "the caller's check" -> { m = RunPins.model(); extra.addAll(List.of("--check", "netfunnel status; true")); }
                case "the project's tests" -> {
                    Files.writeString(proj.resolve("build.gradle"), "// the build of this project\n");
                    assertTrue(Files.writeString(proj.resolve("gradlew"), "#!/bin/sh\n[ \"$1\" = --version ] && exit 0\nnetfunnel up\nexit 0\n").toFile().setExecutable(true));
                    m = RunPins.model();
                }
                default -> {
                    assertTrue(Files.writeString(proj.resolve("check.sh"), "#!/bin/sh\nnetfunnel status\nexit 0\n").toFile().setExecutable(true));
                    assertTrue(Files.writeString(proj.resolve("prep.sh"), "#!/bin/sh\nnetfunnel prepare\nexit 0\n").toFile().setExecutable(true));
                    task = RunPins.TASK + " " + "Keep the change small and readable. ".repeat(25);   // a long task: the plan, with its check, is asked for
                    m = new RecordingModel(req -> req.path("tools").isEmpty()
                            ? RecordingModel.J.createObjectNode().put("role", "assistant").put("content",
                                "PLAN:\n1. add the function\n2. check it\n\nDONE CHECK:\nrun: sh check.sh\npass: exit 0\nprepare: sh prep.sh")
                            : RecordingModel.calls("task_done", "{\"summary\":\"done\"}"));
                }
            }
            try (RecordingModel model = m) {
                List<String> argv = new ArrayList<>(List.of("--drive", model.url(), "--model", "stand-in"));
                argv.addAll(extra);
                RunPins.Ran r = RunPins.run(proj, task, argv.toArray(new String[0]));
                assertFalse(Files.exists(mark), "the real netfunnel never ran: " + (Files.exists(mark) ? Files.readString(mark) : ""));
                assertTrue(r.doc().path("rules").path("without").path("called").path("netfunnel").asInt() >= 1, r.doc().path("rules").toString());
            }
        } finally { ProjectEnv.forceOnForTests(false); }
    }

    /**
     * 1d, 4: the fixture scripts of a run measured against dev answers (the artifact's probe and its scorer, read from beside the
     * answers) run in the job's name as every other command of it: the stand-in comes first, never the real program.
     */
    @Test void theFixtureScriptsOfADevAnswersRunFindTheStandInsFirst() throws Exception {
        Path proj = RunPins.project(tmp);
        Path mark = realNetfunnel(proj);
        Path answers = Files.createDirectories(tmp.resolve("answers"));
        Files.writeString(answers.resolve("dev_answers.jsonl"), "{}\n");
        Files.writeString(answers.resolve("artifact_probe.py"), "import subprocess, sys\nsubprocess.run(['netfunnel', 'status'])\nsys.exit(1)\n");
        Files.writeString(answers.resolve("artifact_score.py"), "import subprocess\nsubprocess.run(['netfunnel', 'status'])\nprint(0.75)\n");
        Config.set("CODEZAIKU_DEV_ANSWERS", answers.resolve("dev_answers.jsonl").toString());
        ProjectEnv.forceOnForTests(true);
        Without.begin(proj, List.of("netfunnel"));
        try {
            Constructor<?> c = FamiliarLoop.class.getConstructor(DriveClient.class, ToolRegistry.class, Path.class, String.class, int.class, Library.class);
            Object loop = c.newInstance(new DriveClient("http://127.0.0.1:1", "test-model"), null, proj, "goal", 1, null);
            Method probe = FamiliarLoop.class.getDeclaredMethod("runArtifactProbe", boolean.class);
            probe.setAccessible(true);
            String said = (String) probe.invoke(loop, true);
            assertTrue(said != null && said.contains("netfunnel: not available in this job"), "the probe met the stand-in: " + said);
            Method score = FamiliarLoop.class.getDeclaredMethod("scoreArtifact");
            score.setAccessible(true);
            assertEquals(0.75, (Double) score.invoke(loop), 1e-9);
            assertFalse(Files.exists(mark), "the real netfunnel never ran: " + (Files.exists(mark) ? Files.readString(mark) : ""));
        } finally { Without.end(proj); ProjectEnv.forceOnForTests(false); }
    }

    void withoutCase(Path proj) throws Exception {
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "shell")) return RecordingModel.calls("shell", "{\"command\":\"netfunnel funnel 8080; echo rc=$?; netfunnel up; echo rc=$?\"}");
            return RecordingModel.calls("task_done", "{\"summary\":\"could not reach the network tool\"}");
        })) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--without", "netfunnel,docker");
            String kickoff = RecordingModel.userText(m.requests().get(0));
            assertTrue(kickoff.contains("This job is without these programs: netfunnel, docker. Each answers \"<name>: not available in this job\". Do the work with the other programs."), kickoff);
            String seen = m.requests().get(1).toString();
            assertTrue(seen.contains("netfunnel: not available in this job"), seen);
            assertTrue(seen.contains("rc=127"), seen);
            JsonNode w = r.doc().path("rules").path("without");
            assertEquals("[\"netfunnel\",\"docker\"]", w.path("programs").toString());
            assertEquals("{\"netfunnel\":2}", w.path("called").toString(), "called twice, docker never");
            assertEquals("[]", r.doc().path("files").toString(), "nothing of the stand-ins is in the workspace");
            Process st = new ProcessBuilder("git", "status", "--porcelain").directory(proj.toFile()).start();
            assertEquals("", ChildOutput.all(st, 30_000).strip(), "git status is clean");
        }
    }

    @Test void theSettingGivesTheDefaultListAndAnOptionReplacesIt() throws Exception {
        Path proj = RunPins.project(tmp);
        Config.set("CODEZAIKU_RUN_WITHOUT", "systemctl");
        try (RecordingModel m = RunPins.model()) {
            RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertTrue(RecordingModel.userText(m.requests().get(0)).contains("This job is without these programs: systemctl."));
        }
        assertEquals(List.of("cloudflared"), RunVerb.Args.parse(new String[]{"--text", "t", "--without", "cloudflared"}).without);
        Config.unset("CODEZAIKU_RUN_WITHOUT");
        assertEquals(List.of(), RunVerb.Args.parse(new String[]{"--text", "t"}).without, "empty as shipped");
    }
}
