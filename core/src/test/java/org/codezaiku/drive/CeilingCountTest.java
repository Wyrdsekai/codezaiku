package org.codezaiku.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 11: what the run's ceiling counts is per request sent, not per call of the loop. Each request that went out is its own entry: an
 * answer that says nothing was generated is not counted, an answer with usage is counted at its usage, anything else at its most.
 * The model server is a stand-in on the loopback that answers each request as the test's script says ({@link CeilingStandIn}). The two
 * whose request runs out of the drive's time limit (30 seconds, the least the setting takes) are {@link CeilingTimeOutCountTest}'s, a
 * class of their own so that a run with forks puts them beside these.
 */
class CeilingCountTest extends CeilingStandIn {

    /**
     * 1d, 1: a request on a connection the other side closed at once, with no byte of an answer, reached nothing that processed it: it
     * is not counted. It is sent again on a new connection (the drive does that for a connection closed while idle), and the resend is
     * a request of its own, counted at its usage.
     */
    @Test void aConnectionClosedAtOnceCostsNothingAndItsResendIsCountedAtItsUsage() {
        script.addAll(List.of("close", "ok"));
        Ceiling c = new Ceiling(100);
        new DriveClient(url(), "m").ceiling(c, PRICES).chat(ask("hello"), null, 100);
        assertEquals(2, bodies.size(), "sent, and sent again");
        assertEquals(2 * 0.001, c.spent(), 1e-9, "the resend's 2 completion tokens; the first send nothing");
        assertEquals(0.0, c.assumed(), 1e-12);
        assertEquals(1, c.calls());
        assertEquals(0.0, c.pending(), 1e-12);
    }

    /** 1d, 1: a request the server took and held for 5 seconds before it closed the connection with no answer may have been processed: its most. */
    @Test void aRequestHeldAndThenDroppedIsCountedAtItsMost() {
        script.addAll(List.of("wait5close", "ok"));
        Ceiling c = new Ceiling(100);
        new DriveClient(url(), "m").ceiling(c, PRICES).chat(ask("hello"), null, 100);
        assertEquals(2, bodies.size());
        assertEquals(0.1 + 2 * 0.001, c.spent(), 1e-9, "the first at its most, the resend at its usage");
        assertEquals(0.1, c.assumed(), 1e-9);
        assertEquals(2, c.calls());
    }

    /**
     * 1d, 1: an address nothing listens on, tried six times under a ceiling that five requests at their most would reach. Nothing reached
     * a server: nothing is spent, the run is not stopped at the ceiling, and each try ends as it does without a ceiling (the loop takes
     * that for the server being away and waits for it, as it would without one).
     */
    @Test void anAddressNothingListensOnCostsNothingHoweverOftenItIsTried() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }
        String dead = "http://127.0.0.1:" + port;
        RuntimeException without = assertThrows(RuntimeException.class, () -> new DriveClient(dead, "m").chat(ask("hello"), null, 100));
        Ceiling c = new Ceiling(0.5);
        DriveClient d = new DriveClient(dead, "m").ceiling(c, PRICES);
        for (int i = 0; i < 6; i++) {
            RuntimeException e = assertThrows(RuntimeException.class, () -> d.chat(ask("hello"), null, 100));
            assertFalse(e instanceof Ceiling.Reached, "try " + (i + 1) + ": " + e.getMessage());
            assertEquals(without.getClass(), e.getClass(), "as without a ceiling");
            assertEquals(without.getMessage(), e.getMessage());
            assertEquals(without.getCause() == null ? null : without.getCause().getClass(), e.getCause() == null ? null : e.getCause().getClass());
        }
        assertEquals(0.0, c.spent(), 1e-12);
        assertEquals(0.0, c.assumed(), 1e-12);
        assertFalse(c.stopped());
        assertEquals(0.0, c.pending(), 1e-12);
    }
}
