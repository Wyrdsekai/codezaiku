package org.codezaiku.redact;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The assigned-credential rule in a language's source file ({@link Redactor.Kind}): a literal is a secret and code is not.
 *
 * <p>After a secret-named key in the code ({@code password}, {@code api_key}, {@code token} and the rest of {@link Redactor#KEYS}) and
 * its separator ({@code =}, {@code :}, {@code :=}, {@code =>}):
 * <ul>
 *   <li>a string literal (quoted, back-quoted, triple-quoted, raw, with a prefix such as {@code r}, {@code b}, {@code f}) has what is
 *       between its quotes masked, all of it, where the rule of every other text would mask a value ({@link Redactor#masksValue});
 *       so too where a type stands between the key's colon and an {@code =} that the literal follows
 *       ({@code token: str = "abc123def456"}); line breaks, comments and parentheses may stand before it, and a literal continued
 *       (by {@code +}, by literals next to each other, by a backslash at a line's end) is masked whole ({@link #value}); in Ruby and
 *       Elixir a symbol is a literal;</li>
 *   <li>anything else is code and is kept whole: a type ({@code token: string}, {@code secret: Optional[str]}), a call and the strings
 *       given to it ({@code os.Getenv("DB_PASSWORD")}), a name, an attribute, an index.</li>
 * </ul>
 * A key that stands in a string literal or a comment (a URL's {@code ?token=}, a YAML text kept in a triple-quoted string,
 * {@code # password: ...}) is not code: there the rule of every other text applies, as it always did. Where each character stands is
 * read by a small reader of the language's quotes and comments ({@link #places}); a string the reader cannot see the end of on its line
 * ends with the line, unless the language's strings of that kind run over lines.
 */
final class SourceText {
    private SourceText() { }

    record Masked(String text, int hits) { }

    static final byte CODE = 0, STRING = 1, COMMENT = 2;

    /** A key and its separator, in code: the value is what follows. */
    private static final Pattern KEY = Pattern.compile("(?i)" + Redactor.KEYS + "([\"'`]?)[ \\t]*(:=|=>|:|=)(?!=)[ \\t]*");

    /** A literal's prefix: Python's r b f u (and pairs), C#'s @ and $, C++'s L u8 R. */
    private static final Pattern PREFIX = Pattern.compile("(?:[rRbBfFuU]{1,2}|@|\\$|L|u8|u8R|R|@\\$|\\$@)?");

    static Masked mask(String text, Redactor.Kind kind) {
        byte[] at = places(text, kind);
        List<int[]> cuts = new ArrayList<>();   // start, end of what is masked: what lies between a literal's quotes, or a value
        // a key in the code: the literal rule
        Matcher k = KEY.matcher(text);
        while (k.find()) {
            if (!inCode(text, at, k.start())) continue;
            List<int[]> lits = value(text, at, k.end(), kind);
            if (lits.isEmpty() && k.group(2).equals(":")) lits = defaultAfterType(text, at, k.end(), kind);
            if (lits.isEmpty()) continue;
            StringBuilder whole = new StringBuilder();
            boolean any = false;
            for (int[] l : lits) { String c = text.substring(l[0], l[1]); whole.append(c); any |= masks(c); }
            if (any || masks(whole.toString())) for (int[] l : lits) if (l[1] > l[0]) cuts.add(new int[]{l[0], l[1]});
        }
        // a key in a string or a comment: the rule of every other text, as it always was
        Matcher m = Redactor.assignedRule().matcher(text);
        while (m.find()) {
            if (inCode(text, at, m.start(1))) continue;
            if (Redactor.masksValue(m.group(2))) cuts.add(new int[]{m.start(2), m.end(2)});
        }
        if (cuts.isEmpty()) return new Masked(text, 0);
        cuts.sort((x, y) -> Integer.compare(x[0], y[0]));
        StringBuilder sb = new StringBuilder();
        int pos = 0, hits = 0;
        for (int[] c : cuts) {
            if (c[0] < pos) continue;   // one inside another: the first stands
            sb.append(text, pos, c[0]).append(Redactor.masked(text.substring(c[0], c[1]), false));
            pos = c[1];
            hits++;
        }
        sb.append(text, pos, text.length());
        return new Masked(sb.toString(), hits);
    }

    /** Whether a literal's text is masked: as every other text masks a value, by the whole of it or by its first word. */
    private static boolean masks(String content) {
        if (Redactor.masksValue(content)) return true;
        Matcher w = FIRST_WORD.matcher(content);
        return w.lookingAt() && Redactor.masksValue(w.group());
    }

    private static final Pattern KEY_WORD = Pattern.compile("(?i)" + Redactor.KEYS);

    /** A value as the rule of every other text reads it: up to a space, a quote, a comma, a semicolon or a brace. */
    private static final Pattern FIRST_WORD = Pattern.compile("[^\\s\"',;}]{4,}");

    /**
     * Whether the key that begins at {@code key} stands in the code: itself; or, a quoted key ({@code "password": ...}), its quotes
     * around it and nothing else, the opening one where a string opens in the code.
     */
    private static boolean inCode(String text, byte[] at, int key) {
        if (at[key] == CODE) return true;
        Matcher w = KEY_WORD.matcher(text).region(key, text.length());
        if (!w.lookingAt() || key == 0 || w.end() >= text.length()) return false;
        int open = key - 1, close = w.end();
        char q = text.charAt(open);
        if ("\"'`".indexOf(q) < 0 || text.charAt(close) != q) return false;
        return at[open] == STRING && (open == 0 || at[open - 1] == CODE) && at[close] == STRING && (close + 1 == text.length() || at[close + 1] != STRING);
    }

    /**
     * The literal a key's separator is followed by, from {@code from}: after spaces, line breaks, comments and opening parentheses
     * ({@code password =\n  "…"}, prettier's layout of a long string; {@code password = ("…")}, Python's wrapped form; a comment between).
     * A literal continued (by a {@code +}, by another literal next to it on its line or after a backslash at its line's end, or by another
     * inside the same parentheses) brings the next literal with it. The spans of each literal's text; empty when no literal follows.
     */
    static List<int[]> value(String text, byte[] at, int from, Redactor.Kind kind) {
        List<int[]> out = new ArrayList<>();
        int n = text.length(), i = from, depth = 0;
        while (i < n) {   // the gap before the literal: anything but code that is not a space, a line break or an opening parenthesis
            char c = text.charAt(i);
            if (at[i] == COMMENT || c == ' ' || c == '\t' || c == '\n' || c == '\r') { i++; continue; }
            if (c == '(' && at[i] == CODE) { depth++; i++; continue; }
            break;
        }
        int[] lit = literal(text, at, i, kind);
        while (lit != null) {
            out.add(lit);
            int j = lit[2];
            boolean plus = false, crossed = false;
            while (j < n) {   // what stands between this literal and a next one that continues it
                char c = text.charAt(j);
                if (at[j] == COMMENT || c == ' ' || c == '\t' || c == '\r') { j++; continue; }
                if (c == '\n') { crossed = true; j++; continue; }
                if (c == '\\' && at[j] == CODE && j + 1 < n && (text.charAt(j + 1) == '\n' || text.charAt(j + 1) == '\r')) { j += 2; continue; }   // a line continued
                if (c == '+' && at[j] == CODE && !plus) { plus = true; j++; continue; }
                break;
            }
            if (crossed && !plus && depth == 0 && !continued(text, lit[2], j)) break;   // a line break alone ends the statement
            lit = literal(text, at, j, kind);
        }
        return out;
    }

    /** Whether the line break between {@code from} and {@code to} follows a backslash at its line's end (the line continued). */
    private static boolean continued(String text, int from, int to) {
        for (int j = from; j < to; j++) if (text.charAt(j) == '\\' && j + 1 < to && (text.charAt(j + 1) == '\n' || text.charAt(j + 1) == '\r')) return true;
        return false;
    }

    /**
     * The span of a literal's text that opens at {@code i} (a prefix allowed), and where the literal ends: from after its opening quote to
     * its closing one, or to its line's end where it does not close there; in Ruby and Elixir a symbol ({@code :secret}) is a literal
     * too, its name the text. Null when what stands at {@code i} is no literal.
     */
    static int[] literal(String text, byte[] at, int i, Redactor.Kind kind) {
        if (i >= text.length()) return null;
        if (kind == Redactor.Kind.RUBY && text.charAt(i) == ':' && at[i] == CODE && i + 1 < text.length()
                && (Character.isLetter(text.charAt(i + 1)) || text.charAt(i + 1) == '_') && (i == 0 || text.charAt(i - 1) != ':')) {
            int e = i + 1;
            while (e < text.length() && (Character.isLetterOrDigit(text.charAt(e)) || text.charAt(e) == '_')) e++;
            if (e < text.length() && (text.charAt(e) == '?' || text.charAt(e) == '!')) e++;
            return new int[]{i + 1, e, e};
        }
        Matcher p = PREFIX.matcher(text).region(i, text.length());
        int q = p.lookingAt() ? p.end() : i;
        if (q >= text.length() || kind.quotes.indexOf(text.charAt(q)) < 0 || at[q] != STRING) return null;
        if (q > i && at[i] != CODE) return null;
        char c = text.charAt(q);
        int open = kind.triple && text.startsWith(String.valueOf(c).repeat(3), q) ? 3 : 1;
        int end = q;
        while (end < text.length() && at[end] == STRING) end++;
        String delim = String.valueOf(c).repeat(open);
        int close = end - open >= q + open && text.startsWith(delim, end - open) ? end - open : end;
        return new int[]{q + open, Math.max(q + open, close), end};
    }

    /**
     * After a key's colon and a type: the literal after the type's {@code =} at the same depth, on the same line ({@code token: str =
     * "abc"}, {@code secret: string = 'x'}); null when the line goes on to a comma, a bracket's end or its end with no such literal.
     */
    static List<int[]> defaultAfterType(String text, byte[] at, int from, Redactor.Kind kind) {
        int depth = 0;
        for (int i = from; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n') return List.of();
            if (at[i] != CODE) continue;
            if (ch == '(' || ch == '[' || ch == '{' || ch == '<') depth++;
            else if (ch == ')' || ch == ']' || ch == '}' || ch == '>') { if (depth == 0) return List.of(); depth--; }
            else if ((ch == ',' || ch == ';') && depth == 0) return List.of();
            else if (ch == '=' && depth == 0) {
                if (i + 1 < text.length() && (text.charAt(i + 1) == '=' || text.charAt(i + 1) == '>')) return List.of();
                return value(text, at, i + 1, kind);
            }
        }
        return List.of();
    }

    /**
     * Where each character of {@code text} stands: in the code, in a string literal (its quotes included) or in a comment, by the
     * language's quotes and comments. A string that runs over lines in the language (a triple-quoted one, a back-quoted one where the
     * kind says so) runs on; any other ends with its line, closed or not.
     */
    static byte[] places(String text, Redactor.Kind kind) {
        int n = text.length();
        byte[] at = new byte[n];
        int i = 0;
        while (i < n) {
            boolean comment = false;
            for (String lc : kind.lineComment) if (text.startsWith(lc, i) && !(kind.blockOpen != null && text.startsWith(kind.blockOpen, i))) { comment = true; break; }
            if (comment) {
                while (i < n && text.charAt(i) != '\n') at[i++] = COMMENT;
                continue;
            }
            if (kind.blockOpen != null && text.startsWith(kind.blockOpen, i)) {
                int close = text.indexOf(kind.blockClose, i + kind.blockOpen.length());
                int end = close < 0 ? n : close + kind.blockClose.length();
                while (i < end) at[i++] = COMMENT;
                continue;
            }
            char c = text.charAt(i);
            if (kind.quotes.indexOf(c) < 0) { at[i++] = CODE; continue; }
            if (c == '\'' && kind.apostropheIsChar) {   // a char ('a', '\n', 'A'); otherwise a lifetime or a name's part: code
                int close = charClose(text, i);
                if (close < 0) { at[i++] = CODE; continue; }
                while (i <= close) at[i++] = STRING;
                continue;
            }
            int open = kind.triple && text.startsWith(String.valueOf(c).repeat(3), i) ? 3 : 1;
            String delim = String.valueOf(c).repeat(open);
            boolean runs = open == 3 || (c == '`' && kind.backquoteRuns);
            boolean escapes = !(c == '`' && kind == Redactor.Kind.GO);
            for (int k = 0; k < open; k++) at[i++] = STRING;
            while (i < n) {
                char d = text.charAt(i);
                if (d == '\n' && !runs) break;
                if (escapes && d == '\\' && i + 1 < n) { at[i++] = STRING; at[i++] = STRING; continue; }
                if (text.startsWith(delim, i)) { for (int k = 0; k < open; k++) at[i++] = STRING; break; }
                at[i++] = STRING;
            }
        }
        return at;
    }

    /** Where a char literal that opens at {@code i} closes, within ten characters on its line; -1 when it does not (a lifetime, a name's quote). */
    private static int charClose(String text, int i) {
        for (int j = i + 1; j < Math.min(text.length(), i + 11); j++) {
            char d = text.charAt(j);
            if (d == '\n') return -1;
            if (d == '\\') { j++; continue; }
            if (d == '\'') return j == i + 1 ? -1 : j;
        }
        return -1;
    }
}
