package org.codezaiku.tools;

import org.codezaiku.Config;
import org.codezaiku.exec.Without;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The programs a job is without are first on the PATH the command actually runs with: inside the command's line, after the project
 * environment's prelude, so a login shell's profile (which runs before the line, and may put its own folders in front) cannot pass over
 * them. Run here through the login-shell form an unsandboxed command takes ({@code bash -lc}), with a profile that puts a real pip first.
 */
class ShellWithoutLineTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() { realHome = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("cz-home").toString()); Config.invalidate(); }
    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    static String bashLogin(Path home, String line) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-lc", line).redirectErrorStream(true);
        pb.environment().put("HOME", home.toString());
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    @Test void aLoginProfileThatPutsItsOwnPipFirstDoesNotPassOverTheStandIn() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "bash and a login profile");
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path home = Files.createDirectories(tmp.resolve("login-home"));
        Path realBin = Files.createDirectories(tmp.resolve("real-bin"));
        Path pip = Files.writeString(realBin.resolve("pip"), "#!/bin/sh\necho REAL PIP\n");
        assertTrue(pip.toFile().setExecutable(true));
        Files.writeString(home.resolve(".bash_profile"), "export PATH='" + realBin + "':\"$PATH\"\n");
        Without.begin(project, List.of("pip"));
        try {
            assertTrue(bashLogin(home, "pip").contains("REAL PIP"), "the profile does put its own pip first");
            String out = bashLogin(home, ShellTool.commandLine(project, "pip --version; echo rc=$?"));
            assertTrue(out.contains("pip: not available in this job") && out.contains("rc=127"), out);
            assertFalse(out.contains("REAL PIP"), out);
            assertTrue(Without.calls(project).containsKey("pip"), "the call is counted");
        } finally {
            Without.end(project);
        }
        assertFalse(ShellTool.commandLine(project, "pip").contains("without"), "a job without nothing: the line as before");
    }
}
