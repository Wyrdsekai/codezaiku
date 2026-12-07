package org.codezaiku.loop;

import org.codezaiku.Config;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 6d, 6: a keep-best snapshot that is not whole is not kept (and the one before it is as it was); a restore never removes or
 * cuts a file the snapshot does not hold whole: it is whole, or nothing is put back. By descent under this machine's sandbox, and
 * where acts go by the path. A file that cannot be read is made by taking its read permission away (a scratch file of the test's).
 */
class ArtifactCopiesTest {

    @TempDir Path tmp;
    String realHome;
    Path root, art, snap;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        root = Files.createDirectories(tmp.resolve("proj"));
        art = Files.createDirectories(root.resolve("output/adapter"));
        snap = root.resolve(".cp-best-artifact");
    }

    @AfterEach void after() throws IOException {
        try (Stream<Path> w = Files.walk(tmp)) { for (Path p : w.toList()) if (!Files.isSymbolicLink(p)) p.toFile().setReadable(true); }
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    void sandboxOn() {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        Sandbox.loginForTests(login);
        assumeTrue(Descent.on(), "skipped: this platform holds no folder open");
        RulePaths.of(root);
    }

    static Map<String, String> files(Path dir) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.exists(dir)) return out;
        try (Stream<Path> w = Files.walk(dir)) {
            for (Path p : w.sorted().toList()) if (Files.isRegularFile(p)) out.put(dir.relativize(p).toString(), Files.readString(p));
        }
        return out;
    }

    static void unreadable(Path f) throws IOException { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("-w-------")); }

    void scenario() throws Exception {
        Files.writeString(art.resolve("adapter_config.json"), "{\"r\": 8}\n");
        Files.writeString(art.resolve("adapter_model.safetensors"), "WEIGHTS-ONE\n");
        // a whole snapshot is kept
        assertNull(ArtifactCopies.snapshot(root, art, snap));
        Map<String, String> best = files(snap);
        assertEquals(Map.of("adapter_config.json", "{\"r\": 8}\n", "adapter_model.safetensors", "WEIGHTS-ONE\n"), best);
        // the next one is not whole (its weights cannot be read): not kept, the one before as it was, nothing left of it
        Files.writeString(art.resolve("adapter_model.safetensors"), "WEIGHTS-TWO\n");
        Files.writeString(art.resolve("adapter_config.json"), "{\"r\": 16}\n");
        unreadable(art.resolve("adapter_model.safetensors"));
        String said = ArtifactCopies.snapshot(root, art, snap);
        assertTrue(said != null && said.startsWith("1 file(s) could not be copied (adapter_model.safetensors ("), said);
        assertEquals(best, files(snap), "the best snapshot as it was: not half of the new one");
        assertFalse(Files.exists(root.resolve(".cp-best-artifact.new")), "the stage taken away");
        art.resolve("adapter_model.safetensors").toFile().setReadable(true);
        // the artifact thrashed: a restore whole puts the snapshot back and takes away what it does not hold
        Files.writeString(art.resolve("extra.bin"), "THRASH\n");
        assertNull(ArtifactCopies.restore(root, snap, art));
        assertEquals(best, files(art));
        // a restore that cannot be whole (a file of the snapshot unreadable) puts nothing back and removes nothing
        Files.writeString(art.resolve("adapter_model.safetensors"), "WEIGHTS-THREE\n");
        Files.writeString(art.resolve("extra.bin"), "THRASH AGAIN\n");
        Map<String, String> before = files(art);
        unreadable(snap.resolve("adapter_model.safetensors"));
        String r = ArtifactCopies.restore(root, snap, art);
        assertTrue(r != null && r.startsWith("1 file(s) of its snapshot could not be copied (adapter_model.safetensors (") && r.endsWith(
                "so nothing was put back and output/adapter is as it was"), r);
        assertEquals(before, files(art), "every file of the artifact as it was, the one the snapshot could not give included: none cut, none taken away");
        try (Stream<Path> w = Files.list(art)) { assertTrue(w.noneMatch(p -> p.getFileName().toString().contains(".cz-restore-")), "no copy left beside a file"); }
    }

    @Test void byDescent() throws Exception {
        sandboxOn();
        scenario();
    }

    @Test void whereActsGoByThePath() throws Exception {
        Sandbox.forTests(null);
        assumeTrue(!Descent.on());
        scenario();
    }
}
