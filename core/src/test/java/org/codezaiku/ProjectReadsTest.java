package org.codezaiku;

import org.codezaiku.exec.Inside;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A CodeZaiku command that reads a project never waits longer than a stated limit on a program it started there, and never on a file
 * it opens there itself, whatever a job (or anything else) left in the project: at the limit it ends what it started, says in one
 * sentence what it could not read, and goes on or ends as the command's own rules say. Each case leaves a still named pipe at
 * .git/HEAD (or at the file the path reads) and runs one verb's read on it, its limit shortened to three seconds (the syntax check's
 * fifteen are its own). The first sandboxed command in a project reads the commands' git identity there once, which a pipe at HEAD
 * holds for its own ten seconds (Sandbox's identity, bounded since round 10): a first read in a project is held to 20 seconds in all.
 * Each runs in a program of its own ({@link ReadsInside}), inside a namespace of the test's own on Linux, and
 * carries a bound of its own: a read that hangs fails the case at that bound, not for good.
 */
class ProjectReadsTest {

    @TempDir Path tmp;

    static long millis(Map<String, String> r, String key) { return Long.parseLong(r.get(key)); }

    @Test @Timeout(150)
    void reviewSaysTheChangeCouldNotBeReadAtItsLimit() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "review", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "uncommittedMillis") < 60_000, out);
        assertEquals("the change in the working tree could not be read: git did not answer within 3 seconds (something git reads there, a named pipe a "
                + "job left in .git perhaps, holds it), so nothing was reviewed", r.get("uncommitted"), out);
        assertTrue(millis(r, "rangeMillis") < 60_000, out);
        assertEquals("the diff of HEAD~1 could not be read: git did not answer within 3 seconds (something git reads there, a named pipe a job left in "
                + ".git perhaps, holds it), so nothing was reviewed", r.get("range"), out);
        assertEquals("0", r.get("left"), "nothing it started is left running: " + out);
    }

    @Test @Timeout(150)
    void askCannotSayWhatGitTracksAndSaysNothingEitherWay() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "ask", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "tookMillis") < 60_000, out);
        assertEquals("unknown", r.get("tracked"), out);
        assertEquals("0", r.get("left"), out);
    }

    @Test @Timeout(150)
    void aRunsStartAndEndSayGitDidNotAnswer() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "run", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "startMillis") < 60_000, out);
        assertEquals("false", r.get("startAvailable"), out);
        assertTrue(r.get("startUnread").matches("git did not answer within 3 seconds in /.*/work-run/p"), "said, never taken for no repository: " + out);
        assertTrue(millis(r, "endMillis") < 60_000, out);
        assertEquals("not read", r.get("endChanged"), "not read, never \"no change\": " + out);
        assertTrue(r.get("endWhy").matches("git did not answer within 3 seconds in /.*/work-run/q"), out);
        assertEquals("0", r.get("left"), out);
    }

    @Test @Timeout(150)
    void theChatsDiffSaysNotReadNeverClean() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "chat", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "tookMillis") < 60_000, out);
        assertEquals("[(git did not answer within 3 seconds, so the working tree was not read: something git reads here, a named pipe a job left in "
                + ".git perhaps, holds it)]", r.get("lines"), out);
        assertEquals("0", r.get("left"), out);
    }

    @Test @Timeout(150)
    void theSearchOfAPipeStopsAtItsLimitAndSaysSo() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "search", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "tookMillis") < 60_000, out);
        assertEquals("ERROR: the search did not end within 3 seconds and was stopped: a file it reads (a named pipe perhaps) holds it; narrow the path",
                r.get("said"), out);
        assertEquals("0", r.get("left"), out);
    }

    @Test @Timeout(150)
    void theSyntaxCheckStopsAtItsFifteenSecondsAndSaysSo() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, ReadsInside.class, "syntax", 90);
        String out = r.get("_out");
        assertTrue(millis(r, "tookMillis") >= 14_000 && millis(r, "tookMillis") < 60_000, out);
        assertEquals(" (the syntax check of this file did not end within 15 seconds and was stopped, so it was not checked)", r.get("said"), out);
        assertEquals("0", r.get("left"), out);
    }
}
