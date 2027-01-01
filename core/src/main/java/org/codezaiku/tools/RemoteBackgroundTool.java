package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;

/**
 * {@code remote_background}: launch a detached long-running command on an attached remote host
 * (such as GPU training, data mining, or a long build) that survives SSH blips, tracks remote PID
 * and log file, integrates with {@code manage_task}, and emits a reactive {@link ChatTasks.WakeEvent}
 * when the job finishes.
 */
public final class RemoteBackgroundTool implements Tool {

    public static final String NAME = "remote_background";

    private final Path root;
    private final ChatTasks tasks;

    public RemoteBackgroundTool(Path root, ChatTasks tasks) {
        this.root = root;
        this.tasks = tasks;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Start a DETACHED long-running command in the background on an attached remote host "
                + "(e.g. GPU training, dataset mining, or a long build). Survives transient SSH drops, "
                + "returns a task-N id immediately, notifies you reactively when it finishes, and can be "
                + "inspected/tailed/killed via manage_task. Use remote_exec for quick commands.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("command").put("type", "string")
                .put("description", "Shell command to run detached on the remote POSIX host.");
        p.putObject("cwd").put("type", "string")
                .put("description", "Optional remote working directory.");
        p.putObject("label").put("type", "string")
                .put("description", "Short label for /tasks and manage_task (e.g. 'train m1 v5 on gpu0').");
        s.putArray("required").add("command");
        return s;
    }

    @Override
    public String execute(JsonNode args) {
        String host = args.path("host").asText("");
        String command = args.path("command").asText("");
        String cwd = args.hasNonNull("cwd") ? args.path("cwd").asText("") : null;
        String label = args.path("label").asText("").strip();
        return RemoteOutside.startBackground(root, tasks, host, command, cwd, label);
    }
}
