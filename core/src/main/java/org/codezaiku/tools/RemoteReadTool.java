package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;

/**
 * {@code remote_read}: read a bounded, source-aware redacted line slice of a file on an attached
 * remote machine ({@link RemoteOutside#read}). Uses argument name {@code path} so
 * {@code FamiliarLoop.FILE_TOOLS} source-aware redaction applies automatically.
 */
public final class RemoteReadTool implements Tool {
    private final Path root;

    public RemoteReadTool(Path root) {
        this.root = root;
    }

    @Override
    public String name() {
        return "remote_read";
    }

    @Override
    public String description() {
        return "Read a text file on an attached remote host over SSH. Returns a bounded line range "
                + "(default lines 1..300, capped at 12k chars), redacted and fenced.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("path").put("type", "string")
                .put("description", "Path of the file on the remote host.");
        p.putObject("start_line").put("type", "integer")
                .put("description", "Optional 1-based first line to read (default 1).");
        p.putObject("end_line").put("type", "integer")
                .put("description", "Optional 1-based last line to read (default start_line + 299).");
        s.putArray("required").add("path");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String path = args.path("path").asText("");
        int startLine = args.path("start_line").asInt(0);
        int endLine = args.path("end_line").asInt(0);
        return RemoteOutside.read(root, host, path, startLine, endLine);
    }
}
