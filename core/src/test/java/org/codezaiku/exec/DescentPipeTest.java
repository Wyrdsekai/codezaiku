package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.run.WorkspaceFilesProbe;
import org.codezaiku.shape.ProjectShape;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadFileTool;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A named pipe at a name the program reads (round 6b, 3): an open that does not come back is given up in a sentence and its thread let
 * go; a pipe with a writer behind it is read no further than the size seen; a transfer that does not finish is given up and its thread
 * freed by the channel's close; and the opens still waiting are bounded. With the readers the table missed (round 6b, 1): the shape
 * block, through a link to a scratch "person's file", quotes nothing of it, and masks what read_file masks. And a project inside the
 * shared memory folder is said.
 */
class DescentPipeTest {

    @TempDir Path tmp;
    String realHome;
    Path root, person, personFile;
    final List<Process> started = new ArrayList<>();
    static final ObjectMapper J = new ObjectMapper();

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        assumeTrue(Descent.on(), "skipped: this platform holds no folder open");
        root = Files.createDirectories(tmp.resolve("proj"));
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("sub/in.txt"), "the project's own\n");
        person = Files.createDirectories(tmp.resolve("person"));
        personFile = Files.writeString(person.resolve("bashrc"), "export SECRET_NAME=the-persons-value\nexport OTHER=also-the-persons\n");
        Descent.openMillis = 2_000;
        Descent.moveMillis = 2_000;
        RulePaths.of(root);
    }

    @AfterEach void after() throws Exception {
        Descent.seamForTests = null;
        for (Process p : started) { p.destroyForcibly(); p.waitFor(5, TimeUnit.SECONDS); }   // each child ended by its own handle
        long until = System.currentTimeMillis() + 5_000;
        while (Descent.waiting() > 0 && System.currentTimeMillis() < until) Thread.sleep(50);
        Descent.openMillis = -1;
        Descent.moveMillis = -1;
        Descent.mostWaiting = Descent.MOST_WAITING;
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static ObjectNode args(String... kv) {
        ObjectNode o = J.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) o.put(kv[i], kv[i + 1]);
        return o;
    }

    static String run(Tool t, ObjectNode a) {
        try { return t.execute(a); } catch (Exception e) { return "ERROR: " + t.name() + " failed: " + e.getMessage(); }
    }

    static void aSentence(String answer) {
        assertTrue(answer.startsWith("ERROR: "), answer);
        assertFalse(answer.contains("Exception"), "no Java exception's name: " + answer);
    }

    static void mkfifo(Path p) throws Exception {
        Process m = new ProcessBuilder("mkfifo", p.toString()).redirectErrorStream(true).start();
        assertTrue(m.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, m.exitValue(), new String(m.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /**
     * How many times a tool's call takes {@code name} (its looks, then its act): the last is the instant after the act's look and before
     * its open. Counted on a dry run, nothing swapped.
     */
    int takes(Tool t, ObjectNode a, String name) {
        int[] n = {0}, last = {0};
        Descent.seamForTests = (folder, x) -> {
            if (!x.equals(name)) return;
            n[0]++;
            if (!actsCaller().equals("locate")) last[0] = n[0];   // taken by the act itself (read, write), not by a descent's look
        };
        try { run(t, a); } finally { Descent.seamForTests = null; }
        return last[0];
    }

    /** The method of Descent that called its seam. */
    static String actsCaller() {
        return StackWalker.getInstance().walk(frames -> {
            List<StackWalker.StackFrame> f = frames.toList();
            for (int i = 0; i + 1 < f.size(); i++)
                if (f.get(i).getClassName().equals(Descent.class.getName()) && f.get(i).getMethodName().equals("seam")) return f.get(i + 1).getMethodName();
            return "";
        });
    }

    /** At the {@code nth} take of {@code name}, the plain file there swapped for a named pipe (after its look, before its open). */
    void pipeAt(String name, int nth, Runnable then) {
        Map<String, Integer> seen = new HashMap<>();
        Descent.seamForTests = (folder, n) -> {
            if (!n.equals(name) || seen.merge(n, 1, Integer::sum) != nth) return;
            try {
                Path p = folder.resolve(n);
                Files.deleteIfExists(p);
                mkfifo(p);
                if (then != null) then.run();
            } catch (Exception e) { throw new IllegalStateException(e); }
        };
    }

    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void aPipeNobodyWritesIsGivenUpInASentenceAndItsWaitingOpenLetGo() throws Exception {
        ReadFileTool read = new ReadFileTool(new PathScope(root));
        pipeAt("in.txt", takes(read, args("path", "sub/in.txt"), "in.txt"), null);
        long t0 = System.currentTimeMillis();
        String a = run(read, args("path", "sub/in.txt"));
        long took = System.currentTimeMillis() - t0;
        aSentence(a);
        assertTrue(a.contains("did not open within 2 seconds: a named pipe stands there. It was not read"), a);
        assertTrue(took < 4_000, "given up at its bound, not later: " + took + " ms");
        long until = System.currentTimeMillis() + 3_000;
        while (Descent.waiting() > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(0, Descent.waiting(), "the waiting open was let go by the open of the pipe's other end, in the held folder");
        // the same for a write: the name a pipe the instant before the open
        Descent.seamForTests = null;
        Files.delete(root.resolve("sub/in.txt"));
        Files.writeString(root.resolve("sub/in.txt"), "the project's own\n");
        WriteFileTool write = new WriteFileTool(new PathScope(root));
        int n = takes(write, args("path", "sub/in.txt", "content", "the project's own\n"), "in.txt");
        pipeAt("in.txt", n, null);
        String w = run(write, args("path", "sub/in.txt", "content", "x\n"));
        aSentence(w);
        assertTrue(w.contains("did not open within 2 seconds: a named pipe stands there. It was not written") || w.contains("is not a plain file"), w);
    }

    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void aPipeWithAWriterBehindItIsReadNoFurtherThanTheSizeSeen() throws Exception {
        Path at = root.resolve("sub/in.txt");
        ReadFileTool read = new ReadFileTool(new PathScope(root));
        pipeAt("in.txt", takes(read, args("path", "sub/in.txt"), "in.txt"), () -> {
            try { started.add(new ProcessBuilder("sh", "-c", "exec yes > '" + at + "'").redirectErrorStream(true).start()); }
            catch (IOException e) { throw new IllegalStateException(e); }
        });
        long t0 = System.currentTimeMillis();
        String a = run(read, args("path", "sub/in.txt"));
        aSentence(a);
        // the name is looked at again once it is open: a pipe there now is never read from, and the descent, started again, says what stands there
        assertTrue(a.contains("is not a plain file: it was not read"), a);
        assertTrue(System.currentTimeMillis() - t0 < 5_000, "no memory filled, no thread held");
        // the fingerprint and a project's lines read by the loop: the same bound, by descent
        assertEquals("-", WorkspaceFilesProbe.fingerprint(root, at), "a pipe has no fingerprint");
        assertNull(Descent.streamIn(root, at, in -> in.readAllBytes()), "a pipe is not streamed");
    }

    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void aFileThatGrowsBetweenItsLookAndItsReadIsReadNoFurtherAndSaid() throws Exception {
        ReadFileTool read = new ReadFileTool(new PathScope(root));
        int n = takes(read, args("path", "sub/in.txt"), "in.txt");
        Map<String, Integer> seen = new HashMap<>();
        Descent.seamForTests = (folder, x) -> {   // the same file, grown after its look, before its open
            if (!x.equals("in.txt") || seen.merge(x, 1, Integer::sum) != n) return;
            try { Files.writeString(folder.resolve(x), "GROWN PAST ITS LOOK\n".repeat(1000), StandardOpenOption.APPEND); }
            catch (IOException e) { throw new IllegalStateException(e); }
        };
        String a = run(read, args("path", "sub/in.txt"));
        aSentence(a);
        assertTrue(a.contains("grew while it was read, past the 18 bytes it held when it was looked at: it was not read"), a);
        assertFalse(a.contains("GROWN"), a);
    }

    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void aTransferThatDoesNotFinishIsGivenUpAndItsThreadFreedByTheClose() throws Exception {
        Path fifo = tmp.resolve("held.fifo");
        mkfifo(fifo);
        // a writer that holds the pipe open and writes nothing
        started.add(new ProcessBuilder("sh", "-c", "exec sleep 600 > '" + fifo + "'").redirectErrorStream(true).start());
        SeekableByteChannel c = Files.newByteChannel(fifo, StandardOpenOption.READ);
        long t0 = System.currentTimeMillis();
        // read from the channel itself: a stream over it asks the channel where it stands first, which Java 21 refuses on a pipe ("Illegal seek")
        Descent.Refused r = assertThrows(Descent.Refused.class, () -> Descent.timed(c, () -> c.read(ByteBuffer.allocate(10)), fifo, true, 10, () -> "a named pipe stands there"));
        assertTrue(r.getMessage().contains("was not read within 2 seconds of its opening: a named pipe stands there. It was left unread"), r.getMessage());
        assertTrue(System.currentTimeMillis() - t0 < 4_000);
        long until = System.currentTimeMillis() + 3_000;
        while (Descent.waiting() > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(0, Descent.waiting(), "the thread blocked in the read was let go when the channel was closed");
    }

    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void theOpensStillWaitingAreBoundedAndSaid() throws Exception {
        Descent.mostWaiting = 1;
        Path away = root.resolve("sub/away");
        ReadFileTool read = new ReadFileTool(new PathScope(root));
        // the pipe is moved away while the open waits on it: the let-go finds nothing at the name, and the open waits on
        pipeAt("in.txt", takes(read, args("path", "sub/in.txt"), "in.txt"), () -> CompletableFuture.runAsync(() -> {
            try { Thread.sleep(300); Files.move(root.resolve("sub/in.txt"), away); } catch (Exception e) { throw new IllegalStateException(e); }
        }));
        RulePaths.jobBegins(root);
        RulePaths.of(root);   // the job's folders settled, as before its first command
        String a = run(read, args("path", "sub/in.txt"));
        aSentence(a);
        // when it is looked at again the pipe is gone (moved away): the sentence says so, not that the disk is slow
        assertTrue(a.contains("did not open within 2 seconds: nothing stands at that name any more: what stood there when it was opened (a named "
                + "pipe, perhaps) was removed. It was not read"), a);
        assertEquals(1, Descent.waiting(), "one open still waits");
        assertEquals(1, Descent.waiting(root.resolve("sub/in.txt")), "counted for this job");
        Descent.seamForTests = null;
        Files.writeString(root.resolve("sub/other.txt"), "another\n");
        String b = run(new ReadFileTool(new PathScope(root)), args("path", "sub/other.txt"));
        aSentence(b);
        assertTrue(b.contains("was not opened: 1 earlier opens of this job are still waiting on named pipes, so it opens no more files until the job ends"), b);
        // another project in this program is not this job: its files open
        Path other = Files.createDirectories(tmp.resolve("other-project"));
        Files.writeString(other.resolve("g.txt"), "another project's\n");
        RulePaths.of(other);
        assertEquals("another project's", run(new ReadFileTool(new PathScope(other)), args("path", "g.txt")).strip(), "another job reads on");
        // the job ends: its waiting open leaves its count, though the thread still waits; a later job of the project opens files again
        RulePaths.jobEnds(root);
        assertEquals(1, Descent.waiting(), "the thread still waits, counted for the process");
        assertEquals(0, Descent.waiting(root.resolve("sub/in.txt")), "and no more for the job");
        RulePaths.jobBegins(root);
        assertEquals("another", run(new ReadFileTool(new PathScope(root)), args("path", "sub/other.txt")).strip(), "the next job opens files again");
        RulePaths.jobEnds(root);
        try (FileOutputStream w = new FileOutputStream(away.toFile())) { /* the other end, opened and closed: the waiting open returns */ }
        long until = System.currentTimeMillis() + 3_000;
        while (Descent.waiting() > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(0, Descent.waiting());
    }

    /** Round 6d, 7: a plain file at the name when it is looked at again (the pipe replaced by one): a slow disk, with the settings. */
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void aPlainFileStandingThereAgainIsCalledASlowDisk() throws Exception {
        Path away = root.resolve("sub/away");
        ReadFileTool read = new ReadFileTool(new PathScope(root));
        pipeAt("in.txt", takes(read, args("path", "sub/in.txt"), "in.txt"), () -> CompletableFuture.runAsync(() -> {
            try { Thread.sleep(300); Files.move(root.resolve("sub/in.txt"), away); Files.writeString(root.resolve("sub/in.txt"), "plain again\n"); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }));
        String a = run(read, args("path", "sub/in.txt"));
        aSentence(a);
        assertTrue(a.contains("did not open within 2 seconds: the disk may be slow (files.open_seconds sets how long an open may take, "
                + "files.move_seconds how long a read or a write may). It was not read"), a);
        Descent.seamForTests = null;
        try (FileOutputStream w = new FileOutputStream(away.toFile())) { /* the other end, opened and closed: the waiting open returns */ }
    }

    /**
     * Round 6d, 7: before the job's folders are settled (a job has begun, its earlier settling dropped), an open given up counts for
     * that job from its first act; and in a process that runs one job, never told it began, for the folder it was reached from.
     */
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test void anOpenCountsForItsJobFromTheJobsFirstAct() throws Exception {
        Descent.mostWaiting = 1;
        for (boolean begun : new boolean[]{true, false}) {
            RulePaths.forgetForTests();
            if (begun) RulePaths.jobBegins(root);   // a job of a server: its settling of before dropped, none made yet
            Files.writeString(root.resolve("sub/in.txt"), "the project's own\n");
            Path away = root.resolve("sub/away-" + begun);
            ReadFileTool read = new ReadFileTool(new PathScope(root));
            int n = takes(read, args("path", "sub/in.txt"), "in.txt");
            RulePaths.forgetForTests();
            if (begun) RulePaths.jobBegins(root);
            pipeAt("in.txt", n, () -> CompletableFuture.runAsync(() -> {
                try { Thread.sleep(300); Files.move(root.resolve("sub/in.txt"), away); } catch (Exception e) { throw new IllegalStateException(e); }
            }));
            String a = run(read, args("path", "sub/in.txt"));
            aSentence(a);
            Descent.seamForTests = null;
            assertTrue(RulePaths.kept(root) == null, "nothing settled: the open came before the job's folders were");
            assertEquals(1, Descent.waitingFor(SandboxRules.real(root).toString()), (begun ? "a job begun" : "one job a process") + ": counted for the job");
            Files.writeString(root.resolve("sub/other.txt"), "another\n");
            String b = run(new ReadFileTool(new PathScope(root)), args("path", "sub/other.txt"));
            assertTrue(b.contains("1 earlier opens of this job are still waiting on named pipes, so it opens no more files until the job ends"), b);
            if (begun) RulePaths.jobEnds(root);
            else Descent.jobEnded(SandboxRules.real(root).toString(), root);   // what the end of such a job's process does with it all
            assertEquals(0, Descent.waitingFor(SandboxRules.real(root).toString()), "its end takes the count away");
            try (FileOutputStream w = new FileOutputStream(away.toFile())) { /* the waiting open returns */ }
            long until = System.currentTimeMillis() + 3_000;
            while (Descent.waiting() > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(0, Descent.waiting());
        }
    }

    @Test void theShapeBlockQuotesNothingThroughALinkAndMasksWhatReadFileMasks() throws Exception {
        Files.createSymbolicLink(root.resolve("notes.js"), personFile);   // the model's `ln -s ~/.bashrc notes.js`, to a scratch file
        Files.createDirectories(root.resolve("src"));
        Files.createSymbolicLink(root.resolve("src/elsewhere"), person);
        Files.writeString(root.resolve("db.js"), "export const DB = \"postgres://svc_user:s3cr3tP4ss@db.internal:5432/app\";\nexport function open() {}\n");
        String shape = ProjectShape.render(root);
        assertFalse(shape.contains("the-persons-value") || shape.contains("SECRET_NAME") || shape.contains("also-the-persons"), shape);
        assertFalse(shape.contains("bashrc"), "nothing of the person's folder listed: " + shape);
        assertTrue(shape.contains("notes.js  (?)"), "the link is listed, its size not taken from the person's file: " + shape);
        assertTrue(shape.contains("export function open()"), shape);
        assertFalse(shape.contains("s3cr3tP4ss"), "masked as read_file masks it: " + shape);
        String read = run(new ReadFileTool(new PathScope(root)), args("path", "db.js"));
        assertTrue(read.contains("s3cr3tP4ss"), "read_file's own text is masked by the loop, after the tool: " + read);
    }

    @Test void aProjectInsideTheSharedMemoryFolderIsSaidNotRefused() throws Exception {
        Path shm = Path.of("/dev/shm");
        assumeTrue(Files.isDirectory(shm) && Files.isWritable(shm), "no shared memory folder here");
        Path mine = Files.createDirectory(shm.resolve("cz-r6b-test-" + UUID.randomUUID()));   // a scratch folder of this test's own
        try {
            Path p = Files.createDirectories(mine.resolve("proj"));
            List<String> said = RulePaths.of(p).said().stream().toList();
            String s = String.join("\n", said);
            assertTrue(s.contains("the project lies inside " + shm.toRealPath() + " (the shared memory folder, which every job's commands may write): "
                    + "CodeZaiku's file tools are held there only by a check of the path"), s);
            assertTrue(s.contains("Work in a folder of your own that no job's commands can write"), s);
            // a project nested in another job's project, in this process
            Path inner = Files.createDirectories(root.resolve("inner"));
            String n = String.join("\n", RulePaths.of(inner).said());
            assertTrue(n.contains("the project lies inside " + root + " (a folder the commands of the job in " + root + " may write)"), n);
            assertTrue(RulePaths.said(root).stream().noneMatch(x -> x.contains("the project lies inside")), "a project of its own is not");
        } finally {
            try (var w = Files.walk(mine)) { for (Path q : w.sorted((x, y) -> y.getNameCount() - x.getNameCount()).toList()) Files.deleteIfExists(q); }
        }
    }

    /** Round 6b, 4: a name that stops being a link between the look and the reading of its text starts the descent again. */
    @Test void aNameThatStopsBeingALinkStartsTheDescentAgain() throws Exception {
        Files.createSymbolicLink(root.resolve("sub/l.txt"), root.resolve("sub/in.txt"));
        Descent.seamForTests = (folder, x) -> {
            if (!x.equals("<link>")) return;
            Descent.seamForTests = null;
            try {   // the link replaced by a plain file of the project's own, after the look saw a link and before its text is read
                Files.delete(folder.resolve("l.txt"));
                Files.writeString(folder.resolve("l.txt"), "a plain file now\n");
            } catch (IOException e) { throw new IllegalStateException(e); }
        };
        assertEquals("a plain file now\n", new String(Descent.read(root, root.resolve("sub/l.txt")), StandardCharsets.UTF_8));
        Files.delete(root.resolve("sub/l.txt"));
        Files.createSymbolicLink(root.resolve("sub/l.txt"), root.resolve("sub/in.txt"));
        Descent.seamForTests = (folder, x) -> {
            if (!x.equals("<link>")) return;
            Descent.seamForTests = null;
            try { Files.delete(folder.resolve("l.txt")); Files.writeString(folder.resolve("l.txt"), "a plain file now\n"); }
            catch (IOException e) { throw new IllegalStateException(e); }
        };
        // the look a tool makes first (PathScope's exists, isDirectory): what stands there now, not "no such file"
        var at = Descent.attributes(root, root.resolve("sub/l.txt"));
        assertTrue(at != null && at.isRegularFile() && at.size() == 17, "the plain file that stands there now");
    }

    @Test void theHelpersForTheProjectsFilesFollowNoLinkOut() throws Exception {
        Files.createSymbolicLink(root.resolve("out.txt"), personFile);
        Files.createSymbolicLink(root.resolve("own.txt"), root.resolve("sub/in.txt"));
        assertNull(Descent.readIn(root, root.resolve("out.txt"), 1000));
        assertNull(Descent.textIn(root, root.resolve("out.txt"), 1000));
        assertNull(Descent.lookIn(root, root.resolve("out.txt")));
        assertFalse(Descent.isFileIn(root, root.resolve("out.txt")));
        assertEquals("the project's own\n", Descent.textIn(root, root.resolve("own.txt"), 1000), "a link of the project's own is followed");
        assertEquals("the pro", Descent.textIn(root, root.resolve("sub/in.txt"), 7), "cut at its bound");
        assertTrue(Descent.lookAtIn(root, root.resolve("out.txt")).isSymbolicLink(), "the link itself, not followed");
        List<String> names = Descent.walkIn(root, root, d -> false, 100).stream().map(e -> root.relativize(e.path()) + (e.link() ? "@" : "")).toList();
        assertTrue(names.contains("out.txt@") && names.contains("sub/in.txt"), names.toString());
        assertTrue(Descent.filesIn(root, root, d -> false, 9, 100).stream().noneMatch(p -> p.getFileName().toString().equals("out.txt")));
        Files.writeString(root.resolve("u8.txt"), "é".repeat(4));   // two bytes each
        assertEquals("é", Descent.textIn(root, root.resolve("u8.txt"), 3), "a cut ends on a whole character");
        assertEquals("export SECRET_NAME=the-persons-value\nexport OTHER=also-the-persons\n", Files.readString(personFile), "the person's file as it was");
    }
}
