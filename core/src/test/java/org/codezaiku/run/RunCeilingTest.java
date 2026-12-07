package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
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
 * {@code run --max-usd <amount>}: before each model call the most it can cost is worked out from the saved prices, and a call that could
 * take the run past the amount is not made; the run ends {@code incomplete} (exit 2) with its files kept, and the document says it was
 * stopped by the ceiling, what was spent and the amount. The stand-in model is priced; it never receives the call that was held back.
 */
class RunCeilingTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** The stand-in as the default saved model, at {@code prices} (dollars per million tokens, in/out). */
    static void priced(RecordingModel m, String prices) throws Exception {
        Config.set("CODEZAIKU_DRIVE", m.url());
        Config.set("CODEZAIKU_MODEL", "stand-in");
        Config.set("CODEZAIKU_MODEL_DEFAULT_PRICES", prices);
    }

    /** A model that never finishes: it reads the file every turn, so only the turns or the money end the run. */
    static RecordingModel reader() throws Exception {
        return new RecordingModel(req -> RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}"));
    }

    @Test void theCallThatCouldCrossTheCeilingIsNotMadeAndTheRunIsIncomplete() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = reader().usage(1000, 50)) {
            priced(m, "100/100");   // each answer: 1,050 tokens = $0.105; the most a call could cost is far more (its completion limit)
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--max-usd", "1.00", "--max-turns", "30");
            int made = m.requests().size();
            assertTrue(made >= 1 && made < 30, "the ceiling ended the run before its turns: " + made);
            JsonNode c = r.doc().path("ceiling");
            assertEquals(1.0, c.path("amount").asDouble());
            assertTrue(c.path("stopped").asBoolean(), c.toString());
            assertEquals(made * 0.105, c.path("spent").asDouble(), 1e-6, "what the calls that were made cost, and nothing for the one held back");
            assertTrue(c.path("spent").asDouble() <= 1.0);
            assertEquals("incomplete", r.status());
            assertEquals(2, r.exit());
            assertTrue(r.doc().path("summary").asText().startsWith(ResultDocument.CEILING_REACHED), r.doc().path("summary").asText());
            assertTrue(r.doc().path("summary").asText().contains("so it was not made"), r.doc().path("summary").asText());
        }
    }

    /** A call that fits only with a lower completion limit is made with exactly the most that fits; the spend never passes the amount. */
    @Test void aCallThatFitsOnlyWithALowerLimitIsMadeWithExactlyThatLimit() throws Exception {
        Path proj = RunPins.project(tmp);
        Config.set("CODEZAIKU_RUN_CEILING_FLOOR", "1000");
        try (RecordingModel m = reader().usage(100, 50)) {
            priced(m, "0/1000");   // the prompt costs nothing; each answer's 50 tokens cost $0.05; a token of limit $0.001
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--max-usd", "4.2", "--max-turns", "6");
            List<JsonNode> reqs = m.requests();
            boolean lowered = false;
            for (int i = 0; i < reqs.size(); i++) {
                double before = i * 0.05;
                int limit = reqs.get(i).path("max_tokens").asInt();
                assertTrue(before + limit * 0.001 <= 4.2 + 1e-9, "request " + i + ": its most fits: " + limit);
                if (before + (limit + 1) * 0.001 > 4.2 + 1e-9) lowered = true;   // exactly the most that fits
            }
            assertTrue(lowered, "a call went with its limit lowered to what is left: " + reqs.stream().map(q -> q.path("max_tokens").asInt()).toList());
            assertTrue(r.doc().path("ceiling").path("spent").asDouble() <= 4.2);
            assertFalse(r.doc().path("ceiling").path("stopped").asBoolean(), "the turns ended the run, not the money");
        }
    }

    @Test void underTheFloorTheCallIsNotMadeAndTheSentenceNamesTheFloor() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = reader().usage(100, 50)) {
            priced(m, "0/1000");
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--max-usd", "4.2", "--max-turns", "30");
            assertTrue(r.doc().path("ceiling").path("stopped").asBoolean(), r.doc().toString());
            assertTrue(r.doc().path("summary").asText().contains("completion tokens, the least a call is made with, so it was not made"), r.doc().path("summary").asText());
            assertEquals(2, r.exit());
        }
    }

    @Test void whereTheHostSaysWhatACallCostThatIsWhatWasSpent() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = reader().usage(1000, 50).reportsCost(0.25)) {
            priced(m, "1/1");   // by the tokens a call costs $0.00105; the host says $0.25
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--max-usd", "1.00", "--max-turns", "30");
            int made = m.requests().size();
            assertEquals(made * 0.25, r.doc().path("ceiling").path("spent").asDouble(), 1e-6);
            assertTrue(made <= 4, "four calls at the host's figure reach the dollar: " + made);
            assertTrue(r.doc().path("ceiling").path("stopped").asBoolean());
        }
    }

    @Test void aModelWithNoPricesIsRefusedBeforeItStartsInASentenceThatNamesModelSet() throws Exception {
        Path proj = RunPins.project(tmp);
        // a public address (a documentation range: nothing answers there and no name is looked up), no prices saved
        RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", "http://203.0.113.7:4791", "--model", "some-hosted-model", "--max-usd", "2");
        assertEquals(1, r.exit());
        assertEquals("failed", r.status());
        String error = r.doc().path("error").asText();
        assertTrue(error.startsWith("A ceiling on what the run may spend (--max-usd) needs the prices of the model it runs on"), error);
        assertTrue(error.contains("codezaiku model set"), error);
        assertFalse(error.contains("Exception"), "the sentence, not a stack's name: " + error);
        assertEquals(0.0, r.doc().path("ceiling").path("spent").asDouble());
        assertFalse(r.doc().path("ceiling").path("stopped").asBoolean());
    }

    @Test void aModelOnThisMachineCostsNothingAndTheCeilingNeverBinds() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {   // 127.0.0.1, no prices saved
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--max-usd", "0.01");
            assertEquals(0, r.exit(), r.doc().toString());
            assertEquals("untested", r.status());
            JsonNode c = r.doc().path("ceiling");
            assertEquals(0.0, c.path("spent").asDouble());
            assertFalse(c.path("stopped").asBoolean());
            assertEquals(4, m.requests().size(), "the job as it runs without a ceiling");
        }
    }
}
