package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadFileTool;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 6c, 3: a copy goes from a held file to a held file as a stream, with no size limit of its own; nothing is cut short without a
 * word. A sparse file past 2 GB (it costs no disk) copied by copy_from, by the loop's snapshot and back, whole and still sparse; and
 * read for the model, refused with its size.
 */
class DescentCopyTest {

    @TempDir Path tmp;
    String realHome;
    Path root, big;
    static final ObjectMapper J = new ObjectMapper();
    static final long SIZE = 3L * 1024 * 1024 * 1024 + 4;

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
        Sandbox.loginForTests(login);
        assumeTrue(Descent.on(), "skipped: this platform holds no folder open");
        root = Files.createDirectories(tmp.resolve("proj"));
        big = root.resolve("big.bin");
        try (RandomAccessFile f = new RandomAccessFile(big.toFile(), "rw")) {   // sparse: 3 GB of holes and "END\n"
            f.seek(SIZE - 4);
            f.write("END\n".getBytes(StandardCharsets.UTF_8));
        }
        RulePaths.of(root);
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static String run(Tool t, String... kv) {
        ObjectNode a = J.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) a.put(kv[i], kv[i + 1]);
        try { return t.execute(a); } catch (Exception e) { return "ERROR: " + t.name() + " failed: " + e.getMessage(); }
    }

    /** The file's size, its last four bytes, and the disk it takes (in 512-byte blocks, from stat). */
    static void whole(Path p) throws Exception {
        assertEquals(SIZE, Files.size(p), "the copy is whole: " + p);
        try (SeekableByteChannel c = Files.newByteChannel(p, StandardOpenOption.READ)) {
            c.position(SIZE - 4);
            ByteBuffer b = ByteBuffer.allocate(4);
            c.read(b);
            assertEquals("END\n", new String(b.array(), StandardCharsets.UTF_8), "its last bytes are the file's own");
        }
        // the blocks it takes: GNU stat's -c on Linux, BSD stat's -f on macOS (each the other's unknown option)
        boolean bsd = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        Process s = new ProcessBuilder("stat", bsd ? "-f" : "-c", "%b", p.toString()).redirectErrorStream(true).start();
        String blocks = ChildOutput.all(s, 60_000).strip();
        assertTrue(s.waitFor(10, TimeUnit.SECONDS));
        assertTrue(Long.parseLong(blocks) < 64L * 1024, "still sparse: " + blocks + " blocks of 512 bytes");
    }

    @Test void copyFromCopiesAFilePast2GbWholeAndSparse() throws Exception {
        long t0 = System.currentTimeMillis();
        String a = run(new WriteFileTool(new PathScope(root)), "path", "copy.bin", "copy_from", "big.bin");
        assertTrue(a.startsWith("copied") || a.startsWith("wrote"), a);
        whole(root.resolve("copy.bin"));
        System.out.println("copy: a 3 GB sparse file by copy_from in " + (System.currentTimeMillis() - t0) + " ms: " + a);
    }

    @Test void theLoopsSnapshotAndItsRestoreCopyItWholeAndSparse() throws Exception {
        Path own = Files.createDirectories(tmp.resolve("own")).resolve("big.bin");
        Descent.copyOut(root, big, own, true);
        whole(own);
        Files.delete(big);
        Descent.copyBack(own, root, big, true);
        whole(big);
    }

    @Test void aReadForTheModelOfAFilePastWhatAReadTakesIsRefusedWithItsSize() {
        String a = run(new ReadFileTool(new PathScope(root)), "path", "big.bin");
        assertTrue(a.contains("big.bin is " + SIZE + " bytes, more than one read can take (" + Descent.LARGEST + "): it was not read. Read a part "
                + "of it with a command (head, tail, sed -n)"), a);
        Descent.Refused r = assertThrows(Descent.Refused.class, () -> Descent.read(SandboxRules.real(root), SandboxRules.real(big)));
        assertTrue(r.getMessage().contains("more than one read can take"), r.getMessage());
    }

    @Test void aCopyOfAFileThatGrowsIsRefusedNotCut() throws Exception {
        Path small = Files.writeString(root.resolve("small.txt"), "one\n");
        Map<String, Integer> seen = new LinkedHashMap<>();
        Descent.seamForTests = (folder, n) -> {   // the source grows after its look, before its open
            if (!n.equals("small.txt") || seen.merge(n, 1, Integer::sum) != 2) return;
            try { Files.writeString(folder.resolve(n), "two\n", StandardOpenOption.APPEND); } catch (IOException e) { throw new IllegalStateException(e); }
        };
        try {
            Descent.Refused r = assertThrows(Descent.Refused.class, () -> Descent.copyIn(root, small, root.resolve("small-copy.txt"), false));
            assertTrue(r.getMessage().contains("grew while it was copied, past the 4 bytes it held when it was looked at: the copy was not finished"), r.getMessage());
        } finally {
            Descent.seamForTests = null;
        }
    }
}
