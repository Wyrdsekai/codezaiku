package org.codezaiku.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.lsp.LspClient;
import org.codezaiku.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tier-1 tests for {@link FamiliarLoop#conversational()}, provider-transition history normalization,
 * on-demand compaction, and shared-LSP lifecycle ownership.
 */
class ConversationalLoopTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String systemText(JsonNode req) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : req.path("messages")) {
            if ("system".equals(m.path("role").asText())) sb.append(m.path("content").asText("")).append('\n');
        }
        return sb.toString();
    }

    private static List<String> toolNames(JsonNode req) {
        List<String> out = new ArrayList<>();
        for (JsonNode t : req.path("tools")) {
            out.add(t.path("function").path("name").asText(""));
        }
        return out;
    }

    @Test
    void plainTextReplyEndsTurnInOneRequestWithToolChoiceAuto(@TempDir Path tmp) throws Exception {
        try (StubDrive stub = new StubDrive(req -> StubDrive.says("Here is the direct prose answer."))) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.standard(tmp, null).withoutControlTools();
            FamiliarLoop loop = new FamiliarLoop(drive, tools, tmp, "Explain this repo.", 10, null, null)
                    .conversational()
                    .sessionContext("Standing context note.");

            FamiliarLoop.Result r = loop.run();
            assertTrue(r.done());
            assertEquals("Here is the direct prose answer.", r.summary());
            assertEquals(1, stub.requests.size());

            JsonNode req = stub.requests.get(0);
            assertEquals("auto", req.path("tool_choice").asText());
            List<String> advertised = toolNames(req);
            assertFalse(advertised.contains("task_done"), "control tools omitted in conversational mode");
            assertFalse(advertised.contains("task_blocked"), "control tools omitted in conversational mode");
            assertTrue(advertised.contains("read_file"));

            String sys = systemText(req);
            assertTrue(sys.contains("Standing context note."), sys);
            assertFalse(sys.contains("GOAL:"), "conversational system prompt never re-pins turn 1 as GOAL");
            assertFalse(sys.contains("ONE-TREE RULE"), "conversational prompt omits coding-only ONE-TREE spam");

            // First non-system message is literally the person's message, not a task_done kickoff.
            JsonNode firstUser = null;
            for (JsonNode m : req.path("messages")) {
                if ("user".equals(m.path("role").asText())) { firstUser = m; break; }
            }
            assertEquals("Explain this repo.", firstUser.path("content").asText());
        }
    }

    @Test
    void toolCallFollowedByShortProseReplyIsNotClobberedByEarlierChatter(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("answer.txt"), "42\n");
        AtomicInteger step = new AtomicInteger();
        try (StubDrive stub = new StubDrive(req -> {
            if (step.incrementAndGet() == 1) {
                ObjectNode msg = StubDrive.calls("read_file", "{\"path\":\"answer.txt\"}");
                msg.put("content", "Let me inspect answer.txt carefully so I can give you an accurate result based on what is actually on disk.");
                return msg;
            }
            return StubDrive.says("42");
        })) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null).withoutControlTools();
            FamiliarLoop.Result r = new FamiliarLoop(drive, tools, tmp, "What is in answer.txt?", 10, null, null)
                    .conversational()
                    .run();

            assertTrue(r.done());
            assertEquals("42", r.summary(), "final assistant prose wins over longer earlier chatter");
            assertEquals(2, stub.requests.size());
        }
    }

    @Test
    void legacyStubCallingTaskDoneStillCompletesCleanlyWithoutControlTools(@TempDir Path tmp) throws Exception {
        try (StubDrive stub = new StubDrive(req -> StubDrive.calls("task_done", "{\"summary\":\"stub finished\"}"))) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null).withoutControlTools();
            FamiliarLoop.Result r = new FamiliarLoop(drive, tools, tmp, "Run stub.", 5, null, null)
                    .conversational()
                    .run();

            assertTrue(r.done());
            assertEquals("stub finished", r.summary());
        }
    }

    @Test
    void persistentMultiTurnCarryOnRemembersEarlierTurnsWithoutGoalDuplication(@TempDir Path tmp) throws Exception {
        AtomicInteger step = new AtomicInteger();
        try (StubDrive stub = new StubDrive(req -> switch (step.incrementAndGet()) {
            case 1 -> StubDrive.says("Got it — the code word is cobalt.");
            default -> StubDrive.says("The code word you gave was cobalt.");
        })) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null).withoutControlTools();

            FamiliarLoop turn1 = new FamiliarLoop(drive, tools, tmp, "Remember the code word is cobalt.", 10, null, null)
                    .conversational()
                    .sessionContext("House rule: concise replies.");
            FamiliarLoop.Result r1 = turn1.run();
            assertTrue(r1.done());

            FamiliarLoop turn2 = new FamiliarLoop(drive, tools, tmp, "What was the code word?", 10, null, null)
                    .conversational()
                    .sessionContext("House rule: concise replies.")
                    .carryOn(turn1.carried(), "What was the code word?");
            FamiliarLoop.Result r2 = turn2.run();
            assertTrue(r2.done());
            assertEquals("The code word you gave was cobalt.", r2.summary());

            JsonNode req2 = stub.requests.get(1);
            String sys2 = systemText(req2);
            assertFalse(sys2.contains("GOAL:"), sys2);
            assertFalse(sys2.contains("cobalt"), "turn 1 user message stays in history, never re-pinned in system");
            assertTrue(sys2.contains("House rule: concise replies."), sys2);

            List<String> roles = new ArrayList<>();
            List<String> contents = new ArrayList<>();
            for (JsonNode m : req2.path("messages")) {
                if ("system".equals(m.path("role").asText())) continue;
                roles.add(m.path("role").asText());
                contents.add(m.path("content").asText(""));
            }
            assertEquals(List.of("user", "assistant", "user"), roles);
            assertEquals("Remember the code word is cobalt.", contents.get(0));
            assertEquals("Got it — the code word is cobalt.", contents.get(1));
            assertEquals("What was the code word?", contents.get(2));
        }
    }

    @Test
    void normalizeForProviderStripsReasoningFieldsAndClosesOpenCalls() {
        ArrayNode raw = JSON.createArrayNode();
        raw.addObject().put("role", "user").put("content", "hi");

        ObjectNode asst1 = raw.addObject();
        asst1.put("role", "assistant");
        asst1.putNull("content");
        asst1.put("reasoning_content", "internal chain");
        asst1.put("reasoning", "alt reasoning");
        asst1.putArray("reasoning_details").addObject().put("k", "v");
        asst1.putArray("reasoning_items").addObject().put("id", "rs_1");
        ObjectNode call = asst1.putArray("tool_calls").addObject();
        call.put("id", "tc_open");
        call.put("type", "function");
        call.putObject("function").put("name", "read_file").put("arguments", "{\"path\":\"a.txt\"}");

        ObjectNode asst2 = raw.addObject();
        asst2.put("role", "assistant");
        asst2.putNull("content");
        asst2.put("reasoning_content", "thinking only");

        ArrayNode norm = FamiliarLoop.normalizeForProvider(raw);

        // Original history is not mutated.
        assertTrue(raw.get(1).has("reasoning_content"));
        assertTrue(raw.get(1).has("reasoning_items"));

        // Synthetic tool response inserted for tc_open right after asst1.
        assertEquals(4, norm.size());
        JsonNode normAsst1 = norm.get(1);
        assertFalse(normAsst1.has("reasoning_content"));
        assertFalse(normAsst1.has("reasoning"));
        assertFalse(normAsst1.has("reasoning_details"));
        assertFalse(normAsst1.has("reasoning_items"));

        JsonNode synthTool = norm.get(2);
        assertEquals("tool", synthTool.path("role").asText());
        assertEquals("tc_open", synthTool.path("tool_call_id").asText());

        JsonNode normAsst2 = norm.get(3);
        assertFalse(normAsst2.has("reasoning_content"));
        assertEquals("", normAsst2.path("content").asText());
    }

    @Test
    void compactConversationWithFocusSummarizesOlderMessagesAndFallsBackToRecord() throws Exception {
        ArrayNode history = JSON.createArrayNode();
        history.addObject().put("role", "user").put("content", "Inspect Client.java and find the retry bug.");
        ObjectNode tcMsg = history.addObject().put("role", "assistant").put("content", "");
        ObjectNode tc = tcMsg.putArray("tool_calls").addObject();
        tc.put("id", "call_1").put("type", "function").putObject("function")
                .put("name", "read_file").put("arguments", "{\"path\":\"Client.java\"}");
        history.addObject().put("role", "tool").put("tool_call_id", "call_1").put("name", "read_file")
                .put("content", "class Client { /* missing backoff on 503 */ }");
        history.addObject().put("role", "assistant").put("content", "Found it: Client.java retries 503 with no delay.");
        history.addObject().put("role", "user").put("content", "Keep exponential backoff at 200ms base.");
        history.addObject().put("role", "assistant").put("content", "Will use 200ms base exponential backoff.");

        String validSummary = "## Progress\n- Done: Read Client.java and confirmed 503 retries have no delay.\n"
                + "- In progress: Implementing 200ms base exponential backoff.\n- Blocked: none\n"
                + "## Next steps\n- Edit Client.java to add capped exponential backoff and add a retry unit test.\n"
                + "## Critical context\n- Focus on backoff timing and retry cap.\n";

        try (StubDrive stub = new StubDrive(req -> StubDrive.says(validSummary))) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            FamiliarLoop.CompactResult res = FamiliarLoop.compactConversation(
                    drive, history, "", "retry backoff", 16_384);

            assertEquals(6, res.messagesBefore());
            assertTrue(res.messagesAfter() < res.messagesBefore(), "compaction shrinks message count");
            assertTrue(res.history().get(0).path("content").asText().contains("compacted checkpoint"));
            assertTrue(res.checkpoint().contains("exponential backoff"));
            assertEquals("Will use 200ms base exponential backoff.",
                    res.history().get(res.history().size() - 1).path("content").asText());

            // The summarize request carried the user's focus text.
            String sent = stub.requests.get(0).toString();
            assertTrue(sent.contains("retry backoff"), sent);
            assertNotEquals("tool", res.history().get(1).path("role").asText(),
                    "compaction cut must never orphan a tool response");
            // Leading user tail message is merged into the checkpoint user message so no user -> user adjacency occurs.
            for (int i = 1; i < res.history().size(); i++) {
                assertFalse("user".equals(res.history().get(i - 1).path("role").asText())
                        && "user".equals(res.history().get(i).path("role").asText()),
                        "compacted history must never have adjacent user messages: " + res.history());
            }
            assertTrue(res.history().get(0).path("content").asText().contains("Keep exponential backoff at 200ms base."));
        }

        // Empty classify reply falls back to Checkpoint.fromRecord cleanly.
        try (StubDrive emptyStub = new StubDrive(req -> StubDrive.says(""))) {
            DriveClient drive = new DriveClient(emptyStub.url(), "t");
            FamiliarLoop.CompactResult fallback = FamiliarLoop.compactConversation(
                    drive, history, "prior fact", "", 16_384);
            assertTrue(fallback.checkpoint().contains("prior fact"));
            assertTrue(fallback.checkpoint().contains("read_file"));
        }
    }

    @Test
    void closeOpenCallsDropsOrphanLeadingAndUnmatchedToolMessages() {
        ArrayNode raw = JSON.createArrayNode();
        raw.addObject().put("role", "tool").put("tool_call_id", "orphan_lead").put("name", "read_file").put("content", "stale");
        raw.addObject().put("role", "user").put("content", "hi");
        raw.addObject().put("role", "tool").put("tool_call_id", "orphan_mid").put("name", "read_file").put("content", "stray");
        ObjectNode asst = raw.addObject().put("role", "assistant").put("content", "");
        asst.putArray("tool_calls").addObject().put("id", "tc_1").put("type", "function")
                .putObject("function").put("name", "read_file").put("arguments", "{\"path\":\"a.txt\"}");
        raw.addObject().put("role", "tool").put("tool_call_id", "tc_wrong").put("name", "read_file").put("content", "wrong");
        raw.addObject().put("role", "tool").put("tool_call_id", "tc_1").put("name", "read_file").put("content", "real");

        ArrayNode cleaned = FamiliarLoop.closeOpenCalls(raw);
        assertEquals(3, cleaned.size(), cleaned.toString());
        assertEquals("user", cleaned.get(0).path("role").asText());
        assertEquals("assistant", cleaned.get(1).path("role").asText());
        assertEquals("tool", cleaned.get(2).path("role").asText());
        assertEquals("tc_1", cleaned.get(2).path("tool_call_id").asText());
        assertEquals("real", cleaned.get(2).path("content").asText());
    }

    @Test
    void cancelledStopsRemainingCallsInMultiToolBatchAndClosesSkippedCalls(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "alpha\n");
        Files.writeString(tmp.resolve("b.txt"), "beta\n");

        ObjectNode twoCalls = JSON.createObjectNode().put("role", "assistant").put("content", "");
        var arr = twoCalls.putArray("tool_calls");
        arr.addObject().put("id", "tc_1").put("type", "function")
                .putObject("function").put("name", "read_file").put("arguments", "{\"path\":\"a.txt\"}");
        arr.addObject().put("id", "tc_2").put("type", "function")
                .putObject("function").put("name", "read_file").put("arguments", "{\"path\":\"b.txt\"}");

        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> executed = new ArrayList<>();
        try (StubDrive stub = new StubDrive(req -> twoCalls)) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null).withoutControlTools();
            tools.listener(new ToolRegistry.Listener() {
                @Override public String permit(String tool, JsonNode args) {
                    executed.add(args.path("path").asText());
                    cancelled.set(true);
                    return "the user declined: stop";
                }
                @Override public void started(String callId, String tool, JsonNode args) { }
                @Override public void finished(String callId, String tool, String result, boolean failed) { }
            });

            FamiliarLoop loop = new FamiliarLoop(drive, tools, tmp, "Read both files.", 5, null, null)
                    .conversational()
                    .cancelIf(cancelled::get);
            FamiliarLoop.Result r = loop.run();

            assertFalse(r.done());
            assertTrue(r.summary().contains("cancelled by the host"), r.summary());
            assertEquals(List.of("a.txt"), executed, "call 2 must never execute after call 1 cancelled");

            ArrayNode carried = loop.carried().history();
            List<String> toolIds = new ArrayList<>();
            for (JsonNode m : carried) {
                if ("tool".equals(m.path("role").asText())) toolIds.add(m.path("tool_call_id").asText());
            }
            assertEquals(List.of("tc_1", "tc_2"), toolIds, "closeOpenCalls must close skipped call tc_2: " + carried);
        }
    }

    @Test
    void conversationalModeDoesNotCloseSharedLspWhileChatModeDoes(@TempDir Path tmp) throws Exception {
        Constructor<LspClient> ctor = LspClient.class.getDeclaredConstructor(Path.class, String[].class, String.class);
        ctor.setAccessible(true);
        Field deadField = LspClient.class.getDeclaredField("dead");
        deadField.setAccessible(true);

        LspClient shared = ctor.newInstance(tmp, new String[]{"true"}, "java");
        try (StubDrive stub = new StubDrive(req -> StubDrive.says("ok"))) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null).withoutControlTools();
            new FamiliarLoop(drive, tools, tmp, "turn 1", 5, null, null)
                    .conversational()
                    .lsp(shared)
                    .run();
            assertFalse(deadField.getBoolean(shared),
                    "conversational() must leave the shared LspClient open for subsequent turns");
        }

        LspClient owned = ctor.newInstance(tmp, new String[]{"true"}, "java");
        try (StubDrive stub = new StubDrive(req -> StubDrive.calls("task_done", "{\"summary\":\"done\"}"))) {
            DriveClient drive = new DriveClient(stub.url(), "t");
            ToolRegistry tools = ToolRegistry.readOnly(tmp, null);
            new FamiliarLoop(drive, tools, tmp, "one-shot chat", 5, null, null)
                    .chat()
                    .lsp(owned)
                    .run();
            assertTrue(deadField.getBoolean(owned),
                    "non-conversational chat() still closes its owned LspClient");
        }
    }
}
