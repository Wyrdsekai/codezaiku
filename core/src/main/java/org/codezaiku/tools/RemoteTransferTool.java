package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;

/**
 * {@code remote_transfer}: push or pull files between a local path confined by {@link PathScope}
 * and an attached remote host using {@code rsync} (with {@code --dry-run} preview) or {@code scp}
 * fallback ({@link RemoteOutside#transfer}).
 */
public final class RemoteTransferTool implements Tool {
    private final Path root;
    private final PathScope scope;

    public RemoteTransferTool(PathScope scope) {
        this(scope.root(), scope);
    }

    public RemoteTransferTool(Path root, PathScope scope) {
        this.root = root;
        this.scope = scope;
    }

    @Override
    public String name() {
        return "remote_transfer";
    }

    @Override
    public String description() {
        return "Push or pull files or directories between the local project (confined by PathScope) "
                + "and an attached remote host. Uses rsync with a dry-run preview when available on "
                + "both ends, falling back to scp otherwise.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("direction").put("type", "string")
                .put("description", "Transfer direction: 'push' (local to remote) or 'pull' (remote to local).");
        p.putObject("local_path").put("type", "string")
                .put("description", "Local file or directory path (confined to the project root unless permitted).");
        p.putObject("remote_path").put("type", "string")
                .put("description", "Remote file or directory path.");
        p.putObject("method").put("type", "string")
                .put("description", "Optional transport: 'auto' (default), 'rsync', or 'scp'.");
        p.putObject("delete").put("type", "boolean")
                .put("description", "When using rsync, delete extraneous files from the destination directory.");
        s.putArray("required").add("direction").add("local_path").add("remote_path");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String direction = args.path("direction").asText("");
        String localPath = args.path("local_path").asText("");
        String remotePath = args.path("remote_path").asText("");
        String method = args.hasNonNull("method") ? args.path("method").asText("auto") : "auto";
        boolean delete = args.path("delete").asBoolean(false);
        return RemoteOutside.transfer(root, scope, host, direction, localPath, remotePath, method, delete);
    }
}
