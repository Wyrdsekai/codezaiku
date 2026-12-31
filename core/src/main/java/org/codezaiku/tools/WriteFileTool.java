package org.codezaiku.tools;

import org.codezaiku.exec.Descent;
import org.codezaiku.exec.Sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class WriteFileTool implements Tool {
    /**
     * Said after a write or an edit, as a fact: the file holds what was sent. A read-back of what was just written costs a turn and
     * tells the model nothing (ZCode and Kimi Code say the same), and the first wording said so as a prohibition ("no need to read it
     * back"), which planted "read it back" in every write result: on the local 27B read-backs halved, and GLM-5.3 through OpenRouter
     * read for sixty turns and finished nothing (2026-10-18, pinned by a request-for-request diff of the two builds). Positive
     * directives only, never a "do not": the standing rule, which this note broke.
     */
    public static final String NO_READ_BACK = "; the file now holds exactly what you sent";

    // llama.cpp's tool-call parser CRASHES on a large/complex content arg — and the threshold is much
    // lower than the old 13KB assumption: battery42 saw a ~5KB sample.mbox write (heavily escaped, lots of
    // \n + quotes) fail to parse at column ~4760 (drive HTTP 500), repeatedly, burning the run. The crash
    // is at the SERVER, before this tool even runs, so this cap is a PROACTIVE guard for local models.
    // Hosted APIs (OpenRouter, Anthropic, OpenAI, Bedrock) do not run llama.cpp's tool parser and can write
    // complete modules in a single turn without burning 10x extra turns on chunked edits.
    static final int LOCAL_CAP = 4_000;
    static final int HOSTED_CAP = 64_000;
    private final PathScope scope;

    public WriteFileTool(PathScope scope) {
        this.scope = scope;
    }

    @Override
    public String name() {
        return "write_file";
    }

    @Override
    public String description() {
        return "Create or overwrite a file with the given text content (relative to the project root).";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("path").put("type", "string");
        props.putObject("content").put("type", "string");
        p.putArray("required").add("path").add("content");
        return p;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String rel = args.path("path").asText();
        String from = args.path("copy_from").asText("").strip();
        if (!from.isEmpty()) return copy(rel, from);
        if (!args.has("content")) return "ERROR: nothing to write. Give the file's text as `content`, or the path of an existing file of the project as `copy_from`.";
        String content = args.path("content").asText();
        int cap = Sandbox.isHosted(scope.root()) ? HOSTED_CAP : LOCAL_CAP;
        if (content.length() > cap) {
            return "ERROR: content too large (" + content.length() + " chars > " + cap + ") — one big write "
                    + "overflows the tool-call parser and fails. Write this file in SMALL PIECES: a short "
                    + "write_file to create it, then ADD the rest with several small edit_file calls; for a "
                    + "data file (e.g. a .mbox fixture) append in chunks via shell (`cat >> " + rel
                    + " <<'EOF' … EOF`). Keep each piece under " + cap + " chars.";
        }
        if (ContainerExec.active()) {                       // container-exec mode (env-gated); off by default
            ContainerExec.write(rel, content);
            scope.recordWrite(rel);
            return "wrote " + content.length() + " chars to " + rel + NO_READ_BACK;
        }
        Path f = scope.resolve(rel);
        scope.writeString(f, content);   // by descent where commands run in a sandbox: a new name renamed over the file, no link followed
        String landed = scope.rel(f);
        scope.recordWrite(landed);
        String redirect = pathNote(rel, landed);
        return "wrote " + content.length() + " chars to " + landed + redirect + SyntaxCheck.check(scope, landed) + NO_READ_BACK;
    }

    /**
     * {@code copy_from}: the file's text is that of another file of the project. For a turn on which this is the one tool and
     * the code already exists under another name: writing it out again costs a long reply, and the cap above refuses a long file.
     */
    private String copy(String rel, String from) throws Exception {
        if (ContainerExec.active()) return "ERROR: copy_from is not available here. Give the file's text as `content`.";
        Path source = scope.resolve(from);
        if (!scope.isRegularFile(source)) return "ERROR: copy_from names `" + from + "`, and the project has no such file. Give the path of an existing file, or the file's text as `content`.";
        Path f = scope.resolve(rel);
        if (source.equals(f)) return "ERROR: copy_from and path are the same file.";
        try { scope.copy(source, f); }
        catch (Descent.SameFile e) {   // two names of one file (a hard link): it holds that text already
            return "ERROR: copy_from and path are two names of the same file (a hard link), which already holds that text: nothing was copied, "
                    + "and the file is as it was.";
        }
        String landed = scope.rel(f);
        scope.recordWrite(landed);
        return "copied " + scope.rel(source) + " to " + landed + " (" + scope.size(f) + " bytes)" + pathNote(rel, landed) + SyntaxCheck.check(scope, landed);
    }

    /** Tell the model when its path was redirected to the real build root (so it stops re-nesting). */
    static String pathNote(String requested, String landed) {
        String req = requested.replace('\\', '/').strip();
        while (req.startsWith("./")) req = req.substring(2);
        if (req.equals(landed)) return "";
        return " (NOTE: redirected from '" + requested + "' — write at the project root, do NOT nest under "
                + "output/ or a project-name folder; the build target is the root)";
    }
}
