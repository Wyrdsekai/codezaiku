package org.codezaiku.run;

import org.codezaiku.drive.DriveClient;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A run and a review job with nothing asked of the line (no number saved on their model, no setting), their window not set, on a server
 * that says how many jobs it serves at once: the requests they send are the ones 214d6f4d sent, in that order (this test passed on
 * 214d6f4d as written); no place is taken, no file is made, and their documents have no line.
 */
class LineNotAskedPinTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true; }
    @AfterEach void back() { DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false; RunPins.homeBack(realHome); }

    /** The requests of the pinned job as 214d6f4d sent them: its window from /props, then its model calls. */
    static final List<String> AS_ON_214D6F4D = List.of(
            "GET /props",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in");

    @Test void aRunWithNothingAskedSendsWhatItSentBefore() throws Exception {
        Path proj = RunPins.project(tmp.resolve("w"));
        RunPins.gitInit(proj);
        try (RecordingModel m = RunPins.model().slots(1)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals("untested", r.status(), r.doc().toString());
            assertEquals(AS_ON_214D6F4D, m.paths(), "the requests, in their order");
            assertFalse(r.doc().has("line"), r.doc().toString());
            assertFalse(Files.exists(tmp.resolve("home/.codezaiku/line")), "no file of the line made");
        }
    }

    /** The requests of the pinned review job as 214d6f4d sent them. */
    static final List<String> REVIEW_AS_ON_214D6F4D = List.of(
            "GET /props",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in",
            "POST /v1/chat/completions stand-in");

    @Test void aReviewJobWithNothingAskedSendsWhatItSentBefore() throws Exception {
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = ReviewJobTest.reporting(new String[]{"high", "calc.py", "    return a * b", "add multiplies"}).slots(1)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RunVerb.Args a = RunVerb.Args.parseReview(new String[]{proj.toString(), "HEAD", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in"});
            RunVerb.State s = new RunVerb.State(a, proj, new PrintStream(out, true, StandardCharsets.UTF_8));
            s.baseline();
            ReviewVerb.execute(s);
            var d = RecordingModel.J.readTree(out.toString(StandardCharsets.UTF_8));
            assertEquals("reviewed", d.path("status").asText(), d.toString());
            assertEquals(REVIEW_AS_ON_214D6F4D, m.paths(), "the requests, in their order");
            assertFalse(d.has("line"), d.toString());
            assertFalse(Files.exists(tmp.resolve("home/.codezaiku/line")), "no file of the line made");
        }
    }
}
