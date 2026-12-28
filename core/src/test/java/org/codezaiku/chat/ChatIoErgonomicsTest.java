// oss-scan: synthetic-credentials
package org.codezaiku.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicReference;

import org.jline.terminal.impl.DumbTerminal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Terminal ergonomics on {@link ChatIo}: multiline collection (backslash continuation, fenced
 * {@code """} blocks, bracketed paste, {@code Alt+Enter}/{@code Ctrl+J}), context-aware tab
 * completion, dimmed live tool output, and non-echoing / non-recorded secret prompts.
 */
class ChatIoErgonomicsTest {

    private static final String REAL_HOME = System.getProperty("user.home");

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", REAL_HOME);
    }

    private ChatIo.Jline jlineWithInput(Path home, String input, ByteArrayOutputStream out) throws Exception {
        System.setProperty("user.home", home.toString());
        var in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        var term = new DumbTerminal("test", "xterm-256color", in, out, StandardCharsets.UTF_8);
        return new ChatIo.Jline(term);
    }

    @Test
    void collectMultilineHandlesBackslashContinuation() {
        Queue<String> more = new ArrayDeque<>(List.of("second line\\", "third line"));
        String result = ChatIo.Jline.collectMultiline("first line\\", more::poll);
        assertThat(result).isEqualTo("first line\nsecond line\nthird line");
    }

    @Test
    void collectMultilineHandlesFencedBlocksWithBlankLinesAndPreservedBackslashes() {
        Queue<String> more = new ArrayDeque<>(List.of("curl \\", "", "  https://example.com", "\"\"\""));
        String result = ChatIo.Jline.collectMultiline("\"\"\"", more::poll);
        assertThat(result).isEqualTo("curl \\\n\n  https://example.com");
    }

    @Test
    void collectMultilineHandlesAlreadyClosedPastedFence() {
        String pasted = "\"\"\"\nline one\nline two\n\"\"\"";
        String result = ChatIo.Jline.collectMultiline(pasted, () -> {
            throw new AssertionError("already-closed fence must not prompt for more lines");
        });
        assertThat(result).isEqualTo("line one\nline two");
    }

    @Test
    void collectMultilineHandlesInlineOpenAndCloseText() {
        Queue<String> more = new ArrayDeque<>(List.of("line two\"\"\""));
        String result = ChatIo.Jline.collectMultiline("\"\"\"line one", more::poll);
        assertThat(result).isEqualTo("line one\nline two");
    }

    @Test
    void collectMultilineNormalizesCrlfAndPreservesPastedDocstringsFollowedByCode() {
        String crlfFence = "\"\"\"\r\nline one\r\nline two\r\n\"\"\"";
        assertThat(ChatIo.Jline.collectMultiline(crlfFence, () -> {
            throw new AssertionError("closed CRLF fence must not prompt for more lines");
        })).isEqualTo("line one\nline two");

        String pythonDocstring = "\"\"\"\r\nModule docstring.\r\n\"\"\"\r\ndef foo():\r\n    return 1";
        assertThat(ChatIo.Jline.collectMultiline(pythonDocstring, () -> {
            throw new AssertionError("pasted docstring followed by code must not be treated as an unclosed fence");
        })).isEqualTo("\"\"\"\nModule docstring.\n\"\"\"\ndef foo():\n    return 1");

        String singleLineDocstring = "\"\"\"Summary.\"\"\"\nclass A {}";
        assertThat(ChatIo.Jline.collectMultiline(singleLineDocstring, () -> {
            throw new AssertionError("single-line docstring followed by code must not prompt");
        })).isEqualTo(singleLineDocstring);
    }

    @Test
    void bracketedPastePreservesNewlinesBangAndBackslash(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        String input = "\u001b[200~error! path\\to\\file\rsecond line\u001b[201~\r";
        try (ChatIo.Jline io = jlineWithInput(home, input, out)) {
            assertThat(io.readMessage("ask > ")).isEqualTo("error! path\\to\\file\nsecond line");
        }
    }

    @Test
    void altEnterAndCtrlJInsertNewlineInReadMessageAndAcceptInReadLine(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        String input = "a\u001b\rb\nc\ry\n";
        try (ChatIo.Jline io = jlineWithInput(home, input, out)) {
            assertThat(io.readMessage("ask > ")).isEqualTo("a\nb\nc");
            // Single-line consent prompts still treat Ctrl+J as accept-line rather than inserting a newline.
            assertThat(io.readLine("[y]es/[n]o > ")).isEqualTo("y");
        }
    }

    @Test
    void shiftEnterSequencesInsertNewlineInReadMessage(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        String input = "one\u001b[13;2utwo\u001b[27;2;13~three\r";
        try (ChatIo.Jline io = jlineWithInput(home, input, out)) {
            assertThat(io.readMessage("ask > ")).isEqualTo("one\ntwo\nthree");
        }
    }

    @Test
    void readMessageSupportsBackslashAndFencedBlocksThroughJline(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        String input = "first \\\rsecond\r\"\"\"\rfenced 1\rfenced 2\r\"\"\"\r";
        try (ChatIo.Jline io = jlineWithInput(home, input, out)) {
            assertThat(io.readMessage("ask > ")).isEqualTo("first \nsecond");
            assertThat(io.readMessage("ask > ")).isEqualTo("fenced 1\nfenced 2");
        }
    }

    @Test
    void completerCompletesInReadMessageAndOmitsTrailingSpaceForDirectories(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        var seenContext = new AtomicReference<String>();
        String input = "/mo\t\rexplain @sr\t\ry\t\r";
        try (ChatIo.Jline io = jlineWithInput(home, input, out)) {
            io.completer((before, word) -> {
                seenContext.set(before + "|" + word);
                if (word.startsWith("/mo")) return List.of("/model");
                if (word.startsWith("@sr")) return List.of("@src/");
                return List.of("/help");
            });
            assertThat(io.readMessage("ask > ")).isEqualTo("/model ");
            assertThat(seenContext.get()).isEqualTo("/mo|/mo");

            // Directory candidates end with '/' so JLine does not append a trailing space.
            assertThat(io.readMessage("ask > ")).isEqualTo("explain @src/");
            assertThat(seenContext.get()).isEqualTo("explain @sr|@sr");

            seenContext.set(null);
            assertThat(io.readLine("[y]es/[n]o > ")).isEqualTo("y");
            assertThat(seenContext.get()).isNull();
        }
    }

    @Test
    void readSecretMasksEchoAndNeverWritesToHistoryFile(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        try (ChatIo.Jline io = jlineWithInput(home, "super-secret-pw\r", out)) {
            assertThat(io.readSecret("Password: ")).isEqualTo("super-secret-pw");
        }
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("super-secret-pw");
        Path history = home.resolve(".codezaiku/chat/history");
        if (Files.exists(history)) {
            assertThat(Files.readString(history, StandardCharsets.UTF_8)).doesNotContain("super-secret-pw");
        }
    }

    @Test
    void printToolOutClearsStatusAndDimsOutput(@TempDir Path home) throws Exception {
        var out = new ByteArrayOutputStream();
        try (ChatIo.Jline io = jlineWithInput(home, "", out)) {
            io.status("… running shell · 2 s");
            io.printToolOut("line 1\n");
        }
        String rendered = out.toString(StandardCharsets.UTF_8);
        assertThat(rendered).contains("\r\u001b[K\u001b[2mline 1\n\u001b[0m");
    }

    @Test
    void defaultImplementationsKeepPlainAndWebContractsSafe() {
        var buf = new StringBuilder();
        ChatIo minimal = new ChatIo() {
            @Override public String readLine(String prompt) { return "plain-line"; }
            @Override public void println(String s) { buf.append(s).append('\n'); }
            @Override public void print(String s) { buf.append(s); }
            @Override public void close() { }
        };
        assertThat(minimal.readMessage("ask > ")).isEqualTo("plain-line");
        assertThat(minimal.readSecret("Password: ")).isNull();
        minimal.completer((line, word) -> List.of("/help"));
        minimal.printToolOut("stdout chunk");
        assertThat(buf.toString()).isEqualTo("stdout chunk");
    }
}
