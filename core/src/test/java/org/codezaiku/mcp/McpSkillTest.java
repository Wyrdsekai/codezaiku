package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.codezaiku.mcp.McpKit.J;
import static org.codezaiku.mcp.McpKit.modern;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M4: the skill handed over by the server, under revision 2026-07-28 (the skills extension): listed and got with its frontmatter, its
 * one file's digest and size, and read by its address; the copy among the program's files is the plugin's, byte for byte; a setting
 * turns it off.
 */
class McpSkillTest {

    @TempDir Path tmp;

    static final Path PLUGIN_SKILL = Path.of("..").toAbsolutePath().normalize().resolve("plugins/codezaiku/skills/codezaiku/SKILL.md");

    static JsonNode result(String method, String params) throws Exception {
        JsonNode env = McpServer.answer(modern(1, method, (ObjectNode) J.readTree(params), false));
        assertFalse(env.has("error"), method + " -> " + env);
        return env.path("result");
    }

    static String sha256(byte[] b) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void theCopyAmongTheProgramsFilesIsThePluginsByteForByte() throws Exception {
        assertArrayEquals(Files.readAllBytes(PLUGIN_SKILL), ServedSkill.bytes(), "the program serves the plugin's skill as it is: copy "
                + PLUGIN_SKILL + " to core/src/main/resources" + ServedSkill.RESOURCE);
    }

    @Test
    void theSkillIsListedWithItsFrontmatterDigestAndSize() throws Exception {
        byte[] file = Files.readAllBytes(PLUGIN_SKILL);
        JsonNode list = result("skills/list", "{}");
        assertEquals("complete", list.path("resultType").asText());
        assertEquals("public", list.path("cacheScope").asText());
        assertEquals(ServedSkill.TTL_MS, list.path("ttlMs").asLong());
        assertEquals("codezaiku", list.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
        assertFalse(list.has("nextCursor"), "one page");
        assertEquals(1, list.path("skills").size());
        JsonNode skill = list.path("skills").path(0);
        assertEquals("skill://codezaiku/SKILL.md", skill.path("uri").asText());
        JsonNode fm = skill.path("frontmatter");
        assertEquals("codezaiku", fm.path("name").asText());
        assertEquals(List.of("codezaiku", "SKILL.md"), List.of(skill.path("uri").asText().substring("skill://".length()).split("/")),
                "the skill's path ends with its name");
        String text = new String(file, StandardCharsets.UTF_8);
        for (var it = fm.fields(); it.hasNext(); ) {
            var e = it.next();
            assertTrue(text.contains("\n" + e.getKey() + ": " + e.getValue().asText() + "\n"), "the frontmatter as the file says it: " + e.getKey());
        }
        assertTrue(fm.path("description").asText().length() > 50);
        JsonNode files = skill.path("resources");
        assertTrue(files.isArray() && files.size() == 1, "every file, once: " + files);
        assertEquals(skill.path("uri").asText(), files.path(0).path("uri").asText());
        assertEquals(sha256(file), files.path(0).path("digest").asText());
        assertEquals(file.length, files.path(0).path("size").asInt());
        assertTrue(files.path(0).path("digest").asText().matches("sha256:[0-9a-f]{64}"));
        // skills/get gives the same skill, by its address
        JsonNode got = result("skills/get", "{\"uri\":\"skill://codezaiku/SKILL.md\"}");
        assertEquals(skill, got.path("skill"));
        assertEquals("complete", got.path("resultType").asText());
        assertEquals("public", got.path("cacheScope").asText());
    }

    @Test
    void theSkillIsReadByItsAddressAndItsBytesAreTheDigests() throws Exception {
        JsonNode read = result("resources/read", "{\"uri\":\"skill://codezaiku/SKILL.md\"}");
        assertEquals("complete", read.path("resultType").asText());
        assertEquals("public", read.path("cacheScope").asText());
        assertTrue(read.path("ttlMs").asLong(-1) >= 0);
        JsonNode c = read.path("contents").path(0);
        assertEquals("skill://codezaiku/SKILL.md", c.path("uri").asText());
        assertEquals("text/markdown", c.path("mimeType").asText());
        byte[] got = c.path("text").asText().getBytes(StandardCharsets.UTF_8);
        JsonNode entry = result("skills/list", "{}").path("skills").path(0).path("resources").path(0);
        assertEquals(entry.path("digest").asText(), sha256(got), "what is read verifies against the listing");
        assertEquals(entry.path("size").asInt(), got.length);
        // the resources are that file and nothing else
        JsonNode res = result("resources/list", "{}");
        assertEquals(1, res.path("resources").size());
        assertEquals("skill://codezaiku/SKILL.md", res.path("resources").path(0).path("uri").asText());
        assertEquals(got.length, res.path("resources").path(0).path("size").asInt());
        assertEquals(0, result("resources/templates/list", "{}").path("resourceTemplates").size());
        // an address that is not served, and a cursor this server never gave: invalid params
        for (String[] bad : new String[][]{{"skills/get", "{\"uri\":\"skill://codezaiku/other.md\"}"}, {"resources/read", "{\"uri\":\"file:///etc/passwd\"}"},
                {"resources/read", "{\"uri\":\"skill://codezaiku/../codezaiku/SKILL.md\"}"}, {"skills/get", "{}"}, {"skills/list", "{\"cursor\":\"2\"}"},
                {"resources/list", "{\"cursor\":\"x\"}"}}) {
            JsonNode env = McpServer.answer(modern(2, bad[0], (ObjectNode) J.readTree(bad[1]), false));
            assertEquals(-32602, env.path("error").path("code").asInt(), bad[0] + " " + bad[1] + " -> " + env);
        }
    }

    @Test
    void theSettingTurnsTheSkillOff() throws Exception {
        String was = McpKit.homeAt(tmp.resolve("home"));
        try {
            Config.set(ServedSkill.SETTING, "off");
            JsonNode d = result("server/discover", "{}");
            assertFalse(d.path("capabilities").path("extensions").has(Modern.SKILLS), d.toString());
            assertFalse(d.path("capabilities").has("resources"), d.toString());
            assertTrue(d.path("capabilities").path("extensions").has(Modern.TASKS));
            for (String m : List.of("skills/list", "skills/get", "resources/read", "resources/list", "resources/templates/list"))
                assertEquals(-32601, McpServer.answer(modern(3, m, null, false)).path("error").path("code").asInt(), m);
            Config.unset(ServedSkill.SETTING);
            JsonNode on = result("server/discover", "{}");
            assertTrue(on.path("capabilities").path("extensions").has(Modern.SKILLS));
            assertTrue(on.path("capabilities").path("resources").isObject());
        } finally { McpKit.homeBack(was); }
    }
}
