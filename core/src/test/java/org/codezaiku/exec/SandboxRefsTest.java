package org.codezaiku.exec;

import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A job that commits nothing, in a linked worktree, where commands are sandboxed: its commands may write the worktree's own folder in
 * the repository and its objects, and only read the rest of the shared .git, so no branch, tag or stash can move. A job without the
 * option is sandboxed as before: the rules are pinned both ways. Where this machine has a sandbox, a real {@code git commit} is tried.
 */
class SandboxRefsTest {

    @TempDir Path home;
    @TempDir Path tmp;
    String realHome;

    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
        return out;
    }

    /** A repository with one commit on main, and a linked worktree of it on branch work: the worktree. */
    Path worktree() throws Exception {
        Path main = Files.createDirectories(tmp.resolve("main"));
        git(main, "init", "-q", "-b", "main");
        git(main, "config", "user.name", "t");
        git(main, "config", "user.email", "t@example.test");
        Files.writeString(main.resolve("a.txt"), "a\n");
        git(main, "add", "-A");
        git(main, "commit", "-q", "-m", "start");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        return tmp.resolve("wt");
    }

    SandboxRules rules(Path project) throws Exception {
        return SandboxRules.of(project, Sandbox.folders(project), Map.of("PATH", "/usr/bin"), List.of(), List.of(), List.of(home), false, false);
    }

    @Test void theRulesWithAndWithoutTheOption() throws Exception {
        Path wt = worktree();
        Path common = SandboxRules.real(tmp.resolve("main/.git")), own = common.resolve("worktrees/wt");
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.LANDLOCK, null, 8, true, "/usr/bin/python3"));

        SandboxRules today = rules(wt);
        assertTrue(today.writes(common.resolve("refs/heads/work")) && today.writes(common.resolve("packed-refs")) && today.writes(common.resolve("HEAD")),
                "without the option, as before: the shared .git is writable: " + today.readWrite());

        assertEquals("the repository's branches, tags and stash were closed to the job's commands (a linked worktree, the Landlock sandbox)",
                Sandbox.closeRefs(wt));
        try {
            SandboxRules closed = rules(wt);
            for (String p : List.of("refs/heads/work", "refs/heads/new.lock", "refs/tags/v1", "refs/stash", "packed-refs", "HEAD", "config", "logs/refs/heads/work"))
                assertFalse(closed.writes(common.resolve(p)), p + ": " + closed.readWrite());
            for (String p : List.of("refs/heads/work", "packed-refs", "config")) assertTrue(closed.reads(common.resolve(p)), p);
            for (Path p : List.of(own.resolve("HEAD"), own.resolve("index"), own.resolve("logs/HEAD"), common.resolve("objects/ab/cdef")))
                assertTrue(closed.writes(p), p + ": " + closed.readWrite());
            assertTrue(closed.writes(SandboxRules.real(wt).resolve("a.txt")), "the worktree's files");
        } finally {
            Sandbox.openRefs(wt);
        }
        assertEquals(today.readWrite(), rules(wt).readWrite(), "open again at the job's end: the rules as before");
    }

    @Test void aPlainRepositoryOrNoSandboxCannotBeClosedThisWay() throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        git(plain, "init", "-q");
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.LANDLOCK, null, 8, true, "/usr/bin/python3"));
        assertNull(Sandbox.closeRefs(plain), "a .git folder inside a writable project cannot be made read-only by Landlock");
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.NONE, "none here", 0, false, null));
        assertNull(Sandbox.closeRefs(worktree()), "no sandbox: the reading and the put-back are all there is");
    }

    @Test void underThisMachinesSandboxACommitInTheWorktreeIsRefusedByGitAndNoRefMoves() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Path wt = worktree();
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        String work = git(wt, "rev-parse", "refs/heads/work"), main = git(wt, "rev-parse", "refs/heads/main");
        assertTrue(Sandbox.closeRefs(wt) != null);
        try {
            String out = sh(wt, "echo b >> a.txt && git commit -qam change; echo rc=$?; git branch other; echo rc=$?; git stash; echo rc=$?; "
                    + "git tag v1; echo rc=$?; git update-ref refs/heads/main HEAD; echo rc=$?");
            assertFalse(out.contains("rc=0"), "every one refused: " + out);
            assertTrue(out.contains("cannot lock ref") || out.contains("Permission denied") || out.contains("Operation not permitted"), out);
            assertEquals(work, git(wt, "rev-parse", "refs/heads/work"));
            assertEquals(main, git(wt, "rev-parse", "refs/heads/main"));
            String detached = sh(wt, "git checkout -q --detach && git commit -qam change; echo rc=$?");
            assertTrue(detached.contains("rc=0"), "a commit on a detached HEAD writes only the worktree's own HEAD, which B puts back: " + detached);
            assertNotEquals(work, git(wt, "rev-parse", "HEAD"));
        } finally {
            Sandbox.openRefs(wt);
        }
        String open = sh(wt, "git checkout -q work && echo c >> a.txt && git commit -qam again; echo rc=$?");
        assertTrue(open.contains("rc=0"), "without the option a commit is made, as before: " + open);
    }

    static String sh(Path project, String script) throws Exception {
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return out;
    }
}
