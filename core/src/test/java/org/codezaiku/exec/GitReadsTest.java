package org.codezaiku.exec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Push and fetch: the job's start's read of the project's branches and the fetch into the project, each with a still named pipe at
 * .git/HEAD, come back at their limit (shortened to three seconds), with what they started ended and the fetch's sentence said. Each
 * runs in a program of its own ({@link GitReadsInside}), inside a namespace of the test's own on Linux, and carries a bound of its own.
 */
class GitReadsTest {

    @TempDir Path tmp;

    @Test @Timeout(150)
    void theStartsReadOfTheProjectsBranchesComesBackAtItsLimit() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, GitReadsInside.class, "tracking", 90);
        String out = r.get("_out");
        assertTrue(Long.parseLong(r.get("tookMillis")) < 60_000, out);
        assertEquals("0", r.get("recorded"), "nothing recorded, and a push says so: " + out);
        assertEquals("0", r.get("left"), out);
    }

    @Test @Timeout(150)
    void theFetchIntoTheProjectComesBackAtItsLimitAndSaysWhy() throws Exception {
        Map<String, String> r = Inside.runHere(tmp, GitReadsInside.class, "into", 90);
        String out = r.get("_out");
        assertTrue(Long.parseLong(r.get("tookMillis")) < 60_000, out);
        assertEquals("null", r.get("returned"), out);
        assertEquals("git did not answer within 3 seconds in the project, so its remote-tracking branch was not updated (something git reads there, a "
                + "named pipe left in .git perhaps, holds it)", r.get("sentence"), out);
        assertEquals("0", r.get("left"), out);
    }
}
