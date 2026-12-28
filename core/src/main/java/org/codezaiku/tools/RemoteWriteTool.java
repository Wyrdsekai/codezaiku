package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;

/**
 * {@code remote_write}: create or overwrite a file on an attached remote host atomically after
 * diff/preview confirmation and pre-image backup ({@link RemoteOutside#write}). Uses argument name
 * {@code path} so source-aware redaction applies.
 */
public final class RemoteWriteTool implements Tool {
    private final Path root;

    public RemoteWriteTool(Path root) {
        this.root = root;
    }

    @Override
    public String name() {
        return "remote_write";
    }

    @Override
    public String description() {
        return "Create or overwrite a text file on an attached remote host over SSH. Previews a "
                + "unified diff for confirmation, backs up prior content for undo, and writes "
                + "atomically.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("path").put("type", "string")
                .put("description", "Path of the file to create or overwrite on the remote host.");
        p.putObject("content").put("type", "string")
                .put("description", "Full text content to write to the remote file.");
        s.putArray("required").add("path").add("content");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String path = args.path("path").asText("");
        String content = args.has("content") ? args.path("content").asText("") : null;
        return RemoteOutside.write(root, host, path, content);
    }
}
