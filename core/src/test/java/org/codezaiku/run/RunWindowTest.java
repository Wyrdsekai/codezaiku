package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A window the job assumed because no server reported one is not final: once a call of the drive has answered, the loop asks again and
 * takes the true figure for the rest of the job. A window a server reported is never asked again. A job that ran its whole length on an
 * assumed window says so in its document. The test task sets CODEZAIKU_CTX for every test; here the stand-in is asked instead.
 */
class RunWindowTest {

    @TempDir Path tmp;
    String realHome;
    HttpServer server;
    final List<JsonNode> chats = new ArrayList<>();
    final AtomicInteger props = new AtomicInteger();
    final AtomicBoolean loaded = new AtomicBoolean();

    @BeforeEach void up() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true; }
    @AfterEach void down() { DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false; if (server != null) server.stop(0); RunPins.homeBack(realHome); }

    /** A llama.cpp-like server: /props as {@code reports} says (always, after the first answered chat, or never); the pinned job's model. */
    String serve(String reports) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            byte[] in = x.getRequestBody().readAllBytes();
            int code = 200;
            String body;
            if (path.equals("/props")) {
                props.incrementAndGet();
                boolean says = reports.equals("always") || (reports.equals("loaded") && loaded.get());
                code = says ? 200 : 503;
                body = says ? "{\"default_generation_settings\":{\"n_ctx\":65536}}" : "{\"error\":{\"message\":\"Loading model\"}}";
            } else if (path.endsWith("/chat/completions")) {
                JsonNode req = RecordingModel.J.readTree(in);
                synchronized (chats) { chats.add(req); }
                var msg = !RunPins.called(req, "write_file")
                        ? RecordingModel.calls("write_file", RecordingModel.J.createObjectNode().put("path", "calc.py").put("content", "def add(a, b):\n    return a + b\n"))
                        : RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
                body = "{\"choices\":[{\"message\":" + msg + ",\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}";
                loaded.set(true);
            } else if (path.equals("/v1/models")) body = "{\"data\":[{\"id\":\"stand-in\"}]}";
            else { code = 404; body = "{}"; }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(code, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test void aServerThatReportsItsWindowOnceLoadedGivesItToTheRestOfTheJob() throws Exception {
        String url = serve("loaded");
        RunPins.Ran r = RunPins.run(RunPins.project(tmp), RunPins.TASK, "--drive", url, "--model", "stand-in");
        assertTrue(chats.size() >= 2, "two calls at least: " + chats.size());
        assertTrue(chats.get(0).path("max_tokens").asInt() <= 4096, "the first call on the assumed 8192: " + chats.get(0).path("max_tokens"));
        assertTrue(chats.get(1).path("max_tokens").asInt() > 4096, "from the second on, the true window's budget: " + chats.get(1).path("max_tokens"));
        assertFalse(r.doc().has("contextWindow"), "the job did not run on an assumed window: " + r.doc());
    }

    @Test void aServerThatNeverReportsStaysAtTheFallbackAndTheDocumentSaysSo() throws Exception {
        String url = serve("never");
        RunPins.Ran r = RunPins.run(RunPins.project(tmp), RunPins.TASK, "--drive", url, "--model", "stand-in");
        for (JsonNode c : chats) assertTrue(c.path("max_tokens").asInt() <= 4096, c.path("max_tokens").toString());
        JsonNode w = r.doc().path("contextWindow");
        assertEquals(8192, w.path("tokens").asInt(), r.doc().toString());
        assertTrue(w.path("assumed").asBoolean());
        assertTrue(w.path("note").asText().contains("set CODEZAIKU_CTX"), w.toString());
        assertEquals("untested", r.status(), "the status is as it was");
    }

    @Test void aWindowTheServerReportedAtOnceIsNeverAskedAgain() throws Exception {
        String url = serve("always");
        RunPins.Ran r = RunPins.run(RunPins.project(tmp), RunPins.TASK, "--drive", url, "--model", "stand-in");
        assertEquals(1, props.get(), "asked once, when the loop began");
        assertFalse(r.doc().has("contextWindow"));
        assertTrue(chats.get(0).path("max_tokens").asInt() > 4096, "the reported window from the first call: " + chats.get(0).path("max_tokens"));
    }
}
