package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CodeZaiku's one line for the person, through an assistant over MCP: one more text item after a finished tool's own, labelled as
 * CodeZaiku's note for the person, on the first such answer of a day only; the tool's own items and structuredContent the same bytes
 * as without it; nothing on an answer that is no end (a task handed back, a job submitted or running), which spends nothing of the day.
 * The line here is a newer version this install does not take by itself (check), known from the day's ask; the home is the test's.
 */
class McpNoteTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path home;
    final String realHome = System.getProperty("user.home");

    @BeforeEach void checkModeWithANewerReleaseKnown() throws Exception {
        System.setProperty("user.home", home.toString());
        Path cz = Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(cz.resolve("config"), "update = check\n");
        Path latest = cz.resolve("codezaiku-latest.txt");
        Files.writeString(latest, "9.9.9");
        Files.setLastModifiedTime(latest, FileTime.from(Instant.now()));
        Config.invalidate();
    }

    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    static JsonNode call(String json) throws Exception { return McpServer.answer(M.readTree(json)); }

    static final String CALL = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"show_conventions\",\"arguments\":{\"project\":\"%s\"}}}";

    @Test
    void theFirstFinishedAnswerOfTheDayCarriesTheLineAfterItsOwnAndTheNextDoesNot() throws Exception {
        String req = String.format(CALL, home.toString().replace("\\", "\\\\"));
        // the same answer with no line to say, for its bytes: the setting off says nothing and asks nothing
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "update = off\n");
        Config.invalidate();
        JsonNode without = call(req);
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "update = check\n");
        Config.invalidate();

        JsonNode with = call(req);
        JsonNode content = with.path("result").path("content");
        assertEquals(2, content.size(), with.toString());
        assertEquals(M.writeValueAsString(without.path("result").path("content").get(0)), M.writeValueAsString(content.get(0)), "the tool's own item, byte for byte");
        String note = content.get(1).path("text").asText();
        assertEquals("text", content.get(1).path("type").asText());
        assertTrue(note.startsWith(McpServer.NOTE_LABEL + "CodeZaiku 9.9.9 is available (this is "), note);
        ObjectNode back = with.deepCopy();
        ((ArrayNode) back.path("result").path("content")).remove(1);
        assertEquals(M.writeValueAsString(without), M.writeValueAsString(back), "nothing else of the answer changed");

        assertEquals(M.writeValueAsString(without), M.writeValueAsString(call(req)), "the second answer of the day is as it always was");
    }

    @Test
    void structuredContentAndTheOwnItemAreTheSameBytesAndAnAnswerThatIsNoEndSpendsNothing() throws Exception {
        String doc = "{\"status\":\"completed\",\"summary\":\"done \\u00e9\",\"files\":[\"a.txt\"],\"turns\":3}";
        String finished = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":" + M.writeValueAsString(doc) + "}],\"structuredContent\":" + doc + ",\"isError\":false}}";
        JsonNode req = M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{}}");

        // no end yet: a job submitted, one running, a task handed back; an error, after which the assistant calls again; a method that is no tool's call
        for (String notYet : new String[]{
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"job ab12 submitted (running). Poll it\"}],\"structuredContent\":{\"jobId\":\"ab12\",\"state\":\"running\"},\"isError\":false}}",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"status: running (3s elapsed)\"}],\"isError\":false}}",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"taskId\":\"t\",\"status\":\"working\",\"resultType\":\"task\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"missing required argument: project\"}],\"isError\":true}}"}) {
            ObjectNode env = (ObjectNode) M.readTree(notYet);
            assertEquals(notYet, M.writeValueAsString(McpServer.withNote(req, env)));
        }
        String asWritten = M.writeValueAsString(M.readTree(finished));   // the answer as the server writes it, before any line
        assertEquals(asWritten, M.writeValueAsString(McpServer.withNote(M.readTree("{\"method\":\"tools/list\"}"), (ObjectNode) M.readTree(finished))));

        // the first finished answer: the day's line, after the tool's own; structuredContent and the first item as they were
        JsonNode with = McpServer.withNote(req, (ObjectNode) M.readTree(finished));
        JsonNode before = M.readTree(finished);
        assertEquals(M.writeValueAsString(before.path("result").path("structuredContent")), M.writeValueAsString(with.path("result").path("structuredContent")));
        assertEquals(M.writeValueAsString(before.path("result").path("content").get(0)), M.writeValueAsString(with.path("result").path("content").get(0)));
        assertEquals(2, with.path("result").path("content").size());
        assertEquals(asWritten, M.writeValueAsString(McpServer.withNote(req, (ObjectNode) M.readTree(finished))), "once a day");
    }

    @Test
    void aTaskThatCompletedCarriesItInItsResult() throws Exception {
        String task = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"taskId\":\"t\",\"status\":\"completed\",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"{}\"}],\"structuredContent\":{},\"isError\":false,\"resultType\":\"complete\"},\"resultType\":\"complete\"}}";
        JsonNode with = McpServer.withNote(M.readTree("{\"method\":\"tasks/get\"}"), (ObjectNode) M.readTree(task));
        JsonNode content = with.path("result").path("result").path("content");
        assertEquals(2, content.size(), with.toString());
        assertTrue(content.get(1).path("text").asText().startsWith(McpServer.NOTE_LABEL));
    }
}
