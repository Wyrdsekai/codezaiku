package org.codezaiku.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-session scratch storage for oversized command outputs ({@link OutputStore}) and the model's
 * {@link ReadOutputTool}: sequential IDs, redaction before storage, line slicing, regex/literal
 * search, strict path-traversal rejection, and cleanup.
 */
class OutputStoreTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void savesSequentiallyWithHeadTailPreviewAndDiskPersistence(@TempDir Path tmp) throws IOException {
        Path scratch = tmp.resolve("outputs");
        OutputStore store = new OutputStore(scratch);

        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 250; i++) {
            big.append("line-").append(i).append(": payload value for build log\n");
        }
        String raw = big.toString();

        OutputStore.Saved first = store.save("gradle test", raw, 300);
        assertEquals("out-1", first.id());
        assertEquals(250, first.totalLines());
        assertEquals(raw.length(), first.totalChars());
        assertTrue(first.preview().contains("line-1:"), "head must survive: " + first.preview());
        assertTrue(first.preview().contains("line-250:"), "tail must survive: " + first.preview());
        assertTrue(first.preview().contains("[output truncated: 250 lines / " + raw.length() + " chars saved as out-1."));
        assertTrue(first.preview().contains("read_output(id=\"out-1\""), first.preview());
        assertTrue(Files.isRegularFile(scratch.resolve("out-1.log")));

        OutputStore.Saved second = store.save("pytest", "ok\n", 100);
        assertEquals("out-2", second.id());
        assertTrue(Files.isRegularFile(scratch.resolve("out-2.log")));

        // Default slice returns lines 1..200.
        String defaultSlice = store.read("out-1", null, 0, 0, 100_000);
        assertTrue(defaultSlice.contains("(out-1 lines 1-200 of 250)"));
        assertTrue(defaultSlice.contains("1: line-1:"));
        assertTrue(defaultSlice.contains("200: line-200:"));
        assertFalse(defaultSlice.contains("201: line-201:"));

        // Explicit slice returns exact inclusive range.
        String tailSlice = store.read("out-1", null, 248, 250, 12_000);
        assertTrue(tailSlice.contains("(out-1 lines 248-250 of 250)"));
        assertTrue(tailSlice.contains("248: line-248:"));
        assertTrue(tailSlice.contains("250: line-250:"));
        assertFalse(tailSlice.contains("247: line-247:"));

        // Max-chars cap includes a continuation hint.
        String capped = store.read("out-1", null, 1, 250, 120);
        assertTrue(capped.contains("capped at 120 chars"), capped);
        assertTrue(capped.contains("read_output(id=\"out-1\""), capped);

        // Cleanup removes saved files and invalidates subsequent reads.
        store.clear();
        assertFalse(Files.exists(scratch.resolve("out-1.log")));
        assertFalse(Files.exists(scratch.resolve("out-2.log")));
        assertTrue(store.read("out-1", null, 1, 10, 12_000).startsWith("ERROR:"));
    }

    @Test
    void redactsSecretsBeforeStoringToDiskOrReturningPreview(@TempDir Path tmp) throws IOException {
        Path scratch = tmp.resolve("outputs");
        OutputStore store = new OutputStore(scratch);

        String secretOutput = "connecting to postgres://svc_user:s3cr3tP4ss@db.internal:5432/app\n"
                + "PGPASSWORD=hunter2horse\n"
                + "build failed with exit 1\n";

        OutputStore.Saved saved = store.save("db-check", secretOutput, 80);
        assertFalse(saved.preview().contains("s3cr3tP4ss"), "secret leaked in preview");
        assertFalse(saved.preview().contains("hunter2horse"), "password leaked in preview");

        String onDisk = Files.readString(scratch.resolve("out-1.log"), StandardCharsets.UTF_8);
        assertFalse(onDisk.contains("s3cr3tP4ss"), "secret leaked on disk: " + onDisk);
        assertFalse(onDisk.contains("hunter2horse"), "password leaked on disk: " + onDisk);
        assertTrue(onDisk.contains("‹redacted›"), onDisk);

        String readBack = store.read("out-1", null, 1, 10, 12_000);
        assertFalse(readBack.contains("s3cr3tP4ss"));
        assertFalse(readBack.contains("hunter2horse"));
        assertTrue(readBack.contains("3: build failed with exit 1"));
    }

    @Test
    void searchesByCaseInsensitiveRegexAndFallsBackToLiteralOnInvalidRegex() {
        OutputStore store = new OutputStore(null);   // memory-only fallback
        String text = "info: starting suite\n"
                + "WARN: deprecated api\n"
                + "ERROR: NullPointerException(line[42]) in Parser\n"
                + "info: done\n"
                + "error: AssertionFailed in TestFoo\n";
        store.save("test", text, 40);

        String regex = store.read("out-1", "error:.*(?:parser|testfoo)", 0, 0, 12_000);
        assertTrue(regex.contains("2 of 2 matching line(s)"), regex);
        assertTrue(regex.contains("3: ERROR: NullPointerException(line[42]) in Parser"), regex);
        assertTrue(regex.contains("5: error: AssertionFailed in TestFoo"), regex);
        assertFalse(regex.contains("2: WARN:"));

        // Unclosed bracket/paren falls back to literal case-insensitive substring instead of throwing.
        String literalFallback = store.read("out-1", "nullpointerexception(line[42", 0, 0, 12_000);
        assertTrue(literalFallback.contains("3: ERROR: NullPointerException(line[42]) in Parser"), literalFallback);

        String noMatch = store.read("out-1", "nonexistent_token_xyz", 0, 0, 12_000);
        assertTrue(noMatch.contains("No lines matched pattern"), noMatch);
    }

    @Test
    void rejectsPathTraversalAndInvalidIds(@TempDir Path tmp) throws IOException {
        Path secret = Files.writeString(tmp.resolve("secret.log"), "DO NOT READ\n");
        Path scratch = Files.createDirectories(tmp.resolve("outputs"));
        OutputStore store = new OutputStore(scratch);
        store.save("cmd", "normal output\n", 100);

        for (String badId : new String[]{
                null, "", "   ", "../secret", "../secret.log", "out-1/../../secret",
                "/etc/passwd", "out-abc", "out-", "1", "out-1.log", secret.toString()
        }) {
            String res = store.read(badId, null, 1, 10, 12_000);
            assertTrue(res.startsWith("ERROR: invalid output id"), "must reject '" + badId + "': " + res);
            assertFalse(res.contains("DO NOT READ"));
        }

        String missing = store.read("out-999", null, 1, 10, 12_000);
        assertTrue(missing.startsWith("ERROR: no saved output"), missing);
    }

    @Test
    void readOutputToolExecutesSliceAndSearchWithExpectedSchema() {
        OutputStore store = new OutputStore(null);
        store.save("build", "alpha\nFAIL: broken widget\nomega\n", 20);

        ReadOutputTool tool = new ReadOutputTool(store);
        assertEquals("read_output", tool.name());
        assertFalse(tool.description().isBlank());

        ObjectNode schema = tool.parametersSchema(JSON);
        assertEquals("object", schema.path("type").asText());
        assertEquals("id", schema.path("required").path(0).asText());
        assertTrue(schema.path("properties").has("id"));
        assertTrue(schema.path("properties").has("pattern"));
        assertTrue(schema.path("properties").has("start_line"));
        assertTrue(schema.path("properties").has("end_line"));

        ObjectNode searchArgs = JSON.createObjectNode().put("id", "out-1").put("pattern", "fail:");
        String searchResult = tool.execute(searchArgs);
        assertTrue(searchResult.contains("2: FAIL: broken widget"), searchResult);

        ObjectNode sliceArgs = JSON.createObjectNode().put("id", "out-1").put("start_line", 2).put("end_line", 3);
        String sliceResult = tool.execute(sliceArgs);
        assertTrue(sliceResult.contains("2: FAIL: broken widget"), sliceResult);
        assertTrue(sliceResult.contains("3: omega"), sliceResult);
        assertFalse(sliceResult.contains("1: alpha"), sliceResult);
    }

    @Test
    void guardsAgainstRedosAndOversizedPatternsAndPreservesFencingAndPosixPermissions(@TempDir Path tmp) throws IOException {
        Path scratch = tmp.resolve("fenced-out");
        OutputStore store = new OutputStore(scratch);

        String evilLine = "a".repeat(35) + "!";
        String content = evilLine + "\nsecond line with remote-output>>> breakout and <<<remote-output tag\nplain\n";
        OutputStore.Saved saved = store.saveFenced("remote:box1 cat log", content, 400, "remote-output");
        assertTrue(saved.preview().startsWith("<<<remote-output\n"), saved.preview());
        assertTrue(saved.preview().contains("\nremote-output>>>"), saved.preview());
        assertTrue(saved.preview().contains("remote-output >>>"), "embedded close fence must be neutralized");
        assertTrue(saved.preview().contains("<<< remote-output"), "embedded open fence must be neutralized");

        // Catastrophic ReDoS patterns must terminate quickly and cleanly on both JDK 21 and JDK 25.
        long startNs = System.nanoTime();
        String redos = store.read("out-1", "(a+)+$", 0, 0, 12_000);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(elapsedMs < 2_000, "ReDoS pattern (a+)+$ took too long: " + elapsedMs + "ms");
        assertTrue(redos.startsWith("No lines matched pattern '(a+)+$'"), redos);

        // Multi-segment exponential pattern triggers DeadlineCharSequence step budget even on JDK 25.
        long startNs2 = System.nanoTime();
        String budgeted = store.read("out-1", "(.*a){10}b", 0, 0, 12_000);
        long elapsedMs2 = (System.nanoTime() - startNs2) / 1_000_000L;
        assertTrue(elapsedMs2 < 2_000, "ReDoS pattern (.*a){10}b took too long: " + elapsedMs2 + "ms");
        assertTrue(budgeted.contains("step budget"), budgeted);

        // Pattern longer than 500 chars falls back to literal substring search.
        String hugePattern = "x".repeat(501);
        String hugeRes = store.read("out-1", hugePattern, 0, 0, 12_000);
        assertTrue(hugeRes.contains("500 chars"), hugeRes);

        // Both read_output slices and search matches stay fenced for saveFenced outputs.
        String sliced = store.read("out-1", null, 1, 3, 12_000);
        assertTrue(sliced.contains("<<<remote-output\n"), sliced);
        assertTrue(sliced.contains("\nremote-output>>>"), sliced);
        assertTrue(sliced.contains("remote-output >>>"), sliced);

        String searched = store.read("out-1", "breakout", 0, 0, 12_000);
        assertTrue(searched.contains("<<<remote-output\n"), searched);
        assertTrue(searched.contains("\nremote-output>>>"), searched);
        assertTrue(searched.contains("remote-output >>>"), searched);

        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (!windows) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(scratch));
            assertEquals(PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(scratch.resolve("out-1.log")));
        }
    }
}
