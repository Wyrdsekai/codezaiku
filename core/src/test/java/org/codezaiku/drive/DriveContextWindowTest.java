package org.codezaiku.drive;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;


import java.nio.file.Files;
import java.nio.file.Path;
/** Behind llama-swap, /props names no model; the upstream server's /props does, and carries the real window. */
class DriveContextWindowTest {
    @Test
    void theWindowComesFromTheUpstreamPropsBehindLlamaSwap() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] out; int code;
            if (path.equals("/props")) { code = 404; out = "{\"src\":\"llama-swap\",\"error\":{\"message\":\"no model id could be identified\"}}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/upstream/qwen3.8-27b/props")) { code = 200; out = "{\"default_generation_settings\":{\"n_ctx\":32768,\"params\":{}},\"total_slots\":4}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/v1/models")) { code = 200; out = "{\"data\":[{\"id\":\"qwen3.8-27b\"}]}".getBytes(StandardCharsets.UTF_8); }
            else { code = 404; out = "{}".getBytes(StandardCharsets.UTF_8); }
            ex.sendResponseHeaders(code, out.length); ex.getResponseBody().write(out); ex.close();
        });
        s.start();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            // the test task may pin CODEZAIKU_CTX, so the probe is asked directly
            assertEquals(32768, new DriveClient(base, "qwen3.8-27b").fromLlamaCppProps());
            // and with no model name there is nothing to ask the proxy for: this is why doctor must pass the configured
            // model, which it did not (it reported 8192 behind llama-swap while every run read 32768)
            assertNull(new DriveClient(base, "").fromLlamaCppProps());
            assertFalse(Files.readString(Path.of("src/main/java/org/codezaiku/Doctor.java")).contains("new DriveClient(driveUrl, \"\")"), "doctor asks with the configured model");
        } finally { s.stop(0); }
    }

    /** llama-swap before the model is loaded: no upstream /props yet; one request loads it and the window is read then. */
    @Test
    void theModelIsLoadedWithOneTokenWhenTheUpstreamHasNoPropsYet() throws Exception {
        boolean[] loaded = {false}; int[] chats = {0};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] out; int code;
            if (path.equals("/props")) { code = 404; out = "{\"src\":\"llama-swap\",\"error\":{\"message\":\"no model id could be identified\"}}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/running")) { code = 200; out = "{\"running\":[]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/v1/chat/completions")) { chats[0]++; loaded[0] = true; code = 200; out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/upstream/qwen3.8-27b/props")) { if (loaded[0]) { code = 200; out = "{\"default_generation_settings\":{\"n_ctx\":98304}}".getBytes(StandardCharsets.UTF_8); } else { code = 502; out = "{\"error\":\"upstream not running\"}".getBytes(StandardCharsets.UTF_8); } }
            else { code = 404; out = "{}".getBytes(StandardCharsets.UTF_8); }
            ex.sendResponseHeaders(code, out.length); ex.getResponseBody().write(out); ex.close();
        });
        s.start();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            assertEquals(98304, new DriveClient(base, "qwen3.8-27b").fromLlamaCppProps(), "the window after loading, not the 8192 fallback");
            assertEquals(1, chats[0], "one request of one token loaded the model");
        } finally { s.stop(0); }
    }

    /**
     * The trial's shape (2026-12-05, a 27B behind llama-swap): the /upstream route starts the model and holds the request while it loads,
     * past the probe's limit. That probe's running out of time ended the whole look, and the load was never asked for: 8192 assumed.
     */
    @Test
    void aProbeThatRunsOutOfTimeWhileTheModelLoadsStillLoadsItAndReadsTheWindow() throws Exception {
        boolean[] loaded = {false}; int[] chats = {0};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] out; int code;
            if (path.equals("/props")) { code = 404; out = "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/v1/chat/completions")) { chats[0]++; loaded[0] = true; code = 200; out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/upstream/qwen3.8-27b/props")) {
                if (!loaded[0]) { try { Thread.sleep(2_000); } catch (InterruptedException e) { return; } }   // loading, longer than the probe waits
                code = 200; out = "{\"default_generation_settings\":{\"n_ctx\":98304}}".getBytes(StandardCharsets.UTF_8);
            }
            else { code = 404; out = "{}".getBytes(StandardCharsets.UTF_8); }   // no /running page
            try { ex.sendResponseHeaders(code, out.length); ex.getResponseBody().write(out); ex.close(); } catch (IOException gone) { /* the probe left */ }
        });
        s.start();
        Duration was = DriveClient.PROPS_LIMIT;
        DriveClient.PROPS_LIMIT = Duration.ofMillis(500);
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;   // the test task sets CODEZAIKU_CTX
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            assertEquals(8192, new DriveClient(base, "qwen3.8-27b").contextWindow(), "a look that only reads (doctor) loads nothing that way");
            assertEquals(0, chats[0], "no request was sent to load it");
            Ceiling c = new Ceiling(5);
            assertEquals(98304, new DriveClient(base, "qwen3.8-27b").ceiling(c, new double[]{0, 1000}).contextWindowForJob(), "on the way into a job: the window after loading");
            assertEquals(1, chats[0], "one request of one token loaded the model");
            assertEquals(0.001, c.spent(), 1e-12, "under a ceiling it counts like any call: no usage came back, so its worst case, one token");
        } finally { DriveClient.PROPS_LIMIT = was; DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false; s.stop(0); }
    }

    /** llama-swap whose /running page does not answer as expected: its own /props names it, and the model is loaded on that word. */
    @Test
    void aProxyThatNamesItselfOnlyOnItsPropsPageIsLoadedToo() throws Exception {
        boolean[] loaded = {false};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] out; int code;
            if (path.equals("/props")) { code = 400; out = "{\"error\":{\"message\":\"no model id could be identified\"}}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/v1/chat/completions")) { loaded[0] = true; code = 200; out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/upstream/m/props") && loaded[0]) { code = 200; out = "{\"default_generation_settings\":{\"n_ctx\":65536}}".getBytes(StandardCharsets.UTF_8); }
            else { code = 404; out = "{}".getBytes(StandardCharsets.UTF_8); }
            ex.sendResponseHeaders(code, out.length); ex.getResponseBody().write(out); ex.close();
        });
        s.start();
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            assertEquals(8192, new DriveClient(base, "m").contextWindow(), "a look that only reads loads nothing that way");
            assertEquals(65536, new DriveClient(base, "m").contextWindowForJob());
        } finally { DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false; s.stop(0); }
    }

    /**
     * N3: a server that does not answer at all is asked once, as on dev. A /props page held past the probe's limit (a blackholed
     * address looks the same) ends the look: no upstream page, no /running page after it.
     */
    @Test
    void aServerThatDoesNotAnswerIsAskedOnceAsOnDev() throws Exception {
        List<String> asked = Collections.synchronizedList(new ArrayList<>());
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        s.createContext("/", ex -> {
            asked.add(ex.getRequestURI().getPath());
            try { Thread.sleep(2_000); } catch (InterruptedException e) { return; }
            try { ex.sendResponseHeaders(404, -1); ex.close(); } catch (IOException gone) { /* the probe left */ }
        });
        s.start();
        Duration was = DriveClient.PROPS_LIMIT;
        DriveClient.PROPS_LIMIT = Duration.ofMillis(500);
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            DriveClient d = new DriveClient(base, "qwen3.8-27b");
            assertNull(d.fromLlamaCppProps());
            assertEquals(List.of("/props"), asked, "one probe, and nothing after it");
        } finally { DriveClient.PROPS_LIMIT = was; s.stop(0); }
    }

    /**
     * N3: dev's warm-up stays as dev has it: a server that shows itself to be llama-swap by its /running page is loaded at any address,
     * on any look (a person's own server reached by a public name is theirs). The ways added since load nothing at such an address.
     */
    @Test
    void devsWarmUpOfALlamaSwapIsKeptAtAnyAddressAndTheNewWaysAreNot() throws Exception {
        boolean[] loaded = {false}; int[] chats = {0};
        boolean[] running = {true};
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] out; int code;
            if (path.equals("/props")) { code = 404; out = "{\"src\":\"llama-swap\",\"error\":{\"message\":\"no model id could be identified\"}}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/running") && running[0]) { code = 200; out = "{\"running\":[]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/v1/chat/completions")) { chats[0]++; loaded[0] = true; code = 200; out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}".getBytes(StandardCharsets.UTF_8); }
            else if (path.equals("/upstream/qwen3.8-27b/props")) { if (loaded[0]) { code = 200; out = "{\"default_generation_settings\":{\"n_ctx\":98304}}".getBytes(StandardCharsets.UTF_8); } else { code = 502; out = "{\"error\":\"upstream not running\"}".getBytes(StandardCharsets.UTF_8); } }
            else { code = 404; out = "{}".getBytes(StandardCharsets.UTF_8); }
            ex.sendResponseHeaders(code, out.length); ex.getResponseBody().write(out); ex.close();
        });
        s.start();
        DriveClient.OWN_NETWORK_FOR_TESTS = false;   // the address is taken for one beyond this machine and its network
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            assertEquals(98304, new DriveClient(base, "qwen3.8-27b").fromLlamaCppProps(), "loaded on its /running page, as on dev");
            assertEquals(1, chats[0]);

            loaded[0] = false; running[0] = false;   // the same proxy, known by its /props page alone
            assertEquals(8192, new DriveClient(base, "qwen3.8-27b").contextWindowForJob(), "a new way, at an address not its own: nothing loaded");
            assertEquals(1, chats[0], "no second load");
        } finally { DriveClient.OWN_NETWORK_FOR_TESTS = null; DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false; s.stop(0); }
    }
}
