package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The model's file tools as they answered before their reads and writes went by descent (round 6), pinned under this machine's real
 * sandbox: an ordinary read, a write into a new folder, an edit, a search; a link of the project's own to a place inside it, read and
 * written through; a link to a place outside, refused. The answers are byte for byte those of a281aebb (the project's path written as
 * {@code <root>}).
 */
class FileToolsPinTest {

    @TempDir Path tmp;
    String realHome;
    Path root, outside;
    static final ObjectMapper J = new ObjectMapper();

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        root = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(root.resolve("a.txt"), "one\ntwo\nthree\n");
        Files.createDirectories(root.resolve("shared/docs"));
        Files.writeString(root.resolve("shared/docs/guide.md"), "# guide\nread me\n");
        Files.createSymbolicLink(root.resolve("docs"), Path.of("shared/docs"));
        outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "the person's own text\n");
        Files.createSymbolicLink(root.resolve("out"), outside);
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static ObjectNode args(String... kv) {
        ObjectNode o = J.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) o.put(kv[i], kv[i + 1]);
        return o;
    }

    String run(Tool t, ObjectNode a) {
        String out;
        try { out = t.execute(a); } catch (Exception e) { out = "ERROR: " + t.name() + " failed: " + e.getMessage(); }
        return out.replace(root.toString(), "<root>").replace(outside.toString(), "<outside>");
    }

    @Test void anOrdinaryJobsFileToolsAnswerAsBefore() throws Exception {
        PathScope scope = new PathScope(root);
        pin("READ_A", READ_A, run(new ReadFileTool(scope), args("path", "a.txt")));
        pin("WRITE_NEW", WRITE_NEW, run(new WriteFileTool(scope), args("path", "new/sub/b.txt", "content", "made\n")));
        assertEquals("made\n", Files.readString(root.resolve("new/sub/b.txt")));
        pin("EDIT_A", EDIT_A, run(new EditFileTool(scope), args("path", "a.txt", "old_string", "two", "new_string", "TWO")));
        assertEquals("one\nTWO\nthree\n", Files.readString(root.resolve("a.txt")));
        pin("COPY_A", COPY_A, run(new WriteFileTool(scope), args("path", "copies/a2.txt", "copy_from", "a.txt")));
        assertEquals("one\nTWO\nthree\n", Files.readString(root.resolve("copies/a2.txt")));
        // the lines in the order grep -r lists the folder, which is the file system's: each system's pinned exactly as 0.3.21 answers it
        // there, copies/a2.txt first on Linux (a281aebb's capture) and a.txt first on a Mac (0.3.21's, captured there in round 8)
        pin("SEARCH", MAC ? SEARCH_MAC : SEARCH, run(new SearchCodeTool(scope), args("pattern", "TWO")));
    }

    @Test void aLinkOfTheProjectsOwnToAPlaceInsideIsReadAndWrittenThrough() throws Exception {
        PathScope scope = new PathScope(root);
        pin("READ_GUIDE", READ_GUIDE, run(new ReadFileTool(scope), args("path", "docs/guide.md")));
        pin("WRITE_THROUGH", WRITE_THROUGH, run(new WriteFileTool(scope), args("path", "docs/new.md", "content", "new\n")));
        assertEquals("new\n", Files.readString(root.resolve("shared/docs/new.md")));
        pin("EDIT_THROUGH", EDIT_THROUGH, run(new EditFileTool(scope), args("path", "docs/guide.md", "old_string", "read me", "new_string", "read me twice")));
        assertEquals("# guide\nread me twice\n", Files.readString(root.resolve("shared/docs/guide.md")));
    }

    @Test void aLinkToAPlaceOutsideIsRefused() throws Exception {
        PathScope scope = new PathScope(root);
        pin("READ_OUT", READ_OUT, run(new ReadFileTool(scope), args("path", "out/secret.txt")));
        pin("WRITE_OUT", WRITE_OUT, run(new WriteFileTool(scope), args("path", "out/x.txt", "content", "x\n")));
        pin("EDIT_OUT", EDIT_OUT, run(new EditFileTool(scope), args("path", "out/secret.txt", "old_string", "own", "new_string", "OWN")));
        assertEquals("the person's own text\n", Files.readString(outside.resolve("secret.txt")));
        assertFalse(Files.exists(outside.resolve("x.txt")));
        assertEquals(List.of("secret.txt"), Files.list(outside).map(p -> p.getFileName().toString()).toList());
    }

    /**
     * The answers and what is left on the disk, as a281aebb gave them (captured on that tree first, by {@link FileToolsPinCapture}
     * compiled against its classes; kept in {@code pins/file-tools-a281aebb-umask*.json}): modes of a new, a written and an edited file
     * under umask 002 and 077, a read-only file, a file in a read-only folder, names of 240 bytes and of 81 Japanese characters, a link
     * of the project's own whose target is missing, a hard-link twin, CRLF, no final newline, a BOM, text that is not UTF-8, an empty
     * file. Each umask in a program of its own, ended by its id.
     */
    @Test void everyPinOfA281aebbHoldsUnderUmask002And077() throws Exception {
        for (String umask : List.of("002", "077")) {
            Path dir = Files.createDirectories(tmp.resolve("capture-" + umask)), out = tmp.resolve("capture-" + umask + ".json");
            List<String> cmd = new ArrayList<>(List.of("sh", "-c", "umask " + umask + "; exec \"$0\" \"$@\"",
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.home=" + dir.resolve("home"),
                    "-cp", System.getProperty("java.class.path"), FileToolsPinCapture.class.getName(), dir.toString(), out.toString()));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try {
                String said = ChildOutput.all(p, 120_000);
                assertTrue(p.waitFor(120, TimeUnit.SECONDS), said);
                assertEquals(0, p.exitValue(), said);
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
            JsonNode was;
            try (var in = FileToolsPinTest.class.getResourceAsStream("/pins/file-tools-a281aebb-umask" + umask + ".json")) { was = J.readTree(in); }
            JsonNode now = J.readTree(out.toFile());
            for (var it = was.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                assertEquals(was.get(k), now.get(k), "umask " + umask + ", " + k);
            }
            assertEquals(was.size(), now.size(), "the same pins");
        }
    }

    /** Pinned: the answer of a281aebb; with CZ_PIN_CAPTURE set (once, on that tree), the answer is written down instead. */
    static void pin(String name, String expected, String actual) throws IOException {
        String capture = System.getenv("CZ_PIN_CAPTURE");
        if (capture != null && !capture.isBlank()) {
            Path f = Path.of(capture);
            ObjectNode o = Files.exists(f) ? (ObjectNode) J.readTree(f.toFile()) : J.createObjectNode();
            o.put(name, actual);
            Files.writeString(f, J.writerWithDefaultPrettyPrinter().writeValueAsString(o));
            return;
        }
        assertEquals(expected, actual, name);
    }

    // ── the answers of a281aebb, captured on that tree before round 6 changed a tool ──────────────────────────────────
    static final String READ_A = "one\ntwo\nthree";
    static final String WRITE_NEW = "wrote 5 chars to new/sub/b.txt; the file now holds exactly what you sent";
    static final String EDIT_A = "edited a.txt; the file now holds exactly what you sent";
    static final String COPY_A = "copied a.txt to copies/a2.txt (14 bytes)";
    static final String SEARCH = "copies/a2.txt:2:TWO\na.txt:2:TWO";
    /** 0.3.21's answer on a Mac (macOS 26.5, APFS), captured there in round 8: the same lines, in the order that file system lists them. */
    static final String SEARCH_MAC = "a.txt:2:TWO\ncopies/a2.txt:2:TWO";
    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    static final String READ_GUIDE = "# guide\nread me";
    static final String WRITE_THROUGH = "wrote 4 chars to shared/docs/new.md (NOTE: redirected from 'docs/new.md' — write at the project root, do NOT nest under output/ or a project-name folder; the build target is the root); the file now holds exactly what you sent";
    static final String EDIT_THROUGH = "edited docs/guide.md; the file now holds exactly what you sent";
    static final String READ_OUT = "ERROR: read_file failed: 'out/secret.txt' resolves to <outside>/secret.txt, which is OUTSIDE the project root <root> — a symlink or parent reference leaves the project. Write to a path relative to the project root instead (e.g. 'app/main.py').";
    static final String WRITE_OUT = "ERROR: write_file failed: 'out/x.txt' resolves to <outside>/x.txt, which is OUTSIDE the project root <root> — a symlink or parent reference leaves the project. Write to a path relative to the project root instead (e.g. 'app/main.py').";
    static final String EDIT_OUT = "ERROR: edit_file failed: 'out/secret.txt' resolves to <outside>/secret.txt, which is OUTSIDE the project root <root> — a symlink or parent reference leaves the project. Write to a path relative to the project root instead (e.g. 'app/main.py').";
}
