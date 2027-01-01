package org.codezaiku.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.Tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Unified {@code subagent} tool exposed to {@code chat}, {@code web}, and {@code run}.
 *
 * <p>Supports single focused delegation (read-only {@code explore}, web+code+RZ {@code research},
 * isolated git-worktree {@code worker}, or workspace {@code code}) as well as parallel batch fan-out
 * via {@code tasks: [...]} — both synchronously and asynchronously ({@code background: true},
 * emitting a single consolidated {@link ChatTasks.WakeEvent} when the entire batch settles).
 */
public final class SubagentTool implements Tool {

    public static final String NAME = "subagent";
    private static final int MAX_BATCH = 6;

    private final SubagentRunner runner;
    private final ChatTasks tasks; // nullable in non-chat surfaces (run/code)
    private final Path projectRoot;
    private final String defaultDriveUrl;
    private final String defaultModel;
    private final Ceiling ceiling;
    private final boolean readOnlyOnly;

    public SubagentTool(SubagentRunner runner, ChatTasks tasks, Path projectRoot,
                        String defaultDriveUrl, String defaultModel, Ceiling ceiling, boolean readOnlyOnly) {
        this.runner = runner;
        this.tasks = tasks;
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.defaultDriveUrl = defaultDriveUrl;
        this.defaultModel = defaultModel;
        this.ceiling = ceiling;
        this.readOnlyOnly = readOnlyOnly;
    }

    @Override
    public String name() { return NAME; }

    @Override
    public String description() {
        String catalog = SkillRegistry.catalogSummary(projectRoot);
        StringBuilder sb = new StringBuilder();
        sb.append("Run one or more focused subagents in fresh context windows (depth capped at 1, shared spend budget). ");
        if (readOnlyOnly) {
            sb.append("Modes available here: 'explore' (read-only codebase search/reading, default) and 'research' (web + ResearchZosho + codebase investigation). ");
        } else {
            sb.append("Modes: 'explore' (read-only codebase exploration, default, safe in parallel), ")
                    .append("'research' (web + ResearchZosho + codebase investigation), ")
                    .append("'worker' (read/write coding in an isolated git worktree branch, safe in parallel — returns branch + diff for review/merge), ")
                    .append("'code' (read/write directly in this workspace, serialized). ");
        }
        sb.append("Pass either a single 'task' or a 'tasks' array (up to 6 items) to fan out independent work in parallel (e.g., multi-model ensemble review or parallel ablations). ")
                .append("Use `subagent_message` afterwards to continue a completed subagent without losing its context. ");
        if (!catalog.isEmpty()) {
            sb.append("Optional 'skill' parameter activates a specialist subagent:\n").append(catalog);
        }
        return sb.toString().strip();
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("task").put("type", "string")
                .put("description", "Self-contained task for a single subagent (including exact verification criteria).");
        ObjectNode mode = props.putObject("mode");
        mode.put("type", "string");
        ArrayNode modes = mode.putArray("enum");
        modes.add("explore").add("research");
        if (!readOnlyOnly) modes.add("worker").add("code");
        mode.put("description", "Subagent mode: explore (default, read-only), research (web+RZ+code)"
                + (readOnlyOnly ? "." : ", worker (isolated git worktree), code (shared workspace)."));
        props.putObject("skill").put("type", "string")
                .put("description", "Optional specialist skill name (e.g. 'ui-designer', 'ui-critic', 'verifier', 'rz-researcher', 'ml-engineer', 'data-scientist', 'reviewer', 'sre').");
        props.putObject("label").put("type", "string")
                .put("description", "Short label shown in status/agent lists.");
        props.putObject("model").put("type", "string")
                .put("description", "Optional saved model name, role ('director', 'fast', 'vision', 'code'), or 'auto'.");
        props.putObject("max_turns").put("type", "integer")
                .put("description", "Turn budget (default 20 explore, 16 research, 35 worker; max 100).");
        if (tasks != null) {
            props.putObject("background").put("type", "boolean")
                    .put("description", "If true, launch the single task or parallel batch in background and receive one consolidated wakeup when done (default false).");
        }
        ObjectNode batch = props.putObject("tasks");
        batch.put("type", "array")
                .put("description", "Optional parallel batch of up to 6 subagent tasks; each item has {task, mode?, skill?, label?, model?, max_turns?}.");
        ObjectNode item = batch.putObject("items");
        item.put("type", "object");
        ObjectNode ip = item.putObject("properties");
        ip.putObject("task").put("type", "string");
        ip.putObject("mode").put("type", "string");
        ip.putObject("skill").put("type", "string");
        ip.putObject("label").put("type", "string");
        ip.putObject("model").put("type", "string");
        ip.putObject("max_turns").put("type", "integer");
        item.putArray("required").add("task");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        if (SubagentRunner.inSubagent()) {
            return "ERROR: subagent cannot be called from inside another subagent (max_depth = 1).";
        }
        boolean background = tasks != null && args.path("background").asBoolean(false);
        JsonNode batchNode = args.path("tasks");
        if (batchNode.isArray() && !batchNode.isEmpty()) {
            if (batchNode.size() > MAX_BATCH) {
                return "ERROR: at most " + MAX_BATCH + " parallel subagent tasks may be launched per call.";
            }
            List<SubagentRunner.Request> reqs = new ArrayList<>();
            for (JsonNode item : batchNode) {
                SubagentRunner.Request req = parseRequest(item, args);
                if (req == null) return "ERROR: each item in 'tasks' must include a non-empty 'task' string.";
                if (readOnlyOnly && !req.mode().readOnly()) {
                    return "ERROR: mutating subagent mode '" + req.mode().id() + "' is not permitted in read-only mode.";
                }
                reqs.add(req);
            }
            if (background) {
                Path log = projectRoot.resolve(".codezaiku").resolve("subagent-batch-" + System.currentTimeMillis() + ".log");
                String label = "subagent batch (" + reqs.size() + " tasks)";
                final ChatTasks.Job[] jobRef = new ChatTasks.Job[1];
                Thread t = new Thread(() -> {
                    List<SubagentRunner.Result> results = runner.runAll(reqs);
                    boolean allOk = results.stream().allMatch(SubagentRunner.Result::ok);
                    String combined = formatBatch(results);
                    String summary = combined.length() > 1400 ? combined.substring(0, 1400) + "…" : combined;
                    tasks.complete(jobRef[0], allOk, summary);
                }, "cz-subagent-batch-bg");
                t.setDaemon(true);
                jobRef[0] = tasks.startExternal(label, log, t);
                t.start();
                return "started background " + label + " as task-" + jobRef[0].id
                        + ". You will receive one consolidated wakeup when all " + reqs.size() + " subagents finish.";
            }
            return formatBatch(runner.runAll(reqs));
        }

        SubagentRunner.Request req = parseRequest(args, args);
        if (req == null) return "ERROR: provide either 'task' or a non-empty 'tasks' array.";
        if (readOnlyOnly && !req.mode().readOnly()) {
            return "ERROR: mutating subagent mode '" + req.mode().id() + "' is not permitted in read-only mode.";
        }

        if (background) {
            Path log = projectRoot.resolve(".codezaiku").resolve("subagent-bg-" + System.currentTimeMillis() + ".log");
            String label = (req.label() == null || req.label().isBlank()) ? "subagent (" + req.mode().id() + ")" : req.label();
            final ChatTasks.Job[] jobRef = new ChatTasks.Job[1];
            Thread t = new Thread(() -> {
                SubagentRunner.Result res = runner.run(req);
                String digest = res.digest();
                tasks.complete(jobRef[0], res.ok(), digest.length() > 800 ? digest.substring(0, 800) + "…" : digest);
            }, "cz-subagent-bg");
            t.setDaemon(true);
            jobRef[0] = tasks.startExternal("subagent: " + label, log, t);
            t.start();
            return "started background subagent as task-" + jobRef[0].id + " (" + label + ", mode=" + req.mode().id()
                    + (req.skill() != null && !req.skill().isBlank() ? ", skill=" + req.skill() : "")
                    + "). Continue the conversation; you will be woken on completion.";
        }

        SubagentRunner.Result res = runner.run(req);
        return res.digest();
    }

    private static String formatBatch(List<SubagentRunner.Result> results) {
        StringBuilder out = new StringBuilder();
        out.append("Completed ").append(results.size()).append(" parallel subagent(s):\n\n");
        for (int i = 0; i < results.size(); i++) {
            if (i > 0) out.append("\n---\n");
            out.append(results.get(i).digest());
        }
        return out.toString();
    }

    private SubagentRunner.Request parseRequest(JsonNode node, JsonNode defaults) {
        String task = node.path("task").asText("").strip();
        if (task.isEmpty()) return null;
        String skill = textOrFallback(node, defaults, "skill");
        String rawMode = textOrFallback(node, defaults, "mode");
        SubagentMode mode = rawMode.isEmpty() ? null : SubagentMode.parse(rawMode, SubagentMode.EXPLORE);
        if (mode == null) {
            if (!skill.isEmpty()) {
                mode = SkillRegistry.find(projectRoot, skill)
                        .map(s -> SubagentMode.parse(s.defaultMode(), SubagentMode.WORKER))
                        .orElse(SubagentMode.EXPLORE);
            } else {
                mode = SubagentMode.EXPLORE;
            }
        }
        String label = node.path("label").asText("").strip();
        String model = textOrFallback(node, defaults, "model");
        int maxTurns = node.has("max_turns") ? node.path("max_turns").asInt(0) : defaults.path("max_turns").asInt(0);
        return new SubagentRunner.Request(
                projectRoot, task, mode, skill.isEmpty() ? null : skill,
                label, model.isEmpty() ? null : model, maxTurns,
                defaultDriveUrl, defaultModel, ceiling, false);
    }

    private static String textOrFallback(JsonNode primary, JsonNode fallback, String key) {
        String v = primary.path(key).asText("").strip();
        if (!v.isEmpty()) return v;
        return fallback == primary ? "" : fallback.path(key).asText("").strip();
    }
}
