package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;

import java.util.List;
import java.util.Locale;

/**
 * Agent tool for inspecting, tailing, sending stdin to, or stopping background tasks,
 * remote detached jobs, async ResearchZosho jobs, subagents, and scheduled timers.
 */
public final class ManageTaskTool implements Tool {

    public static final String NAME = "manage_task";
    private final ChatTasks tasks;
    private final boolean readOnly;

    public ManageTaskTool(ChatTasks tasks, boolean readOnly) {
        this.tasks = tasks;
        this.readOnly = readOnly;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Inspect or control background tasks and active schedules: "
                + "'list' shows every background command, remote job, subagent, RZ job, and timer; "
                + "'status' or 'tail' shows a task's live state, elapsed time, and recent log lines; "
                + "'send_input' delivers stdin to a running interactive task; "
                + "'kill' stops a running task or cancels an active schedule.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode act = props.putObject("action");
        act.put("type", "string");
        ArrayNode vals = act.putArray("enum");
        vals.add("list").add("status").add("tail");
        if (!readOnly) vals.add("send_input").add("kill");
        act.put("description", "Action to perform on background tasks or schedules.");
        props.putObject("task_id").put("type", "string")
                .put("description", "Task id (e.g. '1' or 'task-1'). Required for status, tail, send_input, and kill.");
        props.putObject("input").put("type", "string")
                .put("description", "Input line to write to stdin (for send_input).");
        props.putObject("tail_lines").put("type", "integer")
                .put("description", "Number of recent log lines to return for status/tail (default 40, max 200).");
        p.putArray("required").add("action");
        return p;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String action = args.path("action").asText("").strip().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) return "ERROR: action is required (list, status, tail, send_input, kill).";
        return switch (action) {
            case "list" -> formatList(tasks.all());
            case "status", "tail" -> {
                int id = parseId(args.path("task_id").asText(""));
                if (id <= 0) yield "ERROR: valid task_id is required (e.g. '1' or 'task-1').";
                int lines = Math.max(1, Math.min(200, args.path("tail_lines").asInt(40)));
                yield tasks.statusDetail(id, lines);
            }
            case "send_input" -> {
                if (readOnly) yield "ERROR: send_input is disabled in read-only plan mode.";
                int id = parseId(args.path("task_id").asText(""));
                if (id <= 0) yield "ERROR: valid task_id is required.";
                if (!args.has("input")) yield "ERROR: input is required for send_input.";
                yield tasks.sendInput(id, args.path("input").asText(""));
            }
            case "kill" -> {
                if (readOnly) yield "ERROR: kill is disabled in read-only plan mode.";
                int id = parseId(args.path("task_id").asText(""));
                if (id <= 0) yield "ERROR: valid task_id is required.";
                yield tasks.kill(id);
            }
            default -> "ERROR: unknown action '" + action + "'. Use list, status, tail, send_input, or kill.";
        };
    }

    static int parseId(String raw) {
        if (raw == null || raw.isBlank()) return -1;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("task-")) s = s.substring(5);
        if (s.startsWith("#")) s = s.substring(1);
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String formatList(List<ChatTasks.Job> all) {
        if (all.isEmpty()) return "No background tasks or schedules in this session.";
        StringBuilder sb = new StringBuilder();
        for (ChatTasks.Job j : all) {
            sb.append("task-").append(j.id)
              .append("  [").append(j.kind.name().toLowerCase(Locale.ROOT)).append("]  ")
              .append(j.state())
              .append("  ").append(j.elapsedText())
              .append("  ").append(j.label);
            if (j.state() != ChatTasks.State.RUNNING && j.kind != ChatTasks.Kind.TIMER) {
                sb.append("  (exit ").append(j.exitCode()).append(')');
            }
            if (j.outFile != null) {
                sb.append("  log=").append(j.outFile);
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }
}
