package org.codezaiku.tools;

import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * First-class code search, so the model stops paying for exploration with its context window.
 *
 * <p>Measured need, one day of live logs: with no search tool the model shells out — a single
 * {@code ls -R} on a real repo cost 22% of a 32k window in one call, one exploration racked up 47
 * {@code read_file} calls, and every unfamiliar codebase is navigated by guesswork. The shell
 * results also arrive uncapped, which is what pushed a live turn into compaction. This tool is the
 * capped, structured answer: ripgrep when the box has it, {@code grep -rn} otherwise, output
 * bounded the way {@code ReadFileTool} bounds reads and for the same re-transmission reason — a
 * fat result enters the history once and is paid for on every later turn.
 *
 * <p>Read-only by construction, so it belongs to every rung including {@code readOnly()}, and the
 * chat consent layer never prompts for it — searching is looking, not acting.
 */
public final class SearchCodeTool implements Tool {

    /** How long one search may take from its start: a minute, which a search of a large tree ends well within. */
    public static volatile long SEARCH_MILLIS = 60_000;   // tests shorten it

    /** Matches shown before the tail is summarized. Small: results ride in the history. */
    static final int MAX_MATCHES = 40;
    static final int MAX_LINE = 200;

    private final PathScope scope;

    public SearchCodeTool(PathScope scope) {
        this.scope = scope;
    }

    @Override
    public String name() {
        return "search_code";
    }

    @Override
    public String description() {
        return "Search file contents in the project (regex). Returns path:line: text matches. "
                + "Use this to FIND where something lives before reading files — one search "
                + "replaces many speculative reads.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("pattern").put("type", "string")
                .put("description", "Regex (ripgrep/grep -E syntax).");
        props.putObject("path").put("type", "string")
                .put("description", "Directory or file to search, relative to the project root. Default: whole project.");
        p.putArray("required").add("pattern");
        return p;
    }

    /**
     * The lines of the answer that come from a file as it was before the job began ({@link PathScope#asItWas}): only those give the
     * addresses written in them. A search of one file prints its lines without the path.
     */
    @Override
    public String givenText(JsonNode args, String answer) {
        if (ContainerExec.active() || answer == null || answer.startsWith("ERROR") || answer.startsWith("no matches")) return null;
        try {
            String rel = args.path("path").asText(".");
            Path target = rel.equals(".") ? scope.root() : scope.resolve(rel);
            if (scope.isRegularFile(target)) return scope.asItWas(target) ? answer : null;   // by descent (PathScope)
            StringBuilder b = new StringBuilder();
            for (String line : answer.split("\n")) {
                Matcher m = MATCH_LINE.matcher(line);
                if (m.lookingAt() && scope.asItWas(scope.resolve(m.group(1)))) b.append(line).append('\n');
            }
            return b.isEmpty() ? null : b.toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A line of the search's answer: the file's path, its line number, the text. */
    private static final Pattern MATCH_LINE = Pattern.compile("^([^:\\n]+):\\d+:");

    @Override
    public String execute(JsonNode args) throws Exception {
        String pattern = args.path("pattern").asText("");
        if (pattern.isBlank()) return "ERROR: empty pattern";
        String rel = args.path("path").asText(".");
        Path target;
        try {
            target = rel.equals(".") ? scope.root() : scope.resolve(rel);
        } catch (IllegalArgumentException e) {
            // The scope's refusal, verbatim — it names the correction the model can act on.
            return "ERROR: " + e.getMessage();
        }

        List<String> cmd = new ArrayList<>();
        // the harness's own search, its words fixed here: sandboxed where there is a sandbox, and run for a hosted model too where there is none
        ProgramOutput.Read has = ProgramOutput.within(Sandbox.in(scope.root()).fixed().command("sh", "-c", "command -v rg").redirectErrorStream(true)
                .start(), 10_000);
        boolean rg = !has.cutOff() && has.exit() == 0;
        if (rg) {
            // -n line numbers, -S smart case, --no-heading path:line:text, capped columns so a
            // minified line cannot flood the result.
            cmd.addAll(List.of("rg", "-n", "-S", "--no-heading", "--max-columns", String.valueOf(MAX_LINE),
                    "-g", "!.git", "-g", "!build", "-g", "!node_modules", "-g", "!.codezaiku",
                    "--", pattern, target.toString()));
        } else {
            cmd.addAll(List.of("grep", "-rnE", "--exclude-dir=.git", "--exclude-dir=build",
                    "--exclude-dir=node_modules", "--exclude-dir=.codezaiku", "--exclude-dir=.codeplane",
                    "--exclude-dir=.ssh", "--exclude-dir=.aws", "--exclude-dir=.gnupg",
                    "--", pattern, target.toString()));
        }
        Process proc = Sandbox.in(scope.root()).fixed().command(cmd)
                .redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        int[] total = {0};
        // read a line at a time within the limit from its start (ProgramOutput): a file it reads that blocks (a named pipe a job left,
        // named as the path to search) stops the search at the limit, and what it found until then is given with a sentence
        ProgramOutput.Read r = ProgramOutput.lines(proc, SEARCH_MILLIS, l -> {
            total[0]++;
            if (lines.size() < MAX_MATCHES) {
                if (l.length() > MAX_LINE) l = l.substring(0, MAX_LINE) + "…";
                // Paths relative to the root, so the result plugs straight into read_file.
                lines.add(l.startsWith(scope.root().toString())
                        ? l.substring(scope.root().toString().length() + 1) : l);
            }
        });
        String stopped = "the search did not end within " + SEARCH_MILLIS / 1000 + " seconds and was stopped: a file it reads (a named pipe perhaps) "
                + "holds it; narrow the path";
        int rc = r.exit();
        // Judge the OUTPUT, not the exit code: grep/rg exit 1 on the entirely legitimate answer
        // "no matches" (the house rule about shell probes, applied to our own tool).
        if (total[0] == 0) {
            if (r.cutOff()) return "ERROR: " + stopped;
            return rc > 1 ? "ERROR: search failed (exit " + rc + ")" : "no matches for: " + pattern;
        }
        String out = String.join("\n", lines);
        if (total[0] > MAX_MATCHES) {
            out += "\n(+" + (total[0] - MAX_MATCHES) + " more matches — narrow the pattern or pass a path)";
        }
        if (r.cutOff()) out += "\n(" + stopped + ")";
        return out;
    }
}
