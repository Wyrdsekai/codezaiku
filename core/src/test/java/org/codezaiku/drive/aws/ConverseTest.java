package org.codezaiku.drive.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A chat-completions request becomes a Converse request, and Converse's answer becomes a chat completion. */
class ConverseTest {

    private static final ObjectMapper J = new ObjectMapper();

    @Test
    void aConversationWithToolsAndAPicture() throws Exception {
        JsonNode body = J.readTree("""
            {"model": "ignored here", "max_tokens": 900, "temperature": 0.2, "stop": ["END"], "tool_choice": "required",
             "tools": [{"type": "function", "function": {"name": "web_search", "description": "search the web", "parameters": {"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]}}},
                       {"type": "function", "function": {"name": "finish"}}],
             "messages": [
               {"role": "system", "content": "You are a librarian."},
               {"role": "system", "content": "Cite what you use."},
               {"role": "user", "content": [{"type": "text", "text": "What is on this page?"}, {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,QUJD"}}]},
               {"role": "assistant", "content": "", "tool_calls": [{"id": "call_1", "type": "function", "function": {"name": "web_search", "arguments": "{\\"query\\": \\"town register 1872\\"}"}},
                                                                 {"id": "call_2", "type": "function", "function": {"name": "web_search", "arguments": "not json"}}]},
               {"role": "tool", "tool_call_id": "call_1", "content": "three results"},
               {"role": "tool", "tool_call_id": "call_2", "content": ""},
               {"role": "user", "content": "Go on."}]}""");
        ObjectNode c = Converse.request(body);
        assertEquals(2, c.path("system").size());
        assertEquals("You are a librarian.", c.path("system").get(0).path("text").asText());
        assertEquals(3, c.path("messages").size(), "the two tool results and the next user message are one turn of the user side: " + c.path("messages"));
        JsonNode user = c.path("messages").get(0), assistant = c.path("messages").get(1), results = c.path("messages").get(2);
        assertEquals("jpeg", user.path("content").get(1).path("image").path("format").asText());
        assertEquals("QUJD", user.path("content").get(1).path("image").path("source").path("bytes").asText());
        assertEquals(2, assistant.path("content").size(), "an empty text is not sent: " + assistant);
        assertEquals("town register 1872", assistant.path("content").get(0).path("toolUse").path("input").path("query").asText());
        assertEquals("not json", assistant.path("content").get(1).path("toolUse").path("input").path("_unparsed").asText());
        assertEquals("user", results.path("role").asText());
        assertEquals("call_1", results.path("content").get(0).path("toolResult").path("toolUseId").asText());
        assertEquals("(nothing)", results.path("content").get(1).path("toolResult").path("content").get(0).path("text").asText());
        assertEquals("Go on.", results.path("content").get(2).path("text").asText());
        assertEquals(900, c.path("inferenceConfig").path("maxTokens").asInt());
        assertEquals("END", c.path("inferenceConfig").path("stopSequences").get(0).asText());
        assertTrue(c.path("toolConfig").path("toolChoice").has("any"), "required is Converse's any");
        assertEquals("finish", c.path("toolConfig").path("tools").get(1).path("toolSpec").path("description").asText(), "Converse wants a description");
        assertEquals("object", c.path("toolConfig").path("tools").get(1).path("toolSpec").path("inputSchema").path("json").path("type").asText());
        assertFalse(Converse.withoutToolChoice(c).path("toolConfig").has("toolChoice"));
        assertTrue(c.path("toolConfig").has("toolChoice"), "the original is left as it was");
    }

    @Test
    void aNamedToolAndAConversationThatBeginsWithTheAssistant() throws Exception {
        ObjectNode c = Converse.request(J.readTree("""
            {"tool_choice": {"type": "function", "function": {"name": "finish"}}, "tools": [{"type": "function", "function": {"name": "finish", "description": "done", "parameters": {"type": "object"}}}],
             "messages": [{"role": "assistant", "content": "I was saying"}, {"role": "user", "content": "yes?"}]}"""));
        assertEquals("finish", c.path("toolConfig").path("toolChoice").path("tool").path("name").asText());
        assertEquals("user", c.path("messages").get(0).path("role").asText(), "Converse wants the user side first");
        assertFalse(c.has("system"));
        assertThrows(IllegalArgumentException.class, () -> Converse.request(J.readTree("{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://example.org/a.png\"}}]}]}")));
    }

    @Test
    void conversesAnswerAsAChatCompletion() throws Exception {
        ObjectNode r = Converse.response(J.readTree("""
            {"output": {"message": {"role": "assistant", "content": [{"reasoningContent": {"reasoningText": {"text": "look first"}}}, {"text": "Let me look."},
               {"toolUse": {"toolUseId": "tooluse_9", "name": "web_search", "input": {"query": "parish register"}}}]}},
             "stopReason": "tool_use", "usage": {"inputTokens": 120, "outputTokens": 30, "totalTokens": 150}}"""), "anthropic.claude");
        JsonNode m = r.path("choices").get(0).path("message");
        assertEquals("Let me look.", m.path("content").asText());
        assertEquals("look first", m.path("reasoning_content").asText());
        assertEquals("tooluse_9", m.path("tool_calls").get(0).path("id").asText());
        assertEquals("{\"query\":\"parish register\"}", m.path("tool_calls").get(0).path("function").path("arguments").asText());
        assertEquals("tool_calls", r.path("choices").get(0).path("finish_reason").asText());
        assertEquals(120, r.path("usage").path("prompt_tokens").asLong());
        ObjectNode cut = Converse.response(J.readTree("{\"output\":{\"message\":{\"content\":[{\"text\":\"and then\"}]}},\"stopReason\":\"max_tokens\",\"usage\":{\"inputTokens\":5,\"outputTokens\":9}}"), "m");
        assertEquals("length", cut.path("choices").get(0).path("finish_reason").asText());
        assertEquals(14, cut.path("usage").path("total_tokens").asLong());
        assertFalse(cut.path("usage").has("cache_read_input_tokens"));
        assertFalse(cut.path("usage").has("cache_creation_input_tokens"));

        ObjectNode cached = Converse.response(J.readTree("{\"output\":{\"message\":{\"content\":[{\"text\":\"ok\"}]}},\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":100,\"outputTokens\":20,\"totalTokens\":120,\"cacheReadInputTokens\":80,\"cacheWriteInputTokens\":15}}"), "m");
        assertEquals(80, cached.path("usage").path("cache_read_input_tokens").asLong());
        assertEquals(15, cached.path("usage").path("cache_creation_input_tokens").asLong());
    }

    private static EventStream.Frame event(String type, String json) {
        return new EventStream.Frame(Map.of(":message-type", "event", ":event-type", type), json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void replyAssemblesFullStreamWithThinkingTextToolUseSummaryAndPostStopMetadata() {
        StringBuilder shown = new StringBuilder(), thought = new StringBuilder();
        Converse.Reply reply = new Converse.Reply(shown::append, thought::append);
        reply.frame(event("messageStart", "{\"role\":\"assistant\"}"));
        assertFalse(reply.started(), "messageStart alone has not begun output");
        // Real Bedrock omits contentBlockStart for reasoning/text blocks and sends it only for toolUse.
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"Check \"}}}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"first.\"}}}"));
        reply.frame(event("contentBlockStop", "{\"contentBlockIndex\":0}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":1,\"delta\":{\"text\":\"Looking \"}}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":1,\"delta\":{\"text\":\"now. \"}}"));
        reply.frame(event("contentBlockStop", "{\"contentBlockIndex\":1}"));
        reply.frame(event("contentBlockStart", "{\"contentBlockIndex\":2,\"start\":{\"toolUse\":{\"toolUseId\":\"tu_1\",\"name\":\"web_search\"}}}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":2,\"delta\":{\"toolUse\":{\"input\":\"{\\\"q\\\":\\\"parish\\\"}\"}}}"));
        reply.frame(event("contentBlockStop", "{\"contentBlockIndex\":2}"));
        reply.frame(event("contentBlockStart", "{\"contentBlockIndex\":3,\"start\":{\"toolUse\":{\"toolUseId\":\"tu_2\",\"name\":\"task_done\"}}}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":3,\"delta\":{\"toolUse\":{\"input\":\"{\\\"sum\"}}}"));
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":3,\"delta\":{\"toolUse\":{\"input\":\"mary\\\":\\\"All done\\\\nOK\\\"}\"}}}"));
        reply.frame(event("contentBlockStop", "{\"contentBlockIndex\":3}"));
        reply.frame(event("messageStop", "{\"stopReason\":\"tool_use\"}"));
        // Bedrock sends metadata with usage AFTER messageStop; Reply must keep accepting frames.
        reply.frame(event("metadata", "{\"usage\":{\"inputTokens\":120,\"outputTokens\":30,\"totalTokens\":150,\"cacheReadInputTokens\":90,\"cacheWriteInputTokens\":10}}"));

        assertTrue(reply.started() && reply.complete() && reply.error() == null);
        assertEquals("Check first.", thought.toString());
        assertEquals("Looking now. All done\nOK", shown.toString(), "text deltas plus decoded task_done summary, excluding web_search args");

        ObjectNode cc = reply.toChatCompletion("anthropic.claude");
        JsonNode msg = cc.path("choices").get(0).path("message");
        assertEquals("Looking now. ", msg.path("content").asText());
        assertEquals("Check first.", msg.path("reasoning_content").asText());
        assertEquals(2, msg.path("tool_calls").size());
        assertEquals("tu_1", msg.path("tool_calls").get(0).path("id").asText());
        assertEquals("{\"q\":\"parish\"}", msg.path("tool_calls").get(0).path("function").path("arguments").asText());
        assertEquals("task_done", msg.path("tool_calls").get(1).path("function").path("name").asText());
        assertEquals("{\"summary\":\"All done\\nOK\"}", msg.path("tool_calls").get(1).path("function").path("arguments").asText());
        assertEquals("tool_calls", cc.path("choices").get(0).path("finish_reason").asText());
        assertEquals(120, cc.path("usage").path("prompt_tokens").asLong());
        assertEquals(30, cc.path("usage").path("completion_tokens").asLong());
        assertEquals(150, cc.path("usage").path("total_tokens").asLong());
        assertEquals(90, cc.path("usage").path("cache_read_input_tokens").asLong());
        assertEquals(10, cc.path("usage").path("cache_creation_input_tokens").asLong());

        // Tool-only reply with task_blocked and empty-arg tool produces null content and "{}" args.
        StringBuilder blockedShown = new StringBuilder();
        Converse.Reply toolOnly = new Converse.Reply(blockedShown::append, null);
        toolOnly.frame(event("contentBlockStart", "{\"contentBlockIndex\":0,\"start\":{\"toolUse\":{\"toolUseId\":\"tu_3\",\"name\":\"task_blocked\"}}}"));
        toolOnly.frame(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"toolUse\":{\"input\":\"{\\\"reason\\\":\\\"Blocked\\\"}\"}}}"));
        toolOnly.frame(event("contentBlockStart", "{\"contentBlockIndex\":1,\"start\":{\"toolUse\":{\"toolUseId\":\"tu_4\",\"name\":\"ping\"}}}"));
        toolOnly.frame(event("messageStop", "{\"stopReason\":\"tool_use\"}"));
        ObjectNode cc2 = toolOnly.toChatCompletion("m");
        assertEquals("Blocked", blockedShown.toString());
        assertTrue(cc2.path("choices").get(0).path("message").path("content").isNull());
        assertEquals("{}", cc2.path("choices").get(0).path("message").path("tool_calls").get(1).path("function").path("arguments").asText());
    }

    @Test
    void replyCapturesExceptionAndErrorFrames() {
        Converse.Reply exc = new Converse.Reply(null, null);
        exc.frame(new EventStream.Frame(
                Map.of(":message-type", "exception", ":exception-type", "throttlingException"),
                "{\"message\":\"Too many requests\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("throttlingException", exc.errorType());
        assertEquals("Too many requests", exc.error());
        assertFalse(exc.started() || exc.complete());

        Converse.Reply err = new Converse.Reply(null, null);
        err.frame(new EventStream.Frame(
                Map.of(":message-type", "error", ":error-code", "ServiceUnavailable", ":error-message", "try again"),
                new byte[0]));
        assertEquals("ServiceUnavailable", err.errorType());
        assertEquals("try again", err.error());
    }

    @Test
    void replyWithoutMetadataOmitsUsageInsteadOfFabricatingZeroTokens() {
        Converse.Reply reply = new Converse.Reply(null, null);
        reply.frame(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"hello\"}}"));
        reply.frame(event("messageStop", "{\"stopReason\":\"end_turn\"}"));
        ObjectNode cc = reply.toChatCompletion("anthropic.claude");
        assertFalse(cc.has("usage"), "missing metadata must omit usage rather than fabricating 0 tokens: " + cc);
    }

    @Test
    void requestSanitizesToolUseIdsConsistentlyAcrossToolUseAndToolResult() throws Exception {
        JsonNode body = J.readTree("""
            {"tools": [{"type": "function", "function": {"name": "read_file", "description": "read", "parameters": {"type": "object"}}}],
             "messages": [
               {"role": "user", "content": "read two files"},
               {"role": "assistant", "content": "", "tool_calls": [
                 {"id": "call:abc.1", "type": "function", "function": {"name": "read_file", "arguments": "{\\"path\\":\\"a\\"}"}},
                 {"id": "call.abc:1", "type": "function", "function": {"name": "read_file", "arguments": "{\\"path\\":\\"b\\"}"}}
               ]},
               {"role": "tool", "tool_call_id": "call:abc.1", "content": "alpha"},
               {"role": "tool", "tool_call_id": "call.abc:1", "content": "beta"}
             ]}""");
        ObjectNode req = Converse.request(body);
        JsonNode asstBlocks = req.path("messages").get(1).path("content");
        JsonNode resBlocks = req.path("messages").get(2).path("content");

        String id1 = asstBlocks.get(0).path("toolUse").path("toolUseId").asText();
        String id2 = asstBlocks.get(1).path("toolUse").path("toolUseId").asText();
        assertTrue(id1.matches("[A-Za-z0-9_-]+"), "id1 must match Bedrock pattern: " + id1);
        assertTrue(id2.matches("[A-Za-z0-9_-]+"), "id2 must match Bedrock pattern: " + id2);
        assertNotEquals(id1, id2, "distinct raw ids colliding under sanitization must remain distinct");
        assertEquals(id1, resBlocks.get(0).path("toolResult").path("toolUseId").asText());
        assertEquals(id2, resBlocks.get(1).path("toolResult").path("toolUseId").asText());
    }
}
