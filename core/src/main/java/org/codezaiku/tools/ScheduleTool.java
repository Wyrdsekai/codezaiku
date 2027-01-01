package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;

import java.nio.file.Path;

/**
 * Schedules a one-shot timer (with optional early cancellation and $0 file-probe trigger) or a
 * bounded recurring check-in. Replaces shell {@code sleep} polling for long-running training,
 * build, hardware-in-the-loop, and async ResearchZosho jobs.
 */
public final class ScheduleTool implements Tool {

    public static final String NAME = "schedule";

    private final ChatTasks tasks;
    private final PathScope scope;

    public ScheduleTool(ChatTasks tasks, PathScope scope) {
        this.tasks = tasks;
        this.scope = scope;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Schedule a one-shot timer (duration_seconds) or a recurring check-in (every_seconds) that "
                + "wakes you up with 'prompt'. Use this instead of shell sleep loops when monitoring long "
                + "training runs, remote jobs, or async research jobs. Set cancel_on ('any' or 'task-N') "
                + "so a completion cancels the fallback timer early, or probe_path to wake immediately at $0 "
                + "when a result file appears or changes. Cancel active timers with manage_task(action='kill').";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("prompt").put("type", "string")
                .put("description", "Reminder / action prompt delivered when the timer fires.");
        props.putObject("duration_seconds").put("type", "integer")
                .put("description", "Seconds to wait for a one-shot timer (mutually exclusive with every_seconds).");
        props.putObject("every_seconds").put("type", "integer")
                .put("description", "Interval in seconds for a recurring check-in (mutually exclusive with duration_seconds).");
        props.putObject("max_iterations").put("type", "integer")
                .put("description", "Maximum triggers for a recurring schedule (default 10, max 60).");
        props.putObject("cancel_on").put("type", "string")
                .put("description", "One-shot timer only: cancel early when a matching event arrives ('never', 'any', or 'task-N').");
        props.putObject("probe_path").put("type", "string")
                .put("description", "Optional workspace-relative file path; creation or modification wakes the timer early at $0.");
        p.putArray("required").add("prompt");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        String prompt = args.path("prompt").asText("").strip();
        if (prompt.isEmpty()) return "ERROR: prompt is required.";

        boolean hasDur = args.has("duration_seconds") && !args.get("duration_seconds").isNull();
        boolean hasEvery = args.has("every_seconds") && !args.get("every_seconds").isNull();
        if (hasDur == hasEvery) {
            return "ERROR: specify exactly one of duration_seconds (one-shot) or every_seconds (recurring).";
        }

        Path probePath = null;
        String rawProbe = args.path("probe_path").asText("").strip();
        if (!rawProbe.isEmpty()) {
            try {
                probePath = scope != null ? scope.resolve(rawProbe) : Path.of(rawProbe);
            } catch (IllegalArgumentException e) {
                return "ERROR: invalid probe_path: " + e.getMessage();
            }
        }

        if (hasDur) {
            int dur = args.path("duration_seconds").asInt(0);
            String cancelOn = args.path("cancel_on").asText("never").strip();
            try {
                ChatTasks.Job j = tasks.scheduleOneShot(dur, prompt, cancelOn, probePath);
                return "scheduled one-shot timer task-" + j.id + " (" + dur + "s"
                        + (cancelOn.isEmpty() || "never".equalsIgnoreCase(cancelOn) ? "" : ", cancel_on=" + cancelOn)
                        + (probePath == null ? "" : ", probe_path=" + rawProbe)
                        + "). End your turn to wait for notifications, or cancel with manage_task(action='kill', task_id='task-" + j.id + "').";
            } catch (IllegalArgumentException e) {
                return "ERROR: " + e.getMessage();
            }
        }

        int every = args.path("every_seconds").asInt(0);
        int maxIter = args.path("max_iterations").asInt(10);
        try {
            ChatTasks.Job j = tasks.scheduleRecurring(every, maxIter, prompt);
            return "scheduled recurring check-in task-" + j.id + " (every " + every + "s, up to " + Math.max(1, Math.min(60, maxIter))
                    + " ticks). Cancel with manage_task(action='kill', task_id='task-" + j.id + "').";
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
    }
}
