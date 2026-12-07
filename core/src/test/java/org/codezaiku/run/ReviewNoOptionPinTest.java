package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code review} given none of the options a directing agent may add behaves and prints exactly as it did at 556fb1dc. The pin was
 * captured from that tree's own build (pin/capture-review.sh in the builder's scratch: its launcher, the test task's settings, a
 * stand-in model that answers as {@link #reviewer} does), every request kept whole and stdout as it came. Compared here whole: the
 * requests (messages, tools with their schemas, tool-call arguments, limits) and stdout; only the project's path and the folder
 * around it, and the tool calls' ids, are put in words, the same way on both sides. The review runs as a host runs it: a program of
 * its own, the verb and its positional arguments.
 */
class ReviewNoOptionPinTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /**
     * The model of the pinned review: a finding the harness can place, one it cannot, then done. Its calls' ids are numbered as the
     * capture's stand-in numbers them (c1, c2, ...): the ids are put in words when the requests are compared, but their length is in
     * the conversation the harness measures when it sets a request's max_tokens, and a review in bundles comes near enough to the
     * window for a few characters to show there.
     */
    static RecordingModel reviewer() throws Exception {
        AtomicInteger ids = new AtomicInteger();
        return new RecordingModel(req -> {
            int n = 0;
            for (JsonNode m : req.path("messages")) if ("assistant".equals(m.path("role").asText()))
                for (JsonNode c : m.path("tool_calls")) if ("report_finding".equals(c.path("function").path("name").asText())) n++;
            ObjectNode call;
            if (n == 0) call = RecordingModel.calls("report_finding", RecordingModel.J.createObjectNode().put("severity", "high").put("file", "calc.py")
                    .put("existing_code", "    return a * b").put("problem", "add multiplies its arguments instead of adding them"));
            else if (n == 1) call = RecordingModel.calls("report_finding", RecordingModel.J.createObjectNode().put("severity", "low").put("file", "calc.py")
                    .put("existing_code", "total = undefined_helper(a)").put("problem", "a call to a helper that does not exist"));
            else call = RecordingModel.calls("task_done", "{\"summary\":\"Two defects reported.\"}");
            ((ObjectNode) call.path("tool_calls").get(0)).put("id", "c" + ids.incrementAndGet());
            return call;
        });
    }

    /** A repository of the test's own: calc.py committed, then changed in the working tree (add() multiplies). */
    static Path changedProject(Path dir) throws Exception {
        Path p = Files.createDirectories(dir.resolve("proj"));
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        RunPins.gitInit(p);
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");
        return p;
    }

    /** {@code codezaiku review} as a host starts it, in {@code proj}, with this home: its stdout and exit code. */
    record Reviewed(int exit, String stdout) { }

    static Reviewed review(Path home, Path proj, String... args) throws Exception { return finish(start(home, proj, false, args)); }

    /** As {@link #review}, with the machine's sandbox as the settings leave it (the test task switches it off for every other test). */
    static Reviewed reviewSandboxed(Path home, Path proj, String... args) throws Exception { return finish(start(home, proj, true, args)); }

    static Process start(Path home, Path proj, boolean sandboxed, String... args) throws Exception { return start(home, proj, sandboxed, Map.of(), args); }

    /** As {@link #start(Path, Path, boolean, String...)}, with these settings in the program's environment (an empty value: taken away). */
    static Process start(Path home, Path proj, boolean sandboxed, Map<String, String> settings, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "review"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(home.resolveSibling("review-stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        if (sandboxed) pb.environment().remove("CODEZAIKU_SANDBOX");
        settings.forEach((k, v) -> { if (v.isEmpty()) pb.environment().remove(k); else pb.environment().put(k, v); });
        return pb.start();
    }

    static Reviewed finish(Process p) throws Exception {
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "the review ended");
        return new Reviewed(p.exitValue(), out);
    }

    static String words(String out, Path proj) {
        String project = proj.toAbsolutePath().normalize().toString(), parent = proj.toAbsolutePath().normalize().getParent().toString();
        return out.replace(project, "<PROJECT>").replace(parent, "<DIR>");
    }

    static String resourceText(String name) throws Exception {
        try (InputStream in = ReviewNoOptionPinTest.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("no resource " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void aReviewWithoutTheOptionsSendsAndPrintsWhatItDidBefore() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = changedProject(tmp);
        try (RecordingModel m = reviewer()) {
            Reviewed r = review(home, proj, proj.toString(), "HEAD", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit());
            assertEquals(RunPins.resource("review-requests.json"), RunPins.whole(m.requests(), proj));
            assertEquals(resourceText("review-stdout.txt"), words(r.stdout(), proj), "stdout, whole");
        }
    }

    /**
     * A change larger than one request's share: calc.py's, and two files of 120 small functions each, every one changed (about 7,300
     * characters of diff each; the whole is 14,863). Reviewed in two bundles, each under the budget, as pin/capture-review-bundled.sh
     * made them on 556fb1dc's build.
     */
    static Path changedInBundles(Path dir) throws Exception {
        Path p = Files.createDirectories(dir.resolve("proj"));
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        for (String f : List.of("big_a", "big_b")) Files.writeString(p.resolve(f + ".py"), functions(f, "+"));
        RunPins.gitInit(p);
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");
        for (String f : List.of("big_a", "big_b")) Files.writeString(p.resolve(f + ".py"), functions(f, "-"));
        return p;
    }

    static String functions(String prefix, String op) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 120; i++) sb.append("def ").append(prefix).append('_').append(i).append("(x):\n    return x ").append(op).append(' ').append(i).append("\n\n\n");
        return sb.toString();
    }

    @Test void aReviewInBundlesWithoutTheOptionsSendsAndPrintsWhatItDidBefore() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = changedInBundles(tmp);
        try (RecordingModel m = reviewer()) {
            Reviewed r = review(home, proj, proj.toString(), "HEAD", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit());
            assertEquals(RunPins.resource("review-bundled-requests.json"), RunPins.whole(m.requests(), proj));
            assertEquals(resourceText("review-bundled-stdout.txt"), words(r.stdout(), proj), "stdout, whole");
        }
    }

    // ── 2c, 8: three changes to the plain review since 556fb1dc, on purpose, each with a test of its own (not a pin of that build) ──

    /** Every request's messages, joined. */
    static String asked(RecordingModel m) {
        StringBuilder all = new StringBuilder();
        for (JsonNode q : m.requests()) all.append(RecordingModel.systemText(q)).append(RecordingModel.userText(q));
        return all.toString();
    }

    /** A lock file of about 16,000 characters, its versions moved by {@code bump}: a generated file whose change is over the budget. */
    static String lockFile(int bump) {
        StringBuilder sb = new StringBuilder("{\n  \"lockfileVersion\": 3,\n  \"packages\": {\n");
        for (int i = 0; i < 300; i++) sb.append("    \"node_modules/pkg-").append(i).append("\": {\"version\": \"1.").append(bump).append('.').append(i).append("\"},\n");
        return sb.append("    \"LOCK-END\": {}\n  }\n}\n").toString();
    }

    /**
     * Changed from 556fb1dc: a change over 12,000 characters that fits in one bundle once its generated files are set aside is sent as
     * that bundle. 556fb1dc sent the first 12,000 characters of the whole diff, the lock file included, and said the lock file was skipped.
     */
    @Test void changedFrom556fb1dcAChangeThatFitsOnceGeneratedFilesAreSetAsideIsSentAsThatBundle() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        Files.writeString(proj.resolve("package-lock.json"), lockFile(0));
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");
        Files.writeString(proj.resolve("package-lock.json"), lockFile(1));
        try (RecordingModel m = reviewer()) {
            Reviewed r = review(home, proj, proj.toString(), "HEAD", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit());
            String asked = asked(m);
            assertTrue(asked.contains("+    return a * b"), "the change the person made is sent");
            assertFalse(asked.contains("node_modules/pkg-"), "the lock file is not");
            assertTrue(r.stdout().contains("review: skipped 1 generated file(s), not reviewed: package-lock.json"), r.stdout());
        }
    }

    /**
     * Changed from 556fb1dc: a change over 12,000 characters made only of generated files sends none of them, and the goal says what
     * the change is. 556fb1dc sent the first 12,000 characters of the lock file as "the change below".
     */
    @Test void changedFrom556fb1dcAChangeMadeOnlyOfGeneratedFilesSendsNoneAndSaysSo() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        Files.writeString(proj.resolve("package-lock.json"), lockFile(0));
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("package-lock.json"), lockFile(1));
        try (RecordingModel m = reviewer()) {
            Reviewed r = review(home, proj, proj.toString(), "HEAD", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit());
            String asked = asked(m);
            assertFalse(asked.contains("node_modules/pkg-"), "nothing of the lock file is sent");
            assertTrue(asked.contains("Find DEFECTS in a change made only of generated files (package-lock.json), which are not shown"), "said as what it is");
            assertFalse(asked.contains("the change below"), "nothing is called the change below");
        }
    }

    /**
     * Changed from 556fb1dc: in a review in bundles, a bundle larger than the budget (one file whose part of the diff is over 12,000
     * characters) is cut to it, and the model is told; 556fb1dc sent it whole, which could not fit the window.
     */
    @Test void changedFrom556fb1dcABundleOverTheBudgetIsCutToIt() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 900; i++) big.append("value_").append(i).append(" = ").append(i).append("\n");
        Files.writeString(proj.resolve("big.py"), big + "the_last_line = 'END-OF-BIG'\n");
        Files.writeString(proj.resolve("other.py"), functions("other", "+"));
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");
        Files.writeString(proj.resolve("big.py"), big.toString().replace(" = ", " == ") + "the_last_line = 'END-OF-BIG-CHANGED'\n");
        Files.writeString(proj.resolve("other.py"), functions("other", "-"));
        try (RecordingModel m = reviewer()) {
            Reviewed r = review(home, proj, proj.toString(), "HEAD", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit());
            assertTrue(r.stdout().contains("bundles so none of it is truncated"), r.stdout());
            String asked = asked(m);
            assertTrue(asked.contains("[... diff truncated — read the file for the rest]"), "the bundle over the budget is cut, and the model told");
            assertFalse(asked.contains("END-OF-BIG-CHANGED"), "what is past the cut is not sent");
            assertTrue(asked.contains("+    return a * b") && asked.contains("+    return x - 1\n"), "the other bundle is sent whole");
        }
    }
}
