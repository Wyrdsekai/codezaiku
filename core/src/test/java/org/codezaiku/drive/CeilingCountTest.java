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
 * The model server is a stand-in on the loopback that answers each request as the test's script says; a request it holds runs out of
 * the drive's time limit (30 seconds, the least the setting takes), so each of these tests takes about half a minute.
 */
class CeilingCountTest {

    static final ObjectMapper M = new ObjectMapper();
    static final double[] PRICES = {0, 1000};   // a completion token is $0.001: a request of 100 tokens costs $0.1 at most
    @TempDir Path home;
    String realHome;
    HttpServer server;
    ExecutorService pool;
    final List<String> script = new ArrayList<>();
    final List<JsonNode> bodies = new ArrayList<>();
    final CountDownLatch over = new CountDownLatch(1);

    @BeforeEach void up() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        Config.set("CODEZAIKU_DRIVE_TIMEOUT", "30");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        server.createContext("/", this::answer);
        server.start();
    }

    @AfterEach void down() {
        over.countDown();
        server.stop(0);
        pool.shutdownNow();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private void answer(HttpExchange x) throws IOException {
        JsonNode body = M.readTree(x.getRequestBody().readAllBytes());
        String act;
        synchronized (bodies) { bodies.add(body); act = script.isEmpty() ? "ok" : script.remove(0); }
        switch (act) {
            case "503" -> reply(x, 503, "{\"error\":\"overloaded\"}");
            case "429" -> { x.getResponseHeaders().add("Retry-After", "1"); reply(x, 429, "{\"error\":{\"message\":\"rate limited\"}}"); }
            case "parse500" -> reply(x, 500, "{\"error\":{\"code\":500,\"message\":\"Failed to parse tool call arguments as JSON\"}}");
            case "close" -> x.close();   // the connection closed with no answer at all, at once
            case "wait5close" -> { try { Thread.sleep(5_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } x.close(); }
            case "hold" -> { try { over.await(90, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } x.close(); }
            default -> reply(x, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}");
        }
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    static ArrayNode ask(String text) {
        ArrayNode m = M.createArrayNode();
        m.addObject().put("role", "user").put("content", text);
        return m;
    }

    /** The reviewer's first sequence: a 503, then a 429, then a resend that runs out of time. The last is counted at its most; the two busy answers generated nothing. */
    @Test void aResendAfterBusyAnswersThatThenRunsOutOfTimeIsCountedAtItsMost() {
        script.addAll(List.of("503", "429", "hold"));
        Ceiling c = new Ceiling(100);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "m").ceiling(c, PRICES).chat(ask("hello"), null, 100));
        assertEquals(3, bodies.size(), "the first send, the resend after the 503 and the one after the 429");
        assertEquals(0.1, c.spent(), 1e-9, "the third ran out of time: counted at its most, 100 completion tokens at $0.001");
        assertEquals(0.1, c.assumed(), 1e-9);
        assertEquals(1, c.calls(), "one request counted: the busy answers are not");
        assertEquals(0.0, c.pending(), 1e-12, "nothing is held once the call is over");
    }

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
