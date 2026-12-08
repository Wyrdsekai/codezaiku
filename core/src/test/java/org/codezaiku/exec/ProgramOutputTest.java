package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A program read within a limit: its own exit as it was, what it left holding its output ended, both streams together waited for two
 * seconds at most once it has ended, and no more of a stream kept than {@link ProgramOutput#MOST}. Each program sleeps a length no
 * other test sleeps, by which what is left of it is found.
 */
class ProgramOutputTest {

    static List<Long> sleeping(String length) {
        List<Long> out = new ArrayList<>();
        ProcessHandle.allProcesses().forEach(h -> { if (h.info().commandLine().orElse("").endsWith("sleep " + length)) out.add(h.pid()); });
        return out;
    }

    static long since(long t0) { return (System.nanoTime() - t0) / 1_000_000; }

    /** What a test left sleeping, ended by its number whatever the test found. */
    static void endLeft(String length) {
        for (long pid : sleeping(length)) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }

    /** It ends and leaves a child on its output: its own exit, cut off, back within the two seconds, and the child ended. */
    @Test
    void aProgramThatEndsLeavingAChildOnItsOutputGivesItsOwnExitAndTheChildIsEnded() throws Exception {
        try {
            Process p = new ProcessBuilder("sh", "-c", "echo hi; sleep 6171 & sleep 0.3; exit 7").start();
            long t0 = System.nanoTime();
            ProgramOutput.Read r = ProgramOutput.within(p, 20_000);
            long took = since(t0);
            assertEquals(7, r.exit(), "its own exit");
            assertTrue(r.cutOff(), "its output was still held");
            assertEquals("hi\n", r.text());
            assertTrue(took < 3_000, "the two seconds after its end: " + took + " ms");
            Thread.sleep(300);
            assertEquals(List.of(), sleeping("6171"), "what held its output was ended");
        } finally {
            endLeft("6171");
        }
    }

    /**
     * An orphan holds both streams (a double fork: its parent is gone at once, so it is never seen under the program), and the program
     * ends a moment later, its output being read: both streams share one two seconds (each had two of its own before). On Linux the orphan
     * is found by the pipe it holds and ended; elsewhere the test ends it. (A program that ends before its output is first read is let go
     * by Java itself, which closes this end of the pipe as the program ends: nothing then holds anything.)
     */
    @Test
    void theTwoStreamsShareTheirTwoSeconds() throws Exception {
        try {
            Process p = new ProcessBuilder("sh", "-c", "( sleep 6172 & ); sleep 0.2; exit 0").start();
            long t0 = System.nanoTime();
            ProgramOutput.Read r = ProgramOutput.within(p, 20_000);
            long took = since(t0);
            String seen = "exit " + r.exit() + ", cut off " + r.cutOff() + ", " + took + " ms, left " + sleeping("6172");
            assertEquals(0, r.exit(), seen);
            assertTrue(r.cutOff(), "its output was still held: " + seen);
            assertTrue(took >= 1_900 && took < 3_000, "one two seconds for both: " + seen);
            Thread.sleep(300);
            if (Files.isDirectory(Path.of("/proc/self/fd"))) assertEquals(List.of(), sleeping("6172"), "found by its pipe and ended");
        } finally {
            endLeft("6172");
        }
    }

    static boolean linux() { return Files.isDirectory(Path.of("/proc/self/fd")); }

    /**
     * Past the limit, on Linux: the program, its child on the output and an orphan in a session of its own on the output are ended, found
     * by the pipe; a child that closed its output (a daemon) is left.
     */
    @Test
    void atTheLimitWhatHoldsTheOutputIsEndedAndADaemonIsLeft() throws Exception {
        assumeTrue(linux() && Files.isExecutable(Path.of("/usr/bin/setsid")), "Linux, with setsid");
        try {
            Process p = new ProcessBuilder("sh", "-c", "sleep 6176 >/dev/null 2>&1 </dev/null & ( setsid sleep 6177 & ); sleep 6178").start();
            ProgramOutput.Read r = ProgramOutput.within(p, 1_000);
            assertEquals(-1, r.exit());
            assertTrue(r.cutOff());
            Thread.sleep(300);
            assertEquals(List.of(), sleeping("6178"), "the program's own child on the output");
            assertEquals(List.of(), sleeping("6177"), "the orphan in a session of its own on the output");
            assertEquals(1, sleeping("6176").size(), "the daemon that closed its output is left");
        } finally {
            endLeft("6176"); endLeft("6177"); endLeft("6178");
        }
    }

    /** After its end, on Linux: what holds the output is ended, and a daemon it started that closed its output is left. */
    @Test
    void afterItsEndWhatHoldsTheOutputIsEndedAndADaemonIsLeft() throws Exception {
        assumeTrue(linux(), "Linux");
        try {
            Process p = new ProcessBuilder("sh", "-c", "sleep 6179 >/dev/null 2>&1 </dev/null & ( sleep 6180 & ); sleep 0.2; exit 0").start();
            ProgramOutput.Read r = ProgramOutput.within(p, 20_000);
            assertEquals(0, r.exit());
            assertTrue(r.cutOff());
            Thread.sleep(300);
            assertEquals(List.of(), sleeping("6180"), "the orphan on the output");
            assertEquals(1, sleeping("6179").size(), "the daemon that closed its output is left");
        } finally {
            endLeft("6179"); endLeft("6180");
        }
    }

    /** A stream longer than the most kept: its first MOST bytes, said, and the program never held on a full pipe. */
    @Test
    void aStreamLongerThanTheMostIsKeptToTheMost() throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "head -c " + (ProgramOutput.MOST + 1_000_000) + " /dev/zero; echo done >&2").start();
        ProgramOutput.Read r = ProgramOutput.within(p, 60_000);
        assertEquals(0, r.exit());
        assertFalse(r.cutOff(), "it ended, and its output was all read");
        assertTrue(r.over());
        assertEquals(ProgramOutput.MOST, r.out().length);
        assertEquals("done\n", r.err());
    }
}
