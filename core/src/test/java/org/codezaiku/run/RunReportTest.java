package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code run --report}: when the loop has ended, however it ended, ONE more call offers the model the hand-back tool and nothing else.
 * The document carries its three lists as {@code report}, beside what the machine knows. The loop's own requests are those of a run
 * without the flag, word for word (the pin of {@link RunNoOptionPinTest}).
 */
class RunReportTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    static boolean handBackAsked(JsonNode req) { return RecordingModel.toolNames(req).equals(List.of("hand_back")); }

    /** The pinned job's model, which answers the hand-back with {@code answer}. */
    static RecordingModel model(String answer) throws Exception {
        RecordingModel job = RunPins.model();
        job.close();
        return new RecordingModel(req -> {
            if (handBackAsked(req)) return answer == null ? RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "All done, nothing to add.")
                    : RecordingModel.calls("hand_back", answer);
            if (!RunPins.called(req, "write_file")) return RecordingModel.calls("write_file", RecordingModel.J.createObjectNode()
                    .put("path", "calc.py").put("content", "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a + b\n"));
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}");
        });
    }

    @Test void oneCallAfterTheLoopWithOneToolAndTheLoopUntouched() throws Exception {
        Path proj = RunPins.project(tmp);
        String lists = "{\"assumed\":[\"add takes numbers only\"],\"not_done\":[],\"questions\":[\"Should add accept strings?\",\"Is a test wanted?\"]}";
        try (RecordingModel m = model(lists)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--report");
            List<JsonNode> reqs = m.requests();
            JsonNode last = reqs.get(reqs.size() - 1);
            assertTrue(handBackAsked(last), "the last call offers the hand-back tool and nothing else: " + RecordingModel.toolNames(last));
            assertEquals("required", last.path("tool_choice").asText());
            assertEquals(1, reqs.stream().filter(RunReportTest::handBackAsked).count(), "one call");
            assertTrue(RecordingModel.userText(last).contains("call hand_back with three lists of short plain sentences"));
            assertEquals(RunPins.resource("dev-requests-ctx.json"), RunPins.whole(reqs.subList(0, reqs.size() - 1), proj),
                    "the loop's requests are, whole, those dev sends for the same job without --report");
            JsonNode rep = r.doc().path("report");
            assertEquals("[\"add takes numbers only\"]", rep.path("assumed").toString());
            assertEquals("[]", rep.path("notDone").toString());
            assertEquals("[\"Should add accept strings?\",\"Is a test wanted?\"]", rep.path("questions").toString());
            assertFalse(rep.has("unavailable"));
            assertFalse(rep.path("turnLimitReached").asBoolean());
            assertFalse(rep.path("lastCheck").path("ran").asBoolean(), "no test ran: " + rep);
            assertEquals(0, r.exit());
            // report came after every field older than it; round 7's leftRunning, newer, comes after it (RunPins.keysBeforeWebAndLeftRunning)
            List<String> older = RunPins.keysBeforeWebAndLeftRunning(r.doc());
            assertEquals("report", older.get(older.size() - 1));
        }
    }

    @Test void anAnswerThatHoldsNoHandBackIsSaidSoAndNoListIsMadeUp() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = model(null)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--report");
            JsonNode rep = r.doc().path("report");
            assertEquals("the model's answer held no hand_back call", rep.path("unavailable").asText(), rep.toString());
            assertFalse(rep.has("assumed") || rep.has("notDone") || rep.has("questions"), rep.toString());
        }
    }

    @Test void aRunOutOfTurnsStillHandsBackAndSaysTheLimitWasReachedBesideTheCheck() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = new RecordingModel(req -> handBackAsked(req)
                ? RecordingModel.calls("hand_back", "{\"assumed\":[],\"not_done\":[\"add is not written\"],\"questions\":[]}")
                : RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}"))) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--report", "--max-turns", "2",
                    "--check", "grep -q 'def add' calc.py");
            JsonNode rep = r.doc().path("report");
            assertEquals("[\"add is not written\"]", rep.path("notDone").toString());
            assertTrue(rep.path("turnLimitReached").asBoolean());
            JsonNode last = rep.path("lastCheck");
            assertEquals("grep -q 'def add' calc.py", last.path("command").asText());
            assertFalse(last.path("passed").asBoolean());
            assertEquals(1, last.path("exit").asInt());
            assertEquals(3, m.requests().size(), "two turns and the hand-back");
            assertEquals("failed", r.status());
        }
    }
}
