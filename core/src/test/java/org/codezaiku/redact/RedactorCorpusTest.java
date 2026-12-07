package org.codezaiku.redact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 6d, 3 and 4, and 6e, 2 and 3: the redaction corpus, captured on a281aebb ({@code /pins/redaction-a281aebb.json}: 157 texts, each with the file it
 * is of, what a281aebb showed of it, how many values it masked and by which rules), compared mask for mask with what is shown now.
 * <ul>
 *   <li>every text that is not of a source file (yaml, json, toml, ini, properties, .env, shell scripts, a Dockerfile, a Makefile,
 *       manifests) and every text with no file (a command's output, a log, a diff, through redact and scrubDiff) is masked exactly as
 *       a281aebb masked it: the text, the count and the rules;</li>
 *   <li>a source file's text is as a281aebb showed it, but for the two lists below, which are the change in both directions: what is
 *       shown now that a281aebb masked (code after a secret-named key), and what is masked now that a281aebb showed (a literal).</li>
 * </ul>
 */
class RedactorCorpusTest {

    /** A source line shown now where a281aebb masked a value of it: what is shown now, and why what is shown is code (or known). */
    record Shown(String now, String why) { }

    /** Source lines shown now, masked on a281aebb: code after a secret-named key (a call, a name, an attribute, an index, a type). */
    static final Map<String, Shown> SHOWN_NOW = new LinkedHashMap<>();
    /** Source lines masked now, shown on a281aebb: a literal after a secret-named key. Some lines are in both lists. */
    static final Map<String, String> MASKED_NOW = new LinkedHashMap<>();

    static void shown(String key, String now, String why) { SHOWN_NOW.put(key, new Shown(now, why)); }

    static {
        for (String ext : List.of("py", "ts", "go", "java")) shown("src/app." + ext + "|password = get_password()", "password = get_password()", "a call");
        shown("login.ts|const creds = { password: hunter2xyz }", "const creds = { password: hunter2xyz }", "a name (a variable)");
        shown("login.ts|login({ password: Hunter2Secret, user })", "login({ password: Hunter2Secret, user })", "a name (a variable)");
        shown("login.ts|  api_key: SomeLongCapitalisedKeyValue", "  api_key: SomeLongCapitalisedKeyValue", "a name (a type or a variable)");
        shown("login.ts|export function auth(token: string): boolean {", "export function auth(token: string): boolean {", "a type");
        shown("login.ts|export function sign(secret: string = 'dev-secret-123456') {}", "export function sign(secret: string = '‹redacted›') {}", "a type; the literal after it masked");
        shown("app.py|conn = {\"password\": secretValue}", "conn = {\"password\": secretValue}", "a name (a variable)");
        shown("app.py|connect(password=str(x))", "connect(password=str(x))", "a call");
        shown("app.py|def rotate(self, secret: Optional[str] = None):", "def rotate(self, secret: Optional[str] = None):", "a type");
        shown("app.py|token = settings.token", "token = settings.token", "an attribute");
        shown("app.py|secret = vault[\"secret\"]", "secret = vault[\"secret\"]", "an index");
        shown("App.java|String token = System.getenv(\"TOKEN\");", "String token = System.getenv(\"TOKEN\");", "a call");
        shown("lib.rs|let secret: String = env::var(\"SECRET\").unwrap();", "let secret: String = env::var(\"SECRET\").unwrap();", "a type and a call");
        shown("App.kt|val token: String = \"kotlin-tok-123456\"", "val token: String = \"‹redacted›\"", "a type; the literal after it masked");
        shown("build.groovy|password = hunter2hunter2", "password = hunter2hunter2", "a name (a bare word is a variable)");
        shown("settings.ts|const s = { password: hunter2hunter2 };", "const s = { password: hunter2hunter2 };", "a name (a variable)");
        shown("Login.jsx|<p>password: hunter2hunter2</p>", "<p>password: hunter2hunter2</p>", "KNOWN: JSX text, which is text, stays as it is (round 6e)");
        shown("app.rb|PASSWORD = <<~EOS\n  hunter2hunter2\nEOS", "PASSWORD = <<~EOS\n  hunter2hunter2\nEOS",
                "a heredoc's opening (code); its text, the secret, was shown by a281aebb too: KNOWN, heredocs");

        MASKED_NOW.put("main.go|secret := \"s3cr3t-value-1234\"", "secret := \"‹redacted›\"");
        MASKED_NOW.put("main.go|password := `raw-go-pw-123456`", "password := `‹redacted›`");
        MASKED_NOW.put("app.py|def login(token: str = \"abc123def456\"):", "def login(token: str = \"‹redacted›\"):");
        MASKED_NOW.put("app.py|PASSWORD = \"correct horse battery staple\"", "PASSWORD = \"‹redacted›\"");
        MASKED_NOW.put("app.py|api_key = r'raw-literal-key-1234'", "api_key = r'‹redacted›'");
        MASKED_NOW.put("app.py|token = f\"tok-{suffix}-literal\"", "token = f\"‹redacted›\"");
        MASKED_NOW.put("app.rb|password => \"ruby-hash-rocket-pw\"", "password => \"‹redacted›\"");
        MASKED_NOW.put("login.ts|export function sign(secret: string = 'dev-secret-123456') {}", "export function sign(secret: string = '‹redacted›') {}");
        MASKED_NOW.put("App.kt|val token: String = \"kotlin-tok-123456\"", "val token: String = \"‹redacted›\"");
        // round 6e: a comment or parentheses before the literal, a literal continued, a PHP array's quoted key
        MASKED_NOW.put("app.ts|const password = // the database's\n  \"hunter2hunter2\";", "const password = // the database's\n  \"‹redacted›\";");
        MASKED_NOW.put("app.ts|const secret = /* rotated monthly */ \"rotated-secret-77\";", "const secret = /* rotated monthly */ \"‹redacted›\";");
        MASKED_NOW.put("settings.py|password = (\"hunter2hunter2\")", "password = (\"‹redacted›\")");
        MASKED_NOW.put("settings.py|password = (\n    \"hunter2\"\n    \"hunter2-tail\"\n)", "password = (\n    \"‹redacted›\"\n    \"‹redacted›\"\n)");
        MASKED_NOW.put("settings.py|password = (  # wrapped\n    \"hunter2hunter2\"\n)", "password = (  # wrapped\n    \"‹redacted›\"\n)");
        MASKED_NOW.put("settings.py|password = \"hunter2\" \\\n    \"hunter2-tail\"", "password = \"‹redacted›\" \\\n    \"‹redacted›\"");
        MASKED_NOW.put("settings.py|password = \"hunter2\" \"hunter2-tail\"", "password = \"‹redacted›\" \"‹redacted›\"");
        MASKED_NOW.put("settings.py|password = \"abc\" + \"hunter2-tail\"", "password = \"‹redacted›\" + \"‹redacted›\"");
        MASKED_NOW.put("config.php|return ['password' => 'php-array-pass-1'];", "return ['password' => '‹redacted›'];");
        // masked then and now; the quotes or the symbol's colon around it now kept, as every other literal's are
        MASKED_NOW.put("app.ts|const token = `template-token-12345`;", "const token = `‹redacted›`;");
        MASKED_NOW.put("config.rb|config.password = :hunter2hunter2", "config.password = :‹redacted›");
        MASKED_NOW.put("config.rb|settings = { password: :hunter2hunter2, user: :bob }", "settings = { password: :‹redacted›, user: :bob }");
        MASKED_NOW.put("config.exs|config :app, secret: :elixir_atom_secret", "config :app, secret: :‹redacted›");
    }

    /** The values a281aebb masked in {@code text}, by laying its masked text over the text. */
    static List<String> maskedValues(String text, String masked) {
        String[] parts = masked.split(Pattern.quote(Redactor.MASK), -1);
        List<String> out = new ArrayList<>();
        if (parts.length == 1) return out;
        StringBuilder p = new StringBuilder("^");
        for (int i = 0; i < parts.length; i++) { if (i > 0) p.append("(.+?)"); p.append(Pattern.quote(parts[i])); }
        Matcher m = Pattern.compile(p.append("$").toString(), Pattern.DOTALL).matcher(text);
        assertTrue(m.matches(), "a281aebb's masked text lies over its text: " + text);
        for (int g = 1; g <= m.groupCount(); g++) out.add(m.group(g));
        return out;
    }

    static int count(String in, String what) {
        int n = 0;
        for (int i = in.indexOf(what); i >= 0; i = in.indexOf(what, i + 1)) n++;
        return n;
    }

    /**
     * Round 6e: over the whole source corpus, every text in which a value a281aebb masked is shown now. Each is in {@link #SHOWN_NOW}
     * with why what is shown is code, or why it is known; no other.
     */
    @Test void everySourceTextWhoseMaskedValueIsShownNowIsListedWithWhy() throws Exception {
        List<String> shownNow = new ArrayList<>();
        int sources = 0, maskedThen = 0;
        for (JsonNode c : corpus()) {
            String file = c.path("file").asText(""), text = c.path("text").asText();
            if (!Redactor.kindOf(file).source()) continue;
            sources++;
            String then = c.path("masked").asText(), now = Redactor.redact(text, file).text();
            List<String> values = maskedValues(text, then);
            if (!values.isEmpty()) maskedThen++;
            for (String v : values) if (count(now, v) > count(then, v)) { shownNow.add(file + "|" + text); break; }
        }
        assertEquals(new ArrayList<>(SHOWN_NOW.keySet()).stream().sorted().toList(), shownNow.stream().sorted().toList(),
                "every text with a value a281aebb masked that is shown now is listed, with why");
        System.out.println("source texts " + sources + ", with a value a281aebb masked " + maskedThen + ", with one of those shown now " + shownNow.size());
    }

    static JsonNode corpus() throws Exception {
        try (InputStream in = RedactorCorpusTest.class.getResourceAsStream("/pins/redaction-a281aebb.json")) { return new ObjectMapper().readTree(in); }
    }

    static List<String> rules(JsonNode n) {
        List<String> out = new ArrayList<>();
        n.forEach(x -> out.add(x.asText()));
        return out;
    }

    @Test void everyTextThatIsNotSourceIsMaskedExactlyAsA281aebbMaskedIt() throws Exception {
        int compared = 0, kinds = 0;
        Set<String> seen = new TreeSet<>();
        for (JsonNode c : corpus()) {
            String file = c.path("file").asText(""), text = c.path("text").asText();
            if (Redactor.kindOf(file).source()) continue;
            Redactor.Result now = file.isEmpty() ? Redactor.redact(text) : Redactor.redact(text, file);
            String at = file + ": " + text;
            assertEquals(c.path("masked").asText(), now.text(), at);
            assertEquals(c.path("count").asInt(), now.count(), at);
            assertEquals(rules(c.path("rules")), now.rules(), at);
            if (c.has("scrubDiff")) assertEquals(c.path("scrubDiff").asText(), Redactor.scrubDiff(text), "the diff, " + at);
            if (!file.isEmpty()) assertEquals(c.path("masked").asText(), Redactor.redact(text, Redactor.Kind.OTHER).text(), at);
            compared++;
            if (seen.add(file.contains(".") ? file.substring(file.lastIndexOf('.')) : file.isEmpty() ? "(no file)" : file)) kinds++;
        }
        assertTrue(compared >= 40, "at least forty texts that are not source: " + compared);
        assertTrue(kinds >= 10, "across the kinds: " + seen);
    }

    @Test void aSourceFilesTextIsAsA281aebbShowedItButForTheTwoLists() throws Exception {
        int listed = 0;
        for (JsonNode c : corpus()) {
            String file = c.path("file").asText(""), text = c.path("text").asText();
            if (!Redactor.kindOf(file).source()) continue;
            String key = file + "|" + text, now = Redactor.redact(text, file).text();
            String expected = SHOWN_NOW.containsKey(key) ? SHOWN_NOW.get(key).now() : MASKED_NOW.containsKey(key) ? MASKED_NOW.get(key) : c.path("masked").asText();
            if (SHOWN_NOW.containsKey(key) || MASKED_NOW.containsKey(key)) listed++;
            assertEquals(expected, now, key + " (a281aebb: " + c.path("masked").asText() + ")");
        }
        Set<String> both = new LinkedHashSet<>(SHOWN_NOW.keySet());
        both.addAll(MASKED_NOW.keySet());
        assertEquals(both.size(), listed, "every listed line is in the corpus");
    }

    /** The four lines the brief names, in .py .ts .go .java: what a281aebb did with each, and what is done now. */
    @Test void theLinesAModelEditsInEachLanguage() throws Exception {
        for (JsonNode c : corpus()) {
            String file = c.path("file").asText("");
            if (!file.startsWith("src/app.")) continue;
            String text = c.path("text").asText(), then = c.path("masked").asText(), now = Redactor.redact(text, file).text();
            switch (text) {
                case "password = os.environ[\"X\"]", "self.password = password", "password: str" -> { assertEquals(text, then, file); assertEquals(text, now, file); }
                case "password = get_password()" -> { assertEquals("password = ‹redacted›", then, file); assertEquals(text, now, file); }
                default -> throw new AssertionError("not one of the four: " + text);
            }
        }
    }
}
