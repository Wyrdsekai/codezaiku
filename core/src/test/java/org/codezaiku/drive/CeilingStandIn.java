package org.codezaiku.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The stand-in model server of the ceiling's counting tests ({@link CeilingCountTest}, {@link CeilingTimeOutCountTest}): it answers each
 * request as the test's script says; a request it holds runs out of the drive's time limit (30 seconds, the least the setting takes).
 */
abstract class CeilingStandIn {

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

    void answer(HttpExchange x) throws IOException {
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

    static void reply(HttpExchange x, int status, String body) throws IOException {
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

}
