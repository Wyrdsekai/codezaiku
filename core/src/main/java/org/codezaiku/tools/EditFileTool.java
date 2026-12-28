package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.lsp.LspClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Unique-match string replacement (the SWE-agent edit primitive) with a FORGIVING fallback: a 9B
 * routinely reproduces a target block with slightly-off indentation/trailing whitespace, which an
 * exact matcher rejects ("old_string not found") and burns turns. So if the exact match misses, we
 * retry on a whitespace-normalized, line-aligned basis (smallcode/opencode finding: forgiving edits
 * are the single highest-ROI small-model ACI fix). On a miss we return a CORRECTIVE error with the
 * nearest near-miss so the next turn can self-correct, rather than a bare "not found".
 */
public final class EditFileTool implements Tool {
    private final PathScope scope;
    private final LspClient lsp; // nullable — enables the symbol-span fallback (push)

    public EditFileTool(PathScope scope) {
        this(scope, null);
    }

    public EditFileTool(PathScope scope, LspClient lsp) {
        this.scope = scope;
        this.lsp = lsp;
    }

    @Override
    public String name() {
        return "edit_file";
    }

    @Override
    public String description() {
        return "Replace an exact unique occurrence of old_string with new_string in a file. "
                + "old_string must match exactly once; include surrounding context to make it unique.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("path").put("type", "string");
        props.putObject("old_string").put("type", "string");
        props.putObject("new_string").put("type", "string");
        p.putArray("required").add("path").add("old_string").add("new_string");
        return p;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String rel = args.path("path").asText();
        String oldS = args.path("old_string").asText();
        String newS = args.path("new_string").asText();
        Path f = scope.resolve(rel);
        String content;
        if (ContainerExec.active()) {                       // container-exec mode (env-gated); off by default
            content = ContainerExec.read(rel);
            if (content == null) return "ERROR: no such file: " + rel;
        } else {
            if (!scope.exists(f)) return "ERROR: no such file: " + rel;
            content = scope.readString(f);   // by descent where commands run in a sandbox (PathScope)
        }
        if (oldS.isEmpty()) return "ERROR: old_string is empty";

        // 1..2b2) pure text-matching cascade (exact → whitespace → anchored → first-line anchored)
        TextEdit.Outcome outcome = TextEdit.apply(rel, content, oldS, newS);
        if (outcome.ok()) {
            EditTelemetry.record(rel, oldS, newS, content, outcome.telemetryKind());
            writeBack(f, rel, outcome.content());
            return "edited " + rel + outcome.matchNote() + SyntaxCheck.check(scope, rel) + WriteFileTool.NO_READ_BACK;
        }
        if (outcome.match() == TextEdit.Match.NOT_UNIQUE) {
            EditTelemetry.record(rel, oldS, newS, content, "not_unique");
            return outcome.error();
        }

        boolean refusedCorrupting = outcome.match() == TextEdit.Match.REFUSED_UNBALANCED;

        // 2c) LSP symbol-span fallback (PUSH, not a tool the 9B must opt into): if old_string targets a
        // whole function/type the language server knows, replace that symbol's EXACT span — no text
        // reproduction needed. This auto-recovers the dominant miss (the model editing a whole function
        // with edit_file and mis-remembering its body) without requiring it to call replace_symbol.
        String bySymbol = symbolReplace(f, content, oldS, newS);
        if (bySymbol != null) {
            if (TextEdit.newlyUnbalanced(content, bySymbol)) refusedCorrupting = true;
            else {
                EditTelemetry.record(rel, oldS, newS, content, "symbol");
                writeBack(f, rel, bySymbol);
                return "edited " + rel + " (matched whole symbol via the language server)" + SyntaxCheck.check(scope, rel) + WriteFileTool.NO_READ_BACK;
            }
        }

        // 3) corrective error: show the ACTUAL current text around the closest region so the next turn
        // copies it exactly instead of re-guessing (aider pattern).
        EditTelemetry.record(rel, oldS, newS, content, refusedCorrupting ? "refused" : "not_found");
        return TextEdit.notFoundError(rel, content, oldS, refusedCorrupting);
    }

    /**
     * Write the edited content back — to the container (env-gated mode) or the host file.
     *
     * <p>An instance method rather than a static one so it can record the write in the run's ledger:
     * all five edit paths funnel through here, so the ledger cannot miss one by someone adding a
     * sixth caller that forgets to record.
     */
    private void writeBack(Path f, String rel, String content) throws IOException {
        if (ContainerExec.active()) ContainerExec.write(rel, content);
        else scope.writeString(f, content);
        scope.recordWrite(rel);
    }

    static boolean newlyUnbalanced(String before, String after) {
        return TextEdit.newlyUnbalanced(before, after);
    }

    /**
     * Symbol-span fallback: if old_string is a DEFINITION (starts with a decl keyword) naming exactly
     * one symbol the language server knows, replace that symbol's exact line span with new_string. The
     * decl-keyword gate prevents triggering on a mere call line that happens to mention the name.
     * Returns null when not confidently a whole-symbol rewrite. Language-general (the span is the LSP's).
     */
    private String symbolReplace(Path file, String content, String oldS, String newS) {
        if (lsp == null) return null;
        String firstLine = firstNonBlank(oldS);
        if (firstLine.isEmpty() || !looksLikeDef(firstLine)) return null;
        var syms = lsp.symbols(file, content);
        if (syms.isEmpty()) return null;
        Set<String> names = new HashSet<>();
        for (var s : syms) names.add(s.name());
        List<String> hits = new ArrayList<>();
        for (String tok : firstLine.split("[^A-Za-z0-9_]+")) {
            if (!tok.isEmpty() && names.contains(tok) && !hits.contains(tok)) hits.add(tok);
        }
        if (hits.size() != 1) return null; // 0 or ambiguous
        String name = hits.get(0);
        var matching = syms.stream().filter(s -> s.name().equals(name)).toList();
        if (matching.size() != 1) return null; // not unique in the file
        var sym = matching.get(0);
        boolean crlf = TextEdit.usesCrLf(content);
        String workContent = crlf ? TextEdit.normalizeCrLf(content) : content;
        String workNew = crlf ? TextEdit.normalizeCrLf(newS) : newS;
        String[] fileLines = workContent.split("\n", -1);
        if (sym.startLine() < 0 || sym.endLine() >= fileLines.length || sym.endLine() < sym.startLine()) {
            return null;
        }
        String reindented = TextEdit.reindent(workNew, TextEdit.leadingWs(fileLines[sym.startLine()]),
                TextEdit.leadingWs(firstNonBlank(workNew)));
        String spliced = TextEdit.spliceLines(fileLines, sym.startLine(), sym.endLine(), reindented);
        return crlf ? TextEdit.restoreCrLf(spliced) : spliced;
    }

    private static String firstNonBlank(String s) {
        for (String l : s.split("\n", -1)) if (!l.isBlank()) return l.strip();
        return "";
    }

    /** First line looks like a symbol DEFINITION (not a call) — the safety gate for symbol-replace. */
    private static boolean looksLikeDef(String line) {
        String t = line.strip();
        for (String kw : new String[]{"fn ", "pub fn", "pub(crate) fn", "async fn", "const fn", "def ",
                "async def", "func ", "fun ", "class ", "struct ", "enum ", "trait ", "impl ", "interface ",
                "type ", "public ", "private ", "protected ", "static ", "internal "}) {
            if (t.startsWith(kw)) return true;
        }
        return false;
    }
}
