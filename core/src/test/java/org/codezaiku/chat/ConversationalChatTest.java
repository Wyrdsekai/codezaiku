package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.tools.OutputStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tier-1 end-to-end tests of interactive {@link ChatRepl} over an in-memory {@link ChatIo} and
 * loopback HTTP stub drive: persistent multi-turn conversation, {@code /compact}, {@code /budget}
 * and interactive {@code Ceiling.Reached} recovery, {@code /model} switching with history
 * normalization, {@code /add-dir}, {@code /resume} (structured and legacy fallback),
 * {@code GEMINI.md} working agreements, external file-drift detection, {@code OutputStore} /
 * {@code read_output}, and tab completion.
 */
class ConversationalChatTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REAL_HOME = System.getProperty("user.home");

    @AfterEach
    void restoreEnvironment() {
        System.setProperty("user.home", REAL_HOME);
        ChatSession.forgetIdsForTests();
    }

    /** Scripted in-memory ChatIo: supports dynamic steps (e.g. modifying a file between turns). */
    private static final class ScriptIo implements ChatIo {
        private final Queue<Supplier<String>> inputs = new ArrayDeque<>();
        final StringBuilder output = new StringBuilder();

        ScriptIo send(String... lines) {
            for (String l : lines) inputs.add(() -> l);
            return this;
        }

        ScriptIo sendLazy(Supplier<String> supplier) {
            inputs.add(supplier);
            return this;
        }

        @Override public String readLine(String prompt) {
            output.append(prompt);
            Supplier<String> next = inputs.poll();
            if (next == null) return null;
            String val = next.get();
            if (val != null) output.append(val).append('\n');
            return val;
        }

        @Override public String readMessage(String prompt) { return readLine(prompt); }
        @Override public void println(String s) { output.append(s).append('\n'); }
        @Override public void print(String s) { output.append(s); }
        @Override public void close() { }

        String out() { return output.toString(); }
    }

    /** Lightweight Tier-1 loopback OpenAI-compatible stub serving /props, /v1/models, and /v1/chat/completions. */
    private static final class MiniDrive implements AutoCloseable {
        final List<JsonNode> chatRequests = new ArrayList<>();
        private final HttpServer server;

        MiniDrive(String modelId, Function<JsonNode, ObjectNode> handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                byte[] out;
                if ("GET".equals(ex.getRequestMethod()) && path.contains("props")) {
                    out = "{\"default_generation_settings\":{\"n_ctx\":16384}}".getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(ex.getRequestMethod()) && path.contains("models")) {
                    out = ("{\"data\":[{\"id\":\"" + modelId + "\"}]}").getBytes(StandardCharsets.UTF_8);
                } else {
                    JsonNode body = JSON.readTree(ex.getRequestBody().readAllBytes());
                    ObjectNode msg;
                    synchronized (chatRequests) {
                        chatRequests.add(body);
                        msg = handler.apply(body);
                    }
                    ObjectNode resp = JSON.createObjectNode();
                    ObjectNode choice = resp.putArray("choices").addObject();
                    choice.put("finish_reason", msg.has("tool_calls") ? "tool_calls" : "stop");
                    choice.set("message", msg);
                    ObjectNode usage = resp.putObject("usage");
                    usage.put("prompt_tokens", 120);
                    usage.put("completion_tokens", 20);
                    usage.put("total_tokens", 140);
                    out = JSON.writeValueAsBytes(resp);
                }
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            });
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        @Override public void close() { server.stop(0); }
    }

    private static ObjectNode says(String text) {
        return JSON.createObjectNode().put("role", "assistant").put("content", text);
    }

    private static ObjectNode calls(String name, String argsJson) {
        ObjectNode m = JSON.createObjectNode().put("role", "assistant").put("content", "");
        ObjectNode c = m.putArray("tool_calls").addObject();
        c.put("id", "c_" + System.nanoTime());
        c.put("type", "function");
        c.putObject("function").put("name", name).put("arguments", argsJson);
        return m;
    }

    private Path setupProject(Path tmp) throws IOException {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        System.setProperty("user.home", home.toString());
        ChatSession.forgetIdsForTests();
        return proj;
    }

    @Test
    void multiTurnPersistentMemoryCostAndOnDemandCompact(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        String validCompact = "## Progress\n- Done: Recorded project codename amber and verified turn history.\n"
                + "- In progress: Answering follow-up questions.\n- Blocked: none\n"
                + "## Next steps\n- Continue assisting with amber.\n";

        try (MiniDrive drive = new MiniDrive("stub", req -> {
            if (!req.has("tools")) return says(validCompact);
            String lastUser = "";
            for (JsonNode m : req.path("messages")) {
                if ("user".equals(m.path("role").asText())) lastUser = m.path("content").asText("");
            }
            if (lastUser.contains("What is the codename?")) return says("The codename is amber.");
            if (lastUser.contains("After compact?")) return says("Still remember amber.");
            if (lastUser.contains("One more turn.")) return says("Acknowledged.");
            return says("Noted: amber.");
        })) {
            ScriptIo io = new ScriptIo().send(
                    "Remember the codename is amber.",
                    "What is the codename?",
                    "/cost",
                    "One more turn.",
                    "/compact amber details",
                    "After compact?",
                    "/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            String out = io.out();
            assertTrue(out.contains("The codename is amber."), out);
            assertEquals(120, chat.lastPromptTokens());
            assertTrue(chat.lastContextWindow() > 0);
            assertTrue(out.contains(String.format(Locale.ROOT, "context: 120 / %,d tokens", chat.lastContextWindow())), out);
            assertTrue(out.contains("compacted:"), out);
            assertTrue(out.contains("(focus: amber details)"), out);
            assertTrue(out.contains("Still remember amber."), out);

            // Turn 2 carried Turn 1's actual user & assistant messages with tool_choice=auto.
            JsonNode turn2Req = drive.chatRequests.get(1);
            assertEquals("auto", turn2Req.path("tool_choice").asText());
            assertTrue(turn2Req.path("messages").toString().contains("Noted: amber."));

            // Turn 4 (after /compact) opened with the compacted checkpoint.
            JsonNode afterCompactReq = drive.chatRequests.get(4);
            assertTrue(afterCompactReq.path("messages").toString().contains("compacted checkpoint"),
                    afterCompactReq.toString());

            // .messages.jsonl was persisted beside the session .md file.
            List<String[]> sessions = ChatSession.list(proj);
            assertEquals(1, sessions.size());
            ChatSession loaded = ChatSession.load(proj, sessions.get(0)[0]).orElseThrow();
            assertTrue(loaded.loadMessages().isPresent());
            assertFalse(loaded.loadMessages().get().history().isEmpty());
        }
    }

    @Test
    void resumeRestoresStructuredMessagesAndLegacyMarkdownOnlySessions(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);

        // Part A: real session saves .messages.jsonl, then a brand-new ChatRepl resumes it.
        try (MiniDrive drive = new MiniDrive("stub", req -> says("Reply for: " + req.path("messages").size()))) {
            ScriptIo io1 = new ScriptIo().send("First secret token is quartz.", "/quit");
            new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io1).run();

            ScriptIo io2 = new ScriptIo().send("/resume", "What was the secret token?", "/quit");
            new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io2).run();

            assertTrue(io2.out().contains("message(s) restored"), io2.out());
            JsonNode resumedReq = drive.chatRequests.get(1);
            String payload = resumedReq.path("messages").toString();
            assertTrue(payload.contains("First secret token is quartz."), payload);
            assertTrue(payload.contains("What was the secret token?"), payload);
        }

        // Part B: legacy .md-only session (no .messages.jsonl) seeds cleanly from session.restate().
        Path projLegacy = Files.createDirectories(tmp.resolve("proj-legacy"));
        ChatSession legacy = ChatSession.start(projLegacy, "legacy migration");
        legacy.topic("legacy migration");
        legacy.decided("keep sqlite storage");
        legacy.turnDone();
        legacy.save();
        assertFalse(Files.exists(legacy.messagesFile()));

        try (MiniDrive drive = new MiniDrive("stub", req -> says("Continuing legacy."))) {
            ScriptIo io = new ScriptIo().send("/resume", "Next step?", "/quit");
            new ChatRepl(projLegacy, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io).run();

            JsonNode req = drive.chatRequests.get(0);
            String payload = req.path("messages").toString();
            assertTrue(payload.contains("[session so far"), payload);
            assertTrue(payload.contains("keep sqlite storage"), payload);
        }
    }

    @Test
    void budgetCommandsAndInteractiveCeilingReachedRaiseAndStop(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        // Very high saved prices ensure a tiny ceiling ($0.01) triggers Ceiling.Reached deterministically.
        double[] highPrices = new double[]{10_000.0, 10_000.0};

        try (MiniDrive drive = new MiniDrive("stub", req -> says("Budget allowed this reply."))) {
            SavedModels.Entry liveEntry = new SavedModels.Entry(
                    "pricey", drive.url(), "stub", highPrices, null, 0.0, null);
            ScriptIo io = new ScriptIo().send(
                    "/budget",
                    "/budget 0.01",
                    "Please answer.",
                    "r 500.00",
                    "/cost",
                    "/budget off",
                    "/budget",
                    "/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10)
                    .entry(liveEntry)
                    .io(io);
            assertEquals(0, chat.run());

            String out = io.out();
            assertTrue(out.contains("budget: off"), out);
            assertTrue(out.contains("Session reached $0.01 budget."), out);
            assertTrue(out.contains("budget raised to $500.00 — continuing"), out);
            assertTrue(out.contains("Budget allowed this reply."), out);
            assertTrue(out.contains("budget: $"), out);
            assertNull(chat.budget(), "/budget off cleared the ceiling");
        }

        // Choosing [s]top at the Ceiling.Reached prompt returns cleanly to the prompt without crashing.
        try (MiniDrive drive = new MiniDrive("stub", req -> says("Should not run."))) {
            SavedModels.Entry liveEntry = new SavedModels.Entry(
                    "pricey", drive.url(), "stub", highPrices, null, 0.0, null);
            ScriptIo io = new ScriptIo().send("Blocked message.", "s", "/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10)
                    .entry(liveEntry)
                    .budget(0.01)
                    .io(io);
            assertEquals(0, chat.run());
            assertTrue(io.out().contains("(stopped at budget)"), io.out());
            assertEquals(0, drive.chatRequests.size());
        }
    }

    @Test
    void modelSwitchPreservesNormalizedHistoryAndBudget(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        try (MiniDrive d1 = new MiniDrive("model-a", req -> {
            ObjectNode m = says("Answer from model A.");
            m.put("reasoning_content", "internal reasoning A");
            m.putArray("reasoning_details").addObject().put("trace", "a");
            return m;
        }); MiniDrive d2 = new MiniDrive("model-b", req -> says("Answer from model B."))) {
            ScriptIo io = new ScriptIo().send(
                    "/budget 10",
                    "Hello model A.",
                    "/model " + d2.url() + " model-b",
                    "Hello model B.",
                    "/quit");

            ChatRepl chat = new ChatRepl(proj, d1.url(), "model-a", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertEquals(d2.url(), chat.currentDriveUrl());
            assertEquals("model-b", chat.currentModel());
            assertNotNull(chat.budget(), "budget survives /model switch");
            assertEquals(1, d2.chatRequests.size());

            JsonNode reqToB = d2.chatRequests.get(0);
            String payload = reqToB.path("messages").toString();
            assertTrue(payload.contains("Answer from model A."), payload);
            assertFalse(payload.contains("reasoning_content"), "provider reasoning stripped on /model switch");
            assertFalse(payload.contains("reasoning_details"), "provider reasoning_details stripped on /model switch");
        }
    }

    @Test
    void addDirAllowsReadingExternalDirectoryAndRemovesCleanly(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Path extra = Files.createDirectories(tmp.resolve("shared-lib"));
        Path extFile = extra.resolve("shared.txt");
        Files.writeString(extFile, "secret-from-extra-dir\n");

        AtomicInteger step = new AtomicInteger();
        try (MiniDrive drive = new MiniDrive("stub", req -> {
            if (step.incrementAndGet() == 1) {
                return calls("read_file", "{\"path\":\"" + extFile.toString().replace("\\", "\\\\") + "\"}");
            }
            return says("Read shared file successfully.");
        })) {
            ScriptIo io = new ScriptIo().send(
                    "/add-dir " + extra,
                    "y",
                    "/add-dir",
                    "Inspect the shared file.",
                    "/add-dir remove " + extra,
                    "/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.YOLO, 10).io(io);
            assertEquals(0, chat.run());

            String out = io.out();
            assertTrue(out.contains("added directory: " + extra.toAbsolutePath().normalize()), out);
            assertTrue(out.contains("removed directory:"), out);
            assertTrue(chat.extraDirs().isEmpty());

            // Step 2 request carries the read_file tool result from the extra directory.
            assertEquals(2, drive.chatRequests.size());
            String step2 = drive.chatRequests.get(1).path("messages").toString();
            assertTrue(step2.contains("secret-from-extra-dir"), step2);
            assertTrue(step2.contains(extra.toAbsolutePath().normalize().toString()), step2);
        }
    }

    @Test
    void geminiMdIsLoadedAsWorkingAgreement(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Files.writeString(proj.resolve("GEMINI.md"), "Always keep imports sorted and explicit.\n");

        try (MiniDrive drive = new MiniDrive("stub", req -> says("Understood."))) {
            ScriptIo io = new ScriptIo().send("Hi", "/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);
            assertTrue(chat.workingAgreements().contains("GEMINI.md"));
            assertTrue(chat.workingAgreements().contains("Always keep imports sorted and explicit."));
            assertEquals(0, chat.run());

            String req = drive.chatRequests.get(0).path("messages").toString();
            assertTrue(req.contains("Always keep imports sorted and explicit."), req);
        }
    }

    @Test
    void externalFileDriftDetectedBetweenTurns(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Path doc = proj.resolve("notes.txt");
        Files.writeString(doc, "version 1\n");

        try (MiniDrive drive = new MiniDrive("stub", req -> says("Noted."))) {
            ScriptIo io = new ScriptIo()
                    .send("Check @notes.txt")
                    .sendLazy(() -> {
                        try {
                            Files.writeString(doc, "version 2 modified externally by editor with extra content\n");
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        return "Summarize it now.";
                    })
                    .send("/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertEquals(2, drive.chatRequests.size());
            String turn2Payload = drive.chatRequests.get(1).path("messages").toString();
            assertTrue(turn2Payload.contains("notes.txt (modified externally)"), turn2Payload);
        }
    }

    @Test
    void outputStoreAndReadOutputToolAreWiredIntoChatTurns(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        OutputStore store = new OutputStore(null);
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            big.append("line ").append(i);
            if (i == 42) big.append(" FATAL_MARKER_XYZ");
            big.append('\n');
        }
        OutputStore.Saved saved = store.save("build", big.toString(), 200);
        assertEquals("out-1", saved.id());

        AtomicInteger step = new AtomicInteger();
        try (MiniDrive drive = new MiniDrive("stub", req -> {
            if (step.incrementAndGet() == 1) {
                return calls("read_output", "{\"id\":\"out-1\",\"pattern\":\"FATAL_MARKER_XYZ\"}");
            }
            return says("Found marker on line 42.");
        })) {
            ScriptIo io = new ScriptIo().send("Check saved output.", "/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10)
                    .outputStore(store)
                    .io(io);
            assertEquals(0, chat.run());

            assertEquals(2, drive.chatRequests.size());
            assertTrue(drive.chatRequests.get(0).path("tools").toString().contains("\"read_output\""));
            String step2 = drive.chatRequests.get(1).path("messages").toString();
            assertTrue(step2.contains("42: line 42 FATAL_MARKER_XYZ"), step2);
        }
    }

    @Test
    void tabCompletionSuggestsSlashCommandsModelsAndAtFiles(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Files.createDirectories(proj.resolve("src"));
        Files.writeString(proj.resolve("src/App.java"), "class App {}\n");
        Files.writeString(proj.resolve("README.md"), "# hi\n");

        ChatRepl chat = new ChatRepl(proj, "http://127.0.0.1:9", "stub", ChatConsent.Mode.ASK, 10);

        List<String> slash = chat.complete("/co", "/co");
        assertTrue(slash.contains("/compact") && slash.contains("/cost") && slash.contains("/commit"), slash.toString());
        assertTrue(chat.complete("/bu", "/bu").contains("/budget"));
        assertTrue(chat.complete("/ad", "/ad").contains("/add-dir"));
        assertTrue(chat.complete("/st", "/st").contains("/status"));

        List<String> models = chat.complete("/model a", "a");
        assertTrue(models.contains("auto"), models.toString());

        List<String> dirs = chat.complete("inspect @s", "@s");
        assertTrue(dirs.contains("@src/"), dirs.toString());

        List<String> files = chat.complete("inspect @src/A", "@src/A");
        assertTrue(files.contains("@src/App.java"), files.toString());
    }

    @Test
    void abandonedTurnTrimsDanglingUserAndContinueWithDoesNotDoubleCountTurns(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        AtomicInteger step = new AtomicInteger();
        try (MiniDrive drive = new MiniDrive("stub", req -> {
            int n = step.incrementAndGet();
            return switch (n) {
                case 1 -> says("Turn one reply.");
                case 2 -> calls("write_file", "{\"path\":\"a.txt\",\"content\":\"hi\"}");
                default -> says("Continued cleanly.");
            };
        })) {
            ScriptIo io = new ScriptIo().send(
                    "First question.",
                    "Write a file.",
                    "s",                        // abandon at write_file approval prompt
                    "just explain instead",     // continueWith note -> triggers one continuation turn
                    "/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            // Exactly 3 turns completed (Turn 1, abandoned Turn 2, continuation Turn 3) — never 4 from double turnDone().
            List<String[]> sessions = ChatSession.list(proj);
            assertEquals(1, sessions.size());
            assertEquals("3", sessions.get(0)[2], "continueWith must not double-count turnDone()");

            // Continuation request has no adjacent user -> user messages.
            JsonNode contReq = drive.chatRequests.get(drive.chatRequests.size() - 1);
            String prevRole = "";
            for (JsonNode m : contReq.path("messages")) {
                String role = m.path("role").asText();
                if ("system".equals(role)) continue;
                assertFalse("user".equals(prevRole) && "user".equals(role),
                        "history must not have adjacent user turns: " + contReq.path("messages"));
                prevRole = role;
            }
        }
    }

    @Test
    void statusCommandAndHomeStartupNoteReportSessionState(@TempDir Path tmp) throws Exception {
        Path homeDir = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        Files.createDirectories(homeDir);
        ScriptIo io = new ScriptIo().send("/status", "/quit");
        ChatRepl chat = new ChatRepl(homeDir, "http://127.0.0.1:9", "demo-model", ChatConsent.Mode.ASK, 10)
                .addRemote("staging-box")
                .io(io);
        assertEquals(0, chat.run());

        String out = io.out();
        assertTrue(out.contains("local shell stays sandboxed without ~/.ssh"), out);
        assertTrue(out.contains("demo-model"), out);
        assertTrue(out.contains("full-access=off"), out);
        assertTrue(out.contains("budget: off"), out);
        assertTrue(out.contains("*staging-box"), out);
    }
}
