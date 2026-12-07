package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.run.RunVerb;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The arguments of the MCP tools {@code code}, {@code review} and {@code ask}, made from the option table of {@code codezaiku run},
 * {@code review} and {@code ask} ({@link RunVerb.Args#options}): one option there is one argument here, with the same meaning, so the
 * two cannot drift. Each option's name without its dashes, in camel case ({@code --max-usd} is {@code maxUsd}); the task's text is
 * {@code goal} for code and {@code question} for ask; the project takes the place of {@code -C}. Left out, as what a tool call cannot
 * mean: the output's form ({@code --output-format}, {@code -q}: a tool call is answered with the document), the folder ({@code -C}: the
 * {@code project} argument), the status file ({@code --status-file}: the job's own, in its folder, is what its task is read from) and
 * {@code --no-session} (taken on the command line only so that another harness's caller is not refused; it changes nothing).
 */
public final class JobArgs {
    private JobArgs() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The options a tool call cannot mean. */
    public static final Set<String> NOT_ARGUMENTS = Set.of("-q", "--quiet", "--output-format", "-C", "--workspace", "--status-file", "--no-session");

    /** The verb a tool runs. */
    public static String verbOf(String tool) { return tool.equals("code") ? "run" : tool; }

    /** The arguments a tool had before it took the option table: a call that gives no other is answered as before. */
    static final Map<String, Set<String>> LEGACY = Map.of(
            "code", Set.of("project", "goal", "mode", "maxTurns", "drive", "model", "async"),
            "review", Set.of("project", "scope", "maxTurns", "drive", "model", "async"));

    /** The argument an option is, for {@code tool}; null for an option a tool call cannot mean. */
    public static String argumentOf(String tool, String option) {
        if (NOT_ARGUMENTS.contains(option)) return null;
        if (option.equals("--text") || option.equals("-t")) return tool.equals("ask") ? "question" : "goal";
        String bare = option.replaceFirst("^-+", "");
        StringBuilder sb = new StringBuilder();
        boolean up = false;
        for (char c : bare.toCharArray()) {
            if (c == '-') { up = true; continue; }
            sb.append(up ? Character.toUpperCase(c) : c);
            up = false;
        }
        return sb.toString();
    }

    /** What each option is, as its argument's description says it. */
    static final Map<String, String> SAID = new LinkedHashMap<>();
    static {
        SAID.put("--task-id", "An id of your own for the job, written in its document (taskId).");
        SAID.put("--provider", "A provider's name, written in the job's document as given; it does not change where the requests go.");
        SAID.put("--model", "A saved model's name (codezaiku model list), auto for best judgement, or a model id on the drive.");
        SAID.put("--drive", "The model server's address.");
        SAID.put("--max-turns", "The most turns the model takes.");
        SAID.put("--wait", "How many minutes somebody waits for the job: 0 says nobody does, so best judgement may take a slower or free model. Also bounds a wait for a place in line.");
        SAID.put("--rules", "Standing rules for the job, in your words: they are in the model's instructions on every turn.");
        SAID.put("--without", "Programs the job's commands do not have, by name, comma-separated (e.g. a deploy tool).");
        SAID.put("--no-web", "No web search, page or library question of the harness's own in this job.");
        SAID.put("--max-usd", "The most the job may spend, in dollars: its work stops there. Needs the model's prices.");
        SAID.put("--text", "The task, in plain language.");
        SAID.put("--mode", "The task's shape: artifact for a task whose whole deliverable is one file; else create, maintain or repair (found from the project when not given).");
        SAID.put("--overseer", "A saved model's name: it plans and reviews while the model does the work.");
        SAID.put("--check", "The command the work is held to: the job ends success when it passes.");
        SAID.put("--check-timeout", "The most seconds one run of the check takes.");
        SAID.put("--report", "Ask the model, after the work, for its hand-back: what it assumed, what it did not do, what it would ask.");
        SAID.put("--plan", "Read and hand over a plan (its steps, the check, what it would assume); nothing is written.");
        SAID.put("--keep", "Keep the job for a follow-up with continue.");
        SAID.put("--no-commit", "At the job's end git is as it was when it began; the work is in the working tree.");
        SAID.put("--open-refs", "In a linked git worktree under the sandbox, the repository's branches, tags, stash and fetching open to the job as "
                + "before. Without it the job commits on a detached HEAD and its commits are put on the worktree's branch when it ends.");
        SAID.put("--continue", "A kept job's id: this call is its follow-up, and goal says what to do next.");
        SAID.put("--uncommitted", "Review the working tree against HEAD, new files included.");
        SAID.put("--brief", "What to look for, in your words.");
    }

    /** The question of an ask, said as its argument. */
    static final String QUESTION = "The question about the code, in plain language.";

    /** The argument's JSON type, from the option's value. */
    static String type(RunVerb.Args.Option o) {
        if (o.value() == null) return "boolean";
        return switch (o.name()) {
            case "--max-turns", "--check-timeout" -> "integer";
            case "--wait", "--max-usd" -> "number";
            default -> "string";
        };
    }

    /** The properties a tool's input schema has from the table, each argument once, in the table's order. */
    static Map<String, ObjectNode> properties(String tool) {
        Map<String, ObjectNode> out = new LinkedHashMap<>();
        for (RunVerb.Args.Option o : RunVerb.Args.options(verbOf(tool))) {
            String arg = argumentOf(tool, o.name());
            if (arg == null || out.containsKey(arg)) continue;
            ObjectNode p = M.createObjectNode();
            p.put("type", type(o));
            String said = arg.equals("question") ? QUESTION : SAID.getOrDefault(o.name(), o.name());
            if (tool.equals("review") && o.name().equals("--no-commit")) said = "A review never moves a ref: taken, and it changes nothing.";
            p.put("description", said);
            out.put(arg, p);
        }
        return out;
    }

    /** The option of the table an argument is, for {@code tool}: the first option whose argument it is; null for none. */
    static String optionOf(String tool, String arg) {
        for (RunVerb.Args.Option o : RunVerb.Args.options(verbOf(tool))) if (arg.equals(argumentOf(tool, o.name()))) return o.name();
        return null;
    }

    /**
     * Whether a call of a tool that had arguments before gives an argument of the option table it did not have: then it is a call of the new
     * form. An argument the tool never took and the table does not hold changes nothing: it is ignored, as it always was.
     */
    static boolean newForm(String tool, JsonNode args, Set<String> taken) {
        Set<String> legacy = LEGACY.get(tool);
        if (legacy == null) return true;
        for (var it = args.fieldNames(); it.hasNext(); ) { String a = it.next(); if (!legacy.contains(a) && taken.contains(a)) return true; }
        return false;
    }

    /**
     * Why a given argument's value is not of its type, in a sentence; null when every one is. A number may come as a number or as its digits
     * in a string, as some clients send it; a list of programs ({@code without}) as a list or as one comma-separated string.
     */
    static String wrongType(JsonNode args, JsonNode properties) {
        for (var it = args.fields(); it.hasNext(); ) {
            var e = it.next();
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) continue;
            String type = properties.path(e.getKey()).path("type").asText("");
            boolean ok = switch (type) {
                case "integer" -> v.isIntegralNumber() || v.isTextual() && v.asText().strip().matches("-?\\d{1,9}");
                case "number" -> v.isNumber() || v.isTextual() && v.asText().strip().matches("\\$?-?\\d+(\\.\\d+)?");
                case "boolean" -> v.isBoolean();
                case "string" -> v.isTextual() || e.getKey().equals("without") && v.isArray();
                default -> true;
            };
            if (!ok) return e.getKey() + " takes " + (type.equals("integer") ? "an integer" : "a " + type) + ", and it was given " + v;
        }
        return null;
    }

    /** An argument the tool does not take, or null when every one is taken. */
    static String unknown(String tool, JsonNode args, Set<String> taken) {
        for (var it = args.fieldNames(); it.hasNext(); ) { String a = it.next(); if (!taken.contains(a)) return a; }
        return null;
    }

    /**
     * The command line of the job a call asks for: the project, the scope (review), each argument as its option (a text through a file of
     * the job's own, so that it is read as written), then the job's own: its id, its status file, its document on stdout, no narration.
     * {@code taskId}: the id the job writes in its document (the caller's own, or the job's).
     */
    static List<String> argv(String tool, JsonNode args, McpJobs.Job job, String taskId) throws IOException {
        List<String> a = new ArrayList<>();
        String project = args.path("project").asText();
        if (tool.equals("review")) {
            a.add(project);
            if (args.hasNonNull("scope") && !args.get("scope").asText().isBlank()) a.add(args.get("scope").asText());
        } else if (tool.equals("ask")) {
            a.add(project);
        } else {
            a.add("-C");
            a.add(project);
        }
        Set<String> done = new LinkedHashSet<>(List.of("project", "scope", "async", "taskId"));
        for (var it = args.fields(); it.hasNext(); ) {
            var e = it.next();
            String arg = e.getKey();
            if (done.contains(arg)) continue;
            String option = optionOf(tool, arg);
            if (option == null) continue;
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) continue;
            if (type(new RunVerb.Args.Option(option, valueOf(tool, option))).equals("boolean")) { if (v.asBoolean(false)) a.add(option); continue; }
            String text = v.isArray() ? join(v) : v.asText();
            if (option.equals("--text") || option.equals("--rules") || option.equals("--brief")) {
                a.add(option);
                a.add("@" + McpJobs.text(job, arg + ".txt", text));
            } else {
                a.add(option);
                a.add(text);
            }
        }
        a.add("--task-id");
        a.add(taskId);
        a.add("--status-file");
        a.add(job.status().toString());
        a.add("--output-format");
        a.add("json");
        a.add("-q");
        return a;
    }

    private static String valueOf(String tool, String option) {
        for (RunVerb.Args.Option o : RunVerb.Args.options(verbOf(tool))) if (o.name().equals(option)) return o.value();
        return null;
    }

    private static String join(JsonNode arr) {
        List<String> parts = new ArrayList<>();
        for (JsonNode x : arr) parts.add(x.asText());
        return String.join(",", parts);
    }
}
