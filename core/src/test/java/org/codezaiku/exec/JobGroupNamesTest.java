package org.codezaiku.exec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 7b, items 3 and 4, on the functions with plain strings and one plain process of the test's own: a process's name is a job's
 * text, cleaned where it is read, so the sandbox line, the log and the document never carry an escape character, a line break or a NUL;
 * and an end signals a number only while it has the start time it was seen with.
 */
class JobGroupNamesTest {

    @TempDir Path tmp;
    final List<Process> started = new ArrayList<>();

    @AfterEach void after() throws Exception {
        for (Process p : started) { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }   // each ended by its own handle
    }

    static boolean clean(String s) {
        return s.indexOf('\u001b') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0 && s.indexOf('\u0000') < 0 && s.indexOf('\u0007') < 0
                && s.indexOf('‮') < 0 && s.indexOf('\u009b') < 0;
    }

    @Test void aNameIsCleanedWhereItIsReadSoTheLineTheLogAndTheDocumentCarryNoneOfIt() {
        String raw = "a\u001b]0;x\u0007\nb\u0000c‮\u009b2J";
        String name = JobGroup.cleanName(raw);
        assertTrue(clean(name), name);
        assertEquals("a?]0;x??b?c??2J", name, "each one made '?', the rest kept");
        // as /proc gives it: the name between the first '(' and the last ')', whatever it holds
        String[] st = JobGroup.stat("4242 (x) y\u001b[2J\nz) S 77 4242 4242 0 -1 4194560 100 0 0 0 0 0 0 0 20 0 1 0 98765 1000 100");
        assertArrayEquals(new String[]{"x) y\u001b[2J\nz", "77", "98765"}, st, "name, parent, start time");
        String read = JobGroup.seenOf(4242, "4242 (x) y\u001b[2J\nz) S 77 4242 4242 0 -1 4194560 100 0 0 0 0 0 0 0 20 0 1 0 98765 1000 100").name();
        assertTrue(clean(read), "cleaned where it is read: " + read);
        assertEquals("98765", JobGroup.seenOf(4242, "4242 (x) S 77 4242 4242 0 -1 4194560 100 0 0 0 0 0 0 0 20 0 1 0 98765 1000 100").start());
        // the names an end gives: the sandbox line, the log line (the same list) and the document's names
        JobGroup.Ended e = new JobGroup.Ended(2, JobGroup.named(List.of(name, read)), true, null);
        for (String n : e.names()) assertTrue(clean(n), n);
        assertTrue(clean(JobGroup.line(e)), JobGroup.line(e));
        assertTrue(clean(JobGroup.line(new JobGroup.Ended(1, JobGroup.named(List.of(read)), false, "refused for this test"))));
        assertEquals("?", JobGroup.cleanName(""), "an empty name is said as ?");
        assertEquals("?", JobGroup.cleanName(null));
        assertEquals(32, JobGroup.cleanName("x".repeat(100)).length(), "at most 32 characters");
        assertEquals("python3", JobGroup.cleanName("python3"), "an ordinary name as it is");
    }

    @Timeout(60)
    @Test void aNumberWhoseStartTimeChangedIsNotSignalled() throws Exception {
        assumeTrue(!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "no sleep program on Windows");
        Process p = new ProcessBuilder("sleep", "30").directory(tmp.toFile()).start();
        started.add(p);
        long pid = p.pid();
        String start = JobGroup.startOf(pid);
        assertNotNull(start, "a start time is read");
        assertTrue(JobGroup.same(pid, start));
        assertFalse(JobGroup.same(pid, start + "0"), "another start time is another process");
        assertFalse(JobGroup.signal(pid, start + "0", true), "a number whose start time changed is not signalled");
        assertFalse(JobGroup.signal(pid, null, true), "nor one seen with none");
        Thread.sleep(200);
        assertTrue(p.isAlive(), "the process with that number now was left alone");
        assertTrue(JobGroup.signal(pid, start, true), "the one seen is signalled");
        assertTrue(p.waitFor(10, TimeUnit.SECONDS), "and ends");
        assertFalse(JobGroup.same(pid, start), "gone");
        assertFalse(JobGroup.signal(pid, start, true), "a number with no process is not signalled");
    }

    @Test void theStartTimeIsReadOnThisSystem() {
        String mine = JobGroup.startOf(ProcessHandle.current().pid());
        assertNotNull(mine);
        assertEquals(mine, JobGroup.startOf(ProcessHandle.current().pid()), "the same each time");
        assertTrue(Files.isDirectory(Path.of("/proc/self")) ? mine.chars().allMatch(Character::isDigit) : mine.contains("T"),
                "/proc's clock ticks on Linux, the system's instant elsewhere: " + mine);
    }
    static byte[] bytes(Object... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (Object o : parts) b.writeBytes(o instanceof byte[] x ? x : o.toString().getBytes(StandardCharsets.US_ASCII));
        return b.toByteArray();
    }

    static final String REST = ") S 77 4242 4242 0 -1 4194560 100 0 0 0 0 0 0 0 20 0 1 0 98765 1000 100 0 0\n";

    /**
     * Round 7b, the last item: a stat line read from its bytes, whatever its name holds. A name that is not UTF-8 (ff fe 78 c3), one with
     * a ')' and a line break inside: each parsed, the name cleaned; a line cut short: refused for that reason. On plain bytes, in a file
     * of the test's own read as /proc's are read; no process started.
     */
    @Test void aStatLineIsReadFromItsBytesWhateverItsNameHolds() throws Exception {
        byte[] notUtf8 = bytes("4242 (", new byte[]{(byte) 0xff, (byte) 0xfe, 0x78, (byte) 0xc3}, REST);
        Path f = Files.write(tmp.resolve("stat"), notUtf8);
        String text = JobGroup.procText(f);   // as every read of /proc in JobGroup: no byte sequence makes it fail
        assertEquals(JobGroup.decoded(notUtf8), text);
        JobGroup.Seen s = JobGroup.seenOf(4242, text);
        assertEquals("??x?", s.name(), "each byte that is not UTF-8 shown as ?");
        assertEquals("98765", s.start());
        assertEquals("77", JobGroup.stat(text)[1]);
        Path g = Files.write(tmp.resolve("stat2"), bytes("4242 (a) b\nc", REST));
        JobGroup.Seen t = JobGroup.seenOf(4242, JobGroup.procText(g));
        assertEquals("a) b?c", t.name(), "a ')' and a line break inside the name");
        assertEquals("98765", t.start());
        assertEquals("77", JobGroup.stat(JobGroup.procText(g))[1]);
        IllegalArgumentException cut = assertThrows(IllegalArgumentException.class,
                () -> JobGroup.stat(JobGroup.procText(Files.write(tmp.resolve("stat3"), bytes("4242 (abc")))));
        assertEquals("a stat line cut short: no end to its name", cut.getMessage());
        IllegalArgumentException atItsEnd = assertThrows(IllegalArgumentException.class,
                () -> JobGroup.stat(JobGroup.procText(Files.write(tmp.resolve("stat5"), bytes("4242 (abc)")))));
        assertEquals("a stat line cut short: no end to its name", atItsEnd.getMessage(), "cut right after its name");
        IllegalArgumentException fewer = assertThrows(IllegalArgumentException.class,
                () -> JobGroup.stat(JobGroup.procText(Files.write(tmp.resolve("stat4"), bytes("4242 (abc) S 77 4242\n")))));
        assertTrue(fewer.getMessage().startsWith("a stat line cut short"), fewer.getMessage());
    }
    /**
     * Round 8: on macOS a job's leftovers are found by its tag, and by the process groups of its launches (macOS shows no environment of
     * its own programs: a shell, sleep, perl); each is named by its own program, whatever its path's length or the spaces in it. The lines
     * are ps's own on a Mac (macOS 26.5, {@code ps -A -E -ww -o pid= -o pgid= -o command=}; the account's name and the environment after
     * the tag left out), the paths the JDK gave for the same processes. ps's {@code comm} column, read before, is cut to 16 characters
     * there: "/Applications/Xc" for this Python, "/Users/someone/c" for the other two.
     */
    /**
     * Round 8c: the look reads each start in UTC (ps given TZ=UTC0) and this program writes it in UTC, whatever its own zone: a Java zone's
     * name is not always a POSIX TZ of the same meaning (TZ=JST-9 makes Java's zone "GMT+09:00", which ps reads as UTC-9), and with it the
     * end of a job on macOS ended nothing (the reviewer's run). The zones of a Japanese and a New York spelling, and one with a half hour.
     */
    @Test void aStartIsComparedInUtcWhateverThisProgramsZone() {
        TimeZone was = TimeZone.getDefault();
        try {
            for (String zone : List.of("GMT+09:00", "GMT-05:00", "Asia/Kolkata", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                assertEquals("Mon Dec  7 13:23:26 2026", JobGroup.lstart("2026-12-07T13:23:26.512Z"), zone);
                // a line as macOS's ps writes it with LC_ALL=C and TZ=UTC0, for a process that started at that instant, in a launch's session
                String ps = "52001  5000 Mon Dec  7 13:23:26 2026     sleep 300\n";
                JobGroup.Look look = JobGroup.fromPs(ps, "tag", Set.of(1L), pid -> "/bin/sleep", pid -> "2026-12-07T13:23:26.512Z",
                        Map.of(52001L, 5000L), Map.of(5000L, 1796649000L));
                assertEquals(List.of(52001L), List.copyOf(look.found().keySet()), zone);
                assertEquals(0, look.unread(), zone);
            }
        } finally {
            TimeZone.setDefault(was);
        }
    }

    /**
     * Round 8c: a look that finds processes of the job (here two in a launch's session) and can match the start of none of them failed;
     * it says so, in the line a person reads and in the document, never a silent nothing ended.
     */
    @Test void aLookThatCanMatchTheStartOfNoneOfWhatItFoundSaysSo() {
        // the starts as ps wrote them when it was given Java's "GMT+09:00", which it read as UTC-9: nine hours off either way
        String ps = "52001  5000 Mon Dec  7 04:23:26 2026     sleep 300\n"
                + "52002  5000 Mon Dec  7 04:23:27 2026     /bin/sh -c while :; do sleep 1; done\n";
        Map<Long, String> starts = Map.of(52001L, "2026-12-07T13:23:26Z", 52002L, "2026-12-07T13:23:27Z");
        JobGroup.Look look = JobGroup.fromPs(ps, "tag", Set.of(1L), pid -> null, starts::get, Map.of(52001L, 5000L, 52002L, 5000L), Map.of(5000L, 1796649000L));
        assertEquals(Map.of(), look.found());
        assertEquals(2, look.unread());
        String failed = JobGroup.failedOf(look);
        assertEquals("the job's end found 2 processes of its commands still running but could not read their start times, so it ended none of them; "
                + "they may still be running.", failed);
        JobGroup.Ended e = new JobGroup.Ended(0, List.of(), false, "macOS's sandbox makes none", failed);
        assertEquals("sandbox: " + failed, JobGroup.line(e), "said, though nothing was ended");
        assertNull(JobGroup.failedOf(new JobGroup.Look(Map.of(), 0)), "a look that found nothing of the job: nothing to say");
    }

    /** A line of macOS's {@code ps -o pid= -o pgid= -o lstart= -o command=} in the C locale. */
    static String row(long pid, long pgid, String start, String command) {
        return String.format(Locale.ROOT, "%5d %5d %s     %s%n", pid, pgid, JobGroup.lstart(start), command);
    }

    @Test void onMacOsAJobsLeftoversAreFoundByTagOrGroupAndNamedByTheirOwnProgram() {
        String tag = "psnamestag0001";
        String py = "/Applications/Xcode.app/Contents/Developer/Library/Frameworks/Python3.framework/Versions/3.9/Resources/Python.app/Contents/MacOS/Python";
        String spaced = "/Users/someone/cz-r8-scratch/psnames/dir with space/sleep two";
        String longer = "/Users/someone/cz-r8-scratch/psnames/a/rather/long/folder/name/for/the/program/to/live/in/sleeper-with-a-long-name";
        Map<Long, String> starts = new LinkedHashMap<>(Map.of(42115L, "1970-01-01T00:16:50Z", 42116L, "1970-01-01T00:16:50Z", 42117L, "1970-01-01T00:16:50Z",
                52001L, "1970-01-01T00:16:40Z", 52002L, "1970-01-01T00:16:41Z", 52003L, "1970-01-01T00:16:39Z", 52004L, "1970-01-01T00:16:41Z",
                97010L, "1970-01-01T00:16:00Z", 401L, "1970-01-01T00:00:01Z", 52010L, "1970-01-01T00:16:40Z"));
        starts.put(42118L, "1970-01-01T00:16:52Z");
        // ps's columns as macOS writes them (each start in the C locale, in this program's zone), the commands as ps showed them on the Mac
        String ps = row(401, 401, starts.get(401L), "/usr/sbin/cfprefsd agent SHELL=/bin/zsh")
                + row(42115, 42103, starts.get(42115L), spaced + " 60 SHELL=/bin/zsh TMPDIR=/var/folders/t6/q14kjmf12mj4d5jdn3rq9xtc0000gn/T/ USER=someone CODEZAIKU_JOB=" + tag)
                + row(42116, 42103, starts.get(42116L), longer + " 60 SHELL=/bin/zsh CODEZAIKU_JOB=" + tag)
                + row(42117, 42103, starts.get(42117L), py + " /Users/someone/cz-r8-scratch/psnames/fixture_server.py SHELL=/bin/zsh CODEZAIKU_JOB=" + tag)
                // a number that changed hands between the look and its start's reading: its start then is not the one ps wrote
                + row(42118, 42103, "1970-01-01T00:16:51Z", "sleep 60 CODEZAIKU_JOB=" + tag)
                // one of macOS's own programs: no environment shown, found by its launch (5000, begun in second 1000)
                + row(52001, 5000, starts.get(52001L), "sleep 300")
                + row(52002, 5000, starts.get(52002L), "/bin/sh -c while :; do sleep 1; done")
                + row(52003, 5000, starts.get(52003L), "sleep 301")
                + row(52004, 6000, starts.get(52004L), "sleep 302")
                + row(52010, 5000, starts.get(52010L), "/usr/bin/perl -e my $f = shift @ARGV; my $j = shift @ARGV;")   // the launch's keeper: CodeZaiku's own
                + row(97010, 97010, starts.get(97010L), "/usr/bin/java -cp x Main CODEZAIKU_JOB=" + tag);
        Map<Long, String> paths = Map.of(42115L, spaced, 42116L, longer, 42117L, py, 52001L, "/bin/sleep", 52002L, "/bin/sh", 52003L, "/bin/sleep");
        // each process's launch: its session as the system gives it (getsid); 52001-52003 and the keeper in launch 5000's, 52004 in another
        Map<Long, Long> session = new LinkedHashMap<>(Map.of(52001L, 5000L, 52002L, 5000L, 52003L, 5000L, 52004L, 6000L, 52010L, 5000L, 42115L, 42103L,
                42116L, 42103L, 42117L, 42103L, 97010L, 97010L, 401L, 401L));
        session.put(42118L, 42103L);
        JobGroup.Look look = JobGroup.fromPs(ps, tag, Set.of(97010L, 52010L), paths::get, starts::get, session, Map.of(5000L, 1000L));
        Map<Long, JobGroup.Seen> found = look.found();
        assertEquals(1, look.unread(), "the one whose start now is not the one the look read (42118): left alone, and counted");
        assertNull(JobGroup.failedOf(look), "a look that ended some has not failed");
        assertEquals(List.of(42115L, 42116L, 42117L, 52001L, 52002L), List.copyOf(found.keySet()),
                "the three with the tag; the two of the launch's session that started with it or after (second 1000), not one before it (52003, "
                        + "a number the session had before), not another's (52004), not this program (97010), not the launch's keeper (52010), not "
                        + "one whose start is not the one ps wrote at the look (42118)");
        assertEquals("sleep two", found.get(42115L).name(), "a path with a space");
        assertEquals("sleeper-with-a-long-name", found.get(42116L).name(), "a long path, whole");
        assertEquals("Python", found.get(42117L).name(), "Xcode's python3, by its program's own name");
        assertEquals("sleep", found.get(52001L).name());
        assertEquals("sh", found.get(52002L).name());
        assertEquals("1970-01-01T00:16:50Z", found.get(42117L).start());
        // where the system gives no path: the first word of its command line, its last part
        assertEquals("Python", JobGroup.nameOf(null, py + " /Users/someone/cz-r8-scratch/psnames/fixture_server.py"));
        assertEquals("python3", JobGroup.nameOf("", "python3 tests/fixture_server.py"));
        assertEquals(List.of(), List.copyOf(JobGroup.fromPs(ps, "anothertag0002", Set.of(1L), paths::get, starts::get, session, Map.of()).found().keySet()), "another job's tag finds none");
    }
}
