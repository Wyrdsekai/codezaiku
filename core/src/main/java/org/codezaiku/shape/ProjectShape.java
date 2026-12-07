package org.codezaiku.shape;

import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;

import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The derived structure map: the real file tree on disk, recomputed every turn and pinned into
 * the system message. Because it is DERIVED (never narrated), it is self-healing and can never
 * drift away from ground truth — strictly better than an LLM-summarized memory (RESET §3.3).
 *
 * <p>Slice 1 = file tree + sizes. Symbols (tree-sitter) and the duplicate/module-conflict warning
 * are a later slice; this is the honest floor.
 */
public final class ProjectShape {
    private static final Set<String> IGNORE_DIRS = Set.of(
            ".git", "build", ".gradle", "node_modules", "target", "__pycache__",
            ".venv", "venv", "dist", ".idea", ".mvn", "bin", "obj");
    private static final int MAX_ENTRIES = 400;

    private ProjectShape() {
    }

    /**
     * Render fitted to a character budget — what the caller can afford to spend on this block.
     *
     * <p>The entry cap alone is not a bound the context window can rely on: it counts entries, and a
     * deep tree pays for path length too. Measured on a 926-file repository, the block came to
     * ~31,900 characters, which is more than half of a 16k-token window in a section that is
     * reassembled every turn and never compacted — so on a large repository the loop could not land a
     * single call, whatever the task was. Sized against the window instead, it degrades: fewer
     * entries, then fewer signatures, and it always says what it left out.
     */
    public static String render(Path root, int maxChars) {
        String full = render(root);
        if (maxChars <= 0 || full.length() <= maxChars) return full;
        return fitTo(full, maxChars);
    }

    /**
     * Trim from the END, which is where the cheapest detail is: the tail of the file list and then
     * the per-file signatures. The header and the build/language facts come first and are what the
     * model needs to place a file at all, so they survive.
     */
    static String fitTo(String full, int maxChars) {
        String note = "\n...[shortened to fit the model's context window]";
        int keep = Math.max(0, maxChars - note.length());
        if (keep == 0) return note.strip();
        String head = full.substring(0, Math.min(full.length(), keep));
        int lastLine = head.lastIndexOf('\n');          // never end mid-path
        if (lastLine > 0) head = head.substring(0, lastLine);
        return head + note;
    }

    /**
     * Render the current tree of {@code root} as a pinned text block. What it quotes of the project's files (the facts, the
     * signatures, the conflicts) is read by descent from the project's real path, no link followed out of it ({@link Descent}), and
     * the block is put through the same redaction a tool's answer is ({@link Redactor}): what {@code read_file} would mask, this masks.
     */
    public static String render(Path root) {
        Path base = root.toAbsolutePath().normalize();
        if (!Descent.isFolderIn(base, base)) {
            return "PROJECT FILES (relative to project root):\n(no such directory)";
        }
        Masked red = new Masked();
        redacted(base, red);
        Redactor.Result r = new Redactor.Result(red.text.toString(), red.count, List.copyOf(red.rules));
        return r.text() + r.note();
    }

    /**
     * The block as its parts are masked: each file's signatures by that file's own kind ({@link Redactor#kindOf}: in a source file a
     * literal after a secret-named key is masked and a type is kept), every other part (the facts, the file list, the conflicts) as a
     * text of no source file.
     */
    private static final class Masked {
        final StringBuilder text = new StringBuilder();
        int count;
        final Set<String> rules = new LinkedHashSet<>();

        void add(String part, Redactor.Kind kind) {
            Redactor.Result r = Redactor.redact(part, kind);
            text.append(r.text());
            count += r.count();
            rules.addAll(r.rules());
        }
    }

    private static void redacted(Path base, Masked out) {
        List<Descent.Entry> entries = new ArrayList<>(walkPruned(base));
        entries.sort(Comparator.comparing(e -> base.relativize(e.path()).toString()));
        List<String> lines = new ArrayList<>();
        for (Descent.Entry e : entries) {
            if (lines.size() >= MAX_ENTRIES) break;
            String rel = base.relativize(e.path()).toString();
            if (isFolder(base, e)) lines.add(rel + "/");
            else lines.add(rel + "  (" + sizeOf(base, e) + ")");
        }
        String header = "PROJECT FILES (relative to project root):";
        if (lines.isEmpty()) { out.add(ProjectFacts.render(base) + header + "\n(empty — nothing built yet)", Redactor.Kind.OTHER); return; }
        if (lines.size() >= MAX_ENTRIES) lines.add("...[truncated; >" + MAX_ENTRIES + " entries]");
        out.add(ProjectFacts.render(base) + header + "\n" + String.join("\n", lines), Redactor.Kind.OTHER);
        signaturesBlock(base, entries, out);
        out.add(conflictsBlock(base), Redactor.Kind.OTHER);
    }

    /** A folder, or a link of the project's own to one (by descent: a link out of the project is none). */
    private static boolean isFolder(Path base, Descent.Entry e) {
        return e.folder() || (e.link() && Descent.isFolderIn(base, e.path()));
    }

    /**
     * Per-file declaration signatures (SPEC_CODEZAIKU_PROJECT_MEMORY §5 pinned tier). Derived every
     * turn, so the model sees the current shape of its OWN code without re-reading files after a
     * compaction. Source files only; capped to stay lean in the small window.
     */
    private static void signaturesBlock(Path base, List<Descent.Entry> entries, Masked out) {
        int maxFiles = 40;
        int shown = 0;
        for (Descent.Entry e : entries) {
            if (!e.file()) continue;   // a link is not followed here: its target, when it is the project's own, is listed itself
            Path p = e.path();
            List<String> sigs = Signatures.of(base, p);
            if (sigs.isEmpty()) continue;
            if (shown == 0) out.add("\n\nFILE SIGNATURES (derived — the current shape of your code; "
                    + "do NOT re-read these files just to recall what you wrote):", Redactor.Kind.OTHER);
            out.add("\n" + base.relativize(p) + ":", Redactor.Kind.OTHER);
            StringBuilder sb = new StringBuilder();
            for (String s : sigs) sb.append("\n  ").append(s);
            out.add(sb.toString(), Redactor.kindOf(p.getFileName().toString()));   // the file's declarations, by its own kind
            if (++shown >= maxFiles) {
                out.add("\n…[more files]", Redactor.Kind.OTHER);
                break;
            }
        }
    }

    /** The one bounded, pruned, churn-tolerant walk every shape reader uses (see {@link TreeWalk}). */
    private static List<Descent.Entry> walkPruned(Path base) {
        return TreeWalk.walk(base, base, IGNORE_DIRS, TreeWalk.MAX_ENTRIES);
    }

    private static String conflictsBlock(Path base) {
        List<String> warnings = Conflicts.detect(base);
        if (warnings.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(
                "\n\n⚠ STRUCTURE CONFLICTS (the project is self-inconsistent — fix these):");
        for (String w : warnings) sb.append("\n - ").append(w);
        return sb.toString();
    }

    private static boolean notIgnored(Path p) {
        for (Path part : p) {
            if (IGNORE_DIRS.contains(part.toString())) return false;
        }
        return true;
    }

    /** A plain file's size as the walk saw it; a link's, its target's when that is the project's own ("?" otherwise). */
    private static String sizeOf(Path base, Descent.Entry e) {
        long b;
        if (e.link()) {
            BasicFileAttributes a = Descent.lookIn(base, e.path());
            if (a == null) return "?";
            b = a.size();
        } else b = e.size();
        if (b < 1024) return b + "B";
        if (b < 1024 * 1024) return (b / 1024) + "K";
        return (b / (1024 * 1024)) + "M";
    }
}
