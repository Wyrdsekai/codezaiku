package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.FamiliarMain;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.codezaiku.mcp.McpKit.modern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1: revision 2026-07-28 beside the earlier ones, over stdio. A request that names the revision in its {@code _meta} is served by its
 * rules; a greeting, or a request that names none or an earlier one, as before, the greeting echoing the client's revision when it is
 * one served. Every tool has a title and the four hints, and a name of 64 characters at most of the characters the revision allows.
 */
class McpModernTest {

    static JsonNode answer(JsonNode req) { return McpServer.answer(req); }

    static int code(JsonNode env) { return env.path("error").path("code").asInt(0); }

    @Test
    void aRequestWhoseMetaIsNotWholeIsInvalidParams() {
        for (String broken : List.of("{}", "{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\"}",
                "{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\",\"" + Modern.CLIENT_CAPABILITIES + "\":\"none\"}",
                "{\"" + Modern.PROTOCOL + "\":7,\"" + Modern.CLIENT_CAPABILITIES + "\":{}}")) {
            ObjectNode req = legacy(1, "tools/list", null);
            try { ((ObjectNode) req.get("params")).set("_meta", J.readTree(broken)); } catch (Exception e) { throw new IllegalStateException(e); }
            JsonNode env = answer(req);
            if (broken.equals("{}")) {   // a _meta that names no revision is a request of the era before, as today
                assertFalse(env.has("error"), env.toString());
                assertFalse(env.path("result").has("resultType"), "served as before: " + env);
                continue;
            }
            assertEquals(-32602, code(env), broken + " -> " + env);
            assertFalse(env.has("result"));
        }
    }

    @Test
    void aRevisionNotServedIsAnsweredWithTheOnesThatAre() {
        ObjectNode req = modern(2, "tools/list", null, false);
        ((ObjectNode) req.path("params").path("_meta")).put(Modern.PROTOCOL, "2099-01-01");
        JsonNode env = answer(req);
        assertEquals(Modern.UNSUPPORTED_VERSION, code(env), env.toString());
        assertEquals(-32022, Modern.UNSUPPORTED_VERSION);
        assertEquals(J.valueToTree(Modern.SUPPORTED), env.path("error").path("data").path("supported"));
        assertEquals("2099-01-01", env.path("error").path("data").path("requested").asText());
        assertTrue(Modern.SUPPORTED.containsAll(List.of("2026-07-28", "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")));
    }

    /** The revision is looked at before the request's shape: a later revision may shape its _meta otherwise, and -32022 is what its client falls back on. */
    @Test
    void aRevisionNotServedIsSaidBeforeTheShapeOfItsMeta() {
        ObjectNode req = legacy(20, "tools/list", null);
        ((ObjectNode) req.get("params")).putObject("_meta").put(Modern.PROTOCOL, "2099-01-01").put("io.modelcontextprotocol/capabilities", "of a later shape");
        JsonNode env = answer(req);
        assertEquals(Modern.UNSUPPORTED_VERSION, code(env), env.toString());
        assertEquals(J.valueToTree(Modern.SUPPORTED), env.path("error").path("data").path("supported"));
    }

    @Test
    void pingAndAnyMethodTheRevisionDoesNotHaveAreMethodNotFound() {
        for (String m : List.of("ping", "notifications/initialized2", "resources/subscribe", "logging/setLevel", "prompts/list",
                "resources/directory/read", "tasks/list", "subscriptions/listen", "no/such")) {
            JsonNode env = answer(modern(3, m, null, true));
            assertEquals(-32601, code(env), m + " -> " + env);
        }
        // the same ping from a client of the era before is answered as it always was
        assertEquals("{}", answer(legacy(4, "ping", null)).path("result").toString());
    }

    @Test
    void discoverSaysWhatTheServerDoesAndHowLongToKeepIt() {
        JsonNode r = answer(modern(5, "server/discover", null, false)).path("result");
        assertEquals(J.valueToTree(Modern.SUPPORTED), r.path("supportedVersions"));
        assertEquals("2026-07-28", r.path("supportedVersions").path(0).asText());
        assertTrue(r.path("capabilities").path("tools").isObject(), r.toString());
        assertTrue(r.path("capabilities").path("resources").isObject(), "the skill's file is a resource: " + r);
        assertTrue(r.path("capabilities").path("extensions").path(Modern.TASKS).isObject(), r.toString());
        assertTrue(r.path("capabilities").path("extensions").path(Modern.SKILLS).isObject(), r.toString());
        assertEquals("complete", r.path("resultType").asText());
        assertTrue(r.path("ttlMs").isIntegralNumber() && r.path("ttlMs").asLong() >= 0, r.toString());
        assertEquals("public", r.path("cacheScope").asText());
        JsonNode info = r.path("_meta").path(Modern.SERVER_INFO);
        assertEquals("codezaiku", info.path("name").asText());
        assertEquals(FamiliarMain.VERSION, info.path("version").asText());
        assertFalse(r.path("instructions").asText().isBlank());
    }

    @Test
    void everyResultIsCompleteAndNamesTheServerAndTheListsSayHowLongToKeepThem() {
        JsonNode list = answer(modern(6, "tools/list", null, false)).path("result");
        assertEquals("complete", list.path("resultType").asText());
        assertEquals("public", list.path("cacheScope").asText());
        assertEquals(Modern.LIST_TTL_MS, list.path("ttlMs").asLong());
        assertEquals("codezaiku", list.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
        assertTrue(list.path("tools").size() >= 12, list.toString());
        // a tool this round does not change, called under the revision: its result as before, complete and named
        JsonNode shown = answer(modern(7, "tools/call", call("research_memory", J.createObjectNode()), false)).path("result");
        assertEquals("complete", shown.path("resultType").asText(), shown.toString());
        assertEquals("codezaiku", shown.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
        assertFalse(shown.path("isError").asBoolean(true), shown.toString());
        // the extension's acknowledgements too
        for (String m : List.of("skills/list", "resources/list", "resources/templates/list")) {
            JsonNode r = answer(modern(8, m, null, false)).path("result");
            assertEquals("complete", r.path("resultType").asText(), m);
            assertEquals("public", r.path("cacheScope").asText(), m);
            assertTrue(r.path("ttlMs").asLong(-1) >= 0, m);
            assertEquals("codezaiku", r.path("_meta").path(Modern.SERVER_INFO).path("name").asText(), m);
        }
    }

    @Test
    void aNotificationIsAnsweredWithNothingInEitherEra() {
        ObjectNode n = modern(0, "notifications/cancelled", J.createObjectNode().put("requestId", 3), false);
        n.remove("id");
        assertNull(answer(n));
        ObjectNode old = legacy(0, "notifications/initialized", null);
        old.remove("id");
        assertNull(answer(old));
    }

    @Test
    void aTaskMethodFromAClientThatDidNotDeclareTheExtensionIsAMissingCapability() {
        for (String m : List.of("tasks/get", "tasks/update", "tasks/cancel")) {
            JsonNode env = answer(modern(9, m, McpKit.taskParams("anything"), false));
            assertEquals(-32021, code(env), m + " -> " + env);
            assertTrue(env.path("error").path("data").path("requiredCapabilities").path("extensions").path(Modern.TASKS).isObject(), env.toString());
        }
        // declared on another request is not declared on this one: every request says it again
        answer(modern(10, "server/discover", null, true));
        assertEquals(-32021, code(answer(modern(11, "tasks/get", McpKit.taskParams("x"), false))));
    }

    @Test
    void anUnknownToolIsInvalidParamsUnderTheRevision() {
        JsonNode env = answer(modern(12, "tools/call", call("no_such_tool", J.createObjectNode()), false));
        assertEquals(-32602, code(env), env.toString());
    }

    @Test
    void theGreetingEchoesTheClientsRevisionWhenItIsOneServed() {
        for (String v : List.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")) {
            JsonNode r = answer(legacy(13, "initialize", J.createObjectNode().put("protocolVersion", v))).path("result");
            assertEquals(v, r.path("protocolVersion").asText());
            assertEquals("{\"tools\":{}}", r.path("capabilities").toString(), "the greeting's capabilities as before");
            assertFalse(r.has("resultType"));
        }
        for (String v : List.of("2026-07-28", "2099-01-01", "")) {
            JsonNode r = answer(legacy(14, "initialize", J.createObjectNode().put("protocolVersion", v))).path("result");
            assertEquals("2024-11-05", r.path("protocolVersion").asText(), v);
        }
        assertEquals("2024-11-05", answer(legacy(15, "initialize", null)).path("result").path("protocolVersion").asText());
        // a request that names an earlier revision in its _meta is of that era
        ObjectNode named = modern(16, "tools/list", null, false);
        ((ObjectNode) named.path("params").path("_meta")).put(Modern.PROTOCOL, "2025-06-18");
        JsonNode r = answer(named).path("result");
        assertFalse(r.has("resultType"), "served as before: " + r);
        assertTrue(r.path("tools").size() >= 12);
    }

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    @Test
    void everyToolHasANameOf64AllowedCharactersATitleAndTheFourHints() {
        List<JsonNode> both = new ArrayList<>();
        answer(modern(17, "tools/list", null, false)).path("result").path("tools").forEach(both::add);
        answer(legacy(18, "tools/list", null)).path("result").path("tools").forEach(both::add);
        Set<String> names = new HashSet<>();
        for (JsonNode t : both) {
            String name = t.path("name").asText();
            names.add(name);
            assertTrue(NAME.matcher(name).matches(), "a name of 1 to 64 of A-Z a-z 0-9 _ - .: " + name);
            assertFalse(t.path("title").asText().isBlank(), name + " has a title");
            JsonNode a = t.path("annotations");
            for (String hint : List.of("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint"))
                assertTrue(a.path(hint).isBoolean(), name + " says " + hint + ": " + a);
            assertEquals(t.path("title").asText(), a.path("title").asText());
            assertEquals("object", t.path("inputSchema").path("type").asText(), name);
        }
        assertEquals(McpServer.KINDS.keySet(), names, "every tool has its kind, and every kind is a tool's");
        // true of what each does: review and ask read; code writes in the project; fix acts on a machine
        for (String reads : List.of("review", "ask", "job_status", "show_conventions", "research_memory", "investigate", "secure", "research")) {
            assertTrue(McpServer.KINDS.get(reads).readOnly(), reads);
            assertFalse(McpServer.KINDS.get(reads).destructive(), reads);
        }
        for (String writes : List.of("code", "fix", "explore_and_fix")) {
            assertFalse(McpServer.KINDS.get(writes).readOnly(), writes);
            assertTrue(McpServer.KINDS.get(writes).destructive(), writes);
            assertFalse(McpServer.KINDS.get(writes).idempotent(), writes);
        }
        for (String sends : List.of("code", "fix", "explore_and_fix", "review", "ask", "research", "investigate", "secure"))
            assertTrue(McpServer.KINDS.get(sends).openWorld(), sends + " sends what it reads to a model server, which may be a hosted API");
        for (String local : List.of("research_memory", "record_convention", "show_conventions", "job_status"))
            assertFalse(McpServer.KINDS.get(local).openWorld(), local + " reads or writes on this machine only");
        assertTrue(McpServer.KINDS.get("research").openWorld(), "research reads the web");
    }

    @Test
    void theLegacyServerAnswersTheSameCallWithoutTheRevisionsFields() {
        JsonNode env = answer(legacy(19, "tools/call", call("research_memory", J.createObjectNode())));
        assertNotNull(env.get("result"));
        assertFalse(env.path("result").has("resultType"));
        assertFalse(env.path("result").has("_meta"));
    }
}
