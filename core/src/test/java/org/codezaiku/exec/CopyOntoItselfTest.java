package org.codezaiku.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.Config;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 6d, 5: copy_from onto a file's hard-link twin (one file, two names) emptied both, because the destination was opened to be
 * cut before the source was read. Now the copy writes nothing and says so, by descent and where acts go by the path; the file keeps
 * its 27 bytes as on a281aebb, whose answer is pinned ({@code /pins/copy-twin-a281aebb.json}: it said it copied, and the file was
 * kept). A copy onto the same name, spelt another way, answers as it did.
 */
class CopyOntoItselfTest {

    @TempDir Path tmp;
    String realHome;
    Path root;
    static final String TEXT = "twenty-seven bytes of text\n";

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        root = Files.createDirectories(tmp.resolve("proj"));
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String copy(String path, String from) throws Exception {
        return new WriteFileTool(new PathScope(root)).execute(new ObjectMapper().createObjectNode().put("path", path).put("copy_from", from));
    }

    void twins() throws IOException {
        Files.deleteIfExists(root.resolve("twin.txt"));
        Files.deleteIfExists(root.resolve("a.txt"));
        Files.writeString(root.resolve("a.txt"), TEXT);
        Files.createLink(root.resolve("twin.txt"), root.resolve("a.txt"));
    }

    void check() throws Exception {
        JsonNode pin;
        try (InputStream in = getClass().getResourceAsStream("/pins/copy-twin-a281aebb.json")) { pin = new ObjectMapper().readTree(in); }
        assertEquals("copied a.txt to twin.txt (27 bytes)", pin.path("twin").path("answer").asText(), "a281aebb said it copied");
        assertEquals(27, pin.path("twin").path("bytes").asInt(), "and the file was kept");
        twins();
        assertEquals("ERROR: copy_from and path are two names of the same file (a hard link), which already holds that text: nothing was copied, "
                + "and the file is as it was.", copy("twin.txt", "a.txt"));
        assertEquals(TEXT, Files.readString(root.resolve("a.txt")), "both names keep the 27 bytes");
        assertEquals(TEXT, Files.readString(root.resolve("twin.txt")));
        assertEquals(pin.path("self").path("answer").asText(), copy("./a.txt", "a.txt"), "the same name spelt another way: as on a281aebb");
        assertEquals(TEXT, Files.readString(root.resolve("a.txt")));
        // an ordinary copy still copies
        assertEquals("copied a.txt to b.txt (27 bytes)", copy("b.txt", "a.txt"));
    }

    @Test void byDescent() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        Sandbox.loginForTests(login);
        assumeTrue(Descent.on(), "skipped: this platform holds no folder open");
        RulePaths.of(root);
        check();
        // the loop's own copy within the project, onto a twin: refused as the same file, nothing written
        twins();
        Descent.SameFile e = assertThrows(Descent.SameFile.class, () -> Descent.copyIn(root, root.resolve("a.txt"), root.resolve("twin.txt"), true));
        assertEquals(root.resolve("a.txt") + " and " + root.resolve("twin.txt") + " are one file: nothing was copied, and it is as it was", e.getMessage());
        assertEquals(TEXT, Files.readString(root.resolve("twin.txt")));
    }

    @Test void whereActsGoByThePath() throws Exception {
        Sandbox.forTests(null);   // the tests' setting: no sandbox, so no descent
        assumeTrue(!Descent.on());
        check();
    }
}
