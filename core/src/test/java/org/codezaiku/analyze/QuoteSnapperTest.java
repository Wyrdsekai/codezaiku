package org.codezaiku.analyze;

// oss-scan: synthetic-credentials
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuoteSnapperTest {

    @Test
    void snapsExactQuotesBlocksEscapesAndRedactsCredentials(@TempDir Path dir) throws Exception {
        Path src = dir.resolve("src/App.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
                package demo;

                public class App {
                    public int add(int a, int b) {
                        return a + b;
                    }

                    public void danger() {
                        String dsn = "postgres://demo:synthetic_pw_998877@db.example/app";
                        System.out.println(dsn);
                    }
                }
                """, StandardCharsets.UTF_8);

        Map<String, Path> roots = Map.of("demo", dir);
        Map<String, String[]> cache = new HashMap<>();

        // Model guessed lines 10..11, actual lines are 4..6 -> snaps accurately
        AnalyzeModel.Ground g = new AnalyzeModel.Ground(
                "demo", "src/App.java", 10, 11,
                "4 | public int add(int a, int b) {\n5 |     return a + b;\n}",
                null, null, false, false);
        AnalyzeModel.Ground snapped = QuoteSnapper.snapOne(g, "demo", roots, cache);
        assertTrue(snapped.verified());
        assertEquals(4, snapped.from());
        assertEquals(6, snapped.to());

        // Hallucinated quote does NOT verify
        AnalyzeModel.Ground fake = new AnalyzeModel.Ground(
                "demo", "src/App.java", 1, 3,
                "public void totallyInventedMethod() { explode(); }",
                null, null, false, false);
        assertFalse(QuoteSnapper.snapOne(fake, "demo", roots, cache).verified());

        // Path traversal, UNIX absolute, and Windows drive-letter escapes are all rejected in snapOne AND excerpt
        assertFalse(QuoteSnapper.snapOne(
                new AnalyzeModel.Ground("demo", "../../etc/passwd", 1, 1, "root", null, null, false, false),
                "demo", roots, cache).verified());
        assertFalse(QuoteSnapper.snapOne(
                new AnalyzeModel.Ground("demo", "C:/Windows/win.ini", 1, 1, "fonts", null, null, false, false),
                "demo", roots, cache).verified());
        assertEquals("", QuoteSnapper.excerpt(dir, "/etc/passwd", 1, 5, 0));
        assertEquals("", QuoteSnapper.excerpt(dir, "../../etc/passwd", 1, 5, 0));
        assertEquals("", QuoteSnapper.excerpt(dir, "C:/Users/example/secret.txt", 1, 5, 0));

        // Redacted URL password matches redacted prompt line without leaking raw password
        String excerpt = QuoteSnapper.excerpt(dir, "src/App.java", 9, 10, 0);
        assertFalse(excerpt.contains("synthetic_pw_998877"));
        assertTrue(excerpt.contains("9 |"));
    }

    @Test
    void analyzeGitHardeningBlocksOptionInjectionAndStripsUrlCredentials() {
        assertTrue(AnalyzeGit.isGitUrl("https://github.com/Wyrdsekai/codezaiku.git"));
        assertTrue(AnalyzeGit.isGitUrl("git@github.com:Wyrdsekai/codezaiku.git"));
        assertTrue(AnalyzeGit.isGitUrl("ssh://git@github.com/Wyrdsekai/codezaiku.git"));

        // Blocked schemes & option injections
        assertFalse(AnalyzeGit.isGitUrl("file:///etc/passwd"));
        assertFalse(AnalyzeGit.isGitUrl("http://169.254.169.254/latest/meta-data"));
        assertFalse(AnalyzeGit.isGitUrl("ssh://-oProxyCommand=id@example.com/repo"));
        assertFalse(AnalyzeGit.isGitUrl("-u@host:repo"));
        assertFalse(AnalyzeGit.isGitUrl("ext::sh -c id"));

        // Credential stripping from URLs and slugs
        String raw = "https://alice:top_secret_pw@git.example.com/org/app.git";
        assertEquals("https://git.example.com/org/app.git", AnalyzeGit.sanitizeUrl(raw));
        assertFalse(AnalyzeGit.canonicalUrlSlug(raw).contains("top_secret_pw"));
    }

    @Test
    void pureSnapQuoteLinesPrefersMatchNearestHintLine() {
        String[] lines = {
                "alpha();",
                "return ok;",
                "beta();",
                "gamma();",
                "return ok;",
                "delta();"
        };
        int[] nearTop = QuoteSnapper.snapQuoteLines(lines, "return ok;", 2);
        assertNotNull(nearTop);
        assertEquals(2, nearTop[0]);

        int[] nearBottom = QuoteSnapper.snapQuoteLines(lines, "return ok;", 5);
        assertNotNull(nearBottom);
        assertEquals(5, nearBottom[0]);

        assertNull(QuoteSnapper.snapQuoteLines(lines, "doesNotExistAnywhere();", 1));
    }

    @Test
    void lenientJsonParserHandlesFencesEmbeddedBackticksTrailingCommasAndTruncation() {
        var fenced = AnalysisReader.parseJsonLenient("Sure! Here is JSON:\n```json\n{\"brief\": \"Works\", \"stories\": [{\"title\": \"Hi\", \"text\": \"Ok\",}],}\n```");
        assertNotNull(fenced);
        assertEquals("Works", fenced.path("brief").asText());

        // Embedded triple backticks inside a JSON string value must NOT corrupt parsing
        var embedded = AnalysisReader.parseJsonLenient("{\"brief\": \"Uses ```java code``` cleanly\", \"findings\": []}");
        assertNotNull(embedded);
        assertEquals("Uses ```java code``` cleanly", embedded.path("brief").asText());

        var truncated = AnalysisReader.parseJsonLenient("{\"findings\": [{\"on\": \"api\", \"says\": \"Missing timeout\"");
        assertNotNull(truncated);
        assertEquals("api", truncated.path("findings").path(0).path("on").asText());
    }
}
