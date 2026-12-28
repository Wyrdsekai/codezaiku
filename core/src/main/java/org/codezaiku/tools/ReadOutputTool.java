package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Search or inspect specific line ranges of truncated command outputs stored in {@link OutputStore}
 * so the model does not re-run long builds or test suites just to see omitted lines.
 */
public final class ReadOutputTool implements Tool {

    private final OutputStore store;

    public ReadOutputTool(OutputStore store) {
        this.store = store;
    }

    @Override
    public String name() {
        return "read_output";
    }

    @Override
    public String description() {
        return "Search or inspect a truncated command output saved in the session scratch store by its id "
                + "(such as out-1). Pass pattern for a case-insensitive regex/substring search with 1-based line "
                + "numbers, or start_line and end_line (1-based inclusive, default 1..200) to slice a line range "
                + "without re-running the command.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("id").put("type", "string")
                .put("description", "Saved output id from a truncated command result (e.g. out-1).");
        props.putObject("pattern").put("type", "string")
                .put("description", "Optional case-insensitive regex or substring to filter matching lines.");
        props.putObject("start_line").put("type", "integer")
                .put("description", "Optional 1-based first line to inspect (default 1).");
        props.putObject("end_line").put("type", "integer")
                .put("description", "Optional 1-based last line to inspect (default 200).");
        p.putArray("required").add("id");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        String id = args.path("id").asText("");
        String pattern = args.hasNonNull("pattern") ? args.path("pattern").asText("") : null;
        int startLine = args.path("start_line").asInt(0);
        int endLine = args.path("end_line").asInt(0);
        return store.read(id, pattern, startLine, endLine, OutputStore.DEFAULT_MAX_CHARS);
    }
}
