package org.codezaiku.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A chat template that takes thinking off only with its own level "off". A model released on 2026-12-04 has one: with
 * {@code enable_thinking: false} beside any other level, the server's own included, llama.cpp answers HTTP 500 "Conflicting thinking
 * settings". CodeZaiku sent {@code enable_thinking: false} alone, so on a server started with a level every no-thinking turn and
 * every decision failed. The drive learns it from the refusal, once, and says "off" from then on; what any other server is sent
 * does not change. The stand-in answers as a real llama.cpp with that template was measured to (2026-12-04).
 */
class ThinkingOffLevelTest {

    private static final ObjectMapper J = new ObjectMapper();
    /** The server's own words, as measured. */
    private static final String REFUSAL = "{\"error\":{\"code\":500,\"message\":\"\\n------------\\nWhile executing CallExpression at line 111, column 28 in source:\\n...!= 'off' -%}\\n"
            + "        {{- raise_exception('Conflicting thinking settings: enable_...\\n  ^\\nError: Jinja Exception: Conflicting thinking settings: enable_thinking=false with reasoning_effort=low.\",\"type\":\"server_error\"}}";

    private HttpServer server;
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    /** Whether the stand-in's template is the one with the level "off", on a server started with a level. */
    private volatile boolean hasOffLevel = true;

    @BeforeEach
    void start() throws Exception {
        DriveClient.forgetOffLevel();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            JsonNode req = J.readTree(ex.getRequestBody().readAllBytes());
            requests.add(req);
            JsonNode kw = req.path("chat_template_kwargs");
            boolean off = kw.path("enable_thinking").isBoolean() && !kw.path("enable_thinking").asBoolean();
            boolean refused = hasOffLevel && off && !"off".equals(kw.path("reasoning_effort").asText(""));
            byte[] b = (refused ? REFUSAL : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(refused ? 500 : 200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); DriveClient.forgetOffLevel(); }

    private DriveClient drive(String model) { return new DriveClient("http://127.0.0.1:" + server.getAddress().getPort(), model); }

    private static ArrayNode hi() {
        ArrayNode msgs = J.createArrayNode();
        msgs.addObject().put("role", "user").put("content", "hi");
        return msgs;
    }

    /** What each request said of thinking: its template settings as written, "-" for none. */
    private List<String> said() {
        List<String> out = new ArrayList<>();
        for (JsonNode r : requests) out.add(r.has("chat_template_kwargs") ? r.get("chat_template_kwargs").toString() : "-");
        return out;
    }

    @Test
    void aNoThinkingTurnIsRefusedOnceThenSaysOffFromThenOn() {
        DriveClient d = drive("m");
        assertEquals("ok", d.chatOps(hi(), J.createArrayNode(), 64, "none").path("content").asText(), "the turn is answered, by the request sent again");
        assertEquals(List.of("{\"enable_thinking\":false}", "{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}"), said(), "one refusal, then the level off");
        requests.clear();
        assertEquals("ok", d.chatOps(hi(), J.createArrayNode(), 64, "none").path("content").asText());
        assertEquals("ok", d.classify(hi(), 16), "a decision of the same drive knows it too");
        assertEquals(List.of("{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}", "{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}"), said(), "no refusal after the first");
    }

    @Test
    void aDecisionIsRefusedOnceThenSaysOff() {
        DriveClient d = drive("m");
        assertEquals("ok", d.classify(hi(), 16), "the decision is answered, where it came back empty before");
        assertEquals(List.of("{\"enable_thinking\":false}", "{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}"), said());
    }

    @Test
    void itIsLearntForADriveNotForItsNeighbourAndAgainByAnotherClientOfTheSameDrive() {
        assertEquals("ok", drive("m").classify(hi(), 16));
        requests.clear();
        assertEquals("ok", drive("m").classify(hi(), 16), "another client of the same address and model");
        assertEquals(List.of("{\"enable_thinking\":false,\"reasoning_effort\":\"off\"}"), said(), "known for the drive, in this process");
        requests.clear();
        assertEquals("ok", drive("other").classify(hi(), 16));
        assertEquals("{\"enable_thinking\":false}", said().get(0), "another model at the same address is asked as before, and learns for itself");
    }

    @Test
    void aTurnThatThinksAndEveryOtherServerAreSentWhatTheyWereSent() {
        hasOffLevel = false;
        DriveClient d = drive("m");
        d.chat(hi(), J.createArrayNode(), 64, "none");
        d.chatOps(hi(), J.createArrayNode(), 64, "none");
        d.classify(hi(), 16);
        assertEquals(List.of("-", "{\"enable_thinking\":false}", "{\"enable_thinking\":false}"), said(), "a server that does not refuse is never told a level");
        hasOffLevel = true;
        requests.clear();
        d.chat(hi(), J.createArrayNode(), 64, "none");
        assertEquals(List.of("-"), said(), "a turn that thinks says nothing of thinking, on such a template too");
    }

    @Test
    void onlyThatRefusalIsTakenForIt() {
        assertTrue(DriveClient.refusesThinkingOffAtThatLevel(500, REFUSAL));
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(400, REFUSAL), "the template's error is llama.cpp's 500");
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, "{\"error\":{\"message\":\"Conflicting thinking settings: enable_thinking=true with reasoning_effort=off.\"}}"), "the template's other conflict, a turn that thinks beside off, is not this one");
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, "{\"error\":{\"message\":\"failed to parse tool call arguments as JSON\"}}"));
        assertFalse(DriveClient.refusesThinkingOffAtThatLevel(500, null));
    }
}
