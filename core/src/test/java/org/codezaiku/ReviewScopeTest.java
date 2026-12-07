package org.codezaiku;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A review's scope never reaches git as an option: the plain command line refuses a scope that begins with '-' before anything runs, and
 * the git command puts its end-of-options mark before the ref.
 */
class ReviewScopeTest {

    @TempDir Path tmp;

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.test"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        return out;
    }

    @Test
    void thePlainCommandLineRefusesAScopeThatBeginsWithADash() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "a POSIX path for the file git would write");
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("a.py"), "x = 1\n");
        git(proj, "init", "-q", "-b", "main");
        git(proj, "add", "-A");
        git(proj, "commit", "-q", "-m", "start");
        Path written = tmp.resolve("written-by-git.txt");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path log = tmp.resolve("review.log");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.home=" + home,
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-cp", System.getProperty("java.class.path"),
                "org.codezaiku.FamiliarMain", "review", proj.toString(), "--output=" + written, "http://127.0.0.1:9")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        String out;
        try {
            p.getOutputStream().close();
            boolean ended = p.waitFor(60, TimeUnit.SECONDS);
            out = Files.readString(log);
            assertTrue(ended, "refused at once, before any model call: " + out);
        } finally {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        assertEquals(2, p.exitValue(), out);
        assertTrue(out.contains("codezaiku review: --output=" + written + " is not a scope"), out);
        assertFalse(Files.exists(written), "git wrote nothing");
    }

    @Test
    void theGitDiffOfAScopeEndsGitsOptionsBeforeTheRef() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("a.py"), "x = 1\n");
        git(proj, "init", "-q", "-b", "main");
        git(proj, "add", "-A");
        git(proj, "commit", "-q", "-m", "start");
        Files.writeString(proj.resolve("a.py"), "x = 2\n");
        git(proj, "commit", "-q", "-am", "two");
        String diff = FamiliarMain.gitDiff(proj, "HEAD~1..HEAD");
        assertTrue(diff.contains("-x = 1\n+x = 2"), "a range before the end of the revisions is read as a range: " + diff);
        FamiliarMain.DiffUnreadable never = assertThrows(FamiliarMain.DiffUnreadable.class, () -> FamiliarMain.gitDiff(proj, "--output=" + tmp.resolve("w.txt")));
        assertTrue(never.getMessage().contains("begins with '-'"), never.getMessage());
        assertFalse(Files.exists(tmp.resolve("w.txt")));
    }

    /** A diff git cannot make is said as failing, in git's words, never read as a change with nothing in it; a patch that cannot be read too. */
    @Test
    void aDiffThatCannotBeMadeIsSaidAsFailing() throws Exception {
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("a.py"), "x = 1\n");
        git(proj, "init", "-q", "-b", "main");
        git(proj, "add", "-A");
        git(proj, "commit", "-q", "-m", "start");
        FamiliarMain.DiffUnreadable e = assertThrows(FamiliarMain.DiffUnreadable.class, () -> FamiliarMain.gitDiff(proj, "no-such-ref..HEAD"));
        assertTrue(e.getMessage().startsWith("git could not make the diff of no-such-ref..HEAD (exit 128: "), e.getMessage());
        assertTrue(e.getMessage().endsWith("so nothing was reviewed"), e.getMessage());
        // a path is no revision: after the end of the revisions git reads the scope as one or fails, never as a path to diff
        assertThrows(FamiliarMain.DiffUnreadable.class, () -> FamiliarMain.gitDiff(proj, "a.py"));
        FamiliarMain.DiffUnreadable p = assertThrows(FamiliarMain.DiffUnreadable.class, () -> FamiliarMain.gitDiff(proj, "@" + tmp.resolve("no-such.diff")));
        assertTrue(p.getMessage().startsWith("the patch " + tmp.resolve("no-such.diff") + " could not be read"), p.getMessage());
        assertEquals("", FamiliarMain.gitDiff(proj, "HEAD..HEAD"), "a change with nothing in it is still that");
    }
}
