package org.codezaiku.tools;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The syntax check after a write of a Python file leaves nothing in the project. It ran {@code python3 -m py_compile}, which writes the
 * compiled file into {@code __pycache__/} beside the source, so every run that wrote a .py file left a folder in the workspace.
 */
class SyntaxCheckTest {

    static boolean python() {
        try { Process p = new ProcessBuilder("python3", "-c", "pass").start(); return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0; }
        catch (Exception e) { return false; }
    }

    static long entries(Path dir) throws Exception { try (Stream<Path> s = Files.walk(dir)) { return s.count(); } }

    @Test void aCleanFileAndABrokenOneLeaveNothingBehindAndTheErrorIsSaid(@TempDir Path project) throws Exception {
        Assumptions.assumeTrue(python(), "python3 is not on this machine");
        Files.writeString(project.resolve("good.py"), "def add(a, b):\n    return a + b\n");
        Files.writeString(project.resolve("bad.py"), "def add(a, b:\n    return a + b\n");
        PathScope scope = new PathScope(project);
        long before = entries(project);
        assertEquals("", SyntaxCheck.check(scope, "good.py"));
        String said = SyntaxCheck.check(scope, "bad.py");
        assertTrue(said.contains("SYNTAX ERROR") && said.contains("bad.py") && said.contains("SyntaxError"), said);
        // the line python names: 1 from 3.10 on ("'(' was never closed"), 2 before (the stock python3 of macOS's command-line tools is 3.9)
        assertTrue(said.contains("line 1") || said.contains("line 2"), said);
        assertTrue(!Files.exists(project.resolve("__pycache__")), "no __pycache__ in the project");
        assertEquals(before, entries(project), "nothing new in the project");
    }
}
