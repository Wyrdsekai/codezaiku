package org.codezaiku.tools;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure text-matching edit cascade shared by local ({@link EditFileTool}) and remote
 * ({@code remote_edit}) file edits, plus unified diff previews for human confirmation.
 *
 * <p>Matching order: exact unique match, then whitespace-normalized line match, then first/last-line
 * anchored match, then first-line anchored match. Every fuzzy fallback is validated against
 * {@link #newlyUnbalanced} so a mis-landed guess never corrupts bracket structure; CRLF files are
 * matched transparently against LF inputs and restored to CRLF on write so Windows remote files
 * keep their native line endings.
 */
public final class TextEdit {
    private TextEdit() { }

    /** How {@link #apply} resolved (or refused) an edit. */
    public enum Match {
        EXACT,
        WHITESPACE,
        ANCHOR,
        FIRST_ANCHOR,
        EMPTY_OLD,
        NOT_UNIQUE,
        REFUSED_UNBALANCED,
        NOT_FOUND
    }

    /** Result of {@link #apply}: updated content when {@link #ok()}, or a corrective error otherwise. */
    public record Outcome(Match match, String content, String error) {
        public boolean ok() {
            return match == Match.EXACT || match == Match.WHITESPACE
                    || match == Match.ANCHOR || match == Match.FIRST_ANCHOR;
        }

        /** Telemetry label matching {@link EditTelemetry}'s historic categories. */
        public String telemetryKind() {
            return switch (match) {
                case EXACT -> "exact";
                case WHITESPACE -> "whitespace";
                case ANCHOR -> "anchor";
                case FIRST_ANCHOR -> "first_anchor";
                case NOT_UNIQUE -> "not_unique";
                case REFUSED_UNBALANCED -> "refused";
                case NOT_FOUND, EMPTY_OLD -> "not_found";
            };
        }

        /** Suffix appended to the tool's confirmation message when a fuzzy fallback matched. */
        public String matchNote() {
            return switch (match) {
                case WHITESPACE -> " (matched ignoring whitespace)";
                case ANCHOR -> " (matched by first/last-line anchors)";
                case FIRST_ANCHOR -> " (matched by first-line anchor)";
                default -> "";
            };
        }
    }

    /** Apply an edit without a path label (for pure callers and tests). */
    public static Outcome apply(String content, String oldS, String newS) {
        return apply("file", content, oldS, newS);
    }

    /**
     * Apply the exact-then-fuzzy replacement cascade to {@code content}. {@code label} is used in
     * corrective error messages (the relative path locally, or {@code host:path} remotely).
     */
    public static Outcome apply(String label, String content, String oldS, String newS) {
        if (oldS == null || oldS.isEmpty()) {
            return new Outcome(Match.EMPTY_OLD, null, "ERROR: old_string is empty");
        }
        String target = content == null ? "" : content;
        String replacement = newS == null ? "" : newS;

        // Normalize CRLF files to LF during matching so model-supplied LF snippets match cleanly,
        // then restore CRLF on output. Leave LF-only files byte-for-byte untouched.
        boolean crlf = usesCrLf(target);
        String workContent = crlf ? normalizeCrLf(target) : target;
        String workOld = crlf ? normalizeCrLf(oldS) : oldS;
        String workNew = crlf ? normalizeCrLf(replacement) : replacement;

        // 1) exact unique match — lossless path, never bracket-gated
        int first = workContent.indexOf(workOld);
        if (first >= 0) {
            if (workContent.indexOf(workOld, first + 1) >= 0) {
                return new Outcome(Match.NOT_UNIQUE, null,
                        "ERROR: old_string is not unique in " + label + " — add more surrounding context.");
            }
            String updated = workContent.substring(0, first) + workNew + workContent.substring(first + workOld.length());
            return new Outcome(Match.EXACT, crlf ? restoreCrLf(updated) : updated, null);
        }

        boolean refusedCorrupting = false;

        // 2) forgiving fallback — line-aligned, ignoring per-line leading/trailing whitespace
        String result = forgivingReplace(workContent, workOld, workNew);
        if (result != null) {
            if (newlyUnbalanced(workContent, result)) refusedCorrupting = true;
            else return new Outcome(Match.WHITESPACE, crlf ? restoreCrLf(result) : result, null);
        }

        // 2b) anchored fallback — unique first and last lines, tolerant of paraphrased middle lines
        result = anchoredReplace(workContent, workOld, workNew);
        if (result != null) {
            if (newlyUnbalanced(workContent, result)) refusedCorrupting = true;
            else return new Outcome(Match.ANCHOR, crlf ? restoreCrLf(result) : result, null);
        }

        // 2b2) first-line-anchored fallback — unique first line with old_string's line count (2..10)
        result = firstAnchoredReplace(workContent, workOld, workNew);
        if (result != null) {
            if (newlyUnbalanced(workContent, result)) refusedCorrupting = true;
            else return new Outcome(Match.FIRST_ANCHOR, crlf ? restoreCrLf(result) : result, null);
        }

        return new Outcome(
                refusedCorrupting ? Match.REFUSED_UNBALANCED : Match.NOT_FOUND,
                null,
                notFoundError(label, workContent, workOld, refusedCorrupting));
    }

    /** Corrective error message showing the closest region of {@code content} for retry. */
    public static String notFoundError(String label, String content, String oldS, boolean refusedCorrupting) {
        String note = refusedCorrupting
                ? "\n(A fuzzy match WAS found but was REFUSED: applying it would unbalance the braces/brackets "
                + "in this file and corrupt its structure. The file is unchanged. Copy old_string EXACTLY "
                + "from the current lines below — do not paraphrase the middle.)"
                : "";
        return "ERROR: old_string not found in " + label + note + nearMiss(content, oldS);
    }

    /** True when {@code content} uses Windows CRLF line endings as its dominant newline form. */
    public static boolean usesCrLf(String content) {
        if (content == null || content.isEmpty()) return false;
        int crlf = 0;
        int lfOnly = 0;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                if (i > 0 && content.charAt(i - 1) == '\r') crlf++;
                else lfOnly++;
            }
        }
        return crlf > 0 && crlf >= lfOnly;
    }

    /** Convert CRLF line endings to LF. */
    public static String normalizeCrLf(String s) {
        return s == null ? "" : s.replace("\r\n", "\n");
    }

    /** Convert LF line endings to CRLF without doubling any existing CR. */
    public static String restoreCrLf(String s) {
        return s == null ? "" : s.replace("\r\n", "\n").replace("\n", "\r\n");
    }

    /**
     * True if {@code before} is bracket-balanced but {@code after} is not — the signature of a fuzzy
     * match that landed on the wrong span and ate or added a delimiter. Disables itself when
     * {@code before} is already unbalanced so files mid-construction or with delimiters inside
     * string/comment literals do not suffer false refusals.
     */
    public static boolean newlyUnbalanced(String before, String after) {
        return isBalanced(before) && !isBalanced(after);
    }

    private static boolean isBalanced(String s) {
        int curly = 0, paren = 0, square = 0;
        for (int i = 0; i < s.length(); i++) {
            switch (s.charAt(i)) {
                case '{' -> curly++;
                case '}' -> curly--;
                case '(' -> paren++;
                case ')' -> paren--;
                case '[' -> square++;
                case ']' -> square--;
                default -> { }
            }
            if (curly < 0 || paren < 0 || square < 0) return false;
        }
        return curly == 0 && paren == 0 && square == 0;
    }

    /**
     * Replace the unique block of file lines whose whitespace-normalized form equals {@code oldS}'s,
     * preserving surrounding text. Returns null on zero or multiple matches.
     */
    static String forgivingReplace(String content, String oldS, String newS) {
        String[] fileLines = content.split("\n", -1);
        String[] oldLines = oldS.split("\n", -1);
        int n = oldLines.length;
        while (n > 0 && oldLines[n - 1].isEmpty()) n--;
        if (n == 0) return null;

        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i + n <= fileLines.length; i++) {
            boolean ok = true;
            for (int k = 0; k < n; k++) {
                if (!fileLines[i + k].strip().equals(oldLines[k].strip())) {
                    ok = false;
                    break;
                }
            }
            if (ok) starts.add(i);
        }
        if (starts.size() != 1) return null;

        int s = starts.get(0);
        return spliceLines(fileLines, s, s + n - 1, reindent(newS, leadingWs(fileLines[s]), leadingWs(oldLines[0])));
    }

    /**
     * Anchored fallback: {@code oldS}'s first and last lines must each match exactly one file line;
     * replaces the span between them when the span length is within 6 lines of {@code oldS}.
     */
    static String anchoredReplace(String content, String oldS, String newS) {
        String[] fileLines = content.split("\n", -1);
        String[] oldLines = oldS.split("\n", -1);
        int n = oldLines.length;
        while (n > 0 && oldLines[n - 1].isEmpty()) n--;
        if (n < 2) return null;
        String firstA = oldLines[0].strip();
        String lastA = oldLines[n - 1].strip();
        if (firstA.isEmpty() || lastA.isEmpty()) return null;
        int s = uniqueLine(fileLines, firstA);
        int e = uniqueLine(fileLines, lastA);
        if (s < 0 || e < 0 || e < s) return null;
        int span = e - s + 1;
        if (Math.abs(span - n) > 6) return null;
        return spliceLines(fileLines, s, e, reindent(newS, leadingWs(fileLines[s]), leadingWs(oldLines[0])));
    }

    /**
     * First-line-anchored fallback: {@code oldS}'s first line matches exactly one file line; replaces
     * {@code oldS}'s own line count (bounded to 2..10 lines) starting there.
     */
    static String firstAnchoredReplace(String content, String oldS, String newS) {
        String[] fileLines = content.split("\n", -1);
        String[] oldLines = oldS.split("\n", -1);
        int n = oldLines.length;
        while (n > 0 && oldLines[n - 1].isEmpty()) n--;
        if (n < 2 || n > 10) return null;
        String firstA = oldLines[0].strip();
        if (firstA.isEmpty()) return null;
        int s = uniqueLine(fileLines, firstA);
        if (s < 0 || s + n > fileLines.length) return null;
        return spliceLines(fileLines, s, s + n - 1, reindent(newS, leadingWs(fileLines[s]), leadingWs(oldLines[0])));
    }

    private static int uniqueLine(String[] lines, String target) {
        int found = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].strip().equals(target)) {
                if (found >= 0) return -1;
                found = i;
            }
        }
        return found;
    }

    /** Replace file lines {@code [from..to]} (inclusive) with {@code replacement}, preserving the rest. */
    static String spliceLines(String[] fileLines, int from, int to, String replacement) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < from; i++) sb.append(fileLines[i]).append('\n');
        sb.append(replacement);
        if (!replacement.endsWith("\n") && to + 1 < fileLines.length) sb.append('\n');
        for (int i = to + 1; i < fileLines.length; i++) {
            sb.append(fileLines[i]);
            if (i < fileLines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * Re-indent {@code newS} to the matched block's indentation so a de-indented model snippet does
     * not break indentation-sensitive languages.
     */
    static String reindent(String newS, String leadFile, String leadOld) {
        if (!leadFile.startsWith(leadOld) || leadFile.length() <= leadOld.length()) return newS;
        String pad = leadFile.substring(leadOld.length());
        String[] nl = newS.split("\n", -1);
        StringBuilder r = new StringBuilder();
        for (int i = 0; i < nl.length; i++) {
            if (!nl[i].isEmpty()) r.append(pad);
            r.append(nl[i]);
            if (i < nl.length - 1) r.append('\n');
        }
        return r.toString();
    }

    static String leadingWs(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        return line.substring(0, i);
    }

    /**
     * Find the file region most similar to {@code oldS} and show its actual current lines with line
     * numbers so the next turn copies verbatim instead of re-guessing.
     */
    public static String nearMiss(String content, String oldS) {
        String[] fileLines = content.split("\n", -1);
        Set<String> oldToks = new HashSet<>();
        for (String l : oldS.split("\n")) for (String w : l.strip().split("\\s+")) if (!w.isEmpty()) oldToks.add(w);
        if (oldToks.isEmpty()) return " — old_string is blank; read_file and copy an exact span.";

        int oldN = Math.max(1, (int) oldS.lines().filter(l -> !l.isBlank()).count());
        int bestStart = -1, bestScore = -1;
        for (int i = 0; i < fileLines.length; i++) {
            int sc = 0;
            for (int k = i; k < Math.min(fileLines.length, i + oldN); k++) {
                for (String w : fileLines[k].strip().split("\\s+")) if (oldToks.contains(w)) sc++;
            }
            if (sc > bestScore) { bestScore = sc; bestStart = i; }
        }
        if (bestStart < 0 || bestScore <= 0) {
            return " — that text isn't in the file. read_file it and copy an exact span before editing.";
        }
        int from = Math.max(0, bestStart - 2);
        int to = Math.min(fileLines.length - 1, bestStart + oldN + 2);
        StringBuilder w = new StringBuilder("\nThe closest region in the file is below — copy old_string "
                + "EXACTLY from these current lines (verbatim, including indentation):\n");
        for (int i = from; i <= to; i++) w.append(i + 1).append(": ").append(fileLines[i]).append('\n');
        return w.toString();
    }

    // ── unified diff preview ────────────────────────────────────────────────────────────────────────

    private record DiffOp(char kind, int oldIdx, int newIdx, String text) { }

    /**
     * Build a clean unified diff preview between {@code before} (nullable for a newly created file)
     * and {@code after}, capped to {@code maxLines} lines so confirmation prompts stay readable.
     */
    public static String unifiedDiff(String label, String before, String after, int maxLines) {
        String safeLabel = (label == null || label.isBlank()) ? "file" : label;
        int limit = maxLines > 0 ? maxLines : 80;
        boolean created = before == null;
        String bNorm = created ? "" : normalizeCrLf(before);
        String aNorm = after == null ? "" : normalizeCrLf(after);
        if (!created && bNorm.equals(aNorm)) {
            return "(no changes)";
        }

        List<String> oldLines = splitDiffLines(bNorm, created);
        List<String> newLines = splitDiffLines(aNorm, false);
        List<DiffOp> ops = diffOps(oldLines, newLines);

        List<String> out = new ArrayList<>();
        out.add("--- " + (created ? "/dev/null" : "a/" + safeLabel));
        out.add("+++ b/" + safeLabel);

        int context = 3;
        int n = ops.size();
        int i = 0;
        while (i < n) {
            while (i < n && ops.get(i).kind() == ' ') i++;
            if (i >= n) break;
            int start = Math.max(0, i - context);
            int end = i;
            while (end < n) {
                if (ops.get(end).kind() != ' ') {
                    end++;
                    continue;
                }
                int eqRun = 0;
                while (end + eqRun < n && ops.get(end + eqRun).kind() == ' ') eqRun++;
                if (end + eqRun >= n || eqRun > context * 2) {
                    end = Math.min(n, end + context);
                    break;
                }
                end += eqRun;
            }

            int oldCount = 0;
            int newCount = 0;
            int oldStart = -1;
            int newStart = -1;
            for (int k = start; k < end; k++) {
                DiffOp op = ops.get(k);
                if (op.kind() != '+') {
                    if (oldStart < 0) oldStart = op.oldIdx() + 1;
                    oldCount++;
                }
                if (op.kind() != '-') {
                    if (newStart < 0) newStart = op.newIdx() + 1;
                    newCount++;
                }
            }
            if (oldStart < 0) oldStart = 0;
            if (newStart < 0) newStart = 0;

            out.add("@@ -" + oldStart + "," + oldCount + " +" + newStart + "," + newCount + " @@");
            for (int k = start; k < end; k++) {
                DiffOp op = ops.get(k);
                out.add(op.kind() + op.text());
            }
            i = end;
        }

        if (out.size() <= limit) {
            return String.join("\n", out);
        }
        int omitted = out.size() - limit;
        List<String> head = new ArrayList<>(out.subList(0, limit));
        head.add("... (" + omitted + " more diff line(s) omitted)");
        return String.join("\n", head);
    }

    private static List<String> splitDiffLines(String s, boolean absent) {
        if (absent || s.isEmpty()) return List.of();
        String trimmed = s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
        String[] parts = trimmed.split("\n", -1);
        List<String> list = new ArrayList<>(parts.length);
        for (String p : parts) list.add(p);
        return list;
    }

    /**
     * Line diff via common-prefix/suffix trimming plus bounded LCS DP. Trimming first keeps large
     * files with localized edits O(changed^2) and instant; huge wholesale rewrites degrade to a
     * single delete/insert block so memory stays strictly bounded.
     */
    private static List<DiffOp> diffOps(List<String> oldLines, List<String> newLines) {
        int oldN = oldLines.size();
        int newN = newLines.size();
        int prefix = 0;
        while (prefix < oldN && prefix < newN && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < oldN - prefix && suffix < newN - prefix
                && oldLines.get(oldN - 1 - suffix).equals(newLines.get(newN - 1 - suffix))) {
            suffix++;
        }

        List<DiffOp> ops = new ArrayList<>(oldN + newN);
        for (int i = 0; i < prefix; i++) {
            ops.add(new DiffOp(' ', i, i, oldLines.get(i)));
        }

        int m = oldN - prefix - suffix;
        int k = newN - prefix - suffix;
        if (m == 0) {
            for (int j = 0; j < k; j++) ops.add(new DiffOp('+', -1, prefix + j, newLines.get(prefix + j)));
        } else if (k == 0) {
            for (int i = 0; i < m; i++) ops.add(new DiffOp('-', prefix + i, -1, oldLines.get(prefix + i)));
        } else if ((long) m * k > 2_000_000L) {
            for (int i = 0; i < m; i++) ops.add(new DiffOp('-', prefix + i, -1, oldLines.get(prefix + i)));
            for (int j = 0; j < k; j++) ops.add(new DiffOp('+', -1, prefix + j, newLines.get(prefix + j)));
        } else {
            int[][] dp = new int[m + 1][k + 1];
            for (int i = m - 1; i >= 0; i--) {
                String ol = oldLines.get(prefix + i);
                for (int j = k - 1; j >= 0; j--) {
                    if (ol.equals(newLines.get(prefix + j))) dp[i][j] = dp[i + 1][j + 1] + 1;
                    else dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
            int i = 0, j = 0;
            while (i < m && j < k) {
                if (oldLines.get(prefix + i).equals(newLines.get(prefix + j))) {
                    ops.add(new DiffOp(' ', prefix + i, prefix + j, oldLines.get(prefix + i)));
                    i++;
                    j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    ops.add(new DiffOp('-', prefix + i, -1, oldLines.get(prefix + i)));
                    i++;
                } else {
                    ops.add(new DiffOp('+', -1, prefix + j, newLines.get(prefix + j)));
                    j++;
                }
            }
            while (i < m) { ops.add(new DiffOp('-', prefix + i, -1, oldLines.get(prefix + i))); i++; }
            while (j < k) { ops.add(new DiffOp('+', -1, prefix + j, newLines.get(prefix + j))); j++; }
        }

        for (int s = 0; s < suffix; s++) {
            int oi = oldN - suffix + s;
            int ni = newN - suffix + s;
            ops.add(new DiffOp(' ', oi, ni, oldLines.get(oi)));
        }
        return ops;
    }
}
