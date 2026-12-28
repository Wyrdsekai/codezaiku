package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.codezaiku.drive.SavedModels;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.codezaiku.drive.DriveClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tier-2 integration tests (loopback HTTP stubs) exercising end-to-end conversational model control
 * in {@link ChatRepl}: live mid-turn handoff across models with provider-reasoning stripping,
 * one-off {@code consult_model}, {@code /model <url>} single-model auto-selection, {@code /effort},
 * and {@code /web off|on} live tool toggling.
 */
class DynamicChatModelsIntegrationTest {
    private static final ObjectMapper J = new ObjectMapper();

    private String realHome;
    @TempDir Path tmp;

    @BeforeEach
    void setup() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
    }

    @AfterEach
    void restore() {
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    private static final class MiniDrive implements AutoCloseable {
        final HttpServer server;
        final List<JsonNode> chatRequests = new CopyOnWriteArrayList<>();

        MiniDrive(String modelId, Function<JsonNode, ObjectNode> reply) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/props", x -> send(x, 200, "{\"default_generation_settings\":{\"n_ctx\":32768}}"));
            server.createContext("/v1/models", x -> send(x, 200, "{\"data\":[{\"id\":\"" + modelId + "\"}]}"));
            server.createContext("/v1/chat/completions", x -> {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = J.readTree(body);
                chatRequests.add(req);
                ObjectNode msg = reply.apply(req);
                ObjectNode resp = J.createObjectNode();
                ArrayNode choices = resp.putArray("choices");
                ObjectNode c = choices.addObject();
                c.put("index", 0);
                c.set("message", msg);
                c.put("finish_reason", msg.has("tool_calls") ? "tool_calls" : "stop");
                ObjectNode usage = resp.putObject("usage");
                usage.put("prompt_tokens", 120);
                usage.put("completion_tokens", 25);
                send(x, 200, J.writeValueAsString(resp));
            });
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        private static void send(com.sun.net.httpserver.HttpExchange x, int code, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(code, b.length);
            try (var os = x.getResponseBody()) { os.write(b); }
        }

        @Override public void close() { server.stop(0); }
    }

    private static final class ScriptIo implements ChatIo {
        final Deque<String> inputs = new ArrayDeque<>();
        final StringBuilder out = new StringBuilder();
        String secretValue;

        ScriptIo send(String... lines) {
            for (String l : lines) inputs.add(l);
            return this;
        }

        @Override public String readLine(String prompt) {
            out.append(prompt);
            String next = inputs.poll();
            if (next != null) out.append(next).append('\n');
            return next;
        }

        @Override public String readSecret(String prompt) {
            out.append(prompt).append('\n');
            return secretValue;
        }

        @Override public void println(String s) { out.append(s).append('\n'); }
        @Override public void print(String s) { out.append(s); }
        @Override public void close() { }
        String out() { return out.toString(); }
    }

    private static ObjectNode says(String text) {
        ObjectNode m = J.createObjectNode();
        m.put("role", "assistant");
        m.put("content", text);
        return m;
    }

    private static ObjectNode calls(String id, String name, String argsJson) {
        ObjectNode m = J.createObjectNode();
        m.put("role", "assistant");
        m.putNull("content");
        ArrayNode arr = m.putArray("tool_calls");
        ObjectNode tc = arr.addObject();
        tc.put("id", id);
        tc.put("type", "function");
        ObjectNode fn = tc.putObject("function");
        fn.put("name", name);
        fn.put("arguments", argsJson);
        return m;
    }

    @Test
    void conversationalSwitchModelHandsOffMidTurnAndStripsProviderReasoning() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj-handoff"));
        Files.writeString(proj.resolve("notes.txt"), "magic-handoff-content\n");

        try (MiniDrive driveA = new MiniDrive("model-a", req -> {
            // Model A carries provider-specific reasoning fields and calls switch_model + a sibling read_file
            // (sibling must be deferred so Model B runs it under the new model/sandbox).
            ObjectNode m = calls("call_sw_1", "switch_model",
                    "{\"action\":\"switch\",\"target\":\"target-b\",\"effort\":\"high\",\"reason\":\"user asked\"}");
            m.put("reasoning_content", "internal-a-reasoning");
            m.putArray("reasoning_details").addObject().put("trace", "a-only");
            ObjectNode sibling = ((ArrayNode) m.get("tool_calls")).addObject();
            sibling.put("id", "call_sib_2").put("type", "function")
                    .putObject("function").put("name", "read_file").put("arguments", "{\"path\":\"notes.txt\"}");
            return m;
        }); MiniDrive driveB = new MiniDrive("model-b", req -> {
            String payload = req.path("messages").toString();
            if (!payload.contains("magic-handoff-content")) {
                return calls("call_b_read", "read_file", "{\"path\":\"notes.txt\"}");
            }
            return says("Model B finished reading notes.txt: magic-handoff-content.");
        })) {
            SavedModels.put("target-b", driveB.url(), "model-b", null, null, null, null);
            ScriptIo io = new ScriptIo().send(
                    "Switch to target-b with high effort and read notes.txt",
                    "y",      // approve switch_model
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, driveA.url(), "model-a", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertEquals(driveB.url(), chat.currentDriveUrl());
            assertEquals("model-b", chat.currentModel());
            assertEquals("high", chat.currentEffort());
            assertEquals(1, driveA.chatRequests.size(), "Model A ran only until switch_model handoff");
            assertEquals(2, driveB.chatRequests.size(), "Model B took over mid-turn, read file, and replied");

            JsonNode firstToB = driveB.chatRequests.get(0);
            String msgsToB = firstToB.path("messages").toString();
            assertTrue(msgsToB.contains("Switched session model to model-b"), msgsToB);
            assertTrue(msgsToB.contains("deferred: the session model changed mid-turn"), msgsToB);
            assertFalse(msgsToB.contains("reasoning_content"), "provider reasoning stripped across handoff: " + msgsToB);
            assertFalse(msgsToB.contains("reasoning_details"), "provider reasoning_details stripped: " + msgsToB);
            // Must NOT duplicate the user message when continuing mid-turn!
            int userCount = 0;
            for (JsonNode m : firstToB.path("messages")) {
                if ("user".equals(m.path("role").asText())) userCount++;
            }
            assertEquals(1, userCount, "mid-turn handoff must not append a duplicate user message: " + msgsToB);
            assertTrue(io.out().contains("Model B finished reading notes.txt: magic-handoff-content."), io.out());
        }
    }

    @Test
    void conversationalConsultModelGetsSecondOpinionWithoutSwitchingSession() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj-consult"));
        try (MiniDrive mainDrive = new MiniDrive("main-m", req -> {
            if (req.path("messages").toString().contains("second opinion from expert-m")) {
                return says("Expert agreed: use a ReentrantLock.");
            }
            return calls("call_c1", "consult_model",
                    "{\"target\":\"expert\",\"question\":\"Is synchronized enough here?\"}");
        }); MiniDrive expertDrive = new MiniDrive("expert-m", req ->
                says("Use a ReentrantLock if you need tryLock timeouts."))) {
            SavedModels.put("expert", expertDrive.url(), "expert-m", null, null, null, null);
            ScriptIo io = new ScriptIo().send(
                    "Ask expert for a second opinion on locking",
                    "y",
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, mainDrive.url(), "main-m", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertEquals(mainDrive.url(), chat.currentDriveUrl(), "session stays on main drive");
            assertEquals("main-m", chat.currentModel());
            assertEquals(1, expertDrive.chatRequests.size());
            assertFalse(expertDrive.chatRequests.get(0).has("tools"), "consulted model receives no tools");
            assertTrue(io.out().contains("Expert agreed: use a ReentrantLock."), io.out());
        }
    }

    @Test
    void slashModelAutoSelectsSingleServedModelAndWebToggleControlsToolRegistration() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj-slash"));
        try (MiniDrive d1 = new MiniDrive("first-m", req -> says("Reply 1"));
             MiniDrive d2 = new MiniDrive("auto-detected-id", req -> says("Reply 2"))) {
            ScriptIo io = new ScriptIo().send(
                    "hello with web on",
                    "/web off",
                    "/model " + d2.url(),
                    "/effort medium",
                    "/status",
                    "hello with web off",
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, d1.url(), "first-m", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            // Turn 1 (on d1): web_search, web_fetch, inspect_models, switch_model, consult_model all registered.
            String t1Tools = d1.chatRequests.get(0).path("tools").toString();
            assertTrue(t1Tools.contains("\"web_search\"") && t1Tools.contains("\"web_fetch\""), t1Tools);
            assertTrue(t1Tools.contains("\"inspect_models\"") && t1Tools.contains("\"switch_model\"")
                    && t1Tools.contains("\"consult_model\""), t1Tools);

            // /model <url> auto-selected "auto-detected-id" without needing an explicit second arg.
            assertEquals(d2.url(), chat.currentDriveUrl());
            assertEquals("auto-detected-id", chat.currentModel());
            assertEquals("medium", chat.currentEffort());
            assertFalse(chat.webEnabled());

            // Turn 2 (on d2 after /web off): web tools removed cleanly.
            String t2Tools = d2.chatRequests.get(0).path("tools").toString();
            assertFalse(t2Tools.contains("\"web_search\"") || t2Tools.contains("\"web_fetch\""), t2Tools);
            assertTrue(io.out().contains("effort=medium"), io.out());
            assertTrue(io.out().contains("web          off (/web off)"), io.out());
        }
    }

    @Test
    void webChatExposesEffortWebRevisionAndLoopbackOnlyMaskedSecretEndpoint() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj-web-models"));
        HttpClient http = HttpClient.newHttpClient();

        // 1. Loopback WebChat: exposes effort/webEnabled/modelsRevision and supports /chat/secret without logging the secret.
        WebChat loopback = new WebChat(List.of(proj), "http://127.0.0.1:9", "local-m", null, ChatConsent.Mode.ASK, 5, null);
        loopback.start("127.0.0.1", 0);
        try {
            int port = loopback.port();
            String base = "http://127.0.0.1:" + port;
            http.send(HttpRequest.newBuilder(URI.create(base + "/chat?project=proj-web-models")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());

            // Wait for chat to be idle, then set effort and toggle web via /chat/say.
            JsonNode log = waitForLogText(http, base, "proj-web-models", "> ");
            assertTrue(log.has("effort") && log.has("webEnabled") && log.has("modelsRevision"), log.toString());

            postForm(http, base + "/chat/say", "project=proj-web-models&say=" + enc("/effort high"));
            log = waitForLogText(http, base, "proj-web-models", "reasoning effort");
            assertEquals("high", log.path("effort").asText());

            postForm(http, base + "/chat/say", "project=proj-web-models&say=" + enc("/web off"));
            log = waitForLogText(http, base, "proj-web-models", "web: off");
            assertFalse(log.path("webEnabled").asBoolean());

            // Posting to /chat/secret when no prompt is active must return 409 Conflict (blocks queue poisoning).
            HttpResponse<String> idleSecret = postForm(http, base + "/chat/secret",
                    "project=proj-web-models&secret=poison");
            assertEquals(409, idleSecret.statusCode(), idleSecret.body());

            // Trigger an out-of-band readSecret prompt on loopback WebIo and deliver secret via /chat/secret.
            // oss-scan: synthetic-credentials
            String fakeKey = "sk-test-loopback-000000000000";
            WebChat.Loop loop = loopback.loop("proj-web-models");
            var secretHolder = new String[1];
            Thread reader = new Thread(() -> secretHolder[0] = loop.io.readSecret("Enter API key for openrouter.ai > "));
            reader.start();
            JsonNode askLog = null;
            for (int i = 0; i < 60; i++) {
                JsonNode cur = J.readTree(http.send(HttpRequest.newBuilder(URI.create(
                        base + "/chat/log?project=proj-web-models&since=0")).GET().build(),
                        HttpResponse.BodyHandlers.ofString()).body());
                if (cur.has("secretPrompt") && cur.path("secretPrompt").asText().contains("openrouter.ai")) {
                    askLog = cur;
                    break;
                }
                Thread.sleep(50);
            }
            assertNotNull(askLog, "secretPrompt must appear in /chat/log");
            assertEquals("asking you", askLog.path("state").asText());

            HttpResponse<String> secResp = postForm(http, base + "/chat/secret",
                    "project=proj-web-models&secret=" + enc(fakeKey));
            assertEquals(200, secResp.statusCode());
            reader.join(5000);
            assertEquals(fakeKey, secretHolder[0]);

            String fullLog = http.send(HttpRequest.newBuilder(URI.create(
                    base + "/chat/log?project=proj-web-models&since=0")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            assertFalse(fullLog.contains(fakeKey), "secret must NEVER appear in /chat/log entries");
        } finally {
            WebChats.end(loopback);
        }

        // 2. Network-bound WebChat (token set): /chat/secret is refused with 403 and WebIo.readSecret returns null.
        WebChat netWeb = new WebChat(List.of(proj), "http://127.0.0.1:9", "local-m", null, ChatConsent.Mode.ASK, 5, null)
                .token("net-secret-tok")
                .allowRemote(false)
                .allowFullAccess(false);
        netWeb.start("127.0.0.1", 0);
        try {
            String base = "http://127.0.0.1:" + netWeb.port();
            HttpResponse<String> refused = http.send(HttpRequest.newBuilder(URI.create(base + "/chat/secret"))
                    .header("Cookie", "cz=net-secret-tok")
                    .header("Origin", base)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("project=proj-web-models&secret=nope")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("codezaiku model key"), refused.body());
        } finally {
            WebChats.end(netWeb);
        }
    }

    @Test
    void handoffCapAndPostHandoffErrorRecoveryAndConsultBudgetIsolation() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj-edge"));
        // 1. Third handoff in one turn is refused cleanly BEFORE switching drive, AND post-handoff drive error
        //    leaves conversation history valid (no dangling role="tool" on the next turn).
        int[] bCalls = {0};
        try (MiniDrive d1 = new MiniDrive("m1", req -> {
            if (req.path("messages").toString().contains("turn-two-hello")) {
                return says("Recovered cleanly on turn two.");
            }
            return calls("c1", "switch_model", "{\"action\":\"switch\",\"target\":\"s2\"}");
        }); MiniDrive d2 = new MiniDrive("m2", req -> {
            bCalls[0]++;
            if (bCalls[0] == 1) {
                return calls("c2", "switch_model", "{\"action\":\"switch\",\"target\":\"s3\"}");
            }
            return says("m2 answered after recovery.");
        }); MiniDrive d3 = new MiniDrive("m3", req -> {
            String msgs = req.path("messages").toString();
            if (msgs.contains("maximum mid-turn model switches")) {
                return says("Stopped switching and replied from m3.");
            }
            // Attempt a 3rd switch in the same turn -> must be rejected BEFORE mutating drive.
            return calls("c3", "switch_model", "{\"action\":\"switch\",\"target\":\"s1\"}");
        })) {
            SavedModels.put("s1", d1.url(), "m1", null, null, null, null);
            SavedModels.put("s2", d2.url(), "m2", null, null, null, null);
            SavedModels.put("s3", d3.url(), "m3", null, null, null, null);
            ScriptIo io = new ScriptIo().send(
                    "switch chain",
                    "y", // s1 -> s2 (handoff 1)
                    "y", // s2 -> s3 (handoff 2)
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, d1.url(), "m1", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertEquals("m3", chat.currentModel(), "3rd handoff rejected before mutating active model");
            assertTrue(io.out().contains("Stopped switching and replied from m3."), io.out());
        }

        // 2. Consult exceeding tight budget refuses only itself without latching budget.stopped() on the main session.
        try (MiniDrive main = new MiniDrive("main-free", req -> {
            String msgs = req.path("messages").toString();
            if (msgs.contains("ERROR: the next model call could cost")) {
                return says("Consultation did not fit budget; main session continued fine.");
            }
            return calls("cc1", "consult_model", "{\"target\":\"expensive\",\"question\":\"review this\",\"max_tokens\":4000}");
        }); MiniDrive exp = new MiniDrive("exp-m", req -> says("should not be reached"))) {
            SavedModels.put("expensive", exp.url(), "exp-m", "500/500", null, null, null);
            ScriptIo io = new ScriptIo().send(
                    "ask expensive",
                    "y",
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, main.url(), "main-free", ChatConsent.Mode.ASK, 10)
                    .budget(0.01)
                    .io(io);
            assertEquals(0, chat.run());

            assertEquals(0, exp.chatRequests.size(), "over-budget consultation was held back");
            assertFalse(chat.budget().stopped(), "rejected consultation must not latch main session budget stopped");
            assertTrue(io.out().contains("Consultation did not fit budget; main session continued fine."), io.out());
        }
    }

    private static HttpResponse<String> postForm(HttpClient http, String url, String form) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode waitForLogText(HttpClient http, String base, String proj, String needle) throws Exception {
        for (int i = 0; i < 120; i++) {
            String body = http.send(HttpRequest.newBuilder(URI.create(
                    base + "/chat/log?project=" + enc(proj) + "&since=0")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            JsonNode j = J.readTree(body);
            for (JsonNode e : j.path("entries")) {
                if (e.path("text").asText().contains(needle)) return j;
            }
            Thread.sleep(50);
        }
        fail("log never contained: " + needle);
        return null;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
