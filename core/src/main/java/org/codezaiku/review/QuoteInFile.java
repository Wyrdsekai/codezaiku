package org.codezaiku.review;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Where a quoted piece of code lives in a whole file ({@code codezaiku ask}'s citations): every place, by its first and last line, in
 * the file's text as the model was shown it (redacted by the redaction that keeps the file's lines, so the lines are the file's own
 * and a quote of a masked line matches it as it reads: the mask is a word like any other). The quote and the file are reduced alike,
 * line by line (each line trimmed and its runs of spaces made one, blank lines dropped), then both are read as one run of words, the
 * lines joined with a space, so that a quote matches whatever its indentation, and across a line the model wrapped otherwise than the
 * file does (two lines of the file quoted as one, or one as two). The quote is placed as it was written first; only where that finds
 * nothing, with a diff's marks taken off its lines ({@link DiffAnchor#normalizeSnippet}): a line of a file that begins with {@code +}
 * or {@code -} (a continued expression, a list) is code, not a mark. A quote matches at word boundaries only: "x = 1" is not found
 * inside "max = 10". A quote of fewer than {@link #MIN_CHARS} characters is too short to say where it is. One place per line at most.
 * Placing is held to a time limit: past it, {@link OutOfTime}.
 */
public final class QuoteInFile {

    private QuoteInFile() { }

    /** Below this, a quote (as reduced) is found in too many places to place one. */
    public static final int MIN_CHARS = 6;

    /** One place: the first and last line, 1-based. */
    public record Place(int startLine, int endLine) { }

    /** Placing ran past its time limit. */
    public static final class OutOfTime extends RuntimeException {
        public OutOfTime() { super("placing ran past its time limit", null, false, false); }
    }

    /** A file reduced for placing, once for all the quotes placed in it: its words in one run, and where each line begins in it. */
    public static final class Index {
        final String text;
        final int[] starts;
        final int[] lines;

        private Index(String text, int[] starts, int[] lines) { this.text = text; this.starts = starts; this.lines = lines; }
    }

    /** {@code content} reduced for placing, by {@code byNanos} (System.nanoTime) or {@link OutOfTime}. */
    public static Index index(String content, long byNanos) {
        String[] raw = content.split("\n", -1);
        StringBuilder joined = new StringBuilder(content.length());
        int[] starts = new int[raw.length], lines = new int[raw.length];
        int k = 0;
        for (int i = 0; i < raw.length; i++) {
            if ((i & 1023) == 0 && System.nanoTime() > byNanos) throw new OutOfTime();
            String n = DiffAnchor.normalizeLine(raw[i]);
            if (n.isEmpty()) continue;
            if (joined.length() > 0) joined.append(' ');
            starts[k] = joined.length();
            lines[k] = i + 1;
            k++;
            joined.append(n);
        }
        return new Index(joined.toString(), Arrays.copyOf(starts, k), Arrays.copyOf(lines, k));
    }

    /** Every place {@code quote} is found in {@code content}, in the file's order; empty when none, or when the quote is too short. */
    public static List<Place> places(String content, String quote) {
        if (content == null || quote == null) return new ArrayList<>();
        return places(index(content, Long.MAX_VALUE), quote, Long.MAX_VALUE);
    }

    /** As {@link #places(String, String)}, in a file indexed once, by {@code byNanos} (System.nanoTime) or {@link OutOfTime}. */
    public static List<Place> places(Index in, String quote, long byNanos) {
        if (in == null || quote == null) return new ArrayList<>();
        String asWritten = String.join(" ", lines(quote));
        List<Place> found = find(in, asWritten, byNanos);
        if (!found.isEmpty()) return found;
        String unmarked = String.join(" ", DiffAnchor.normalizeSnippet(quote));
        return unmarked.equals(asWritten) ? found : find(in, unmarked, byNanos);
    }

    /** The quote reduced as the file is: each line trimmed, its runs of spaces made one, blank lines dropped; nothing taken off. */
    static List<String> lines(String text) {
        List<String> out = new ArrayList<>();
        for (String raw : text.split("\n", -1)) {
            String n = DiffAnchor.normalizeLine(raw);
            if (!n.isEmpty()) out.add(n);
        }
        return out;
    }

    private static List<Place> find(Index in, String target, long byNanos) {
        List<Place> out = new ArrayList<>();
        if (target.length() < MIN_CHARS || in.starts.length == 0) return out;
        String text = in.text;
        int lastLine = -1;
        for (int at = text.indexOf(target); at >= 0; at = text.indexOf(target, at + 1)) {
            if (System.nanoTime() > byNanos) throw new OutOfTime();
            int end = at + target.length();
            if (isWord(target.charAt(0)) && at > 0 && isWord(text.charAt(at - 1))) continue;
            if (isWord(target.charAt(target.length() - 1)) && end < text.length() && isWord(text.charAt(end))) continue;
            int line = lineAt(in, at);
            if (line == lastLine) continue;   // one place per line
            lastLine = line;
            out.add(new Place(line, lineAt(in, end - 1)));
        }
        return out;
    }

    private static boolean isWord(char c) { return Character.isLetterOrDigit(c) || c == '_'; }

    /** The line the character at {@code offset} of the joined text belongs to. */
    private static int lineAt(Index in, int offset) {
        int lo = 0, hi = in.starts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (in.starts[mid] <= offset) lo = mid; else hi = mid - 1;
        }
        return in.lines[lo];
    }

    /**
     * Of several places, the one a citation is placed at: the one nearest the other citations of the same answer in the same file (by
     * the distance of its first line to theirs, the nearest of them counting); with none there, the first in the file.
     */
    public static Place nearest(List<Place> places, List<Integer> othersInFile) {
        if (places.isEmpty()) return null;
        if (othersInFile == null || othersInFile.isEmpty()) return places.get(0);
        Place best = places.get(0);
        int bestD = Integer.MAX_VALUE;
        for (Place p : places) {
            int d = Integer.MAX_VALUE;
            for (int o : othersInFile) d = Math.min(d, Math.abs(p.startLine() - o));
            if (d < bestD) { bestD = d; best = p; }
        }
        return best;
    }
}
