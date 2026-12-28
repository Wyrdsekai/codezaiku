package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;

/**
 * {@code remote_edit}: apply a unique-match (with forgiving fallback) text edit to a file on an
 * attached remote host after showing the exact unified diff for user confirmation
 * ({@link RemoteOutside#edit}). Uses argument name {@code path} so source-aware redaction applies.
 */
public final class RemoteEditTool implements Tool {
    private final Path root;

    public RemoteEditTool(Path root) {
        this.root = root;
    }

    @Override
    public String name() {
        return "remote_edit";
    }

    @Override
    public String description() {
        return "Replace a unique occurrence of old_string with new_string in a file on an attached "
                + "remote host. Shows a unified diff for confirmation, backs up the prior content "
                + "for undo, preserves CRLF line endings, and writes atomically over SSH.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("path").put("type", "string")
                .put("description", "Path of the file to edit on the remote host.");
        p.putObject("old_string").put("type", "string")
                .put("description", "Existing text to replace (include surrounding context so it is unique).");
        p.putObject("new_string").put("type", "string")
                .put("description", "Replacement text.");
        s.putArray("required").add("path").add("old_string").add("new_string");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String path = args.path("path").asText("");
        String oldS = args.path("old_string").asText("");
        String newS = args.path("new_string").asText("");
        return RemoteOutside.edit(root, host, path, oldS, newS);
    }
}
