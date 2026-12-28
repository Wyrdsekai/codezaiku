package org.codezaiku.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Structured message-transcript persistence beside {@code .md} and {@code .log.jsonl}.
 *
 * <p>Pins the compatibility boundary with pre-0.4.0 sessions (missing file returns empty), atomic
 * save/load with checkpoints and tool messages, cleanup on {@link ChatSession#discard()}, and
 * resilience to blank or corrupt lines.
 */
class ChatSessionMessagesTest {

    private static final String REAL_HOME = System.getProperty("user.home");
    private static final ObjectMapper JSON = new ObjectMapper();

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", REAL_HOME);
    }

    private ChatSession session(Path root, String prompt) {
        System.setProperty("user.home", root.toString());
        return ChatSession.start(root, prompt);
    }

    private ObjectNode msg(String role, String content) {
        ObjectNode o = JSON.createObjectNode();
        o.put("role", role);
        o.put("content", content);
        return o;
    }

    @Test
    void missingMessagesFileReturnsEmptySoLegacySessionsResumeCleanly(@TempDir Path root) {
        ChatSession s = session(root, "legacy session");
        s.decided("keep markdown format");
        s.turnDone();
        s.save();
        s.log("user", "hello");

        assertThat(Files.exists(s.stateFile())).isTrue();
        assertThat(Files.exists(s.transcriptFile())).isTrue();
        assertThat(Files.exists(s.messagesFile())).isFalse();
        assertThat(s.loadMessages()).isEmpty();
    }

    @Test
    void saveAndLoadRoundTripHistoryWithToolCallsAndWithoutCheckpoint(@TempDir Path root) throws Exception {
        ChatSession s = session(root, "fix retry bug");
        ArrayNode history = JSON.createArrayNode();
        history.add(msg("user", "check Client.java"));

        ObjectNode assistantCall = JSON.createObjectNode();
        assistantCall.put("role", "assistant");
        assistantCall.putNull("content");
        ArrayNode calls = assistantCall.putArray("tool_calls");
        ObjectNode call = calls.addObject();
        call.put("id", "call_1");
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", "read_file");
        fn.put("arguments", "{\"path\":\"Client.java\"}");
        history.add(assistantCall);

        ObjectNode toolResult = JSON.createObjectNode();
        toolResult.put("role", "tool");
        toolResult.put("tool_call_id", "call_1");
        toolResult.put("content", "class Client {}");
        history.add(toolResult);
        history.add(msg("assistant", "Client.java is empty.\nWant me to implement it?"));

        s.saveMessages(history, null);

        assertThat(Files.isRegularFile(s.messagesFile())).isTrue();
        // No meta line when checkpoint is absent.
        assertThat(Files.readAllLines(s.messagesFile(), StandardCharsets.UTF_8)).hasSize(4);

        ChatSession.SavedMessages loaded = s.loadMessages().orElseThrow();
        assertThat(loaded.checkpoint()).isNull();
        assertThat(loaded.history()).isEqualTo(history);
    }

    @Test
    void saveAndLoadRoundTripCheckpointAndOverwriteAtomically(@TempDir Path root) throws Exception {
        ChatSession s = session(root, "long multi-turn session");
        ArrayNode turn1 = JSON.createArrayNode();
        turn1.add(msg("user", "first"));
        turn1.add(msg("assistant", "reply 1"));
        s.saveMessages(turn1, "Earlier turns summary:\n- explored parser\n- agreed on 3 retries");

        ChatSession.SavedMessages loaded1 = s.loadMessages().orElseThrow();
        assertThat(loaded1.checkpoint())
                .isEqualTo("Earlier turns summary:\n- explored parser\n- agreed on 3 retries");
        assertThat(loaded1.history()).isEqualTo(turn1);

        // Saving again replaces the previous transcript and leaves no stray .tmp files behind.
        ArrayNode turn2 = JSON.createArrayNode();
        turn2.add(msg("user", "second"));
        s.saveMessages(turn2, "Updated checkpoint");

        ChatSession.SavedMessages loaded2 = s.loadMessages().orElseThrow();
        assertThat(loaded2.checkpoint()).isEqualTo("Updated checkpoint");
        assertThat(loaded2.history()).isEqualTo(turn2);

        try (var entries = Files.list(s.messagesFile().getParent())) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }

    @Test
    void blankCheckpointIsOmittedAndLoadsAsNull(@TempDir Path root) throws Exception {
        ChatSession s = session(root, "blank checkpoint");
        ArrayNode history = JSON.createArrayNode();
        history.add(msg("user", "ping"));
        s.saveMessages(history, "   \n  ");

        assertThat(Files.readAllLines(s.messagesFile(), StandardCharsets.UTF_8)).hasSize(1);
        ChatSession.SavedMessages loaded = s.loadMessages().orElseThrow();
        assertThat(loaded.checkpoint()).isNull();
        assertThat(loaded.history()).isEqualTo(history);
    }

    @Test
    void discardRemovesMessagesFileBesideStateAndTranscript(@TempDir Path root) {
        ChatSession s = session(root, "aborted session");
        ArrayNode history = JSON.createArrayNode();
        history.add(msg("user", "hello"));

        s.save();
        s.log("user", "hello");
        s.saveMessages(history, "cp");
        assertThat(Files.exists(s.stateFile())).isTrue();
        assertThat(Files.exists(s.transcriptFile())).isTrue();
        assertThat(Files.exists(s.messagesFile())).isTrue();

        s.discard();
        assertThat(Files.exists(s.stateFile())).isFalse();
        assertThat(Files.exists(s.transcriptFile())).isFalse();
        assertThat(Files.exists(s.messagesFile())).isFalse();
    }

    @Test
    void corruptBlankAndMalformedLinesAreSkippedOnLoad(@TempDir Path root) throws Exception {
        ChatSession s = session(root, "corrupt lines");
        Files.createDirectories(s.messagesFile().getParent());
        String raw = String.join("\n",
                "",
                "   ",
                "{truncated json",
                "{\"type\":\"meta\",\"checkpoint\":\"kept summary\"}",
                "{\"type\":\"msg\",\"message\":{\"role\":\"user\",\"content\":\"first\"}}",
                "not json at all",
                "{\"type\":\"msg\",\"message\":\"not-an-object\"}",
                "{\"type\":\"msg\"}",
                "{\"type\":\"unknown\",\"foo\":1}",
                "42",
                "{\"type\":\"msg\",\"message\":{\"role\":\"assistant\",\"content\":\"second\"}}",
                "");
        Files.writeString(s.messagesFile(), raw, StandardCharsets.UTF_8);

        ChatSession.SavedMessages loaded = s.loadMessages().orElseThrow();
        assertThat(loaded.checkpoint()).isEqualTo("kept summary");
        assertThat(loaded.history()).hasSize(2);
        assertThat(loaded.history().get(0).path("role").asText()).isEqualTo("user");
        assertThat(loaded.history().get(0).path("content").asText()).isEqualTo("first");
        assertThat(loaded.history().get(1).path("role").asText()).isEqualTo("assistant");
        assertThat(loaded.history().get(1).path("content").asText()).isEqualTo("second");
    }

    @Test
    void saveMessagesHandlesNullHistoryGracefully(@TempDir Path root) {
        ChatSession s = session(root, "empty history");
        s.saveMessages(null, "checkpoint only");

        ChatSession.SavedMessages loaded = s.loadMessages().orElseThrow();
        assertThat(loaded.checkpoint()).isEqualTo("checkpoint only");
        assertThat(loaded.history()).isEmpty();
    }

    @Test
    void saveMessagesSurvivesAnUnwritableDestinationAndCleansUpTempFile(@TempDir Path root) throws Exception {
        ChatSession s = session(root, "blocked-messages");
        // Place a non-empty directory at messagesFile() so Files.move fails even when CODEZAIKU_CHAT_DIR is set.
        Files.createDirectories(s.messagesFile().resolve("blocker"));
        ArrayNode history = JSON.createArrayNode();
        history.add(msg("user", "hi"));

        // Must not throw and must remove its temporary sibling file after the failed move.
        s.saveMessages(history, "cp");
        assertThat(s.loadMessages()).isEmpty();
        try (var entries = Files.list(s.messagesFile().getParent())) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }
}
