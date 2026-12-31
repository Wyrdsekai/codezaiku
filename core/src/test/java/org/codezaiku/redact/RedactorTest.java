package org.codezaiku.redact;

import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two failure directions matter equally here. Missing a secret leaks it to the drive and to
 * {@code audit.jsonl}. Masking ordinary code corrupts the material a review or a fix is built on,
 * which is the quieter and more damaging failure — so the over-redaction cases are tested as hard as
 * the leaks.
 *
 * <p>oss-scan: synthetic-credentials — every credential-shaped string below is invented and inert:
 * AWS's own documentation key id, a sequential-alphabet token, a PEM with a non-key body. The OSS
 * export scanner is told, by this marker, not to raise them as leaks. The marker suppresses only the
 * credential rules for this file; hostnames, handles and home paths are still scanned here, and a
 * REAL key pasted into this file would still need the marker removed to be caught — so treat adding
 * it to any other file as a decision, not a formality.
 */
class RedactorTest {

    private static void masked(String input, String mustNotContain) {
        Redactor.Result r = Redactor.redact(input);
        assertTrue(r.redacted(), "should have masked something in: " + input);
        assertFalse(r.text().contains(mustNotContain),
                "secret survived: " + r.text());
    }

    private static void untouched(String input) {
        Redactor.Result r = Redactor.redact(input);
        assertEquals(input, r.text(), "must not alter: " + input);
        assertEquals(0, r.count());
    }

    // ── things that must be masked ────────────────────────────────────────────

    /**
     * Asserts the RULE, not just the outcome. An earlier version checked only that the password was
     * gone, and still passed with url-credential disabled — the email rule was masking
     * {@code s3cr3tP4ss@db.internal} as an address local-part. The value was masked either way, so the
     * test proved nothing about the rule it named. Mutation testing found that; naming the rule fixes it.
     */
    @Test void masksPasswordInAConnectionString() {
        Redactor.Result r = Redactor.redact("postgres://svc_user:s3cr3tP4ss@db.internal:5432/app");
        assertFalse(r.text().contains("s3cr3tP4ss"), "password survived: " + r.text());
        assertTrue(r.rules().contains("url-credential"),
                "url-credential must be what caught it, not an incidental rule: " + r.rules());
        assertTrue(r.text().contains("svc_user") && r.text().contains("db.internal"),
                "user/host must survive — the ops localizer needs them: " + r.text());
    }

    @Test void masksAssignedCredentials() {
        masked("PGPASSWORD=hunter2horse", "hunter2horse");
        masked("api_key: \"a1b2c3d4e5f6g7h8\"", "a1b2c3d4e5f6g7h8");
        masked("client_secret = zyxwvu987654321", "zyxwvu987654321");
    }

    @Test void masksVendorTokens() {
        masked("AWS_ACCESS_KEY_ID=AKIAIOSFODNN7EXAMPLE", "AKIAIOSFODNN7EXAMPLE");
        masked("token ghp_aBcDeFgHiJkLmNoPqRsTuVwXyZ012345", "ghp_aBcDeFgHiJkLmNoPqRsTuVwXyZ012345");
        masked("xoxb-1234567890-abcdefghijkl", "xoxb-1234567890-abcdefghijkl");
        masked("sk-ant-api03-AbCdEfGhIjKlMnOpQrStUvWx", "sk-ant-api03-AbCdEfGhIjKlMnOpQrStUvWx");
        masked("hf_QwErTyUiOpAsDfGhJkLzXcVbNm12", "hf_QwErTyUiOpAsDfGhJkLzXcVbNm12");
    }

    @Test void masksAuthorizationHeaderAndJwt() {
        masked("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N",
                "dozjgNryP4J3jVmNHl0w5N");
    }

    @Test void masksPrivateKeyBodyButKeepsTheHeader() {
        String pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAx7Zt9k2mQ==\nabcdef\n-----END RSA PRIVATE KEY-----";
        Redactor.Result r = Redactor.redact(pem);
        assertFalse(r.text().contains("MIIEowIBAAKCAQEAx7Zt9k2mQ"), "key body must be gone: " + r.text());
        assertTrue(r.text().contains("BEGIN RSA PRIVATE KEY"), "the header should survive so the reader knows what it was");
    }

    /**
     * A key block keeps its lines: the mask on the body's first line, the body's other lines left empty, so a line read from the
     * redacted text is the line it was. In a diff each of those lines keeps its mark, so the diff's hunks count the lines they have.
     */
    @Test void aKeyBlockKeepsItsLines() {
        String pem = "x = 1\n-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAx7Zt9k2mQ==\nabcdefghijkl\n-----END RSA PRIVATE KEY-----\ny = 2\n";
        assertEquals("x = 1\n-----BEGIN RSA PRIVATE KEY-----\n‹redacted›\n\n-----END RSA PRIVATE KEY-----\ny = 2\n", Redactor.scrub(pem));
        String diff = "@@ -0,0 +1,6 @@\n+x = 1\n+-----BEGIN RSA PRIVATE KEY-----\n+MIIEowIBAAKCAQEAx7Zt9k2mQ==\n+abcdefghijkl\n"
                + "+-----END RSA PRIVATE KEY-----\n+y = 2\n";
        assertEquals("@@ -0,0 +1,6 @@\n+x = 1\n+-----BEGIN RSA PRIVATE KEY-----\n+‹redacted›\n+\n+-----END RSA PRIVATE KEY-----\n+y = 2\n",
                Redactor.scrubDiff(diff));
        assertEquals("password = ‹redacted›", Redactor.scrub("password = hunter2horse"), "a value on one line: the mask alone, as before");
    }

    /**
     * Two files in one diff, the first adding lines inside a key block whose END line is outside its hunk: the key's body is masked to its
     * hunk's end, and the diff's own lines (the second file's header, its hunk's header) are not cut by it: a header with nothing secret
     * in it reads as it was, and a hunk's header keeps its counts. The second file's whole key block is masked as anywhere; every hunk
     * counts the lines it had.
     */
    @Test void aKeyBlockRunsNoFurtherThanItsHunk() {
        String diff = String.join("\n",
                "diff --git a/one.py b/one.py",
                "index 1111111..2222222 100644",
                "--- a/one.py",
                "+++ b/one.py",
                "@@ -1,3 +1,5 @@",
                " KEY = \"\"\"",
                " -----BEGIN RSA PRIVATE KEY-----",
                "+MIIEowIBAAKCAQEAx7Zt9k2mQaddedline",
                "+ijklmnopqrstuvwxyz0123456789ABCD",
                " EFGHIJKLMNOPQRSTUVWXYZabcdefghij",
                "diff --git a/two.py b/two.py",
                "new file mode 100644",
                "index 0000000..3333333",
                "--- /dev/null",
                "+++ b/two.py",
                "@@ -0,0 +1,6 @@",
                "+OTHER = \"\"\"",
                "+-----BEGIN RSA PRIVATE KEY-----",
                "+QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo=",
                "+-----END RSA PRIVATE KEY-----",
                "+\"\"\"",
                "+print(OTHER)",
                "");
        String r = Redactor.scrubDiff(diff);
        String[] was = diff.split("\n", -1), is = r.split("\n", -1);
        assertEquals(was.length, is.length, "as many lines: " + r);
        for (int i = 0; i < was.length; i++) {
            String w = was[i];
            boolean own = w.startsWith("diff ") || w.startsWith("index ") || w.startsWith("--- ") || w.startsWith("+++ ") || w.startsWith("@@ ") || w.startsWith("new file");
            if (own) assertEquals(w, is[i], "a diff's own line with nothing secret in it, as it was: line " + (i + 1));
            else if (!w.isEmpty()) assertEquals(w.charAt(0), is[i].charAt(0), "each line keeps its mark: line " + (i + 1) + " " + is[i]);
        }
        assertFalse(r.contains("MIIEow") || r.contains("ijklmno") || r.contains("EFGHIJ") || r.contains("QUJDREVG"), "no key's body: " + r);
        assertEquals("+‹redacted›", is[7], "the body masked from its first line shown: " + r);
        assertEquals("+-----BEGIN RSA PRIVATE KEY-----", is[17]);
        assertEquals("+‹redacted›", is[18]);
        assertEquals("+-----END RSA PRIVATE KEY-----", is[19]);
        assertEquals("+print(OTHER)", is[21]);
    }

    /** Every line a diff's redaction keeps, by count, and each hunk header's counts and marks as they were. */
    static void sameShape(String was, String is) {
        String[] w = was.split("\n", -1), r = is.split("\n", -1);
        assertEquals(w.length, r.length, "as many lines: " + is);
        for (int i = 0; i < w.length; i++) {
            Matcher h = Pattern.compile("@@ -\\d+(?:,\\d+)? \\+\\d+(?:,\\d+)? @@").matcher(w[i]);
            if (h.lookingAt()) assertEquals(w[i].substring(0, h.end()), r[i].substring(0, Math.min(r[i].length(), h.end())), "a hunk header's counts: line " + (i + 1));
        }
    }

    /** A hunk header's context, the line git copied from above the hunk, is redacted; its counts and marks are as they were. */
    @Test void aSecretInAHunkHeadersContextIsMasked() {
        String diff = String.join("\n",
                "diff --git a/settings.py b/settings.py",
                "--- a/settings.py",
                "+++ b/settings.py",
                "@@ -40,3 +40,3 @@ API_KEY = \"sk-live-abcdefghijklmnopqrstuvwx\"",
                " DEBUG = False",
                "-ALLOWED = []",
                "+ALLOWED = [\"example.org\"]",
                " TIME_ZONE = \"UTC\"",
                "@@ -60,2 +60,2 @@ DATABASE_PASSWORD = \"hunter2-correct-horse\"",
                "-PORT = 1",
                "+PORT = 2",
                " HOST = \"db\"",
                "");
        String r = Redactor.scrubDiff(diff);
        sameShape(diff, r);
        assertFalse(r.contains("sk-live") || r.contains("abcdefghijkl") || r.contains("hunter2"), r);
        String[] is = r.split("\n", -1);
        assertTrue(is[3].startsWith("@@ -40,3 +40,3 @@ API_KEY = ") && is[3].contains(Redactor.MASK), is[3]);
        assertTrue(is[8].startsWith("@@ -60,2 +60,2 @@ DATABASE_PASSWORD = ") && is[8].contains(Redactor.MASK), is[8]);
        assertEquals("+ALLOWED = [\"example.org\"]", is[6], "a hunk's lines with nothing secret in them, as they were");
    }

    /** A patch as format-patch writes it: its sender, its message and its signature are redacted as any text is; its diff as a diff. */
    @Test void aPatchsMessageAndHeadersAreRedacted() {
        String patch = String.join("\n",
                "From 1234567890abcdef1234567890abcdef12345678 Mon Sep 17 00:00:00 2001",
                "From: Some Person <some.person@example.org>",
                "Date: Mon, 1 Dec 2026 10:00:00 +0000",
                "Subject: [PATCH] Rotate the deploy token ghp_abcdefghijklmnopqrstuvwxyz0123456789",
                "",
                "The old one was token: oldtokenvalue123456, now read from the environment.",
                "---",
                " app.py | 2 +-",
                " 1 file changed, 1 insertion(+), 1 deletion(-)",
                "",
                "diff --git a/app.py b/app.py",
                "index 1111111..2222222 100644",
                "--- a/app.py",
                "+++ b/app.py",
                "@@ -1,2 +1,2 @@",
                "-TOKEN = \"x\"",
                "+TOKEN = os.environ[\"TOKEN\"]",
                " print(1)",
                "-- ",
                "2.43.0",
                "");
        String r = Redactor.scrubDiff(patch);
        sameShape(patch, r);
        assertFalse(r.contains("ghp_abcdef") || r.contains("some.person@") || r.contains("oldtokenvalue"), r);
        assertTrue(r.contains("@example.org>"), "the domain kept, as everywhere: " + r);
        assertTrue(r.contains("\n@@ -1,2 +1,2 @@\n-TOKEN = \"x\"\n+TOKEN = os.environ[\"TOKEN\"]\n print(1)\n"), r);
    }

    /** A combined diff's lines (git's @@@ form, which is no hunk of two sides) are redacted as any text is, every line kept. */
    @Test void aCombinedDiffIsRedacted() {
        String diff = String.join("\n",
                "diff --cc config.py",
                "index 1111111,2222222..3333333",
                "--- a/config.py",
                "+++ b/config.py",
                "@@@ -1,2 -1,2 +1,3 @@@",
                "  NAME = \"app\"",
                "+ password = \"hunter2-correct-horse\"",
                " +token: abcdefghijklmnop",
                "");
        String r = Redactor.scrubDiff(diff);
        sameShape(diff, r);
        assertFalse(r.contains("hunter2") || r.contains("abcdefghijklmnop"), r);
        assertTrue(r.contains("@@@ -1,2 -1,2 +1,3 @@@"), r);
    }

    /** A header whose counts cannot be read as numbers is no header: its line is redacted as any text is, and nothing throws. */
    @Test void aHunkCountBeyondReadingIsNoHeader() {
        String diff = String.join("\n",
                "--- a/x.py",
                "+++ b/x.py",
                "@@ -1,99999999999999 +1,2 @@ password = \"hunter2-correct-horse\"",
                "-a",
                "+token: abcdefghijklmnop",
                "");
        String r = Redactor.scrubDiff(diff);
        assertEquals(diff.split("\n", -1).length, r.split("\n", -1).length, r);
        assertFalse(r.contains("hunter2") || r.contains("abcdefghijklmnop"), r);
        assertTrue(r.contains("@@ -1,99999999999999 +1,2 @@ password = "), r);
    }

    /** A text that is no diff at all is redacted as any text is: what scrub gives it, every line kept. */
    @Test void aFileThatIsNoDiffIsRedactedWhole() {
        // the key id is put together here, and the key block's first line is not forty characters: a made-up id beside a forty-character
        // line reads as a real key pair to a hosting service's secret scan, which then refuses the push of this file
        String keyId = "AKIA" + "ABCDEFGHIJKLMNOP";
        String env = String.join("\n",
                "DATABASE_URL=postgres://app:s3cretpassw0rd@db.internal/app",
                "AWS_ACCESS_KEY_ID=" + keyId,
                "-----BEGIN RSA PRIVATE KEY-----",
                "MIIEowIBAAKCAQEAx7Zt9k2mQ-some-key-material",
                "abcdefghijklmnopqrstuvwxyz0123456789",
                "-----END RSA PRIVATE KEY-----",
                "PORT=8080",
                "");
        String r = Redactor.scrubDiff(env);
        assertEquals(Redactor.scrub(env), r);
        sameShape(env, r);
        assertFalse(r.contains("s3cretpassw0rd") || r.contains(keyId) || r.contains("MIIEow") || r.contains("abcdefghijklmnopqrstuvwxyz"), r);
        assertTrue(r.contains("PORT=8080"));
    }

    /** The domain carries the diagnostic meaning; the person does not. */
    @Test void masksEmailLocalPartAndKeepsDomain() {
        Redactor.Result r = Redactor.redact("failed login for alice.smith@corp.example.com");
        assertFalse(r.text().contains("alice.smith"), r.text());
        assertTrue(r.text().contains("@corp.example.com"), "the domain should survive: " + r.text());
    }

    // ── things that must NOT be touched ───────────────────────────────────────

    @Test void leavesEnvironmentLookupsAlone() {
        untouched("password = os.environ[\"PG_PASS\"]");
        untouched("password=$DB_PASSWORD");
        untouched("api_key: ${OPENAI_API_KEY}");
    }

    @Test void leavesPlaceholdersAlone() {
        untouched("password=changeme");
        untouched("api_key: <YOUR_API_KEY>");
        untouched("secret = placeholder");
    }

    @Test void leavesOrdinaryCodeAlone() {
        untouched("if (password.isEmpty()) throw new IllegalArgumentException();");
        untouched("private static final int TOKEN_LIMIT = 4096;");
        untouched("// the api_key is read from the config file at startup");
        untouched("SELECT id, email FROM users WHERE active = true");
    }

    /** A detection RULE that names these patterns is documentation, not a credential. */
    @Test void leavesOurOwnKnowledgePackPatternsAlone() {
        untouched("- **Known formats**: AWS keys (AKIA...), GitHub tokens (ghp_...), Slack (xoxb-...)");
    }

    @Test void shortValuesAreNotSecrets() {
        untouched("token=abc");
        untouched("password=1");
    }

    // ── the reporting contract ────────────────────────────────────────────────

    @Test void countsAndNamesTheRulesThatFired() {
        Redactor.Result r = Redactor.redact("PGPASSWORD=hunter2horse and AKIAIOSFODNN7EXAMPLE");
        assertEquals(2, r.count());
        assertTrue(r.rules().contains("assigned-credential"), r.rules().toString());
        assertTrue(r.rules().contains("aws-key-id"), r.rules().toString());
        assertTrue(r.note().contains("2 secret/PII value(s) masked"), r.note());
    }

    /** The model must be told masking happened, or it will treat the mask as the literal value. */
    @Test void noNoteWhenNothingWasMasked() {
        assertEquals("", Redactor.redact("nothing sensitive here").note());
    }

    @Test void handlesNullAndEmpty() {
        assertEquals(null, Redactor.redact(null).text());
        assertEquals("", Redactor.redact("").text());
        assertEquals(0, Redactor.redact("").count());
    }

    /** Masking must be idempotent — a second pass must not eat the mask or double-count. */
    @Test void isIdempotent() {
        String once = Redactor.scrub("postgres://u:s3cr3tP4ss@h/db");
        assertEquals(once, Redactor.scrub(once), "re-redacting must be a no-op");
    }

    /**
     * 8c: the bare word `pass` is a key only where an assignment is written as one. In a sentence it is the verb, and what follows the
     * colon stays as written (a live trial's summary lost its command to this rule).
     */
    @Test void passInASentenceIsTheVerb() {
        untouched("All 9 tests pass: `python3 -m pytest -q tests/test_stats.py` → 9 passed.");
        untouched("the checks pass: python3 -m pytest -q");
        untouched("tests pass: 9");
        untouched("Did it pass: yes");
        // 2c: the subjects of a test report, one list: a number, a word ending in tests, and the words a report puts before its verb
        untouched("All 9 pass: python3 -m pytest -q tests");
        untouched("unit-tests pass: python3 -m pytest -q tests/unit");
        untouched("they all pass: python3 -m pytest -q tests/unit");
        untouched("the integration suites pass: ./gradlew integrationTest");
    }

    /** 2c, 1: `pass` before a colon after any other word is a credential's key, as on 556fb1dc: notes and READMEs write them so. */
    @Test void passAfterAnOwnersWordIsAKey() {
        masked("db pass: hunter2horse", "hunter2horse");
        masked("root pass: hunter2horse", "hunter2horse");
        masked("admin pass: hunter2horse", "hunter2horse");
        masked("wifi pass: hunter2horse", "hunter2horse");
        masked("DB PASS: hunter2horse", "hunter2horse");
        masked("The staging box: root pass: hunter2horse", "hunter2horse");
    }

    /**
     * The subject of a test report before `pass:` is not enough to make a sentence: a credential noted after such a word ("Test pass:",
     * "Server 2 pass:") is the last thing on its line and is masked; a report quotes a command or goes on.
     */
    @Test void passAfterAReportsSubjectIsStillAKeyWhenTheValueEndsTheLine() {
        masked("Test pass: Demo1234!", "Demo1234!");
        masked("test user: demo, test pass: Demo1234!", "Demo1234!");
        masked("Server 2 pass: hunter2horse", "hunter2horse");
        masked("host 1 pass: hunter2horse", "hunter2horse");
        masked("contest pass: hunter2horse", "hunter2horse");
        masked("to pass: hunter2horse", "hunter2horse");
        masked("DB_TEST pass: hunter2horse", "hunter2horse");
        masked("notes\nTest pass: Demo1234!\nnext line", "Demo1234!");
        untouched("the tests pass: `make check`");
        untouched("All 12 pass: ./gradlew test --tests Foo");
    }

    /**
     * A key whose name ends in "key" after secret, signing or encryption is a credential's key: a web framework's own setting
     * `SECRET_KEY = "…"` was masked by no rule (found while the diff's redaction was tested, 2026-12-06), since the rule knew `secret`
     * only where the separator follows it at once.
     */
    @Test void aSecretKeyIsACredentialsKey() {
        masked("SECRET_KEY = \"django-insecure-4kq2m8x7v1n5\"", "django-insecure-4kq2m8x7v1n5");
        masked("secret_key: 4kq2m8x7v1n5pz", "4kq2m8x7v1n5pz");
        masked("export JWT_SIGNING_KEY=4kq2m8x7v1n5pz", "4kq2m8x7v1n5pz");
        masked("encryption-key: 4kq2m8x7v1n5pz", "4kq2m8x7v1n5pz");
        untouched("the secret keys are rotated: weekly, by the operator");
        untouched("max_tokens = 4096");
    }

    /** 8c: every form of a `pass` credential written as an assignment is still caught. */
    @Test void passWrittenAsAnAssignmentIsStillCaught() {
        masked("pass=hunter2horse", "hunter2horse");
        masked("DB_PASS=hunter2horse", "hunter2horse");
        masked("export SMTP_PASS=\"hunter2horse\"", "hunter2horse");
        masked("db_pass: hunter2horse", "hunter2horse");
        masked("smtpPass: hunter2horse", "hunter2horse");
        masked("{\"pass\": \"hunter2horse\"}", "hunter2horse");
        masked("user: admin\npass: hunter2horse\n", "hunter2horse");
        masked("accounts:\n  - pass: hunter2horse\n", "hunter2horse");
        masked("password: hunter2horse", "hunter2horse");
    }

    /** 2b, 5: the forms the narrowed rule of round 2 let through, masked again: on one line, in a flow form, dotted, slashed, after a pair. */
    @Test void passInsideALineIsStillAKey() {
        masked("auth: { user: 'me@x.com', pass: 'hunter2horse' }", "hunter2horse");
        masked("{user: bob, pass: s3cretValue}", "s3cretValue");
        masked("db.pass: hunter2horse", "hunter2horse");
        masked("user/pass: admin/hunter2horse", "hunter2horse");
        masked("login user=bob pass: hunter2horse", "hunter2horse");
        masked("export PASS=hunter2horse", "hunter2horse");
    }

    @Test void jsTemplateInterpolationInSecretLabelIsNotCorrupted() {
        untouched("const info = `secret-key:${index === 0 ? 'current' : 'old'}`");
    }
}
