package org.codezaiku.drive.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.DriveClient.SummaryStream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * Between the chat format the rest of the program speaks (OpenAI's chat completions) and Amazon Bedrock's Converse API, which
 * is the one interface Bedrock gives to nearly every chat model it hosts: Claude, Llama, Nova, Qwen, Mistral and the others.
 * A request is turned into a Converse request, and Converse's answer back into a chat completion, so that nothing above the
 * model client knows which of the two it talked to.
 */
public final class Converse {

    private Converse() { }

    private static final ObjectMapper J = new ObjectMapper();

    /** {@code body}: a chat-completions request (messages, tools, tool_choice, max_tokens, temperature, top_p, stop). The model id goes in the address, not here. */
    public static ObjectNode request(JsonNode body) {
        ObjectNode out = J.createObjectNode();
        ArrayNode system = J.createArrayNode(), messages = J.createArrayNode();
        boolean usesTools = false;
        Map<String, String> idMap = new HashMap<>();
        Set<String> usedIds = new HashSet<>();
        for (JsonNode m : body.path("messages")) {
            String role = m.path("role").asText("user");
            if (role.equals("system") || role.equals("developer")) { String t = text(m.path("content")); if (!t.isBlank()) system.addObject().put("text", t); continue; }
            ArrayNode blocks = J.createArrayNode();
            if (role.equals("tool")) {
                usesTools = true;
                ObjectNode result = blocks.addObject().putObject("toolResult");
                result.put("toolUseId", sanitizeToolUseId(m.path("tool_call_id").asText(""), idMap, usedIds));
                String t = text(m.path("content"));
                result.putArray("content").addObject().put("text", t.isBlank() ? "(nothing)" : t);
                role = "user";   // Converse has no tool role: a tool's result is something the user side says
            } else {
                content(m.path("content"), blocks);
                for (JsonNode call : m.path("tool_calls")) {
                    usesTools = true;
                    ObjectNode use = blocks.addObject().putObject("toolUse");
                    use.put("toolUseId", sanitizeToolUseId(call.path("id").asText(""), idMap, usedIds));
                    use.put("name", call.path("function").path("name").asText(""));
                    use.set("input", object(call.path("function").path("arguments")));
                }
                if (!role.equals("assistant")) role = "user";
            }
            if (blocks.isEmpty()) blocks.addObject().put("text", "(nothing)");   // Converse refuses a message with no content
            // Converse wants the two sides to take turns: what one side says in several messages becomes one message
            JsonNode last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
            if (last != null && last.path("role").asText().equals(role)) ((ArrayNode) last.path("content")).addAll(blocks);
            else { ObjectNode msg = messages.addObject(); msg.put("role", role); msg.set("content", blocks); }
        }
        if (!messages.isEmpty() && messages.get(0).path("role").asText().equals("assistant")) { ObjectNode first = J.createObjectNode(); first.put("role", "user"); first.putArray("content").addObject().put("text", "(continue)"); messages.insert(0, first); }
        if (!system.isEmpty()) out.set("system", system);
        out.set("messages", messages);
        ObjectNode inference = J.createObjectNode();
        if (body.path("max_tokens").isNumber()) inference.put("maxTokens", body.path("max_tokens").asInt());
        else if (body.path("max_completion_tokens").isNumber()) inference.put("maxTokens", body.path("max_completion_tokens").asInt());
        if (body.path("temperature").isNumber()) inference.put("temperature", body.path("temperature").asDouble());
        if (body.path("top_p").isNumber()) inference.put("topP", body.path("top_p").asDouble());
        if (body.path("stop").isArray()) { ArrayNode s = inference.putArray("stopSequences"); body.path("stop").forEach(x -> s.add(x.asText())); }
        else if (body.path("stop").isTextual()) inference.putArray("stopSequences").add(body.path("stop").asText());
        if (!inference.isEmpty()) out.set("inferenceConfig", inference);
        ArrayNode tools = J.createArrayNode();
        for (JsonNode t : body.path("tools")) {
            JsonNode f = t.path("function");
            if (f.path("name").asText("").isBlank()) continue;
            ObjectNode spec = tools.addObject().putObject("toolSpec");
            spec.put("name", f.path("name").asText());
            String d = f.path("description").asText(""); spec.put("description", d.isBlank() ? f.path("name").asText() : d);
            JsonNode schema = f.path("parameters").isObject() ? f.path("parameters") : J.createObjectNode().put("type", "object");
            spec.putObject("inputSchema").set("json", schema);
        }
        if (!tools.isEmpty()) {
            ObjectNode config = out.putObject("toolConfig");
            config.set("tools", tools);
            JsonNode choice = body.path("tool_choice");
            if (choice.isTextual() && choice.asText().equals("required")) config.putObject("toolChoice").putObject("any");
            else if (choice.isObject() && !choice.path("function").path("name").asText("").isBlank()) config.putObject("toolChoice").putObject("tool").put("name", choice.path("function").path("name").asText());
            // "auto" is Converse's own default, and it has no "none": the tools stay, because the history may hold their calls
        } else if (usesTools) throw new IllegalArgumentException("the conversation holds tool calls but the request lists no tools: Converse needs the tools to read them");
        return out;
    }

    /** The same request without a forced tool choice: some models on Bedrock take tools but not a choice among them. */
    public static ObjectNode withoutToolChoice(ObjectNode converseRequest) {
        ObjectNode copy = converseRequest.deepCopy();
        if (copy.path("toolConfig").isObject()) ((ObjectNode) copy.path("toolConfig")).remove("toolChoice");
        return copy;
    }

    /** Converse's answer as a chat completion. */
    public static ObjectNode response(JsonNode converse, String model) {
        StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
        ArrayNode calls = J.createArrayNode();
        for (JsonNode block : converse.path("output").path("message").path("content")) {
            if (block.has("text")) text.append(block.path("text").asText(""));
            else if (block.has("toolUse")) {
                JsonNode use = block.path("toolUse");
                ObjectNode call = calls.addObject();
                call.put("id", use.path("toolUseId").asText("")); call.put("type", "function");
                ObjectNode f = call.putObject("function");
                f.put("name", use.path("name").asText(""));
                f.put("arguments", use.path("input").isMissingNode() || use.path("input").isNull() ? "{}" : use.path("input").toString());
            } else if (block.has("reasoningContent")) reasoning.append(block.path("reasoningContent").path("reasoningText").path("text").asText(""));
        }
        ObjectNode out = J.createObjectNode();
        out.put("object", "chat.completion"); out.put("model", model);
        ObjectNode choice = out.putArray("choices").addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        if (text.length() > 0 || calls.isEmpty()) message.put("content", text.toString()); else message.putNull("content");
        if (reasoning.length() > 0) message.put("reasoning_content", reasoning.toString());
        if (!calls.isEmpty()) message.set("tool_calls", calls);
        choice.put("finish_reason", finishReason(converse.path("stopReason").asText("")));
        JsonNode u = converse.path("usage");
        if (u.isObject() && !u.isEmpty()) putUsage(out, u);
        return out;
    }

    private static String finishReason(String stopReason) {
        return switch (stopReason == null ? "" : stopReason) {
            case "tool_use" -> "tool_calls";
            case "max_tokens" -> "length";
            case "content_filtered", "guardrail_intervened" -> "content_filter";
            default -> "stop";
        };
    }

    private static void putUsage(ObjectNode out, JsonNode u) {
        ObjectNode usage = out.putObject("usage");
        long in = u.path("inputTokens").asLong(0), outTokens = u.path("outputTokens").asLong(0);
        usage.put("prompt_tokens", in);
        usage.put("completion_tokens", outTokens);
        usage.put("total_tokens", u.path("totalTokens").asLong(in + outTokens));
        if (u.hasNonNull("cacheReadInputTokens")) usage.put("cache_read_input_tokens", u.path("cacheReadInputTokens").asLong(0));
        if (u.hasNonNull("cacheWriteInputTokens")) usage.put("cache_creation_input_tokens", u.path("cacheWriteInputTokens").asLong(0));
    }

    /**
     * An EventStream reply from Bedrock {@code /converse-stream}, emitting text, thinking, and finishing-tool summary
     * deltas live while assembling the exact same chat-completion shape as {@link #response(JsonNode, String)}.
     */
    public static final class Reply {
        private record ToolCall(String id, String name) { }

        private final Consumer<String> onText;
        private final Consumer<String> onThinking;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final TreeMap<Integer, ToolCall> toolCalls = new TreeMap<>();
        private final TreeMap<Integer, StringBuilder> toolInputBufs = new TreeMap<>();
        private final Map<Integer, SummaryStream> summaries = new HashMap<>();
        private String stopReason = "";
        private JsonNode usage;
        private boolean started;
        private boolean complete;
        private String error;
        private String errorType;

        public Reply(Consumer<String> onText, Consumer<String> onThinking) {
            this.onText = onText;
            this.onThinking = onThinking;
        }

        /** Processes one decoded AWS EventStream frame; keeps reading past {@code messageStop} so trailing {@code metadata} usage is captured. */
        public void frame(EventStream.Frame frame) {
            String msgType = frame.messageType();
            if ("exception".equals(msgType)) {
                errorType = frame.exceptionType();
                String msg = "";
                try {
                    JsonNode n = frame.json(J);
                    msg = n.path("message").asText(n.path("Message").asText(""));
                } catch (IOException ignored) {
                    if (frame.payload() != null && frame.payload().length > 0) {
                        msg = new String(frame.payload(), StandardCharsets.UTF_8);
                    }
                }
                error = !msg.isBlank() ? msg : (!errorType.isBlank() ? errorType : "stream exception");
                return;
            }
            if ("error".equals(msgType)) {
                errorType = frame.headers().getOrDefault(":error-code", "");
                String msg = frame.headers().getOrDefault(":error-message", "");
                if (msg.isBlank() && frame.payload() != null && frame.payload().length > 0) {
                    try {
                        JsonNode n = frame.json(J);
                        msg = n.path("message").asText(n.path("Message").asText(""));
                    } catch (IOException ignored) {
                        msg = new String(frame.payload(), StandardCharsets.UTF_8);
                    }
                }
                error = !msg.isBlank() ? msg : (!errorType.isBlank() ? errorType : "stream error");
                return;
            }
            if (!"event".equals(msgType)) return;
            JsonNode p;
            try { p = frame.json(J); } catch (IOException ignored) { return; }
            switch (frame.eventType()) {
                case "messageStart" -> { }
                case "contentBlockStart" -> {
                    started = true;
                    int idx = p.path("contentBlockIndex").asInt(0);
                    JsonNode tu = p.path("start").path("toolUse");
                    if (tu.isObject()) {
                        toolCalls.put(idx, new ToolCall(tu.path("toolUseId").asText(""), tu.path("name").asText("")));
                        toolInputBufs.computeIfAbsent(idx, k -> new StringBuilder());
                    }
                }
                case "contentBlockDelta" -> {
                    started = true;
                    int idx = p.path("contentBlockIndex").asInt(0);
                    JsonNode delta = p.path("delta");
                    if (delta.has("text")) {
                        String s = delta.path("text").asText("");
                        if (!s.isEmpty()) {
                            text.append(s);
                            if (onText != null) onText.accept(s);
                        }
                    }
                    JsonNode rc = delta.path("reasoningContent");
                    if (rc.isObject()) {
                        String s = rc.path("text").asText("");
                        if (s.isEmpty()) s = rc.path("reasoningText").path("text").asText("");
                        if (!s.isEmpty()) {
                            reasoning.append(s);
                            if (onThinking != null) onThinking.accept(s);
                        }
                    }
                    JsonNode tu = delta.path("toolUse");
                    if (tu.isObject()) {
                        String frag = tu.path("input").asText("");
                        if (!frag.isEmpty()) {
                            toolInputBufs.computeIfAbsent(idx, k -> new StringBuilder()).append(frag);
                            if (onText != null) {
                                ToolCall tc = toolCalls.get(idx);
                                if (tc != null && ("task_done".equals(tc.name) || "task_blocked".equals(tc.name))) {
                                    // The coding loop runs with tool_choice=required so prose arrives inside the finishing tool's arguments.
                                    summaries.computeIfAbsent(idx, k -> new SummaryStream(
                                            "task_done".equals(tc.name) ? "summary" : "reason", onText)).feed(frag);
                                }
                            }
                        }
                    }
                }
                case "contentBlockStop" -> { }
                case "messageStop" -> {
                    stopReason = p.path("stopReason").asText("");
                    complete = true;
                }
                case "metadata" -> {
                    if (p.path("usage").isObject()) usage = p.path("usage").deepCopy();
                }
                default -> { }
            }
        }

        public boolean started() { return started; }
        public boolean complete() { return complete; }
        public String error() { return error; }
        public String errorType() { return errorType; }

        /** Produces the exact same OpenAI-style chat completion shape as {@link Converse#response(JsonNode, String)}. */
        public ObjectNode toChatCompletion(String model) {
            ArrayNode calls = J.createArrayNode();
            for (var entry : toolCalls.entrySet()) {
                int idx = entry.getKey();
                ToolCall tc = entry.getValue();
                ObjectNode call = calls.addObject();
                call.put("id", tc.id);
                call.put("type", "function");
                ObjectNode f = call.putObject("function");
                f.put("name", tc.name);
                StringBuilder buf = toolInputBufs.get(idx);
                String raw = buf == null ? "" : buf.toString();
                f.put("arguments", raw.isBlank() ? "{}" : raw);
            }
            ObjectNode out = J.createObjectNode();
            out.put("object", "chat.completion");
            out.put("model", model);
            ObjectNode choice = out.putArray("choices").addObject();
            choice.put("index", 0);
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            if (text.length() > 0 || calls.isEmpty()) message.put("content", text.toString());
            else message.putNull("content");
            if (reasoning.length() > 0) message.put("reasoning_content", reasoning.toString());
            if (!calls.isEmpty()) message.set("tool_calls", calls);
            choice.put("finish_reason", finishReason(stopReason));
            // Omit usage when Bedrock sent no metadata frame so Ceiling does not settle the call as $0.00.
            if (usage != null && !usage.isEmpty()) putUsage(out, usage);
            return out;
        }
    }

    /** A message's content as Converse blocks: text, and a picture given as a data: address. */
    private static void content(JsonNode content, ArrayNode blocks) {
        if (content.isTextual()) { if (!content.asText().isBlank()) blocks.addObject().put("text", content.asText()); return; }
        for (JsonNode part : content) {
            String type = part.path("type").asText("");
            if (type.equals("text")) { if (!part.path("text").asText("").isBlank()) blocks.addObject().put("text", part.path("text").asText()); }
            else if (type.equals("image_url")) {
                String url = part.path("image_url").path("url").asText("");
                Matcher m = Pattern.compile("^data:image/(png|jpe?g|gif|webp);base64,(.+)$", Pattern.DOTALL).matcher(url);
                if (!m.matches()) throw new IllegalArgumentException("Bedrock takes a picture as its data, not as a web address: fetch the picture and send it as a data: address");
                ObjectNode image = blocks.addObject().putObject("image");
                image.put("format", m.group(1).equals("jpg") ? "jpeg" : m.group(1));
                image.putObject("source").put("bytes", m.group(2).replaceAll("\\s+", ""));
            }
        }
    }

    private static String text(JsonNode content) {
        if (content.isTextual()) return content.asText();
        StringBuilder b = new StringBuilder();
        for (JsonNode part : content) if (part.path("type").asText("").equals("text")) b.append(part.path("text").asText(""));
        return b.toString();
    }

    /**
     * Sanitizes tool call IDs to Bedrock Converse's {@code [A-Za-z0-9_-]} character set consistently across
     * {@code toolUse} and {@code toolResult} so switching mid-session from another provider never 400s.
     */
    private static String sanitizeToolUseId(String raw, Map<String, String> mapped, Set<String> used) {
        String key = raw == null ? "" : raw.strip();
        String existing = mapped.get(key);
        if (existing != null) return existing;
        String base = key.replaceAll("[^A-Za-z0-9_-]", "_");
        if (base.isEmpty()) base = "call";
        if (base.length() > 64) base = base.substring(0, 64);
        String candidate = base;
        int suffix = 2;
        while (!used.add(candidate)) {
            String tag = "_" + suffix++;
            String prefix = base.length() + tag.length() > 64 ? base.substring(0, 64 - tag.length()) : base;
            candidate = prefix + tag;
        }
        mapped.put(key, candidate);
        return candidate;
    }

    /** A tool call's arguments arrive as JSON written in a string; Converse wants the object itself. */
    private static JsonNode object(JsonNode arguments) {
        if (arguments.isObject()) return arguments;
        String s = arguments.asText("").strip();
        if (s.isEmpty()) return J.createObjectNode();
        try { JsonNode n = J.readTree(s); return n.isObject() ? n : J.createObjectNode().set("value", n); }
        catch (Exception e) { return J.createObjectNode().put("_unparsed", s); }
    }
}
