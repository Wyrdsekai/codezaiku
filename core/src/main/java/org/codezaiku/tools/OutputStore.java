package org.codezaiku.tools;

import org.codezaiku.redact.Redactor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Per-session scratch store for oversized command outputs so the model can search or inspect
 * specific line ranges via {@link ReadOutputTool} without re-running expensive builds or tests.
 *
 * <p>Every output is scrubbed via {@link Redactor#scrub} BEFORE hitting disk or memory so stored
 * scratch files never preserve raw credentials. IDs are strictly sequential ({@code out-1},
 * {@code out-2}, ...) and validated on read to prevent path traversal.
 */
public final class OutputStore {

    public static final int DEFAULT_MAX_CHARS = 12_000;
    public static final int DEFAULT_WINDOW_LINES = 200;

    private static final int MAX_REGEX_PATTERN_LENGTH = 500;
    private static final int MAX_REGEX_CHAR_OPS = 500_000;
    private static final Pattern VALID_ID = Pattern.compile("^out-\\d+$");

    public record Saved(String id, int totalLines, int totalChars, String preview) { }

    private static final class SearchLimitException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        SearchLimitException() { super(null, null, false, false); }
    }

    /**
     * Bounded {@link CharSequence} that caps total {@code charAt} inspections across a regex search
     * and checks thread interruption so catastrophic backtracking (ReDoS) cannot hang a session.
     */
    private static final class DeadlineCharSequence implements CharSequence {
        private final CharSequence delegate;
        private final int[] remainingOps;

        DeadlineCharSequence(CharSequence delegate, int[] remainingOps) {
            this.delegate = delegate;
            this.remainingOps = remainingOps;
        }

        @Override
        public int length() {
            return delegate.length();
        }

        @Override
        public char charAt(int index) {
            int left = --remainingOps[0];
            if (left < 0 || ((left & 0x3FF) == 0 && Thread.currentThread().isInterrupted())) {
                throw new SearchLimitException();
            }
            return delegate.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new DeadlineCharSequence(delegate.subSequence(start, end), remainingOps);
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    private final Path dir;
    private final AtomicInteger nextId = new AtomicInteger(0);
    private final Map<String, String> memory = new ConcurrentHashMap<>();
    private final Map<String, String> labels = new ConcurrentHashMap<>();
    private final Map<String, String> fences = new ConcurrentHashMap<>();
    private final Set<String> diskIds = ConcurrentHashMap.newKeySet();

    /** Creates a store writing under {@code dir}, or in memory only when {@code dir} is null. */
    public OutputStore(Path dir) {
        this.dir = dir == null ? null : dir.toAbsolutePath().normalize();
    }

    /**
     * Redacts and stores {@code fullOutput}, returning a head+tail preview capped to
     * {@code inlineBudgetChars} with a concrete {@code read_output} call for follow-up inspection.
     */
    public Saved save(String label, String fullOutput, int inlineBudgetChars) {
        return saveInternal(label, fullOutput, inlineBudgetChars, null);
    }

    /**
     * Redacts and stores untrusted {@code fullOutput} tagged with {@code fenceTag} (for example
     * {@code "remote-output"}) so both the inline preview and every subsequent {@link #read} slice
     * or search result remain wrapped in {@code <<<tag ... tag>>>} with embedded markers neutralized.
     */
    public Saved saveFenced(String label, String fullOutput, int inlineBudgetChars, String fenceTag) {
        String cleanTag = (fenceTag == null || fenceTag.isBlank()) ? null : fenceTag.strip();
        return saveInternal(label, fullOutput, inlineBudgetChars, cleanTag);
    }

    private Saved saveInternal(String label, String fullOutput, int inlineBudgetChars, String fenceTag) {
        String scrubbed = Redactor.scrub(fullOutput == null ? "" : fullOutput);
        String id = "out-" + nextId.incrementAndGet();
        labels.put(id, label == null ? "" : label);
        if (fenceTag != null) {
            fences.put(id, fenceTag);
        }

        int totalChars = scrubbed.length();
        int totalLines = (int) scrubbed.lines().count();

        if (dir != null) {
            try {
                Files.createDirectories(dir);
                setPosixPermsBestEffort(dir, "rwx------");
                Path logFile = dir.resolve(id + ".log");
                Files.writeString(logFile, scrubbed, StandardCharsets.UTF_8);
                setPosixPermsBestEffort(logFile, "rw-------");
                diskIds.add(id);
            } catch (IOException e) {
                // Keep output available in memory if the scratch directory cannot be written.
                memory.put(id, scrubbed);
            }
        } else {
            memory.put(id, scrubbed);
        }

        int budget = Math.max(0, inlineBudgetChars);
        String body;
        if (budget == 0) {
            body = "";
        } else if (scrubbed.length() <= budget) {
            body = scrubbed;
        } else {
            int head = budget / 2;
            int tail = budget - head;
            int omitted = scrubbed.length() - budget;
            body = scrubbed.substring(0, head)
                    + "\n...[omitted " + omitted + " chars]...\n"
                    + scrubbed.substring(scrubbed.length() - tail);
        }

        String rendered = fenceTag != null ? wrapFence(body, fenceTag) : body;
        String note = "\n[output truncated: " + totalLines + " lines / " + totalChars + " chars saved as " + id
                + ". Use read_output(id=\"" + id + "\", pattern=\"...\", start_line=1, end_line=100) "
                + "to search or inspect specific lines without re-running.]";
        return new Saved(id, totalLines, totalChars, rendered + note);
    }

    /**
     * Reads back a saved output by {@code id}: filters by case-insensitive regex (falling back to
     * literal substring on invalid syntax, oversized patterns, or regex backtracking exhaustion)
     * when {@code pattern} is given, otherwise slices 1-based inclusive lines {@code [startLine..endLine]}
     * (default {@code 1..200}). Output is capped to {@code maxChars} (default {@value #DEFAULT_MAX_CHARS}).
     */
    public String read(String id, String pattern, int startLine, int endLine, int maxChars) {
        if (id == null || !VALID_ID.matcher(id.strip()).matches()) {
            return "ERROR: invalid output id '" + id + "' (expected format: out-1, out-2, ...).";
        }
        String cleanId = id.strip();
        String text = load(cleanId);
        if (text == null) {
            return "ERROR: no saved output with id '" + cleanId + "'.";
        }
        List<String> lines = text.lines().toList();
        int total = lines.size();
        if (total == 0) {
            return "(" + cleanId + " is empty)";
        }
        int cap = maxChars > 0 ? maxChars : DEFAULT_MAX_CHARS;
        String fenceTag = fences.get(cleanId);

        if (pattern != null && !pattern.isBlank()) {
            return search(cleanId, lines, pattern, startLine, endLine, cap, fenceTag);
        }
        return slice(cleanId, lines, startLine, endLine, cap, fenceTag);
    }

    private String load(String cleanId) {
        String inMem = memory.get(cleanId);
        if (inMem != null) return inMem;
        if (dir == null) return null;
        Path file = dir.resolve(cleanId + ".log").normalize();
        if (!dir.equals(file.getParent())) return null;
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String search(String cleanId, List<String> lines, String pattern,
                                 int startLine, int endLine, int cap, String fenceTag) {
        int total = lines.size();
        int from = startLine > 0 ? startLine : 1;
        int to = endLine > 0 ? Math.min(total, endLine) : total;
        if (from > total || from > to) {
            return "No lines matched pattern '" + pattern + "' in " + cleanId + " (" + total + " total lines).";
        }

        // Long patterns skip regex compilation so oversized model inputs cannot trigger costly automata.
        if (pattern.length() > MAX_REGEX_PATTERN_LENGTH) {
            return literalSearch(cleanId, lines, pattern, from, to, cap, fenceTag,
                    "pattern exceeded " + MAX_REGEX_PATTERN_LENGTH + " chars; used literal substring search");
        }

        Pattern compiled;
        try {
            compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            // Models often pass error messages containing unescaped parentheses or brackets; treat as literal substring.
            return literalSearch(cleanId, lines, pattern, from, to, cap, fenceTag, null);
        }

        StringBuilder body = new StringBuilder();
        int totalMatches = 0;
        int shownMatches = 0;
        boolean capped = false;
        int[] budget = { MAX_REGEX_CHAR_OPS };
        try {
            for (int i = from - 1; i < to; i++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new SearchLimitException();
                }
                String line = lines.get(i);
                if (!compiled.matcher(new DeadlineCharSequence(line, budget)).find()) continue;
                totalMatches++;
                if (capped) continue;
                String numbered = (i + 1) + ": " + line;
                if (body.length() > 0 && body.length() + 1 + numbered.length() > cap) {
                    capped = true;
                    continue;
                }
                if (body.length() == 0 && numbered.length() > cap) {
                    body.append(numbered, 0, cap);
                    shownMatches++;
                    capped = true;
                    continue;
                }
                if (body.length() > 0) body.append('\n');
                body.append(numbered);
                shownMatches++;
            }
        } catch (SearchLimitException e) {
            return literalSearch(cleanId, lines, pattern, from, to, cap, fenceTag,
                    "regex search exceeded step budget; fell back to literal substring search");
        }
        return formatSearchResult(cleanId, pattern, total, totalMatches, shownMatches, capped, cap,
                body.toString(), fenceTag, null);
    }

    private static String literalSearch(String cleanId, List<String> lines, String pattern,
                                        int from, int to, int cap, String fenceTag, String fallbackNote) {
        int total = lines.size();
        String needle = pattern.toLowerCase(Locale.ROOT);
        StringBuilder body = new StringBuilder();
        int totalMatches = 0;
        int shownMatches = 0;
        boolean capped = false;
        for (int i = from - 1; i < to; i++) {
            String line = lines.get(i);
            if (!line.toLowerCase(Locale.ROOT).contains(needle)) continue;
            totalMatches++;
            if (capped) continue;
            String numbered = (i + 1) + ": " + line;
            if (body.length() > 0 && body.length() + 1 + numbered.length() > cap) {
                capped = true;
                continue;
            }
            if (body.length() == 0 && numbered.length() > cap) {
                body.append(numbered, 0, cap);
                shownMatches++;
                capped = true;
                continue;
            }
            if (body.length() > 0) body.append('\n');
            body.append(numbered);
            shownMatches++;
        }
        return formatSearchResult(cleanId, pattern, total, totalMatches, shownMatches, capped, cap,
                body.toString(), fenceTag, fallbackNote);
    }

    private static String formatSearchResult(String cleanId, String pattern, int total, int totalMatches,
                                             int shownMatches, boolean capped, int cap, String body,
                                             String fenceTag, String fallbackNote) {
        if (totalMatches == 0) {
            String suffix = fallbackNote == null ? "" : "; " + fallbackNote;
            return "No lines matched pattern '" + pattern + "' in " + cleanId
                    + " (" + total + " total lines" + suffix + ").";
        }
        String rendered = fenceTag != null ? wrapFence(body, fenceTag) : body;
        StringBuilder out = new StringBuilder();
        out.append('(').append(cleanId).append(" matches for \"").append(pattern).append("\": ")
                .append(shownMatches).append(" of ").append(totalMatches).append(" matching line(s), ")
                .append(total).append(" total lines");
        if (fallbackNote != null) out.append("; ").append(fallbackNote);
        out.append(")\n").append(rendered);
        if (capped) {
            int omitted = totalMatches - shownMatches;
            out.append("\n...[capped at ").append(cap).append(" chars");
            if (omitted > 0) out.append("; ").append(omitted).append(" more matching line(s) omitted");
            out.append(" — narrow pattern or pass start_line/end_line]");
        }
        return out.toString();
    }

    private static String slice(String cleanId, List<String> lines, int startLine, int endLine,
                                int cap, String fenceTag) {
        int total = lines.size();
        int start = startLine > 0 ? startLine : 1;
        if (start > total) {
            return "ERROR: start_line " + start + " is past end of " + cleanId + " (" + total + " lines).";
        }
        int end = endLine > 0 ? Math.min(total, endLine) : Math.min(total, start + DEFAULT_WINDOW_LINES - 1);
        if (end < start) {
            return "ERROR: end_line " + end + " is before start_line " + start + ".";
        }

        StringBuilder body = new StringBuilder();
        int lastShown = start - 1;
        boolean capped = false;
        for (int lineNo = start; lineNo <= end; lineNo++) {
            String numbered = lineNo + ": " + lines.get(lineNo - 1);
            if (body.length() > 0 && body.length() + 1 + numbered.length() > cap) {
                capped = true;
                break;
            }
            if (body.length() == 0 && numbered.length() > cap) {
                body.append(numbered, 0, cap);
                lastShown = lineNo;
                capped = true;
                break;
            }
            if (body.length() > 0) body.append('\n');
            body.append(numbered);
            lastShown = lineNo;
        }

        String rendered = fenceTag != null ? wrapFence(body.toString(), fenceTag) : body.toString();
        StringBuilder out = new StringBuilder();
        out.append('(').append(cleanId).append(" lines ").append(start).append('-').append(lastShown)
                .append(" of ").append(total).append(")\n")
                .append(rendered);
        if (capped && lastShown < total) {
            int nextStart = lastShown + 1;
            int nextEnd = Math.min(total, nextStart + DEFAULT_WINDOW_LINES - 1);
            out.append("\n...[capped at ").append(cap).append(" chars; continue with read_output(id=\"")
                    .append(cleanId).append("\", start_line=").append(nextStart)
                    .append(", end_line=").append(nextEnd).append(")]");
        }
        return out.toString();
    }

    /** Neutralize embedded fence tokens inside untrusted output before wrapping with {@code fenceTag}. */
    private static String wrapFence(String text, String fenceTag) {
        String open = "<<<" + fenceTag;
        String close = fenceTag + ">>>";
        String safe = (text == null ? "" : text)
                .replace(open, "<<< " + fenceTag)
                .replace(close, fenceTag + " >>>");
        return open + "\n" + safe + "\n" + close;
    }

    private static void setPosixPermsBestEffort(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Best-effort owner-only permissions on POSIX; ignored on Windows or non-POSIX mounts.
        }
    }

    /** Removes scratch files written by this store and clears in-memory entries. */
    public void clear() {
        memory.clear();
        labels.clear();
        fences.clear();
        if (dir != null) {
            for (String id : List.copyOf(diskIds)) {
                try { Files.deleteIfExists(dir.resolve(id + ".log")); }
                catch (IOException ignored) { /* best-effort session cleanup */ }
            }
        }
        diskIds.clear();
    }
}
