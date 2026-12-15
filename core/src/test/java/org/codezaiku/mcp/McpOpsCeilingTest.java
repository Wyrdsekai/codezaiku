package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.ops.OpsAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.call;
import static org.codezaiku.mcp.McpKit.legacy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 13: the ops tools over MCP. The caller's ceiling can only lower the level this machine's owner set, the tools' description says
 * so, and a word that is none of the five levels is refused with the five named, before anything runs (it meant guarded, a level that
 * acts). Only refused calls are made here: an accepted one would sense the machine.
 */
class McpOpsCeilingTest {

    @TempDir Path tmp;
    String was;

    @BeforeEach void ownHome() throws Exception { was = McpKit.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { McpKit.homeBack(was); }

    static JsonNode tool(String name) {
        for (JsonNode t : McpServer.answer(legacy(1, "tools/list", null)).path("result").path("tools")) if (t.path("name").asText().equals(name)) return t;
        throw new AssertionError("no tool " + name);
    }

    @Test void theDescriptionSaysTheCallerCanOnlyLowerTheOwnersLevel() {
        for (String name : new String[]{"fix", "explore_and_fix"}) {
            String said = tool(name).path("inputSchema").path("properties").path("ceiling").path("description").asText();
            assertEquals(McpServer.CEILING_ARGUMENT, said, name);
            assertTrue(said.contains("It can only lower the level this machine's owner set") && said.contains("never raise it")
                    && said.contains("Any other word is refused"), said);
        }
    }

    @Test void aCeilingThatIsNoLevelIsRefusedBeforeAnythingRuns() {
        String why = "ceiling 'gaurded' is not a level: give one of observe, localize, propose, guarded, unattended.";
        JsonNode fix = McpServer.answer(legacy(2, "tools/call", call("fix", J.createObjectNode().put("scope", "compose:a-stack-of-the-test")
                .put("ceiling", "gaurded").put("drive", "http://127.0.0.1:9")))).path("result");
        assertTrue(fix.path("isError").asBoolean(false), fix.toString());
        assertEquals(why, fix.path("content").path(0).path("text").asText(), fix.toString());
        JsonNode explore = McpServer.answer(legacy(3, "tools/call", call("explore_and_fix", J.createObjectNode().put("target", "local")
                .put("ceiling", "gaurded").put("drive", "http://127.0.0.1:9")))).path("result");
        assertTrue(explore.path("isError").asBoolean(false), explore.toString());
        assertEquals(why, explore.path("content").path(0).path("text").asText(), explore.toString());
        assertEquals(why, OpsAuthority.refusal("gaurded"));
    }
}
