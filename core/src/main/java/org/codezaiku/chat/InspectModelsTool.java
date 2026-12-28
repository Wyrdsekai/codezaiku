package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.Tool;

/**
 * Read-only chat tool to inspect active model settings, saved models, live local endpoints,
 * user-named remote endpoints, local {@code .gguf} files, and CodeZaiku's {@code llama-swap} catalog.
 */
final class InspectModelsTool implements Tool {
    static final String NAME = "inspect_models";

    private final ChatModelControl control;

    InspectModelsTool(ChatModelControl control) {
        this.control = control;
    }

    @Override public String name() { return NAME; }

    @Override public String description() {
        return "Inspect the active chat model/effort/thinking settings, all saved models (hosted and local, with "
                + "key status and prices), and optionally scan running local servers (Ollama, LM Studio, llama-swap, "
                + "llama.cpp), probe a user-named remote model server URL, or list local .gguf files and curated "
                + "downloadable local models. Read-only; safe in every mode.";
    }

    @Override public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("scan_local").put("type", "boolean")
                .put("description", "Scan common local ports (8211, 11434, 8200, 8080, 1234, 8000, 5000) for running model servers.");
        props.putObject("probe_url").put("type", "string")
                .put("description", "Optional HTTP(S) model server URL or host:port named by the user to probe (/v1/models and /api/tags).");
        props.putObject("include_local_files").put("type", "boolean")
                .put("description", "Include local .gguf files in ~/models, llama-swap configured/loaded models, and curated downloadable rows.");
        return p;
    }

    @Override public String execute(JsonNode args) {
        boolean scanLocal = args != null && args.path("scan_local").asBoolean(false);
        String probeUrl = args == null ? null : args.path("probe_url").asText(null);
        boolean includeLocal = args != null && args.path("include_local_files").asBoolean(false);
        return control.inspect(scanLocal, probeUrl, includeLocal);
    }
}
