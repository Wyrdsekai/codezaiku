package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2b, item 10: the job form of {@code review} keeps what the plain form does (the SARIF file its setting asks for), and a saved model
 * at its monthly cap does one thing for a job, run or review: refused before anything is sent, {@code failed} (exit 1), with the
 * {@code error} a run wrote at 556fb1dc, to the letter (2c: pinned from that build, pin/capture-cap.sh, dev-cap-error.txt). The plain
 * review's exit 3 is unchanged.
 */
class JobFormKeepsTest {

    @TempDir Path tmp;
    String realHome;
    Path home;

    @BeforeEach void home() throws Exception { home = tmp.resolve("home"); realHome = RunPins.homeAt(home); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    @Test void aSavedModelAtItsCapRefusesARunJobAndAReviewJobAlike() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            SavedModels.Entry capped = SavedModels.put("capped", m.url(), "stand-in", "1/2", null, "0.5", null);
            Spend.record("code", tmp, capped, new long[]{100_000, 0, 0, 0}, 1.0);
            String why = Spend.capReached(SavedModels.get("capped"));
            assertNotNull(why);
            String devs = ReviewNoOptionPinTest.resourceText("dev-cap-error.txt");   // what 556fb1dc's run wrote, with this saved model and spend
            assertEquals("java.lang.IllegalStateException: " + why, devs, "the pin is of this case");

            Path proj = RunPins.project(tmp.resolve("run"));
            RunPins.gitInit(proj);
            RunPins.Ran run = RunPins.run(proj, RunPins.TASK, "--model", "capped");
            assertEquals(1, run.exit());
            assertEquals("failed", run.doc().path("status").asText(), run.doc().toString());
            assertEquals(devs, run.doc().path("error").asText(), "a run without new options writes dev's error, to the letter");

            Path reviewed = ReviewNoOptionPinTest.changedProject(tmp.resolve("review"));
            ReviewNoOptionPinTest.Reviewed job = ReviewNoOptionPinTest.review(home, reviewed, reviewed.toString(), "HEAD", "--output-format", "json", "-q",
                    "--model", "capped");
            JsonNode d = ReviewJobTest.only(job.stdout());
            assertEquals(1, job.exit());
            assertEquals("failed", d.path("status").asText(), d.toString());
            assertEquals(devs, d.path("error").asText(), "a review job, as a run job");

            ReviewNoOptionPinTest.Reviewed plain = ReviewNoOptionPinTest.review(home, reviewed, reviewed.toString(), "HEAD", "--model", "capped");
            assertEquals(3, plain.exit(), "the plain review's exit at the cap, as it was");
            assertEquals(0, m.requests().size(), "nothing was sent");
        }
    }

    @Test void aReviewJobWritesTheSarifItsSettingAsksFor() throws Exception {
        Path sarif = tmp.resolve("out.sarif");
        Path reviewHome = Files.createDirectories(tmp.resolve("review-home"));
        Files.createDirectories(reviewHome.resolve(".codezaiku"));
        Files.writeString(reviewHome.resolve(".codezaiku/config"), "CODEZAIKU_SARIF=" + sarif + "\n");
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = ReviewJobTest.reporting(new String[]{"high", "calc.py", "    return a * b", "add multiplies"})) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(reviewHome, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = ReviewJobTest.only(r.stdout());
            assertEquals("reviewed", d.path("status").asText(), d.toString());
            assertTrue(Files.isRegularFile(sarif), "the SARIF file is written");
            String text = Files.readString(sarif);
            assertTrue(text.contains("add multiplies") && text.contains("2.1.0"), "the finding, in SARIF 2.1.0: " + text);
            assertEquals("{\"path\":\"" + sarif + "\",\"written\":true}", d.path("sarif").toString());
        }
    }

    /** 2c, 7: a SARIF file the job writes inside the project is the job's report, named in sarif, not one of the review's files. */
    @Test void aSarifFileInsideTheProjectIsNotOneOfTheReviewsFiles() throws Exception {
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Path sarif = proj.resolve("review.sarif");
        Path reviewHome = Files.createDirectories(tmp.resolve("review-home"));
        Files.createDirectories(reviewHome.resolve(".codezaiku"));
        Files.writeString(reviewHome.resolve(".codezaiku/config"), "CODEZAIKU_SARIF=" + sarif + "\n");
        try (RecordingModel m = ReviewJobTest.reporting(new String[]{"high", "calc.py", "    return a * b", "add multiplies"})) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(reviewHome, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in").stdout());
            assertTrue(Files.isRegularFile(sarif), "written in the project");
            assertEquals("[]", d.path("files").toString(), "the review's commands changed nothing: " + d);
            assertEquals(sarif.toString(), d.path("sarif").path("path").asText());
        }
    }
}
