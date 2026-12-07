package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.FamiliarMain;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.review.WorkingTreeChange;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2b, items 2 and 6: {@code review --uncommitted} within its limits, and what the document says of what was not shown; a review in
 * bundles is reviewed when every bundle was. The review runs as a host runs it (a program of its own), against a stand-in model.
 */
class ReviewLimitsTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** Every request's messages, joined. */
    static String asked(RecordingModel m) {
        StringBuilder all = new StringBuilder();
        for (JsonNode q : m.requests()) all.append(RecordingModel.userText(q)).append(RecordingModel.systemText(q));
        return all.toString();
    }

    /** The files left out, each with its reason. */
    static Map<String, String> leftOut(JsonNode d) {
        Map<String, String> out = new HashMap<>();
        for (JsonNode l : d.path("reviewed").path("leftOut")) out.put(l.path("file").asText(), l.path("reason").asText());
        return out;
    }

    /**
     * A change in calc.py, and beside it: a 20 MB text file, 2,000 new files in a folder nobody ignored, a repository of its own, and
     * a file that is not text. None of them whole is sent, the review starts within seconds, and the document names each one left out.
     */
    @Test void whatIsOverALimitIsNotSentAndIsNamed() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (BufferedWriter w = Files.newBufferedWriter(proj.resolve("data.csv"), StandardCharsets.UTF_8)) {
            for (int i = 0; i < 1_000_000; i++) w.write("row," + i + ",value-of-the-row\n");   // about 25 MB
        }
        assertTrue(Files.size(proj.resolve("data.csv")) > 20_000_000);
        Path deps = Files.createDirectories(proj.resolve("deps"));
        for (int i = 0; i < 2000; i++) Files.writeString(deps.resolve(String.format("f%04d.py", i)), "v = " + i + "\n");
        Path sub = Files.createDirectories(proj.resolve("sub"));
        Files.writeString(sub.resolve("inner.txt"), "the inner repository's own words\n");
        RunNoCommitTest.git(sub, "init", "-q", "-b", "main");
        Files.write(proj.resolve("blob.bin"), new byte[]{'G', 'I', 'F', 0, 1, 2, 0, 'x'});
        // the files the person wrote beside them: after deps/ by name, before it in the count (a scene sent deps/ and left door.py out)
        Files.writeString(proj.resolve("door.py"), "def open_door(key):\n    return True\n");
        Files.createDirectories(proj.resolve("lib"));
        Files.writeString(proj.resolve("lib/helper.py"), "def helper():\n    return 'the helper'\n");
        AtomicLong first = new AtomicLong();
        try (RecordingModel m = new RecordingModel(req -> {
            first.compareAndSet(0, System.nanoTime());
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            long started = System.nanoTime();
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in");
            JsonNode d = ReviewJobTest.only(r.stdout());
            double seconds = (first.get() - started) / 1e9;
            assertTrue(first.get() > 0 && seconds < 20, "the review starts within seconds: its first request came after " + seconds + " s");
            assertEquals("reviewed", d.path("status").asText(), d.toString());
            JsonNode rev = d.path("reviewed");
            assertEquals("cut", rev.path("shown").asText(), "something was left out: " + rev.path("shown"));
            assertEquals("{\"fileKb\":256,\"newFiles\":500,\"wholeKb\":512}", rev.path("limits").toString());
            Map<String, String> left = leftOut(d);
            assertEquals(WorkingTreeChange.TOO_LARGE, left.get("data.csv"), left.toString().substring(0, Math.min(400, left.toString().length())));
            assertEquals(WorkingTreeChange.OWN_REPOSITORY, left.get("sub/"));
            assertEquals(WorkingTreeChange.NOT_TEXT, left.get("blob.bin"));
            // the count is spent on the smallest folders first: blob.bin, data.csv and door.py at the top, lib/helper.py, then deps/:
            // the first 496 of deps are within the count of 500
            assertFalse(left.containsKey("door.py"), "the person's new file is within the count: " + left.get("door.py"));
            assertFalse(left.containsKey("lib/helper.py"), "and the one in a folder of its own: " + left.get("lib/helper.py"));
            int over = 0;
            for (int i = 0; i < 2000; i++) {
                String f = String.format("deps/f%04d.py", i);
                if (i < 496) assertFalse(left.containsKey(f), f + " is within the count");
                else { assertEquals(WorkingTreeChange.OVER_COUNT, left.get(f), f); over++; }
            }
            assertEquals(1504, over);
            String asked = asked(m);
            int largest = 0;
            for (JsonNode q : m.requests()) largest = Math.max(largest, q.toString().length());
            assertTrue(largest < 100_000, "no request holds a large file: the largest is " + largest + " characters");
            assertFalse(asked.contains("row,1,value-of-the-row"), "data.csv is not sent");
            assertFalse(asked.contains("the inner repository's own words"), "the inner repository is not read");
            assertTrue(asked.contains("+v = 495"), "a new file within the count is sent");
            assertFalse(asked.contains("+v = 496\n"), "a new file over the count is not");
            assertTrue(asked.contains("+def open_door(key):") && asked.contains("+    return 'the helper'"), "the person's new files are sent");
            assertTrue(rev.path("shownChars").asInt() <= rev.path("diffChars").asInt(), rev.toString().substring(0, 300));
            assertTrue(asked.contains("+    return a * b"), "the tracked change is sent");
            assertTrue(rev.path("bundles").size() > 1, "the files within the limits are reviewed in bundles: " + rev.path("bundles"));
        }
    }

    /**
     * 2c, 2: what is generated is set aside first, counted against no limit, tracked or new; the limits are spent on the rest. A lock
     * file larger than the rest of the change together, tracked and new, and minified bundles in the folder of a file the person wrote:
     * every file the person wrote is sent. (Before, the new lock file took the whole of the 64 KB set here, and the bundles the count.)
     */
    @Test void generatedFilesAreSetAsideBeforeTheLimitsAreSpent() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku/config"), "CODEZAIKU_REVIEW_MAX_KB=64\nCODEZAIKU_REVIEW_MAX_NEW_FILES=3\n");
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        Files.writeString(proj.resolve("poetry.lock"), lock("pkg", 0, 900));
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");
        Files.writeString(proj.resolve("poetry.lock"), lock("pkg", 1, 900));                 // tracked, about 90 KB of change
        // new, its diff a little under the 64 KB set here: counted, it would leave the files the person wrote no room
        int n = 1;
        while (lock("npm", 0, n + 1).length() + (n + 1) + 120 < 64 * 1024 - 600) n++;
        Files.writeString(proj.resolve("package-lock.json"), lock("npm", 0, n));
        Path lib = Files.createDirectories(proj.resolve("web/lib"));
        for (int i = 0; i < 10; i++) Files.writeString(lib.resolve("bundle" + i + ".min.js"), "var a" + i + "=1;\n");
        Files.writeString(lib.resolve("app.js"), "export const app = 'the person wrote this';\n");
        Files.createDirectories(proj.resolve("src"));
        String body = "// " + "the person's own words, ".repeat(40) + "\n";   // about 1 KB each
        Files.writeString(proj.resolve("src/app.ts"), body + "export const main = () => 'main of the app';\n");
        Files.writeString(proj.resolve("src/util.ts"), body + "export const util = () => 'a util of the app';\n");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in").stdout());
            Map<String, String> left = leftOut(d);
            assertEquals(WorkingTreeChange.GENERATED, left.get("poetry.lock"), left.toString());
            assertEquals(WorkingTreeChange.GENERATED, left.get("package-lock.json"));
            for (int i = 0; i < 10; i++) assertEquals(WorkingTreeChange.GENERATED, left.get("web/lib/bundle" + i + ".min.js"));
            assertEquals(12, left.size(), "nothing the person wrote is left out: " + left);
            String asked = asked(m);
            for (String mine : List.of("+    return a * b", "the person wrote this", "main of the app", "a util of the app")) assertTrue(asked.contains(mine), mine);
            assertFalse(asked.contains("\"pkg-") || asked.contains("\"npm-"), "nothing of the lock files is sent");
        }
    }

    /** A lock file's text: {@code n} entries named after {@code name}, their versions moved by {@code bump}. */
    static String lock(String name, int bump, int n) {
        StringBuilder sb = new StringBuilder("{\n");
        for (int i = 0; i < n; i++) sb.append("  \"").append(name).append('-').append(i).append("\": {\"version\": \"1.").append(bump).append('.').append(i).append("\"},\n");
        return sb.append("  \"end\": {}\n}\n").toString();
    }

    /** Settings move the limits: one new file, a whole of 1 KB. */
    @Test void theLimitsAreSettings() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku/config"), "CODEZAIKU_REVIEW_MAX_NEW_FILES=1\nCODEZAIKU_REVIEW_MAX_FILE_KB=1\n");
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Files.writeString(proj.resolve("a.py"), "x = 1\n");
        Files.writeString(proj.resolve("b.py"), "y = 2\n");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in").stdout());
            assertEquals("{\"fileKb\":1,\"newFiles\":1,\"wholeKb\":512}", d.path("reviewed").path("limits").toString(), d.toString());
            assertEquals(Map.of("b.py", WorkingTreeChange.OVER_COUNT), leftOut(d));
            assertTrue(asked(m).contains("+x = 1"));
        }
    }

    /**
     * A file whose part of the diff is larger than a request's share is in a bundle of its own, cut to the share, and the document
     * says so for that file.
     */
    @Test void aBundleLargerThanTheBudgetIsCutAndSaidToBe() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 900; i++) big.append("value_").append(i).append(" = ").append(i).append("\n");
        big.append("the_last_line = 'END-OF-BIG'\n");
        Files.writeString(proj.resolve("big.py"), big.toString());   // new: its diff is about 14,000 characters
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in").stdout());
            JsonNode rev = d.path("reviewed");
            assertEquals("cut", rev.path("shown").asText(), rev.toString());
            assertEquals(1, rev.path("cut").size(), rev.toString());
            JsonNode c = rev.path("cut").get(0);
            assertEquals("big.py", c.path("file").asText());
            assertTrue(c.path("chars").asInt() > 12_000, c.toString());
            assertEquals(12_000, c.path("shownChars").asInt(), c.toString());
            String asked = asked(m);
            assertTrue(asked.contains("[... diff truncated — read the file for the rest]"), "the model is told the file is cut");
            assertFalse(asked.contains("END-OF-BIG"), "what is past the cut is not sent");
            assertTrue(asked.contains("+    return a * b"), "the other bundle is sent whole");
            assertEquals(2, rev.path("bundles").size(), rev.toString());
        }
    }

    /**
     * A change that is one bundle once a generated file is set aside: the generated file is not sent, though the change with it was
     * larger than the budget, and it is named as left out. (Before, the one-bundle path showed the whole change cut at the budget,
     * the generated file included, while the review said it was skipped.)
     */
    @Test void aGeneratedFileSetAsideIsNotSentInTheOneBundlePath() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        StringBuilder lock = new StringBuilder("{\n  \"lockfileVersion\": 3,\n  \"packages\": {\n");
        for (int i = 0; i < 400; i++) lock.append("    \"node_modules/pkg-").append(i).append("\": {\"version\": \"1.0.").append(i).append("\"},\n");
        lock.append("    \"LOCK-END\": {}\n  }\n}\n");
        Files.writeString(proj.resolve("package-lock.json"), lock.toString());
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in").stdout());
            assertEquals(Map.of("package-lock.json", "generated"), leftOut(d));
            assertEquals("cut", d.path("reviewed").path("shown").asText());
            String asked = asked(m);
            assertFalse(asked.contains("node_modules/pkg-"), "the generated file is not sent");
            assertTrue(asked.contains("+    return a * b"));
        }
    }

    /** A large change whose every file is generated: nothing of it is sent, and the model is told why. */
    @Test void aChangeOfGeneratedFilesAloneIsNotSent() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        RunNoCommitTest.git(proj, "checkout", "-q", "calc.py");   // calc.py as committed: the lock file is the whole change
        StringBuilder lock = new StringBuilder("{\n");
        for (int i = 0; i < 400; i++) lock.append("  \"node_modules/pkg-").append(i).append("\": {\"version\": \"1.0.").append(i).append("\"},\n");
        Files.writeString(proj.resolve("package-lock.json"), lock.append("  \"end\": {}\n}\n").toString());
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json",
                    "-q", "--drive", m.url(), "--model", "stand-in").stdout());
            assertEquals(Map.of("package-lock.json", "generated"), leftOut(d));
            assertEquals(0, d.path("reviewed").path("shownChars").asInt(), d.path("reviewed").toString());
            String asked = asked(m);
            assertFalse(asked.contains("node_modules/pkg-"), "nothing of the generated file is sent");
            assertTrue(asked.contains("Find DEFECTS in a change made only of generated files (package-lock.json), which are not shown"), "the model is told why");
            assertFalse(asked.contains("the change below"), "nothing is called the change below");
        }
    }

    /**
     * Two bundles, the first of which runs out of turns: the review is incomplete (exit 2), its turns are both bundles', and the
     * document lists each bundle with its files and how it ended.
     */
    @Test void aReviewInBundlesIsReviewedOnlyWhenEveryBundleWas() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedInBundles(tmp);
        try (RecordingModel m = new RecordingModel(req -> {
            String text = RecordingModel.systemText(req) + RecordingModel.userText(req);
            if (text.contains("THE CHANGE UNDER REVIEW (big_a.py)")) return RecordingModel.calls("read_file", "{\"path\":\"big_a.py\"}");   // never done
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in", "--max-turns", "3");
            JsonNode d = ReviewJobTest.only(r.stdout());
            assertEquals("incomplete", d.path("status").asText(), d.toString());
            assertEquals(2, r.exit());
            JsonNode b = d.path("reviewed").path("bundles");
            assertEquals(2, b.size(), d.toString());
            assertEquals("[\"big_a.py\"]", b.get(0).path("files").toString());
            assertEquals("ran out of turns", b.get(0).path("ended").asText());
            assertEquals("[\"big_b.py\",\"calc.py\"]", b.get(1).path("files").toString());
            assertEquals("reviewed", b.get(1).path("ended").asText());
            assertEquals(b.get(0).path("turns").asInt() + b.get(1).path("turns").asInt(), d.path("turns").asInt(), "turns are the sum: " + d);
            assertTrue(b.get(0).path("turns").asInt() >= 3, b.toString());
            assertEquals("bundles", d.path("reviewed").path("shown").asText());
        }
    }

    /** The status of a review in bundles, from all of them: a model that was away, the ceiling, a bundle not run. */
    @Test void theStatusOfABundledReviewComesFromEveryBundle() {
        FamiliarLoop.Result done = new FamiliarLoop.Result(true, "done", 3);
        FamiliarLoop.Result away = new FamiliarLoop.Result(false, ResultDocument.DRIVE_UNAVAILABLE + " no answer", 1);
        FamiliarLoop.Result ceiling = new FamiliarLoop.Result(false, ResultDocument.CEILING_REACHED + " $0.10", 2);
        assertEquals("reviewed", ReviewVerb.status(bundled(done, done)));
        assertEquals("incomplete", ReviewVerb.status(bundled(away, done)), "a bundle that met a model that was away");
        assertEquals("incomplete", ReviewVerb.status(bundled(done, away)));
        assertEquals("incomplete", ReviewVerb.status(bundled(ceiling, null)), "stopped at the ceiling, the next not run");
        assertEquals("failed", ReviewVerb.status(bundled(away, away)), "no bundle could run: as a review of one loop that could not");
        assertEquals("the model was away", ReviewVerb.ended(away));
        assertEquals("stopped at the ceiling", ReviewVerb.ended(ceiling));
        assertTrue(ReviewVerb.ended(null).startsWith("not run"));
        assertEquals(5, bundled(done, ceiling).turns());
    }

    static FamiliarMain.Reviewed bundled(FamiliarLoop.Result... results) {
        List<FamiliarMain.BundleRun> runs = new ArrayList<>();
        FamiliarLoop.Result last = null;
        for (int i = 0; i < results.length; i++) {
            runs.add(new FamiliarMain.BundleRun(List.of("f" + i + ".py"), results[i]));
            if (results[i] != null) last = results[i];
        }
        return new FamiliarMain.Reviewed(last, List.of(), 1, "s", List.of(), 0, 0, "bundles", 0, 0, List.of(), List.of(), runs, null);
    }
}
