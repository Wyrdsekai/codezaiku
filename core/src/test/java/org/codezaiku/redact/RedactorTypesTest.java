package org.codezaiku.redact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 6c, 4, as ruled again in 6d: in a source file a literal after a key that names a secret is masked, and code is not (a type, a
 * call, a name); every other file, and every text with no file, is masked exactly as a281aebb masks it ({@link RedactorCorpusTest}).
 * Pairs in .ts, .py, .java, .go, .rs, .yaml, .env, .json; and what read_file showed the model of typed code on a281aebb, against what
 * it shows now.
 */
class RedactorTypesTest {

    static String in(String text, String file) { return Redactor.redact(text, file).text(); }

    static void kept(String text, String file) { assertEquals(text, in(text, file), file + ": a type kept: " + text); }

    static void masked(String text, String secret, String file) {
        String r = in(text, file);
        assertFalse(r.contains(secret), file + ": the value masked: " + r);
        assertTrue(r.contains(Redactor.MASK), r);
    }

    @Test void typeScript() {
        kept("export function auth(token: string): boolean {", "a.ts");
        kept("signIn(username: string, password: string) {}", "a.ts");
        kept("constructor(public secret: string) {}", "a.ts");
        kept("maybe(apiKey: string | null, keys: string[], later: Promise<string>): void {}", "a.ts");
        kept("verify(secret: SessionSecret) {}", "a.ts");
        masked("export const config = { password: \"hunter2hunter2\" };", "hunter2hunter2", "a.ts");
        masked("function withDefault(token: string = \"abc123def456\") {}", "abc123def456", "a.ts");
    }

    @Test void python() {
        kept("def auth(token: str) -> bool:", "a.py");
        kept("def connect(secret: Optional[str] = None):", "a.py");
        kept("    api_key: SecretStr", "a.py");
        kept("def f(api_key: SecretStr = None):", "a.py");
        masked("def connect(password: str = \"hunter2hunter2\"):", "hunter2hunter2", "a.py");
        masked("    token: str = \"abc123def456\"", "abc123def456", "a.py");
        masked("password = \"hunter2hunter2\"", "hunter2hunter2", "a.py");
    }

    @Test void java() {
        kept("record Login(String user, String password) { }", "A.java");   // no colon: nothing to mask, as before
        kept("void auth(String token, char[] password) {}", "A.java");
        masked("String password = \"hunter2hunter2\";", "hunter2hunter2", "A.java");
    }

    @Test void go() {
        kept("func auth(token string) bool {", "a.go");
        kept("type Config struct { Password string `json:\"password\"` }", "a.go");
        masked("password := \"hunter2hunter2\"", "hunter2hunter2", "a.go");
    }

    @Test void rust() {
        kept("fn auth(token: &str) -> bool {", "a.rs");
        kept("struct Login { password: String, api_key: Option<String> }", "a.rs");
        kept("fn sign(secret: &mut Vec<u8>) {}", "a.rs");
        masked("let password = \"hunter2hunter2\";", "hunter2hunter2", "a.rs");
    }

    /** Round 6d: a file that is not source is masked exactly as a281aebb masks it, a type word after the key included. */
    @Test void settingsFilesMaskAValueAsTheyAlwaysDid() {
        masked("password: string", "string", "a.yaml");              // as a281aebb: nothing in a settings file is taken for a type
        masked("password: hunter2", "hunter2", "a.yaml");
        masked("password: Hunter2xyz", "Hunter2xyz", "a.yaml");
        masked("password: long-horse-battery-staple", "long-horse-battery-staple", "a.yaml");   // the reviewer's: a passphrase that begins with a type word
        masked("API_KEY: string", "string", "x.env");
        masked("API_KEY=sk_live_abcdef123456", "sk_live_abcdef123456", "x.env");
        masked("PASSWORD=hunter2hunter2", "hunter2hunter2", ".env");
        masked("{\"password\": \"string\"}", "string", "a.json");
        masked("{\"password\": \"hunter2hunter2\"}", "hunter2hunter2", "a.json");
    }

    /** Round 6d: a text with no file (a command's output, a log, a diff) is masked exactly as a281aebb masks it. */
    @Test void whereNoKindIsKnownTheTextIsMaskedAsBefore() {
        assertEquals("auth(token: ‹redacted› boolean", Redactor.redact("auth(token: string): boolean").text());
        assertEquals("password := os.Getenv(\"DB_PASSWORD\")", Redactor.redact("password := os.Getenv(\"DB_PASSWORD\")").text(), "no := separator outside source");
        assertFalse(Redactor.redact("api_key: SecretStr").text().contains("SecretStr"));
        assertTrue(Redactor.scrubDiff("+    token: string = \"abc123def456\"\n").contains(Redactor.MASK));
    }

    /** Round 6d, 4: Go's := before a call is code, kept whole, the strings given to the call included; before a literal, masked. */
    @Test void goCodeIsNotMangled() {
        kept("password := os.Getenv(\"DB_PASSWORD\")", "main.go");
        kept("token := req.Header.Get(\"X-Token\")", "main.go");
        masked("secret := \"s3cr3t-value-1234\"", "s3cr3t-value-1234", "main.go");
    }

    /** Round 6d: in a source file, a key inside a string or a comment is masked as in any other text. */
    @Test void aKeyInAStringOrACommentOfASourceFileIsMaskedAsAnyText() {
        masked("URL = \"https://example.org/hook?token=query-tok-abcdef\"", "query-tok-abcdef", "a.py");
        masked("# password: comment-pass-9988", "comment-pass-9988", "a.py");
        masked("CONFIG = \"\"\"\npassword: docstring-pass-1234\n\"\"\"", "docstring-pass-1234", "a.py");
        masked("// token: comment-token-445566", "comment-token-445566", "a.ts");
        masked("/* password: block-comment-pass-1 */", "block-comment-pass-1", "a.ts");
    }

    /** Round 6e, 2: line breaks, indentation, comments and parentheses before the literal; a literal continued, masked whole. */
    @Test void aLiteralAfterALineBreakACommentOrParenthesesIsMasked() {
        masked("export const apiKey =\n  \"9f8e7d6c5b4a3f2e1d0c\";", "9f8e7d6c5b4a3f2e1d0c", "client.ts");
        masked("const s = {\n  password:\n    'hunter2hunter2',\n};", "hunter2hunter2", "config.js");
        masked("CONFIG = {\n    \"PASSWORD\":\n        \"hunter2hunter2\",\n}", "hunter2hunter2", "settings.py");
        masked("val token =\n    \"hunter2hunter2\"", "hunter2hunter2", "Config.kt");
        masked("const password = // the database's\n  \"hunter2hunter2\";", "hunter2hunter2", "app.ts");
        masked("password = (\"hunter2hunter2\")", "hunter2hunter2", "a.py");
        String wrapped = in("password = (\n    \"hunter2\"\n    \"tail-of-it\"\n)", "a.py");
        assertFalse(wrapped.contains("hunter2") || wrapped.contains("tail-of-it"), "both parts: " + wrapped);
        String cont = in("password = \"hunter2\" \\\n    \"tail-of-it\"", "a.py");
        assertFalse(cont.contains("tail-of-it"), "the continued part too: " + cont);
        // a line break alone ends the statement: a literal on the next line after code is not the key's
        kept("password = get_password()\nprint(\"a line of its own\")", "a.py");
        kept("if token:\n    raise ValueError(\"no token given\")", "a.py");
    }

    /** Round 6e, 3: a Ruby or Elixir symbol after a key is a value, masked as a literal is. */
    @Test void aRubySymbolIsAValue() {
        masked("config.password = :hunter2hunter2", "hunter2hunter2", "config.rb");
        masked("settings = { password: :hunter2hunter2 }", "hunter2hunter2", "config.rb");
        masked("config :app, secret: :elixir_atom_secret", "elixir_atom_secret", "config.exs");
        kept("user: :bob, mode: :fast", "config.rb");
    }

    @Test void anEmailInADefaultArgumentStaysMasked() {
        assertFalse(in("    email: str = \"test@example.com\"", "a.py").contains("test@"), "known: masked, as every address's person is");
    }

    /** read_file's answer for two typed files, as the loop masks it before the model sees it: on a281aebb (the pin), and now. */
    @Test void whatReadFileShowsOfTypedCodeAgainstA281aebb(@TempDir Path tmp) throws Exception {
        ObjectMapper j = new ObjectMapper();
        JsonNode before;
        try (InputStream in = getClass().getResourceAsStream("/pins/typed-read-a281aebb.json")) { before = j.readTree(in); }
        for (String f : new String[]{"auth.ts", "auth.py"}) {
            try (InputStream in = getClass().getResourceAsStream("/pins/typed/" + f)) { Files.write(tmp.resolve(f), in.readAllBytes()); }
        }
        ReadFileTool r = new ReadFileTool(new PathScope(tmp.toRealPath()));
        ObjectNode a = j.createObjectNode();
        a.put("path", "auth.ts");
        Redactor.Result ts = Redactor.redact(r.execute(a), "auth.ts");
        a.put("path", "auth.py");
        Redactor.Result py = Redactor.redact(r.execute(a), "auth.py");
        // a281aebb masked the types and let two defaults through (the pin was taken before auth.ts got its last line, the export scanner's marker)
        assertTrue(before.get("auth.ts").asText().contains("auth(token: ‹redacted› boolean"), before.toString());
        assertTrue(before.get("auth.py").asText().contains("password: str = \"hunter2hunter2\""), before.toString());
        // now: the types as written, the values masked
        assertEquals("""
                export function auth(token: string): boolean { return token.length > 0; }
                export async function signIn(username: string, password: string) {}
                export class Session { constructor(public secret: string) {} }
                export function maybe(apiKey: string | null, keys: string[], later: Promise<string>): void {}
                export const config = { password: "‹redacted›" };
                export function withDefault(token: string = "‹redacted›") {}
                // oss-scan: synthetic-credentials: the values in this file are made up.
                """, ts.text() + "\n");
        assertEquals("""
                from typing import Optional
                from pydantic import SecretStr

                def auth(token: str) -> bool:
                    return bool(token)

                def connect(secret: Optional[str] = None, api_key: SecretStr = None, password: str = "‹redacted›"):
                    pass

                class Settings:
                    api_key: SecretStr
                    token: str = "‹redacted›"
                    email: str = "‹redacted›@example.com"
                """, py.text() + "\n");
    }
}
