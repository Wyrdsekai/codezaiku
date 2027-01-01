package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.exec.RemoteTarget;

import java.nio.file.Path;

/**
 * {@code remote_exec}: execute a shell command on an attached remote machine over SSH outside the
 * sandbox ({@link RemoteOutside#exec}). Read-only vs mutating classification, kill-switch checks,
 * interactive confirmation, secret redaction, output spilling, and fencing all happen in
 * {@link RemoteOutside}.
 */
public final class RemoteExecTool implements Tool {
    private final Path root;
    private final boolean readOnlyOnly;

    public RemoteExecTool(Path root) {
        this(root, false);
    }

    public RemoteExecTool(Path root, boolean readOnlyOnly) {
        this.root = root;
        this.readOnlyOnly = readOnlyOnly;
    }

    @Override
    public String name() {
        return "remote_exec";
    }

    @Override
    public String description() {
        return (readOnlyOnly ? "Run a read-only diagnostic command" : "Run a command")
                + " on an attached remote host over SSH. Only hosts explicitly attached to "
                + "the session are allowed; omit host to use the active remote host. Output is "
                + "redacted and fenced as untrusted data.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("command").put("type", "string")
                .put("description", "Shell command to execute on the remote host.");
        p.putObject("cwd").put("type", "string")
                .put("description", "Optional remote working directory.");
        p.putObject("timeout").put("type", "integer")
                .put("description", "Optional timeout in seconds (default 120, max 1800).");
        s.putArray("required").add("command");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String command = args.path("command").asText("");
        if (readOnlyOnly && !RemoteTarget.isReadOnly(RemoteTarget.Os.LINUX, command)) {
            return "DENIED: remote_exec is in read-only mode — mutating command refused: " + command;
        }
        String cwd = args.hasNonNull("cwd") ? args.path("cwd").asText("") : null;
        int timeout = args.path("timeout").asInt(0);
        return RemoteOutside.exec(root, host, command, cwd, timeout);
    }
}
