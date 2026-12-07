package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a client of an earlier revision gets, to the byte, as the server answered before revision 2026-07-28 was served beside it
 * (captured on 93579809): its greeting, ping, the list of tools, a call of each tool that needs no model, a notification, an unknown
 * method and an unknown tool. The one difference allowed since: the greeting echoes the client's own revision when it is one served,
 * and the list's tools carry what was added to them (a title, the annotations, the arguments of the option table, the ask tool), each
 * taken away below before the list is compared.
 */
class McpLegacyPinTest {

    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
    }
    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    /** The requests of the pin, in order: each a JSON-RPC line as a client of 2024-11-05 sends it. PROJECT stands for a folder of the test's. */
    static final List<String> REQUESTS = List.of(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"pin\",\"version\":\"1\"}}}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"research_memory\",\"arguments\":{}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"research_memory\",\"arguments\":{\"query\":\"how to add two numbers\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"record_convention\",\"arguments\":{\"project\":\"PROJECT\",\"convention\":\"use snake_case\",\"kind\":\"correct\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"show_conventions\",\"arguments\":{\"project\":\"PROJECT\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":{\"name\":\"job_status\",\"arguments\":{}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"job_status\",\"arguments\":{\"jobId\":\"code-999\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"code\",\"arguments\":{\"goal\":\"x\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"no_such_tool\",\"arguments\":{}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"no/such/method\",\"params\":{}}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":9}}");

    /** Each request's answer as this tree gives it: the line written, or "" for none; the test's folder written as PROJECT. */
    List<String> answers() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("proj"));
        List<String> out = new ArrayList<>();
        for (String r : REQUESTS) {
            ObjectNode env = McpServer.answer(M.readTree(r.replace("PROJECT", project.toString())));   // through the router, as stdio is
            // the program's own version reads as <release>: a release changes it, and no pin may move for that
            out.add(env == null ? "" : M.writeValueAsString(env).replace(project.toString(), "PROJECT")
                    .replace("\"version\":\"" + FamiliarMain.VERSION + "\"", "\"version\":\"<release>\""));
        }
        return out;
    }

    /** The list of tools as it was: what was added to each since taken away (a title, annotations, arguments, the ask tool). */
    static JsonNode asItWas(JsonNode env, JsonNode pinned) {
        ObjectNode e = env.deepCopy();
        ArrayNode tools = (ArrayNode) e.path("result").path("tools");
        Map<String, JsonNode> was = new LinkedHashMap<>();
        for (JsonNode t : pinned.path("result").path("tools")) was.put(t.path("name").asText(), t);
        for (Iterator<JsonNode> it = tools.iterator(); it.hasNext(); ) {
            ObjectNode t = (ObjectNode) it.next();
            JsonNode old = was.get(t.path("name").asText());
            if (old == null) { it.remove(); continue; }   // a tool added since
            t.remove("title");
            t.remove("annotations");
            ObjectNode props = (ObjectNode) t.path("inputSchema").path("properties");
            for (Iterator<String> names = props.fieldNames(); names.hasNext(); ) if (!old.path("inputSchema").path("properties").has(names.next())) names.remove();
        }
        return e;
    }

    @Test void anEarlierClientIsAnsweredAsBefore() throws Exception {
        List<String> now = answers();
        Path pinFile = Path.of("src/test/resources/org/codezaiku/mcp/legacy-pin.json");
        if ("1".equals(System.getenv("CODEZAIKU_PIN_CAPTURE"))) {   // run once on the tree before the change, with CODEZAIKU_PIN_CAPTURE=1
            Files.writeString(pinFile, M.writerWithDefaultPrettyPrinter().writeValueAsString(now) + "\n");
            return;
        }
        List<String> pinned;
        try (InputStream in = McpLegacyPinTest.class.getResourceAsStream("legacy-pin.json")) {
            assertNotNull(in, "the pin");
            pinned = M.readValue(new String(in.readAllBytes(), StandardCharsets.UTF_8), M.getTypeFactory().constructCollectionType(List.class, String.class));
        }
        assertEquals(pinned.size(), now.size());
        for (int i = 0; i < pinned.size(); i++) {
            String req = REQUESTS.get(i), was = pinned.get(i), is = now.get(i);
            if (req.contains("\"tools/list\"")) {
                assertEquals(was, M.writeValueAsString(asItWas(M.readTree(is), M.readTree(was))), "the list, but for what was added: " + req);
            } else {
                assertEquals(was, is, req);
            }
        }
    }
}
