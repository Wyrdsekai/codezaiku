package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.Tool;

/**
 * Chat tool to switch the session's active model/endpoint, load or install a local model, adjust
 * reasoning effort or thinking display, or save/remove named models — always gated by explicit user
 * confirmation via {@link ChatConsent#modelAct}.
 */
final class SwitchModelTool implements Tool {
    static final String NAME = "switch_model";

    private final ChatModelControl control;

    SwitchModelTool(ChatModelControl control) {
        this.control = control;
    }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "Switch the active chat model/server, load or install a local model (Ollama, LM Studio, local .gguf, "
                + "or curated llama-swap row), unload the local model, change reasoning effort or thinking display, "
                + "or save/remove named models. ONLY call this when the user explicitly asks to change, load, "
                + "configure, save, or remove a model — never switch to a hosted or paid model on your own initiative. "
                + "Changes are session-only by default unless make_default=true or save_as is requested. Always asks "
                + "the user for confirmation; if switching mid-turn, the new model takes over immediately.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode act = props.putObject("action");
        act.put("type", "string");
        var en = act.putArray("enum");
        for (String a : new String[]{"switch", "load_local", "unload_local", "configure", "save", "remove"}) en.add(a);
        act.put("description", "Operation: switch (default), load_local, unload_local, configure (effort/thinking), save, or remove.");
        props.putObject("target").put("type", "string")
                .put("description", "Saved model name, 'auto', 'default', provider word (anthropic, openai, openrouter, gemini, deepseek, bedrock...), endpoint URL or host:port, curated local row (e.g. qwen3.5-9b, gemma-4-e4b), or local .gguf path.");
        props.putObject("model_id").put("type", "string")
                .put("description", "Explicit model ID on the target server or provider (auto-selected if an endpoint serves one model).");
        props.putObject("effort").put("type", "string")
                .put("description", "Optional reasoning effort override: default, off, on, low, medium, or high.");
        props.putObject("thinking").put("type", "boolean")
                .put("description", "Optional toggle for showing streamed model reasoning.");
        props.putObject("web").put("type", "boolean")
                .put("description", "Optional toggle for enabling/disabling chat web_search and web_fetch tools for this session.");
        props.putObject("save_as").put("type", "string")
                .put("description", "Optional alias to persist this model in ~/.codezaiku/config (letters, digits, hyphens).");
        props.putObject("make_default").put("type", "boolean")
                .put("description", "When true, also update persistent default drive/model (default false: session-only).");
        props.putObject("prices").put("type", "string")
                .put("description", "Optional prices per million tokens when saving (in/out or in/out/cache).");
        props.putObject("cap").put("type", "string")
                .put("description", "Optional monthly USD cap when saving.");
        props.putObject("tier").put("type", "string")
                .put("description", "Optional tier (A, B, or C) when saving.");
        props.putObject("note").put("type", "string")
                .put("description", "Optional note when saving.");
        props.putObject("gpu").put("type", "string")
                .put("description", "Optional GPU index or 'all' when installing/adding a local model.");
        props.putObject("idle_minutes").put("type", "integer")
                .put("description", "Optional idle unload minutes when installing/adding a local model.");
        props.putObject("ctx").put("type", "integer")
                .put("description", "Optional context window size when adding a local GGUF model.");
        props.putObject("parallel").put("type", "integer")
                .put("description", "Optional parallel slots when adding a local GGUF model.");
        props.putObject("reason").put("type", "string")
                .put("description", "Short note explaining what the user asked for.");
        return p;
    }

    @Override public String execute(JsonNode args) {
        if (args == null) return "ERROR: missing arguments";
        Boolean thinking = args.has("thinking") && !args.get("thinking").isNull()
                ? args.get("thinking").asBoolean() : null;
        Boolean web = args.has("web") && !args.get("web").isNull()
                ? args.get("web").asBoolean() : null;
        Integer idle = args.has("idle_minutes") && args.get("idle_minutes").isInt()
                ? args.get("idle_minutes").asInt() : null;
        Integer ctx = args.has("ctx") && args.get("ctx").isInt()
                ? args.get("ctx").asInt() : null;
        Integer parallel = args.has("parallel") && args.get("parallel").isInt()
                ? args.get("parallel").asInt() : null;
        var req = new ChatModelControl.SwitchRequest(
                text(args, "action"),
                text(args, "target"),
                text(args, "model_id"),
                text(args, "effort"),
                thinking,
                web,
                text(args, "save_as"),
                args.path("make_default").asBoolean(false),
                text(args, "prices"),
                text(args, "cap"),
                text(args, "tier"),
                text(args, "note"),
                text(args, "gpu"),
                idle,
                ctx,
                parallel,
                text(args, "reason"));
        return control.executeSwitch(req, false);
    }

    private static String text(JsonNode args, String field) {
        JsonNode n = args.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }
}
