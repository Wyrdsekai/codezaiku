package org.codezaiku.drive;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 11, a count whose request runs out of the drive's time limit (30 seconds, the least the setting takes), so it takes about half a minute:
 * moved from {@link CeilingCountTest} as it was, a class of its own so that a run with forks puts it beside the others (the other such
 * count is {@link CeilingTimeOutCountTest}'s).
 */
class CeilingRecoveryTimeOutTest extends CeilingStandIn {

    /**
     * The reviewer's second sequence: the model's tool call will not parse (llama.cpp's 500, four times: the first send and three
     * resends), and the recovery request then runs out of time. Each 500 came after the model wrote, and the recovery's cost never came
     * back: five requests, each at its most.
     */
    @Test void aRecoveryRequestThatRunsOutOfTimeIsCountedAtItsMost() {
        script.addAll(List.of("parse500", "parse500", "parse500", "parse500", "hold"));
        Ceiling c = new Ceiling(100);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "m").ceiling(c, PRICES).chat(ask("hello"), null, 100));
        assertEquals(5, bodies.size(), "four sends answered 500, then the recovery request");
        JsonNode recovery = bodies.get(4).path("messages");
        assertTrue(recovery.get(recovery.size() - 1).path("content").asText().contains("could not be parsed"), "the fifth is the recovery's: " + bodies.get(4));
        assertFalse(bodies.get(4).has("tools"));
        assertEquals(0.5, c.spent(), 1e-9, "five requests at $0.1 each");
        assertEquals(5, c.calls());
        assertEquals(0.0, c.pending(), 1e-12);
    }
}
