package org.codezaiku.review;

import org.codezaiku.ChildOutput;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2c, 2: how a new file is read for {@code review --uncommitted}: it cannot block the review, nor be another file than the one looked at. */
class WorkingTreeChangeTest {

    @TempDir Path tmp;

    static void run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        ChildOutput.all(p, 60_000);
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + " failed");
    }

    /** A FIFO at the name when it is opened (put there after the listing): the open would wait for a writer forever; the read gives up. */
    @Test void aFifoCannotHoldTheReview() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "mkfifo: not on Windows");   // Linux and macOS have it
        Path fifo = tmp.resolve("pipe.txt");
        run(tmp, "mkfifo", fifo.toString());
        long start = System.nanoTime();
        assertNull(WorkingTreeChange.readPlain(fifo, null, 1024, 300));
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000, "it gave up within its time");
    }

    /** The file read is the file looked at: one put in its place between the look and the read is not taken. */
    @Test void aFileSwappedAfterItWasLookedAtIsNotRead() throws Exception {
        Path f = tmp.resolve("a.py");
        Files.writeString(f, "x = 1\n");
        BasicFileAttributes looked = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        assertArrayEquals("x = 1\n".getBytes(), WorkingTreeChange.readPlain(f, looked, 1024, 1000), "the same file: read");
        Path other = tmp.resolve("b.py");
        Files.writeString(other, "y = 2\n");
        Files.move(other, f, StandardCopyOption.REPLACE_EXISTING);
        assertNull(WorkingTreeChange.readPlain(f, looked, 1024, 1000), "another file under the same name: not read");
    }

    /**
     * The reading of all the new files together has one time limit: what is not read by then is left out and named, so slow storage
     * cannot hold a review for as long as every file's own limit added up.
     */
    @Test void theNewFilesTogetherAreReadWithinOneTimeLimit() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("slow"));
        run(proj, "git", "init", "-q", "-b", "main");
        Files.writeString(proj.resolve("a.py"), "x = 1\n");
        Files.writeString(proj.resolve("b.py"), "y = 2\n");
        long was = WorkingTreeChange.COLLECT_MILLIS;
        try {
            WorkingTreeChange.COLLECT_MILLIS = 0;   // the time is already up when the first file is reached
            WorkingTreeChange.Collected none = WorkingTreeChange.collect(proj, new WorkingTreeChange.Limits(1 << 20, 100, 1 << 20));
            Map<String, String> left = none.leftOut().stream().collect(Collectors.toMap(WorkingTreeChange.LeftOut::file, WorkingTreeChange.LeftOut::reason));
            assertEquals(Map.of("a.py", WorkingTreeChange.NOT_IN_TIME, "b.py", WorkingTreeChange.NOT_IN_TIME), left);
            assertFalse(none.diff().contains("x = 1") || none.diff().contains("y = 2"), none.diff());
        } finally { WorkingTreeChange.COLLECT_MILLIS = was; }
        WorkingTreeChange.Collected all = WorkingTreeChange.collect(proj, new WorkingTreeChange.Limits(1 << 20, 100, 1 << 20));
        assertTrue(all.leftOut().isEmpty() && all.diff().contains("+x = 1") && all.diff().contains("+y = 2"), all.diff());
    }

    /** A new file the project's attributes mark binary or -diff is not text, whatever its bytes; the rest are sent. */
    @Test void theProjectsAttributesSayWhatIsNotText() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        run(proj, "git", "init", "-q", "-b", "main");
        Files.writeString(proj.resolve(".gitattributes"), "*.dat -diff\n*.bin binary\n");
        Files.writeString(proj.resolve("table.dat"), "plain words in a data file\n");
        Files.writeString(proj.resolve("blob.bin"), "plain words in a binary file\n");
        Files.writeString(proj.resolve("notes.txt"), "plain words in notes\n");
        WorkingTreeChange.Collected c = WorkingTreeChange.collect(proj, new WorkingTreeChange.Limits(1 << 20, 100, 1 << 20));
        Map<String, String> left = c.leftOut().stream().collect(Collectors.toMap(WorkingTreeChange.LeftOut::file, WorkingTreeChange.LeftOut::reason));
        assertEquals(Map.of("table.dat", WorkingTreeChange.NOT_TEXT, "blob.bin", WorkingTreeChange.NOT_TEXT), left);
        assertTrue(c.diff().contains("+plain words in notes"), c.diff());
        assertFalse(c.diff().contains("data file") || c.diff().contains("binary file"), c.diff());
    }
}
