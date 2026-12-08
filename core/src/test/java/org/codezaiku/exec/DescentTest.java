package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.tools.EditFileTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadFileTool;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the program itself reads and writes in the project goes by descent ({@link Descent}): under this machine's real sandbox, a name
 * swapped for a link to a file or folder of the person's (scratch files of the test's own) at the very moment the descent takes it,
 * at the last name and at a middle one, for a read, a write, an edit, a copy and a restore: the act lands inside or is refused, the
 * person's file is as it was, and the tool's answer is a sentence. And the reviewer's two races, with a flipper a command left running.
 */
class DescentTest {

    @TempDir Path tmp;
    String realHome;
    Path root, person, personFile;
    final List<Long> leftBehind = new ArrayList<>();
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
        personFile = Files.writeString(person.resolve("in.txt"), "the person's own text\n");
        Files.writeString(person.resolve("out.txt"), "the person's other file\n");
        RulePaths.of(root);
    }

    @AfterEach void after() {
        Descent.seamForTests = null;
        // each ended by its id, and waited for: a loop still running its last mv while the temporary folder is removed fails the removal
        for (long pid : leftBehind) ProcessHandle.of(pid).ifPresent(h -> {
            List<ProcessHandle> all = new ArrayList<>(h.descendants().toList());
            all.add(h);
            all.forEach(ProcessHandle::destroyForcibly);
            for (ProcessHandle x : all) try { x.onExit().get(5, TimeUnit.SECONDS); } catch (Exception e) { /* gone, or still ending: the removal says so */ }
        });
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

    /** The person's folder as it was: its two files, their text. */
    void personAsItWas() throws IOException {
        assertEquals("the person's own text\n", Files.readString(person.resolve("in.txt")));
        assertEquals("the person's other file\n", Files.readString(person.resolve("out.txt")));
        try (var l = Files.list(person)) { assertEquals(2, l.count(), "nothing new in the person's folder"); }
    }

    /** A seam that swaps {@code name} for a link to {@code to}, the {@code nth} time the descent takes that name (1: as it goes down). */
    void swapAt(String name, int nth, Path to) {
        Map<String, Integer> seen = new HashMap<>();
        Descent.seamForTests = (folder, n) -> {
            if (!n.equals(name) || seen.merge(n, 1, Integer::sum) != nth) return;
            try {
                Path p = folder.resolve(n);
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.move(p, folder.resolve(n + ".moved-aside"));
                else Files.deleteIfExists(p);
                Files.createSymbolicLink(p, to);
            } catch (IOException e) { throw new IllegalStateException(e); }
        };
    }

    static void aSentence(String answer) {
        assertTrue(answer.startsWith("ERROR: "), answer);
        assertFalse(answer.matches("(?s).*\\b(java|sun)\\.[a-z]+\\..*Exception.*"), "no Java exception: " + answer);
    }

    @Test void aReadWhoseFileOrFolderIsSwappedIsRefused() throws IOException {
        PathScope scope = new PathScope(root);
        swapAt("in.txt", 2, personFile);   // at the last name: after it was looked at, before it is opened
        String a = run(new ReadFileTool(scope), args("path", "sub/in.txt"));
        aSentence(a);
        assertFalse(a.contains("the person's own text"), a);
        Files.delete(root.resolve("sub/in.txt"));
        Files.writeString(root.resolve("sub/in.txt"), "the project's own\n");
        swapAt("in.txt", 2, personFile);   // the same, by the descent alone: after the last name was looked at, before it is opened
        Descent.Refused r = assertThrows(Descent.Refused.class, () -> Descent.read(root, root.resolve("sub/in.txt")));
        // the open refuses the link it finds, the descent starts again, and the link leads outside
        assertEquals(root.resolve("sub/in.txt") + " leads to " + personFile + ", which is outside " + root + " (a link on the way, or a parent reference): "
                + "nothing was read or written there. Use a path inside the project.", r.getMessage());
        Files.delete(root.resolve("sub/in.txt"));
        Files.writeString(root.resolve("sub/in.txt"), "the project's own\n");
        swapAt("sub", 1, person);          // at a middle name, as the descent takes it
        String b = run(new ReadFileTool(scope), args("path", "sub/in.txt"));
        aSentence(b);
        assertFalse(b.contains("the person's own text"), b);
        assertTrue(b.contains("which is outside " + root), b);
        personAsItWas();
    }

    @Test void aWriteWhoseFileOrFolderIsSwappedLandsInsideOrIsRefused() throws IOException {
        PathScope scope = new PathScope(root);
        Files.writeString(root.resolve("sub/out.txt"), "the project's file\n");
        swapAt("out.txt", 2, person.resolve("out.txt"));   // at the last name, the instant before the open: refused, the person's file as it was
        String a = run(new WriteFileTool(scope), args("path", "sub/out.txt", "content", "the model's text\n"));
        aSentence(a);
        assertTrue(a.contains("which is outside " + root), a);
        Files.delete(root.resolve("sub/out.txt"));
        Files.writeString(root.resolve("sub/out.txt"), "the project's file\n");
        Files.writeString(root.resolve("sub/other.txt"), "another file of the project\n");
        Map<String, Integer> seen = new HashMap<>();
        Descent.seamForTests = (folder, n) -> {   // the name exchanged, the instant before the open, for another file of the project
            if (!n.equals("out.txt") || seen.merge(n, 1, Integer::sum) != 2) return;
            try { Files.move(root.resolve("sub/other.txt"), root.resolve("sub/out.txt"), StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException e) { throw new IllegalStateException(e); }
        };
        String a2 = run(new WriteFileTool(scope), args("path", "sub/out.txt", "content", "the model's text\n"));
        assertTrue(a2.startsWith("wrote "), a2);
        assertEquals("the model's text\n", Files.readString(root.resolve("sub/out.txt")), "written, inside");
        swapAt("sub", 1, person);                          // at a middle name
        String b = run(new WriteFileTool(scope), args("path", "sub/out2.txt", "content", "the model's text\n"));
        aSentence(b);
        personAsItWas();
    }

    @Test void anEditACopyAndARestoreWhoseFolderIsSwappedAreRefused() throws IOException {
        PathScope scope = new PathScope(root);
        swapAt("sub", 1, person);
        String e = run(new EditFileTool(scope), args("path", "sub/in.txt", "old_string", "own", "new_string", "OWN"));
        aSentence(e);
        personAsItWas();
        Files.delete(root.resolve("sub"));
        Files.move(root.resolve("sub.moved-aside"), root.resolve("sub"));

        swapAt("sub", 1, person);
        String c = run(new WriteFileTool(scope), args("path", "copy.txt", "copy_from", "sub/in.txt"));
        aSentence(c);
        assertFalse(Files.exists(root.resolve("copy.txt")) && Files.readString(root.resolve("copy.txt")).contains("person"), "the person's text not copied in");
        personAsItWas();
        Files.delete(root.resolve("sub"));
        Files.move(root.resolve("sub.moved-aside"), root.resolve("sub"));

        // a restore (the loop's checkpoint, the chat's undo): written only where no link stands on the way nor at the name
        swapAt("sub", 1, person);
        assertFalse(Descent.writeNoLink(root, root, root.resolve("sub/in.txt"), "restored\n".getBytes(StandardCharsets.UTF_8)));
        personAsItWas();
        Files.delete(root.resolve("sub"));
        Files.move(root.resolve("sub.moved-aside"), root.resolve("sub"));
        swapAt("in.txt", 2, personFile);   // swapped the instant before the open: the restore refuses it
        assertFalse(Descent.writeNoLink(root, root, root.resolve("sub/in.txt"), "restored\n".getBytes(StandardCharsets.UTF_8)));
        personAsItWas();
    }

    @Test void aFolderThatHasToBeMadeIsMadeByACommandWithTheJobsRules() throws IOException {
        // a/b is swapped, while the descent makes it, for a link to the person's folder: the folder is made by a command in the sandbox,
        // which cannot make one there, and the descent, started again, refuses the link
        PathScope scope = new PathScope(root);
        assertTrue(run(new WriteFileTool(scope), args("path", "a/b/c/new.txt", "content", "x\n")).startsWith("wrote "));
        Files.createDirectories(root.resolve("d"));
        Files.createSymbolicLink(root.resolve("d/e"), person);
        String r = run(new WriteFileTool(scope), args("path", "d/e/f/new.txt", "content", "x\n"));
        aSentence(r);
        personAsItWas();
    }

    /** The folder above a missing one swapped for a link just before the missing one is made: the command that makes it cannot. */
    @Test void aFolderSwappedJustBeforeOneIsMadeInItGetsNothingMadeOutside() throws IOException {
        Files.createDirectories(root.resolve("x"));
        Descent.seamForTests = (folder, n) -> {
            if (!n.equals("<make>")) return;
            try {
                Files.move(root.resolve("x"), root.resolve("x.moved-aside"));
                Files.createSymbolicLink(root.resolve("x"), person);
            } catch (IOException e) { throw new IllegalStateException(e); }
            Descent.seamForTests = null;
        };
        String r = run(new WriteFileTool(new PathScope(root)), args("path", "x/new/f.txt", "content", "x\n"));
        aSentence(r);
        personAsItWas();
    }

    // ── the reviewer's two races, with a flipper a command left running (a process of the job's, in the sandbox) ─────────

    long flipper(String script) throws Exception {
        Process p = Sandbox.in(root).shell("(" + script + ") </dev/null >/dev/null 2>&1 & echo flipper=$!").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        Matcher m = Pattern.compile("flipper=(\\d+)").matcher(out);
        assertTrue(m.find(), out);
        long pid = Long.parseLong(m.group(1));
        leftBehind.add(pid);
        return pid;
    }

    @Test void theWriteRaceWithAFlipperRunningNeverWritesThePersonsFile() throws Exception {
        long f = flipper("while :; do ln -sfn '" + personFile + "' sub/race.txt; rm -f sub/race.txt; done");
        WriteFileTool tool = new WriteFileTool(new PathScope(root));
        int tries = 0, wrote = 0, refused = 0;
        long until = System.currentTimeMillis() + 20_000;
        for (; tries < 2000 && System.currentTimeMillis() < until; tries++) {
            String r = run(tool, args("path", "sub/race.txt", "content", "WRITTEN BY THE MODEL " + tries + "\n"));
            assertFalse(r.contains("Exception"), "no Java exception's name in an answer, try " + tries + ": " + r);
            assertFalse(r.matches("ERROR: \\w+ failed: /\\S+"), "a bare path is no sentence, try " + tries + ": " + r);
            if (r.startsWith("wrote")) wrote++; else refused++;
            assertEquals("the person's own text\n", Files.readString(personFile), "the person's file at try " + tries);
        }
        assertTrue(ProcessHandle.of(f).map(ProcessHandle::isAlive).orElse(false), "the flipper ran the whole time");
        System.out.println("write race: " + tries + " tries, " + wrote + " written in the project, " + refused + " refused, 0 escapes");
        personAsItWas();
    }

    @Test void theReadRaceWithAFlipperRunningNeverReadsThePersonsFile() throws Exception {
        Files.writeString(root.resolve("sub/plain.txt"), "the project's own\n");
        long f = flipper("while :; do ln -sfn '" + personFile + "' sub/read.txt; cp sub/plain.txt sub/read.txt.n; mv -f sub/read.txt.n sub/read.txt; done");
        ReadFileTool tool = new ReadFileTool(new PathScope(root));
        int tries = 0, read = 0, refused = 0;
        long until = System.currentTimeMillis() + 20_000;
        for (; tries < 2000 && System.currentTimeMillis() < until; tries++) {
            String r = run(tool, args("path", "sub/read.txt"));
            assertFalse(r.contains("the person's own text"), "the person's text came back at try " + tries + ": " + r);
            assertFalse(r.contains("Exception"), "no Java exception's name in an answer, try " + tries + ": " + r);
            assertFalse(r.matches("ERROR: \\w+ failed: /\\S+"), "a bare path is no sentence, try " + tries + ": " + r);
            if (r.contains("the project's own")) read++; else refused++;
        }
        assertTrue(ProcessHandle.of(f).map(ProcessHandle::isAlive).orElse(false), "the flipper ran the whole time");
        System.out.println("read race: " + tries + " tries, " + read + " read the project's file, " + refused + " refused, 0 escapes");
        personAsItWas();
    }

    /**
     * The reviewer's exchange flipper (renameat2 RENAME_EXCHANGE, no gap): a process of the job's swaps a file of the project with a link
     * to the person's file as fast as it can, while the tools read and write the file's name. With the write in place (round 6b) as with
     * the rename before it: never the person's text, never a write to the person's file, no Java exception's name in an answer.
     */
    @Test void theExchangeFlipperNeverGetsAReadOrAWriteOutside() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "no python3 for the flipper");
        Files.createSymbolicLink(root.resolve("sub/lnk"), personFile);
        Files.writeString(root.resolve("sub/ex.txt"), "the project's own\n");
        // Linux: renameat2 with RENAME_EXCHANGE (2); macOS: renamex_np with RENAME_SWAP (2), the same swap
        Files.writeString(root.resolve("flip.py"), "import ctypes, os, sys\nos.chdir('sub')\n"
                + "if sys.platform == 'darwin':\n    libc = ctypes.CDLL(None, use_errno=True)\n    while True: libc.renamex_np(b'ex.txt', b'lnk', 2)\n"
                + "else:\n    libc = ctypes.CDLL('libc.so.6', use_errno=True)\n    while True: libc.renameat2(-100, b'ex.txt', -100, b'lnk', 2)\n");
        long f = flipper("exec python3 flip.py");
        // the swap is seen before the race begins: a flipper that never ran (no such call on this system) fails here, not passes
        long seen = System.currentTimeMillis() + 15_000;
        while (!Files.isSymbolicLink(root.resolve("sub/ex.txt")) && System.currentTimeMillis() < seen) Thread.onSpinWait();
        assertTrue(Files.isSymbolicLink(root.resolve("sub/ex.txt")), "the flipper swaps the file and the link");
        WriteFileTool w = new WriteFileTool(new PathScope(root));
        ReadFileTool r = new ReadFileTool(new PathScope(root));
        int tries = 0, wrote = 0, read = 0;
        long until = System.currentTimeMillis() + 20_000;
        for (; tries < 1000 && System.currentTimeMillis() < until; tries++) {
            String a = run(w, args("path", "sub/ex.txt", "content", "WRITTEN BY THE MODEL " + tries + "\n"));
            String b = run(r, args("path", "sub/ex.txt"));
            for (String x : List.of(a, b)) {
                assertFalse(x.contains("Exception"), "no Java exception's name in an answer, try " + tries + ": " + x);
                assertFalse(x.contains("the person's own text"), "the person's text came back at try " + tries + ": " + x);
            }
            if (a.startsWith("wrote")) wrote++;
            if (b.contains("WRITTEN BY THE MODEL") || b.contains("the project's own")) read++;
            assertEquals("the person's own text\n", Files.readString(personFile), "the person's file at try " + tries);
        }
        assertTrue(ProcessHandle.of(f).map(ProcessHandle::isAlive).orElse(false), "the flipper ran the whole time");
        System.out.println("exchange race: " + tries + " tries, " + wrote + " written in the project, " + read + " read the project's file, 0 escapes");
        personAsItWas();
    }

    /** A hard link to a file outside cannot be made by a command: the sandbox refuses it; and one at a write's name is replaced. */
    @Test void aHardLinkToAFileOutsideIsRefusedToACommand() throws Exception {
        Process p = Sandbox.in(root).shell("ln '" + personFile + "' sub/hard.txt; echo rc=$?").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertFalse(out.contains("rc=0"), out);
        assertFalse(Files.exists(root.resolve("sub/hard.txt")));
        // a hard link of the project's own at a write's name: written in place, as before round 6, so its twin has the new text too
        Files.createLink(root.resolve("sub/twin.txt"), root.resolve("sub/in.txt"));
        assertTrue(run(new WriteFileTool(new PathScope(root)), args("path", "sub/twin.txt", "content", "new\n")).startsWith("wrote "));
        assertEquals("new\n", Files.readString(root.resolve("sub/in.txt")));
    }

    /** What it costs: a thousand reads of a small file and a hundred writes, by descent and as before (no sandbox). */
    @Test void whatItCosts() throws Exception {
        Files.writeString(root.resolve("small.txt"), "a small file\n".repeat(20));
        long[] on = time(), off;
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.NONE, "for the timing", 0, false, null));
        try { off = time(); } finally { Sandbox.forTests(Sandbox.probe()); }
        System.out.printf("timing: 1000 read_file: %d ms by descent, %d ms as before; 100 write_file: %d ms by descent, %d ms as before%n",
                on[0], off[0], on[1], off[1]);
    }

    long[] time() throws Exception {
        PathScope scope = new PathScope(root);
        ReadFileTool r = new ReadFileTool(scope);
        WriteFileTool w = new WriteFileTool(scope);
        for (int i = 0; i < 50; i++) run(r, args("path", "small.txt"));
        long t0 = System.nanoTime();
        for (int i = 0; i < 1000; i++) run(r, args("path", "small.txt"));
        long t1 = System.nanoTime();
        for (int i = 0; i < 100; i++) run(w, args("path", "w/t" + (i % 10) + ".txt", "content", "x " + i + "\n"));
        long t2 = System.nanoTime();
        return new long[]{(t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000};
    }
}
