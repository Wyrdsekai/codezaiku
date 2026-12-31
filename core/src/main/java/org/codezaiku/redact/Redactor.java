package org.codezaiku.redact;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks credentials and personal data in text before it leaves the machine or lands on disk.
 *
 * <p>Two exits needed this and had neither. Every tool result — {@code docker logs}, a read file, a
 * fetched page — is fed straight into the model turn, and every ops action is appended to the audit
 * trail. Service logs routinely carry connection strings with inline passwords, and a {@code .env} or
 * a config file read for context carries whatever is in it. So the harness was shipping secrets to
 * the drive and writing them to {@code audit.jsonl}, in a project whose own knowledge pack teaches
 * people to look for exactly these patterns.
 *
 * <p>This is a DIFFERENT job from {@code StackLocalizer.neutralizeLogText}, and both are applied.
 * That one defuses instruction-shaped text so attacker-written logs cannot steer the agent; this one
 * masks values so secrets do not travel. Injection defence and disclosure defence.
 *
 * <p><b>Masking is shape-aware on purpose.</b> A rule broad enough to catch every secret also mangles
 * ordinary code, and a review or a fix built on mangled source is worse than one built on a leaked
 * password. So a value is left alone when it is plainly not a secret: a placeholder, an environment
 * lookup, a variable reference, or too short to be key material. The counts are returned so the
 * caller can tell the model that masking happened — an unexplained {@code ‹redacted›} in a log is
 * confusing, and a model that thinks the password is literally that string will act on it.
 */
public final class Redactor {

    /** Redacted text plus how many values were masked, by rule. */
    public record Result(String text, int count, List<String> rules) {
        public boolean redacted() { return count > 0; }

        /** A one-line note for the model, or "" when nothing was masked. */
        public String note() {
            if (count == 0) return "";
            return "\n[" + count + " secret/PII value(s) masked as ‹redacted› by the harness before you saw "
                    + "this — the real values are NOT available to you. Rules: " + String.join(", ", rules) + "]";
        }
    }

    /** What a masked value is replaced by. */
    public static final String MASK = "‹redacted›";

    private record Rule(String id, Pattern pattern, int valueGroup) { }

    /**
     * Values that are obviously not secrets. Checked against the captured VALUE, so a rule can stay
     * simple: {@code password=os.environ["PG_PASS"]} matches the assignment shape but is skipped here.
     */
    private static final Pattern NOT_A_SECRET = Pattern.compile(
            "(?i)^(?:"
            + "\\$\\{?[a-z_][\\w.]*\\}?"                    // $VAR / ${VAR}
            + "|\\$\\{[a-z_$][\\w.$]*"                      // JS/TS template interpolation `${expr ...}` split at whitespace
            + "|(?:os\\.environ|process\\.env|env)\\b.*"    // env lookups
            + "|<[^>]*>|\\{\\{[^}]*\\}\\}"                  // <PLACEHOLDER> / {{template}}
            + "|(?:your|my|the)[-_ ]?\\w*"                  // your-token, my_password
            + "|change ?me|changeit|placeholder|redacted|example|sample|dummy|test|none|null|nil|empty"
            + "|password|passwd|secret|token|apikey|api[-_]key|xxx+|\\*+|\\.\\.\\.+"
            + ")$");

    /** Below this a "secret" is a flag value or a short word, not key material. */
    private static final int MIN_SECRET_LEN = 6;

    /**
     * What stands before `pass:` when the word is the verb of a test report, not a credential's key: a number, a word that is or ends in
     * one of test, check, suite, case, spec, build, assertion (one or more), or one of all, it, they, these, those, everything, still,
     * now, should, must, to, did, does, not. One list; a lookbehind of bounded length, as Java's must be.
     */
    static final String TEST_REPORT_SUBJECT = "(?:\\b\\d{1,12}|\\b[\\w-]{0,40}(?:tests?|checks?|suites?|cases?|specs?|builds?|assertions?)"
            + "|\\b(?:all|it|they|these|those|everything|still|now|should|must|to|did|does|not))";

    /** After `pass`, a colon and then a backtick, or a word with more words after it on the line: a sentence that goes on, not a value that ends its line. */
    static final String SENTENCE_GOES_ON = "[ \\t]*:[ \\t]*(?:`|\\S+[ \\t]+\\S)";

    /** The names of a credential's key, before its separator: the same in every kind of text. */
    static final String KEYS = "(?:pass(?:wo?rd)|pass(?=[\"']?\\s*=)|pass(?=[\"']?\\s*:)(?!(?<=" + TEST_REPORT_SUBJECT + "[ \\t]pass)" + SENTENCE_GOES_ON + ")|pwd|secret|token|"
            + "api[_-]?key|access[_-]?key|secret[_-]?key|signing[_-]?key|encryption[_-]?key|auth[_-]?token|client[_-]?secret|private[_-]?key)";

    private static final List<Rule> RULES = List.of(
            // Whole key blocks: mask the body, keep the header so the reader knows what was there.
            new Rule("private-key",
                    Pattern.compile("(-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----)"
                            + "([\\s\\S]*?)(-----END)"), 2),
            // Vendor-prefixed tokens are unambiguous — no placeholder check needed.
            new Rule("aws-key-id", Pattern.compile("\\b(AKIA[0-9A-Z]{16})\\b"), 1),
            new Rule("github-token",
                    Pattern.compile("\\b((?:ghp|gho|ghs|ghu|ghr)_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\\b"), 1),
            new Rule("slack-token", Pattern.compile("\\b(xox[baprs]-[A-Za-z0-9-]{10,})\\b"), 1),
            new Rule("openai-key", Pattern.compile("\\b(sk-(?:ant-)?[A-Za-z0-9_-]{20,})\\b"), 1),
            new Rule("hf-token", Pattern.compile("\\b(hf_[A-Za-z0-9]{20,})\\b"), 1),
            new Rule("google-key", Pattern.compile("\\b(AIza[0-9A-Za-z_-]{35})\\b"), 1),
            new Rule("jwt", Pattern.compile("\\b(eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b"), 1),
            // Authorization headers, however the value is shaped.
            new Rule("auth-header",
                    Pattern.compile("(?i)(authorization\\s*[:=]\\s*(?:bearer|basic|token)?\\s*)([^\\s\"',;]{8,})"), 2),
            // scheme://user:PASSWORD@host — the classic way a password reaches a log.
            new Rule("url-credential",
                    Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://[^\\s:/@]+:)([^\\s@/]+)(@)"), 2),
            // password=... / api_key: "..." — the broadest rule, so the placeholder guard matters most here.
            // The key may be QUOTED (`{"password": "x"}`), which an audit found leaking: the rule
            // required the key name to sit directly against its separator, and a closing quote broke it.
            new Rule("assigned-credential",
                    // the bare word `pass` before a colon is a key, as it always was ("db pass: …", "wifi pass: …"), except where what
                    // stands before it, with one space between, is the subject of a test report (TEST_REPORT_SUBJECT): a number ("All 9
                    // pass: …"), a word that is or ends in test, check, suite, case, spec, build or assertion, one or more ("unit-tests
                    // pass: …", "the checks pass: …", whose command a live trial saw masked), or one of all, it, they, these, those,
                    // everything, still, now, should, must, to, did, does, not ("Did it pass: yes", "they all pass: …"). Before `=` it is a
                    // key always. And the subject alone does not make a sentence: "Test pass: Demo1234!" and "Server 2 pass: …" are
                    // credentials in a README. A report goes on after what follows the colon, or quotes a command there; a credential
                    // is the last thing on its line. So the exception also needs what follows the colon to open with a backtick or to
                    // be followed by more words on the line (SENTENCE_GOES_ON).
                    // In a source file, where the key stands in the code, the literal rule takes its place (SourceText).
                    Pattern.compile("(?i)(" + KEYS + "[\"']?\\s*[:=]\\s*[\"']?)([^\\s\"',;}]{4,})", Pattern.MULTILINE), 2),
            // CREDENTIALS PASSED AS COMMAND-LINE FLAGS, which take a SPACE and so never matched the
            // key=value rule above. This is the shape that matters most here: our own ops runs handle
            // redis passwords constantly (`--requirepass`, and the card tells the model to use
            // `redis-cli -a <pass>`), and the audit file is what gets attached to a ticket.
            new Rule("password-flag",
                    Pattern.compile("(?i)((?:--requirepass|--password|--passwd|--pass|--auth|--token)"
                            + "(?:\\s+|=))([^\\s\"';|]{2,})"), 2),
            new Rule("engine-cli-auth-flag",
                    Pattern.compile("(?i)((?:redis-cli|valkey-cli|keydb-cli)[^|;]*?\\s-a\\s+)"
                            + "([^\\s\"';|]{2,})"), 2),
            new Rule("mysql-password-flag",           // -p sticks to its value: `mysql -psecret`
                    Pattern.compile("(?i)(\\bmysql(?:dump|admin)?\\b[^|;]*?\\s-p)([^\\s\"';|]{2,})"), 2),
            new Rule("basic-auth-flag",               // curl -u user:secret
                    Pattern.compile("(?i)((?:^|\\s)-u\\s+[^\\s:\"']+:)([^\\s\"';|]{2,})"), 2),
            new Rule("runtime-config-secret",         // CONFIG SET requirepass <value>
                    Pattern.compile("(?i)(\\bconfig\\s+set\\s+(?:requirepass|masterauth)\\s+)"
                            + "([^\\s\"';|]{2,})"), 2),
            // PII: keep the domain, mask who. An address is often the only personal datum in a log,
            // and the domain is usually the part that carries diagnostic meaning.
            new Rule("email",
                    Pattern.compile("\\b([A-Za-z0-9._%+-]{1,64})(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})\\b"), 1)
    );

    /**
     * Mask every secret-shaped value in {@code text}. Never throws; null in, null out. The text keeps its lines: a value that runs over
     * several lines (a key block's body) is replaced by the mask on its first line and the line breaks it covered, so every line after
     * it is the line it was, and a line number read from the redacted text is the file's own.
     */
    public static Result redact(String text) { return redact(text, false); }

    /**
     * As {@link #redact}, for a unified diff, every line of it redacted and every line kept. Each hunk's lines are redacted apart, and each
     * line a masked value covers keeps its first character, the diff's mark (a space, {@code +} or {@code -}), so the redacted diff is
     * still a diff and its hunks still count the lines they had; a key block cut by its hunk (its END line outside the lines shown, or its
     * BEGIN line) is masked from its first line shown to the hunk's end, or from the hunk's start to its END line. A hunk's header keeps
     * its counts and marks ({@code @@ -1,3 +1,5 @@}) and has what follows them, the line git copied from above the hunk, redacted. Every
     * other line (a file's header, a patch's message and its headers, a combined diff's lines, a text that is no diff at all) is redacted
     * as any text is, its lines kept.
     */
    public static String scrubDiff(String diff) {
        if (diff == null || diff.isEmpty()) return diff;
        String[] lines = diff.split("\n", -1);
        List<String> out = new ArrayList<>();
        int i = 0, other = 0;   // other: where the run of lines that are no hunk's began
        while (i < lines.length) {
            Matcher h = HUNK.matcher(lines[i]);
            if (!h.lookingAt()) { i++; continue; }
            if (i > other) out.add(redact(String.join("\n", Arrays.asList(lines).subList(other, i)), false).text());
            out.add(lines[i].substring(0, h.end()) + redact(lines[i].substring(h.end()), false).text());   // the counts as they are, the rest redacted
            i++;
            int old = h.group(2) == null ? 1 : Integer.parseInt(h.group(2)), neu = h.group(4) == null ? 1 : Integer.parseInt(h.group(4));
            int start = i;
            while (i < lines.length && (old > 0 || neu > 0 || lines[i].startsWith("\\"))) {
                String l = lines[i];
                char c = l.isEmpty() ? ' ' : l.charAt(0);
                if (c == '\\') { i++; continue; }
                if (c == '+') neu--; else if (c == '-') old--; else { old--; neu--; }
                i++;
            }
            if (i > start) out.add(hunk(String.join("\n", Arrays.asList(lines).subList(start, i))));
            other = i;
        }
        if (lines.length > other) out.add(redact(String.join("\n", Arrays.asList(lines).subList(other, lines.length)), false).text());
        return String.join("\n", out);
    }

    /** A hunk's header, its counts readable as numbers (nine digits at most): a line whose counts cannot be read is no header. */
    private static final Pattern HUNK = Pattern.compile("@@ -(\\d{1,9})(?:,(\\d{1,9}))? \\+(\\d{1,9})(?:,(\\d{1,9}))? @@");
    private static final Pattern KEY_BEGIN = Pattern.compile("-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----");
    private static final Pattern KEY_END = Pattern.compile("-----END (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----");

    /** One hunk's lines, redacted: a whole key block as everywhere; one its hunk cuts, from its first line shown to the hunk's end, or from the hunk's start. */
    private static String hunk(String body) {
        String r = redact(body, true).text();
        Matcher b = KEY_BEGIN.matcher(r);
        int lastBegin = -1, lastBeginEnd = -1;
        while (b.find()) { lastBegin = b.start(); lastBeginEnd = b.end(); }
        if (lastBegin >= 0 && !KEY_END.matcher(r).find(lastBeginEnd)) {   // its END is past the hunk: the body to the hunk's end
            String rest = r.substring(lastBeginEnd);
            if (keyBody(rest)) r = r.substring(0, lastBeginEnd) + maskedLines(rest, false);
        }
        Matcher e = KEY_END.matcher(r);
        if (e.find()) {
            int lineStart = r.lastIndexOf('\n', e.start()) + 1;
            if (!KEY_BEGIN.matcher(r.substring(0, e.start())).find() && lineStart > 0) {   // its BEGIN is before the hunk: the hunk's start to its END line
                String before = r.substring(0, lineStart - 1);
                if (keyBody(before)) r = maskedLines(before, true) + r.substring(lineStart - 1);
            }
        }
        return r;
    }

    /** Whether lines of a diff hold a key's body: more than 20 characters once their marks and spaces are taken off. */
    private static boolean keyBody(String lines) {
        int n = 0;
        for (String l : lines.split("\n", -1)) n += l.isEmpty() ? 0 : l.substring(1).strip().length();
        return n > 20;
    }

    /** Lines of a diff masked: each keeps its mark, the mask on the first with anything else; {@code fromALine}: the text begins a line. */
    private static String maskedLines(String text, boolean fromALine) {
        String[] ls = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        boolean placed = false;
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) sb.append('\n');
            boolean startsLine = i > 0 || fromALine;
            String keep = startsLine && !ls[i].isEmpty() ? ls[i].substring(0, 1) : "";
            sb.append(keep);
            if (!placed && !ls[i].substring(keep.length()).isBlank()) { sb.append(MASK); placed = true; }
        }
        return sb.toString();
    }

    /** What a masked value is replaced by: the mask, and the line breaks the value covered (each with its diff mark, in a diff). */
    static String masked(String value, boolean diff) {
        if (value.indexOf('\n') < 0) return MASK;
        String[] lines = value.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        boolean placed = false;
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            String keep = diff && i > 0 && !lines[i].isEmpty() ? lines[i].substring(0, 1) : "";
            sb.append(keep);
            if (!placed && !lines[i].substring(keep.length()).isBlank()) { sb.append(MASK); placed = true; }
        }
        return placed ? sb.toString() : MASK + sb;
    }

    /**
     * What kind of file a text is from, where the caller knows it: a source file of a language in which what follows a name is an
     * expression or a type ({@link #kindOf}, by a closed list of extensions), each with what makes a string literal and a comment in it;
     * or OTHER: every other file (settings of every form, scripts, manifests) and every text with no file (a command's output, a log, a
     * diff), which is masked exactly as it always was.
     */
    public enum Kind {
        OTHER(List.of(), null, null, "", false, false, false),
        /** Python, GDScript */
        PYTHON(List.of("#"), null, null, "\"'", true, false, false),
        /** JavaScript, TypeScript: a back-quoted template runs over lines */
        SCRIPT(List.of("//"), "/*", "*/", "\"'`", false, false, true),
        /** Go: a back-quoted string is raw and runs over lines; a rune in single quotes */
        GO(List.of("//"), "/*", "*/", "\"'`", false, true, true),
        /** Java, Kotlin, Scala, Groovy, C#, Swift, Dart, C, C++, Objective-C++, Rust, PHP: a char in single quotes; a text block in triple quotes */
        C(List.of("//"), "/*", "*/", "\"'", true, true, false),
        /** PHP: comments also after # */
        PHP(List.of("//", "#"), "/*", "*/", "\"'", false, false, false),
        /** Ruby, Elixir */
        RUBY(List.of("#"), null, null, "\"'", true, false, false),
        /** Lua */
        LUA(List.of("--"), "--[[", "]]", "\"'", false, false, false),
        /** Haskell: a quote is part of a name (x') */
        HASKELL(List.of("--"), "{-", "-}", "\"", false, false, false),
        /** OCaml */
        OCAML(List.of(), "(*", "*)", "\"", false, false, false);

        final List<String> lineComment;
        final String blockOpen, blockClose, quotes;
        final boolean triple, apostropheIsChar, backquoteRuns;

        Kind(List<String> lineComment, String blockOpen, String blockClose, String quotes, boolean triple, boolean apostropheIsChar, boolean backquoteRuns) {
            this.lineComment = lineComment; this.blockOpen = blockOpen; this.blockClose = blockClose; this.quotes = quotes;
            this.triple = triple; this.apostropheIsChar = apostropheIsChar; this.backquoteRuns = backquoteRuns;
        }

        /** Whether text of this kind is a language's source. */
        public boolean source() { return this != OTHER; }
    }

    /** The source files, by extension: languages in which what follows a name is an expression or a type. */
    static final Map<String, Kind> SOURCE_FILES = Map.ofEntries(
            Map.entry("py", Kind.PYTHON), Map.entry("pyi", Kind.PYTHON), Map.entry("gd", Kind.PYTHON),
            Map.entry("ts", Kind.SCRIPT), Map.entry("tsx", Kind.SCRIPT), Map.entry("mts", Kind.SCRIPT), Map.entry("cts", Kind.SCRIPT),
            Map.entry("js", Kind.SCRIPT), Map.entry("jsx", Kind.SCRIPT), Map.entry("mjs", Kind.SCRIPT), Map.entry("cjs", Kind.SCRIPT),
            Map.entry("go", Kind.GO),
            Map.entry("java", Kind.C), Map.entry("kt", Kind.C), Map.entry("kts", Kind.C), Map.entry("scala", Kind.C), Map.entry("groovy", Kind.C),
            Map.entry("cs", Kind.C), Map.entry("swift", Kind.C), Map.entry("dart", Kind.C), Map.entry("c", Kind.C), Map.entry("h", Kind.C),
            Map.entry("cc", Kind.C), Map.entry("cpp", Kind.C), Map.entry("hpp", Kind.C), Map.entry("mm", Kind.C), Map.entry("rs", Kind.C),
            Map.entry("php", Kind.PHP),
            Map.entry("rb", Kind.RUBY), Map.entry("ex", Kind.RUBY), Map.entry("exs", Kind.RUBY),
            Map.entry("lua", Kind.LUA), Map.entry("hs", Kind.HASKELL), Map.entry("ml", Kind.OCAML));

    /** The kind of the file named {@code name}: a language's source file by its extension ({@link #SOURCE_FILES}), anything else OTHER. */
    public static Kind kindOf(String name) {
        if (name == null) return Kind.OTHER;
        String n = name.strip();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        String base = n.substring(slash + 1);
        int dot = base.lastIndexOf('.');
        if (dot <= 0) return Kind.OTHER;
        return SOURCE_FILES.getOrDefault(base.substring(dot + 1).toLowerCase(Locale.ROOT), Kind.OTHER);
    }

    /** As {@link #redact(String)}, for the text of a file of {@code kind}. */
    public static Result redact(String text, Kind kind) { return redact(text, false, kind); }

    /** As {@link #redact(String)}, for the text of the file named {@code fileName} ({@link #kindOf}). */
    public static Result redact(String text, String fileName) { return redact(text, false, kindOf(fileName)); }

    private static Result redact(String text, boolean diff) { return redact(text, diff, Kind.OTHER); }

    private static Result redact(String text, boolean diff, Kind kind) {
        if (text == null || text.isEmpty()) return new Result(text, 0, List.of());
        String out = text;
        int total = 0;
        List<String> fired = new ArrayList<>();

        for (Rule rule : RULES) {
            if (kind.source() && rule.id().equals("assigned-credential")) {
                SourceText.Masked m = SourceText.mask(out, kind);
                if (m.hits() > 0) { out = m.text(); total += m.hits(); fired.add(rule.id()); }
                continue;
            }
            Matcher m = rule.pattern().matcher(out);
            StringBuilder sb = new StringBuilder();
            int hits = 0;
            while (m.find()) {
                String value = m.group(rule.valueGroup());
                if (!shouldMask(rule.id(), value)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                    continue;
                }
                StringBuilder rep = new StringBuilder();
                for (int g = 1; g <= m.groupCount(); g++) {
                    String piece = m.group(g);
                    if (piece == null) continue;
                    rep.append(g == rule.valueGroup() ? masked(piece, diff) : piece);
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep.toString()));
                hits++;
            }
            m.appendTail(sb);
            if (hits > 0) { out = sb.toString(); total += hits; fired.add(rule.id()); }
        }
        return new Result(out, total, List.copyOf(fired));
    }

    /** The assigned-credential rule of every text that is not source, for {@link SourceText}: the pattern, and whether a value is masked. */
    static Pattern assignedRule() { return RULES.stream().filter(r -> r.id().equals("assigned-credential")).findFirst().orElseThrow().pattern(); }

    static boolean masksValue(String value) { return shouldMask("assigned-credential", value); }

    /** Convenience for callers that only want the text. */
    public static String scrub(String text) { return redact(text).text(); }

    private static boolean shouldMask(String ruleId, String value) {
        if (value == null || value.isBlank()) return false;
        String v = value.strip();
        // A key block body is whitespace-heavy base64; the length floor and placeholder list do not apply.
        if (ruleId.equals("private-key")) return v.length() > 20;
        // The local part of an address is short by nature, and the vendor-prefixed rules already
        // proved their shape — only the guessy rules get the placeholder and length checks.
        if (ruleId.equals("email")) return true;
        if (v.length() < MIN_SECRET_LEN) return false;
        return !NOT_A_SECRET.matcher(v).matches();
    }

    private Redactor() { }
}
