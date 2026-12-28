package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.Tool;

/**
 * One-off second-opinion chat tool: asks another saved, hosted, or user-named model a single
 * tool-free question without changing the session's active model. Always user-confirmed.
 */
final class ConsultModelTool implements Tool {
    static final String NAME = "consult_model";

    private final ChatModelControl control;

    ConsultModelTool(ChatModelControl control) {
        this.control = control;
    }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "Ask another model (saved name, 'auto', provider + model_id, or a user-named endpoint URL) "
                + "for a one-off second opinion or review WITHOUT switching this session's active model. "
                + "ONLY call when the user asks to consult or get a second opinion from another model. "
                + "Always asks the user for confirmation and redacts secrets before sending.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("target").put("type", "string")
                .put("description", "Saved model name, 'auto', provider word, or user-named endpoint URL/host:port.");
        props.putObject("model_id").put("type", "string")
                .put("description", "Optional explicit model ID on that provider or endpoint.");
        props.putObject("question").put("type", "string")
                .put("description", "Self-contained question and any relevant code/context to send to the consulted model.");
        props.putObject("effort").put("type", "string")
                .put("description", "Optional reasoning effort for this call: default, off, on, low, medium, or high.");
        props.putObject("max_tokens").put("type", "integer")
                .put("description", "Optional max output tokens (default 2048, max 8192).");
        p.putArray("required").add("target").add("question");
        return p;
    }

    @Override public String execute(JsonNode args) {
        if (args == null) return "ERROR: missing arguments";
        Integer maxTokens = args.has("max_tokens") && args.get("max_tokens").isInt()
                ? args.get("max_tokens").asInt() : null;
        var req = new ChatModelControl.ConsultRequest(
                text(args, "target"),
                text(args, "model_id"),
                text(args, "question"),
                text(args, "effort"),
                maxTokens);
        return control.consult(req);
    }

    private static String text(JsonNode args, String field) {
        JsonNode n = args.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }
}
