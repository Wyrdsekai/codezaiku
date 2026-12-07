package org.codezaiku.exec;

import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 7, F3, under this machine's sandbox: the store of the Pythons uv installs for jobs ({@link UvPython#store}) is read and run from
 * by a job's command, and never written by one. A stand-in "python" there (a script of the test's own) stands for an interpreter.
 */
class UvStoreTest {

    @TempDir Path tmp;
    String realHome;
    Path project;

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
        project = Files.createDirectories(tmp.resolve("proj"));
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    @Test void aJobsCommandRunsAPythonOfTheStoreAndCannotWriteIt() throws Exception {
        Path bin = Files.createDirectories(UvPython.store().resolve("cpython-3.12.12-linux-x86_64-gnu/bin"));
        Path py = Files.writeString(bin.resolve("python3.12"), "#!/bin/sh\necho \"the store's python ran: $*\"\n");
        Files.setPosixFilePermissions(py, PosixFilePermissions.fromString("rwxr-xr-x"));
        RulePaths.of(project);
        Process p = Sandbox.in(project).shell("'" + py + "' -V; ls '" + UvPython.store() + "'; touch '" + bin.resolve("planted") + "'; echo rc=$?; "
                + "printf x > '" + py + "'; echo rc=$?").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertTrue(out.contains("the store's python ran: -V"), "read and run: " + out);
        assertTrue(out.contains("cpython-3.12.12-linux-x86_64-gnu"), "listed: " + out);
        assertFalse(out.contains("rc=0"), "never written: " + out);
        assertFalse(Files.exists(bin.resolve("planted")));
        assertTrue(Files.readString(py).startsWith("#!/bin/sh"), "the interpreter as it was");
    }
}
