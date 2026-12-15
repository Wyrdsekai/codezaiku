package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code run --check '<command>'}: the caller's command is THE check of the job. It is the done check the loop holds the work to, what
 * the model is told the project's tests are run with, and the verdict after the loop; the harness runs no other test in the job (the
 * project's own test command, found by the harness, which here leaves a mark when it runs). {@code --check-timeout} is its limit, and a
 * check that ran out of time is said as that.
 */
class RunCheckTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** The pinned project, with a build the harness finds and whose test command leaves a line in {@code marker} when it runs. */
    Path withDetectedTests(Path marker) throws Exception {
        Path p = RunPins.project(tmp);
        Files.writeString(p.resolve("build.gradle"), "// the build of this test's project\n");
        Path gw = p.resolve("gradlew");
        Files.writeString(gw, "#!/bin/sh\n[ \"$1\" = --version ] && exit 0\necho ran >> '" + marker + "'\nexit 0\n");
        assertTrue(gw.toFile().setExecutable(true));
        return p;
    }

    static int lines(Path f) throws Exception { return Files.exists(f) ? (int) Files.readAllLines(f).stream().filter(l -> !l.isBlank()).count() : 0; }

    /** The control: without --check, the harness runs the project's own test command (the mark is left). */
    @Test void withoutACheckTheProjectsOwnTestsRunAsBefore() throws Exception {
        Path detected = tmp.resolve("detected.log");
        Path proj = withDetectedTests(detected);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertTrue(lines(detected) >= 1, "the project's own tests ran");
            assertFalse(r.doc().has("check"), r.doc().toString());
        }
    }

    @Test void theCallersCheckIsTheDoneCheckTheTestsTheModelIsToldOfAndTheVerdict() throws Exception {
        Path detected = tmp.resolve("detected.log"), checked = tmp.resolve("checked.log");
        Path proj = withDetectedTests(detected);
        String check = "grep -q 'def add' calc.py && echo checked >> '" + checked + "'";
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", check);
            assertEquals(0, lines(detected), "the harness ran no other test in the job");
            assertTrue(lines(checked) >= 2, "the check ran at task_done and again for the verdict: " + lines(checked));
            String system = RecordingModel.systemText(m.requests().get(0));
            assertTrue(system.contains("DONE CHECK (given by whoever gave the task; the project's tests are run with this command;"), system);
            assertTrue(system.contains(" run: `" + check + "`\n pass when: it exits 0"), system);
            assertTrue(system.contains("VERIFY YOUR OWN WORK by running the build and tests via shell (the project's tests: `" + check + "`)"), system);
            JsonNode c = r.doc().path("check");
            assertEquals(check, c.path("command").asText());
            assertEquals(0, c.path("exit").asInt());
            assertFalse(c.path("timedOut").asBoolean());
            assertTrue(c.has("seconds"));
            assertTrue(r.doc().path("testsRan").asBoolean());
            assertEquals("success", r.status(), "a check that ran and passed, behind a finished run");
            assertEquals(0, r.exit());
            // check came after every field older than it; round 7's leftRunning, newer, comes after it (RunPins.keysBeforeWebAndLeftRunning)
            List<String> older = RunPins.keysBeforeWebAndLeftRunning(r.doc());
            assertEquals(List.of("check"), older.subList(older.size() - 1, older.size()), "the new field comes after every other older than it");
        }
    }

    @Test void theWorkIsHeldToTheCheckAndARedCheckIsTheVerdict() throws Exception {
        Path proj = withDetectedTests(tmp.resolve("detected.log"));
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "grep -q 'def mul' calc.py");
            boolean bounced = m.requests().stream().anyMatch(q -> RecordingModel.userText(q).contains(
                    "Before finishing: the harness ran the done check given with the task, and it does not pass: `grep -q 'def mul' calc.py` → exit 1"));
            assertTrue(bounced, "the first task_done was sent back with the check's result");
            assertEquals("failed", r.status());
            assertEquals(1, r.exit());
            assertEquals(1, r.doc().path("check").path("exit").asInt());
        }
    }

    /**
     * Round 13: the caller's own check that ran out of time is not a success. It was reported {@code untested}, whose exit code is 0, so a
     * caller that reads the exit code saw success for a check that never finished (found 2026-12-15). It is {@code failed}, exit 1, and
     * the check field says in words that it did not finish within its limit; the counts stay those of no verdict.
     */
    @Test void aCheckThatRanOutOfTimeIsAFailureSaidAsThatNotAsAFailingSuite() throws Exception {
        Path proj = withDetectedTests(tmp.resolve("detected.log"));
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "sleep 30", "--check-timeout", "1");
            boolean told = m.requests().stream().anyMatch(q -> RecordingModel.userText(q).contains(
                    "TIMED OUT after 1 seconds (the time limit given with the task for this check); nothing it printed counts."));
            assertTrue(told, "the model is told the check ran out of time");
            assertEquals("failed:1", r.status() + ":" + r.exit(), "the status and exit code of a failure, never those of a success: " + r.doc());
            JsonNode c = r.doc().path("check");
            assertTrue(c.path("timedOut").asBoolean(), c.toString());
            assertTrue(c.path("seconds").asLong() < 15, "killed at its limit: " + c);
            assertEquals("the check did not finish within its limit of 1 second, so the job is reported as failed", c.path("note").asText(), c.toString());
            assertFalse(r.doc().path("testsRan").asBoolean(), "no verdict, not a red one");
            assertEquals(0, r.doc().path("testsFailed").asInt());
        }
    }

    /** A check that finished within its limit says nothing of one: the field is as before. */
    @Test void aCheckThatFinishedHasNoNote() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "exit 1");
            assertEquals(List.of("command", "exit", "seconds", "timedOut"), RunPins.keys(r.doc().path("check")), r.doc().toString());
        }
    }

    /** The caller's check is judged by its exit code alone: the excuses for a detected runner (none installed, nothing collected) are not its. */
    @ParameterizedTest
    @ValueSource(strings = {"echo 'No tests found'; exit 1", "exit 127", "echo 'jest: command not found'; exit 2"})
    void aCheckThatExitsNonZeroIsFailedWhateverItPrints(String check) throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", check);
            assertEquals("failed", r.status(), r.doc().toString());
            assertEquals(1, r.exit());
            assertTrue(r.doc().path("testsRan").asBoolean());
        }
    }

    /** A caller's check that exits 0 is a pass, whatever its output counts. */
    @Test void aCheckThatExitsZeroIsSuccessWhateverItsOutputCounts() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "echo '============ 0 passed in 0.01s ============'");
            assertEquals("success", r.status(), r.doc().toString());
            assertEquals(0, r.exit());
        }
    }
}
