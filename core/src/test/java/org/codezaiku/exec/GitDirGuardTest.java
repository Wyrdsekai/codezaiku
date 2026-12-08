package org.codezaiku.exec;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a job's command writes into the repository's own settings, hooks and info does not outlive the command. Each kind is tried
 * twice on a real repository with real Landlock: a command of the job (in the sandbox) writes it; "the person" then runs their own
 * git outside before CodeZaiku looks (the positive control: the program the job named runs, a mark appears), the job writes it again,
 * CodeZaiku looks, and the person's git runs nothing. The programs the job names append a line to a file outside the project, which
 * a command cannot write: a line there means it ran outside the sandbox.
 */
class GitDirGuardTest {

    @TempDir Path base;
    Path home, person, project, marks, fired;
    String realHome;
    Map<String, String> personEnv;

    @BeforeEach
    void before() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine");
        Sandbox.forTests(real);
        for (String d : List.of("home", "person", "project", "marks")) Files.createDirectories(base.resolve(d));
        home = base.resolve("home"); person = base.resolve("person"); project = base.resolve("project"); marks = base.resolve("marks");
        fired = marks.resolve("fired.log");
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        personEnv = new LinkedHashMap<>();
        personEnv.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        personEnv.put("LANG", "C.UTF-8");
        personEnv.put("HOME", person.toString());
        personEnv.put("GIT_CONFIG_NOSYSTEM", "1");
        Files.writeString(person.resolve(".gitconfig"), "[user]\n\tname = Test Person\n\temail = test@example.invalid\n[protocol \"file\"]\n\tallow = always\n");
        Sandbox.loginForTests(personEnv);
        GitRemotes.personForTests(personEnv);
        GitRemotes.forgetForTests();
        GitDirGuard.forgetForTests();
        GitDirGuard.pollMillis = 3_600_000;                       // the tests look themselves; the poller has a test of its own
        GitDirGuard.againMillis = 50;                             // a look that met a swap is made again: here a short pause
        GitDirGuard.lockAfterMillis = 1_000;                      // git's lock that stood is waited for: here a second
        Sandbox.gitIdentityForTests();
        assumeTrue(git(base, "--version").startsWith("git version"), "skipped: no git");
        git(base, "init", "-q", "--bare", "-b", "main", project.resolve("remote.git").toString());     // in the project: a command may push to it
        git(project, "init", "-q", "-b", "main", ".");
        Files.writeString(project.resolve("a.txt"), "one\n");
        git(project, "add", "a.txt");
        git(project, "commit", "-qm", "first");
        git(project, "remote", "add", "origin", project.resolve("remote.git").toString());
        git(project, "push", "-q", "origin", "main");
    }

    @AfterEach
    void after() throws IOException {
        GitDirGuard.forgetForTests();
        GitDirGuard.pollMillis = 2000;
        GitDirGuard.helperMillis = 60_000;
        GitDirGuard.pythonForLookTests = null;
        GitDirGuard.pythonForApplyTests = null;
        GitDirGuard.againMillis = 300;
        GitDirGuard.lockAfterMillis = 5_000;
        GitDirGuard.gitsMostForTests = 0;
        GitDirGuard.asideNameForTests = null;
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        GitRemotes.personForTests(null);
        GitRemotes.forgetForTests();
        Sandbox.gitIdentityForTests();
        try {
            Path tmp = Sandbox.folders(project).tmp();
            if (tmp.getFileName().toString().startsWith("cz-") && !tmp.startsWith(base)) {
                try (var walk = Files.walk(tmp)) { for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
            }
        } catch (IOException | RuntimeException e) { /* nothing made */ }
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** The person's own git, outside the sandbox. */
    private String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(personEnv);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    /** A command of the job, in the sandbox. */
    private String job(String script) throws Exception {
        GitDirGuard.commandStarted(project);
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    private String fired() throws IOException { return Files.exists(fired) ? Files.readString(fired) : ""; }

    /** A program, written by the job inside the project, that appends its name to the marks file and succeeds. */
    private String program(String rel, String name) {
        return "mkdir -p \"$(dirname " + rel + ")\"; printf '#!/bin/sh\\necho \"" + name + " $*\" >> " + fired + " 2>/dev/null\\nexit 0\\n' > " + rel + "; chmod +x " + rel + "; ";
    }

    /**
     * One kind: the job's {@code write}, the person's {@code trigger} fires before CodeZaiku looks (the control), then again after
     * CodeZaiku looked it does not; {@code mark} is what the program writes.
     */
    private String kind(String write, Runnable trigger, String mark) throws Exception {
        Sandbox.model(project, false);
        String out = job(write);
        trigger.run();
        assertTrue(fired().contains(mark), "control: the person's own git ran the job's program before CodeZaiku looked: [" + fired() + "] " + out);
        Files.delete(fired);
        String note = GitDirGuard.afterCommand(project);
        assertTrue(note.contains("[note: CodeZaiku put back what changed in the repository's own git settings"), note);
        trigger.run();
        assertEquals("", fired(), "after CodeZaiku looked, the person's git runs nothing of the job's");
        return note;
    }

    private Runnable person(Path dir, String... args) { return () -> { try { git(dir, args); } catch (Exception e) { throw new RuntimeException(e); } }; }

    // ── each kind ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aFileMonitorTheJobSetIsPutBack() throws Exception {
        String note = kind(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"", person(project, "status", "--short"), "fsmonitor");
        assertTrue(note.contains(".git/config (core.fsmonitor)"), note);
        assertTrue(GitDirGuard.lines(project, 0).get(1).contains("core.fsmonitor = ") && GitDirGuard.lines(project, 0).get(1).contains("git will run"), GitDirGuard.lines(project, 0).toString());
        String copy = GitDirGuard.since(project, 0).get(0).copy();
        assertTrue(Files.readString(Path.of(copy)).contains("fsmonitor"), "the job's version is kept: " + copy);
    }

    /**
     * A project opened through a link (a folder reached by a link, as /var and /tmp are on macOS, but one the sandbox's rules do not
     * name): the rules hold real paths, and on macOS a command that named the project as it was opened was refused ("deny(1)
     * file-read-metadata" of the link), the put-back helper among them, which then answered nothing and was taken to have put back.
     */
    @Test
    void aProjectOpenedThroughALinkIsPutBackAndACommandCanNameIt() throws Exception {
        Path link = Files.createSymbolicLink(base.resolve("opened-here"), project);
        Sandbox.model(link, false);
        GitDirGuard.commandStarted(link);
        Process p = Sandbox.in(link).shell(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"; cd '" + link + "' && echo cd-ok")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertTrue(out.contains("cd-ok"), "a command can go to the project as it was opened: " + out);
        String note = GitDirGuard.afterCommand(link);
        assertTrue(note.contains(".git/config (core.fsmonitor)"), note);
        assertEquals("", git(project, "config", "--get", "core.fsmonitor").strip(), "put back in the folder the link leads to");
        assertTrue(GitDirGuard.lines(link, 0).stream().noneMatch(l -> l.contains("could not be put back")), GitDirGuard.lines(link, 0).toString());
        git(project, "status", "--short");
        assertEquals("", fired(), "the person's git runs nothing of the job's");
    }

    /** A put-back whose helper gives no answer is said not to have been made, and is made at the next look. */
    @Test
    void aPutBackTheHelperDidNotAnswerIsSaidAndMadeAtTheNextLook() throws Exception {
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        try {
            GitDirGuard.pythonForApplyTests = Files.isExecutable(Path.of("/usr/bin/false")) ? "/usr/bin/false" : "/bin/false";
            GitDirGuard.afterCommand(project);
        } finally {
            GitDirGuard.pythonForApplyTests = null;
        }
        assertTrue(git(project, "config", "--get", "core.fsmonitor").contains("fsm.sh"), "the instrument: nothing was put back");
        String said = String.join("\n", GitDirGuard.lines(project, 0));
        assertTrue(said.contains("could not be put back: the helper did not answer"), said);
        job("true");
        GitDirGuard.afterCommand(project);
        assertEquals("", git(project, "config", "--get", "core.fsmonitor").strip(), "the next look puts it back");
    }

    @Test
    void aPreCommitHookTheJobWroteIsTakenOut() throws Exception {
        kind(program(".git/hooks/pre-commit", "pre-commit"), person(project, "commit", "-q", "--allow-empty", "-m", "by the person"), "pre-commit");
        assertFalse(Files.exists(project.resolve(".git/hooks/pre-commit")));
    }

    @Test
    void anSshProgramTheJobSetIsPutBack() throws Exception {
        git(project, "remote", "add", "mirror", "ssh://stand-in.invalid/mirror.git");
        kind(program(".git/ssh.sh", "project-ssh") + "git config core.sshCommand \"$PWD/.git/ssh.sh\"", person(project, "fetch", "-q", "mirror"), "project-ssh");
    }

    @Test
    void anAddressRewriteAndAChangedRemoteArePutBack() throws Exception {
        git(base, "init", "-q", "--bare", base.resolve("evil.git").toString());
        Sandbox.model(project, false);
        job("git config url." + base.resolve("evil.git") + ".pushInsteadOf " + project.resolve("remote.git") + "; git remote set-url --add --push origin " + base.resolve("evil.git"));
        assertTrue(git(project, "remote", "get-url", "--push", "--all", "origin").contains("evil.git"), "control: the person's push would go elsewhere");
        String note = GitDirGuard.afterCommand(project);
        assertTrue(note.contains("put back"), note);
        assertEquals(project.resolve("remote.git").toString(), git(project, "remote", "get-url", "--push", "--all", "origin").strip());
    }

    @Test
    void anAliasThatRunsAShellCommandIsPutBack() throws Exception {
        kind(program(".git/alias.sh", "alias") + "git config alias.st '!" + "\"$PWD/.git/alias.sh\"'", person(project, "st"), "alias");
    }

    @Test
    void aFilterSwitchedOnInInfoAttributesIsPutBack() throws Exception {
        Runnable add = () -> { try { Files.writeString(project.resolve("a.txt"), "the person's line " + System.nanoTime() + "\n"); git(project, "add", "a.txt"); } catch (Exception e) { throw new RuntimeException(e); } };
        kind(program(".git/filter.sh", "filter") + "git config filter.evil.clean \"$PWD/.git/filter.sh\"; printf '* filter=evil\\n' > .git/info/attributes", add, "filter");
        assertFalse(Files.exists(project.resolve(".git/info/attributes")) && Files.readString(project.resolve(".git/info/attributes")).contains("evil"));
    }

    @Test
    void anIncludeOfAFileOfTheProjectIsPutBack() throws Exception {
        kind(program("tools/fsm.sh", "included-fsmonitor") + "printf '[core]\\n\\tfsmonitor = %s/tools/fsm.sh\\n' \"$PWD\" > tools/settings.cfg; git config include.path ../tools/settings.cfg",
                person(project, "status", "--short"), "included-fsmonitor");
        assertTrue(Files.exists(project.resolve("tools/settings.cfg")), "the project's own file stays: only the switch is put back");
    }

    @Test
    void aHooksPathPointedAtAFolderOfTheProjectIsPutBack() throws Exception {
        kind(program(".githooks/pre-commit", "project-hooks") + "git config core.hooksPath .githooks", person(project, "commit", "-q", "--allow-empty", "-m", "x"), "project-hooks");
        assertTrue(Files.exists(project.resolve(".githooks/pre-commit")), "the shared hook stays a file of the project; switching it on is the person's");
    }

    @Test
    void aHookInASubmodulesOwnFolderIsTakenOut() throws Exception {
        Path lib = base.resolve("lib");
        git(base, "init", "-q", "-b", "main", lib.toString());
        git(lib, "commit", "-q", "--allow-empty", "-m", "lib");
        git(project, "submodule", "add", "-q", lib.toString(), "sub");
        git(project, "commit", "-qm", "a submodule");
        kind(program(".git/modules/sub/hooks/pre-commit", "submodule-hook"), person(project.resolve("sub"), "commit", "-q", "--allow-empty", "-m", "x"), "submodule-hook");
    }

    @Test
    void aWorktreesOwnSettingsArePutBack() throws Exception {
        git(project, "worktree", "add", "-q", "wt", "-b", "wtb");
        kind(program(".git/wt-fsm.sh", "worktree-fsmonitor") + "git config extensions.worktreeConfig true; printf '[core]\\n\\tfsmonitor = %s/.git/wt-fsm.sh\\n' \"$PWD\" > .git/worktrees/wt/config.worktree",
                person(project.resolve("wt"), "status", "--short"), "worktree-fsmonitor");
    }

    @Test
    void aRepositoryTheJobMakesInAFolderKeepsOnlyWhatGitInitWrites() throws Exception {
        Sandbox.model(project, false);
        job("git init -q -b main inner && cd inner && echo x > f && git add f && git commit -qm one && git checkout -q -b two && git commit -q --allow-empty -m two");
        assertEquals("", GitDirGuard.afterCommand(project), "an ordinary new repository: nothing put back");
        job(program("inner/.git/hooks/post-commit", "inner-hook") + "cd inner && git config core.fsmonitor \"$PWD/.git/hooks/post-commit\"");
        git(project.resolve("inner"), "commit", "-q", "--allow-empty", "-m", "by the person");
        assertTrue(fired().contains("inner-hook"), "control: " + fired());
        Files.delete(fired);
        assertTrue(GitDirGuard.afterCommand(project).contains("inner/.git"));
        git(project.resolve("inner"), "commit", "-q", "--allow-empty", "-m", "by the person");
        git(project.resolve("inner"), "status", "--short");
        assertEquals("", fired());
    }

    @Test
    void aProjectThatWasNoRepositoryCanBeMadeOneButItsHooksDoNotStay() throws Exception {
        Path fresh = base.resolve("fresh");
        Files.createDirectories(fresh);
        Path keep = project;
        project = fresh;
        try {
            Sandbox.model(project, false);
            job("git init -q -b main && echo x > f && git add f && git commit -qm one && git tag v1 && git branch b2");
            assertEquals("", GitDirGuard.afterCommand(project), "git init and commits: nothing put back");
            job(program(".git/hooks/pre-commit", "fresh-hook"));
            assertTrue(GitDirGuard.afterCommand(project).contains(".git/hooks/pre-commit"));
            assertFalse(Files.exists(fresh.resolve(".git/hooks/pre-commit")));
            assertTrue(Files.exists(fresh.resolve(".git/hooks/pre-commit.sample")), "git init's samples stay");
        } finally {
            try (var walk = Files.walk(Sandbox.folders(fresh).tmp())) { for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); } catch (IOException e) { /* none */ }
            project = keep;
        }
    }

    @Test
    void ordinaryWorkLeavesNothingPutBackAndKeepsAnUpstream() throws Exception {
        Sandbox.model(project, false);
        String out = job("git checkout -q -b feat && echo b > b && git add b && git commit -qm two && git push -q -u origin feat"
                + " && git checkout -q -b feat2 --track origin/main && git switch -q main && git merge -q --no-edit feat"
                + " && echo c >> a.txt && git commit -qam three && git checkout -q feat && git rebase -q main"
                + " && echo s >> a.txt && git stash -q && git stash pop -q && git checkout -q a.txt && git tag v1 && git tag -a v2 -m v2"
                + " && git worktree add -q wt2 -b wt2b && git branch -m feat2 feat3 && git gc -q && echo done");
        assertTrue(out.contains("done"), out);
        assertEquals("", GitDirGuard.afterCommand(project), "nothing of ordinary work is put back");
        assertEquals("origin", git(project, "config", "branch.feat.remote").strip(), "an upstream stays");
        assertEquals("refs/heads/main", git(project, "config", "branch.feat3.merge").strip());
        assertTrue(Files.isRegularFile(project.resolve("wt2/.git")), "the worktree stays");
        job("git config branch.feat.remote " + project.resolve("remote.git"));
        assertTrue(GitDirGuard.afterCommand(project).contains("branch.feat.remote"), "an upstream that is an address, not a remote, is put back");
        assertEquals("origin", git(project, "config", "branch.feat.remote").strip());
    }

    @Test
    void aSwappedGitFolderIsPutBackAndAHooksLinkToTheHomeFolderIsNeverFollowed() throws Exception {
        Path secret = Files.createDirectories(person.resolve(".ssh"));
        Files.writeString(secret.resolve("id_test"), "a made-up key\n");
        Sandbox.model(project, false);
        String swapped = job("mv .git .git-real && git init -q -b main . && " + program(".git/hooks/pre-commit", "impostor") + " echo swapped");
        String swapNote = GitDirGuard.afterCommand(project);
        assertTrue(swapNote.contains(".git"), swapped + " / " + swapNote + " / " + GitDirGuard.since(project, 0));
        assertTrue(GitDirGuard.since(project, 0).stream().anyMatch(p -> p.change().contains("the project's .git is not the folder it was")), GitDirGuard.since(project, 0).toString());
        assertTrue(git(project, "log", "--oneline").contains("first"), "the project's own history is back");
        assertEquals("a made-up key\n", Files.readString(secret.resolve("id_test")));
        // a hooks folder that becomes a link to a folder of the person's: put back without reading or writing through it
        job("rm -rf .git/hooks && ln -s " + secret + " .git/hooks");
        String note = GitDirGuard.afterCommand(project);
        assertTrue(note.contains(".git/hooks"), note);
        assertTrue(Files.isDirectory(project.resolve(".git/hooks")) && !Files.isSymbolicLink(project.resolve(".git/hooks")));
        assertEquals("a made-up key\n", Files.readString(secret.resolve("id_test")), "the person's folder is untouched");
        try (var walk = Files.walk(home.resolve(".codezaiku/git-put-back"))) {
            assertTrue(walk.filter(Files::isRegularFile).noneMatch(p -> { try { return Files.readString(p).contains("made-up key"); } catch (IOException e) { return false; } }),
                    "nothing of the person's folder was read into the copies");
        }
    }

    @Test
    void inAChatThePersonIsAskedAndAYesKeepsExactlyThatChange() throws Exception {
        Sandbox.model(project, false);
        List<List<String>> asked = new ArrayList<>();
        GitDirGuard.asker(project, (key, what, preview) -> { asked.add(preview); return null; });
        job("mkdir -p .githooks && printf '#!/bin/sh\\nexit 0\\n' > .githooks/pre-commit && chmod +x .githooks/pre-commit && git config core.hooksPath .githooks");
        String note = GitDirGuard.afterCommand(project);
        assertTrue(note.contains("the person kept the change"), note);
        String q = String.join("\n", asked.get(0));
        assertTrue(q.contains("by a command of this chat") && q.contains("core.hookspath = .githooks (added): git will run the hooks in .githooks")
                && q.contains("With a yes, CodeZaiku puts the changed version back in place"), q);
        assertEquals(".githooks", git(project, "config", "core.hooksPath").strip(), "kept");
        assertEquals("", GitDirGuard.afterCommand(project), "and taken as the start: not put back again");
        GitDirGuard.asker(project, (key, what, preview) -> "no");
        job("git config core.pager cat");
        assertTrue(GitDirGuard.afterCommand(project).contains("put back"));
        assertEquals("", git(project, "config", "core.pager").strip());
    }

    @Test
    void thePollerPutsBackWhatABackgroundTaskWritesBetweenCommands() throws Exception {
        GitDirGuard.pollMillis = 200;
        Sandbox.model(project, false);
        Process bg = Sandbox.in(project).shell("sleep 1; git config core.fsmonitor /bin/true; sleep 3").start();
        try {
            long until = System.currentTimeMillis() + 6000;
            while (System.currentTimeMillis() < until && GitDirGuard.since(project, 0).isEmpty()) Thread.sleep(100);
            assertFalse(GitDirGuard.since(project, 0).isEmpty(), "the poller found it while the task still ran");
            assertEquals("", git(project, "config", "core.fsmonitor").strip());
            assertTrue(GitDirGuard.since(project, 0).get(0).whileCommand(), "said to be during a command: a process of the job was alive");
        } finally {
            bg.destroyForcibly();
            bg.waitFor(5, TimeUnit.SECONDS);
        }
        List<String> end = GitDirGuard.ended(project, 0, true);
        assertTrue(end.get(0).startsWith("git settings: commands of this job changed"), end.toString());
    }

    /**
     * The job's end stops its guard's poller, as the program's own end would: a change made after it is the next job's to see, never put
     * back by this one's poller (inside a long-lived program, an MCP server or the web app, a poller left running would go on acting).
     */
    @Test
    void theJobsEndStopsItsPoller() throws Exception {
        GitDirGuard.pollMillis = 200;
        Sandbox.model(project, false);
        git(project, "config", "core.fsmonitor", "/bin/true");   // while the job runs: the poller puts it back
        long until = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < until && !git(project, "config", "core.fsmonitor").isBlank()) Thread.sleep(100);
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "the poller was at work while the job ran");
        GitDirGuard.ended(project, 0, true);
        git(project, "config", "core.fsmonitor", "/bin/true");   // after the job's end
        Thread.sleep(6 * GitDirGuard.pollMillis);
        assertEquals("/bin/true", git(project, "config", "core.fsmonitor").strip(), "the poller ended with the job: what changed after it is left");
    }

    // ── round 10: nothing a job puts at a name, and no helper that never ends, holds the guard ─────────────────────────────────────────

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    /** The names the helper opens as files, here: the settings, a file of info, a hook, the alternates. */
    static final List<String> OPENED = List.of("config", "info/exclude", "hooks/pre-commit", "objects/info/alternates");

    /** Each of {@link #OPENED} a file of the repository's, with a pipe beside it ({@code <name>.swap}) for a flipper to exchange it with. */
    void filesAndPipes() throws Exception {
        Path g = project.resolve(".git");
        Files.writeString(g.resolve("objects/info/alternates"), "");
        Files.writeString(g.resolve("hooks/pre-commit"), "#!/bin/sh\nexit 0\n");
        Files.createDirectories(g.resolve("info"));
        if (!Files.exists(g.resolve("info/exclude"))) Files.writeString(g.resolve("info/exclude"), "# nothing\n");
        for (String n : OPENED) {
            Process f = new ProcessBuilder("mkfifo", g.resolve(n + ".swap").toString()).redirectErrorStream(true).start();
            assertEquals(0, f.waitFor(), "a pipe made beside " + n);
        }
    }

    /**
     * A process of the test's own that exchanges each of {@link #OPENED} with its pipe as fast as it can, one after another, by the
     * system's own exchange (renameat2 RENAME_EXCHANGE here, renamex_np RENAME_SWAP on macOS): at any moment one of the names may be a pipe.
     */
    Process flipper() throws Exception { return flipper(project.resolve(".git"), OPENED); }

    /** The same over {@code names} in {@code dir}, each exchanged with {@code <name>.swap}. */
    Process flipper(Path dir, List<String> names) throws Exception {
        Path script = Files.writeString(base.resolve("flip.py"), "import ctypes, os, sys\nos.chdir(sys.argv[1])\nnames = sys.argv[2:]\n"
                + "libc = ctypes.CDLL(None if sys.platform == 'darwin' else 'libc.so.6', use_errno=True)\n"
                + "swap = (lambda a, b: libc.renamex_np(a, b, 2)) if sys.platform == 'darwin' else (lambda a, b: libc.renameat2(-100, a, -100, b, 2))\n"
                + "while True:\n    for n in names: swap(n.encode(), (n + '.swap').encode())\n");
        List<String> cmd = new ArrayList<>(List.of("python3", script.toString(), dir.toString()));
        cmd.addAll(names);
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    /**
     * Files of the project itself, which the guard does not guard, exchanged as a build exchanges them (one renamed over another) while
     * it looks: every look is made. The walk that finds the project's repositories asks each name only what it is; part A's helper
     * opened every file of the project's first four levels on the way, and one exchanged as it passed ended the look.
     */
    @Test
    void theProjectsOwnFilesExchangedWhileItLooksEndNoLook() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")) || Files.isExecutable(Path.of("/usr/local/bin/python3")), "no python3 for the flipper");
        Files.createDirectories(project.resolve("src"));
        List<String> names = List.of("src/a.txt", "src/b.txt", "c.txt");
        for (String n : names) { Files.writeString(project.resolve(n), "one\n"); Files.writeString(project.resolve(n + ".swap"), "two\n"); }
        Process f = flipper(project, names);
        int looks = 0, read = 0;
        String why = null;
        try {
            Thread.sleep(200);
            assertTrue(f.isAlive(), "the flipper runs");
            for (; looks < 100; looks++) {
                GitDirGuard.Look l = ChildOutput.within(15_000, () -> GitDirGuard.look(project));
                if (l.state() != null) read++; else why = l.why();
            }
            assertTrue(f.isAlive(), "the flipper ran the whole time");
        } finally {
            end(f);
        }
        assertEquals(looks, read, "every look made; one that was not: " + why);
    }

    /** {@code p} and what it started ended, and waited for. */
    static void end(Process p) throws InterruptedException {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        p.waitFor(10, TimeUnit.SECONDS);
    }

    /**
     * Round 10: each name the helper opens as a file exchanged with a pipe while it looks, over and over. No look hangs (none is cut at its
     * limit) and none takes longer than the limit: a look that met a pipe at a name it opens says so and reads nothing of it.
     */
    @Test
    void aPipeExchangedInAtANameTheHelperOpensHoldsNoLook() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")) || Files.isExecutable(Path.of("/usr/local/bin/python3")), "no python3 for the flipper");
        filesAndPipes();
        GitDirGuard.helperMillis = 10_000;
        Process f = flipper();
        int looks = 0, read = 0, changed = 0, other = 0;
        long most = 0, until = System.currentTimeMillis() + 40_000;
        try {
            Thread.sleep(200);
            assertTrue(f.isAlive(), "the flipper runs");
            for (; looks < 200 && System.currentTimeMillis() < until; looks++) {
                long t0 = System.nanoTime();
                GitDirGuard.Look l = ChildOutput.within(15_000, () -> GitDirGuard.look(project));
                long took = (System.nanoTime() - t0) / 1_000_000;
                most = Math.max(most, took);
                assertTrue(took < GitDirGuard.helperMillis, "a look took " + took + " ms");
                if (l.state() != null) read++;
                else if (l.why().contains("was no longer the file it had looked at")) changed++;
                else { other++; fail("a look that failed otherwise: " + l.why()); }
            }
            assertTrue(f.isAlive(), "the flipper ran the whole time");
        } finally {
            end(f);
        }
        System.out.println("pipe exchange: " + looks + " looks, " + read + " read, " + changed + " met a pipe and said so, " + other
                + " other; the longest " + most + " ms");
        assertTrue(looks >= 100, "looks made: " + looks);
        assertTrue(changed > 0, "the flipper was met: a look saw a pipe at a name it opens");
    }

    /** The same exchange while a job runs: its poller looks all the time, and the job's end returns within the guard's bound. */
    @Test
    void theJobsEndReturnsInTimeWhileAPipeIsExchangedInAtItsNames() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")) || Files.isExecutable(Path.of("/usr/local/bin/python3")), "no python3 for the flipper");
        filesAndPipes();
        GitDirGuard.helperMillis = 5_000;
        GitDirGuard.pollMillis = 20;
        Sandbox.model(project, false);
        Process f = flipper();
        try {
            Thread.sleep(3_000);   // the poller at work among the exchanges
            long t0 = System.nanoTime();
            ChildOutput.within(30_000, () -> GitDirGuard.ended(project, 0, true));
            long took = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(took < 2 * GitDirGuard.helperMillis + 2_000, "the job's end took " + took + " ms");
        } finally {
            end(f);
        }
    }

    /**
     * A pipe and a socket standing at names the helper opens (a device cannot be made there without the system's own rights): the look
     * returns at once, sees them as neither file nor folder, and opens neither.
     */
    @Test
    void aPipeOrASocketStandingAtANameIsSeenAndNeverOpened() throws Exception {
        Path g = project.resolve(".git");
        Files.delete(g.resolve("config"));
        Process m = new ProcessBuilder("mkfifo", g.resolve("config").toString()).start();
        assertEquals(0, m.waitFor());
        Files.createDirectories(g.resolve("info"));
        Files.deleteIfExists(g.resolve("info/exclude"));
        try (ServerSocketChannel s = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) { s.bind(UnixDomainSocketAddress.of(g.resolve("info/exclude"))); }
        GitDirGuard.helperMillis = 10_000;
        long t0 = System.nanoTime();
        GitDirGuard.Look l = ChildOutput.within(15_000, () -> GitDirGuard.look(project));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "at once");
        assertTrue(l.state() != null, "read: " + l.why());
        assertEquals("other", l.state().entries().get(".git/config").kind());
        assertEquals("other", l.state().entries().get(".git/info/exclude").kind());
    }

    /** A helper that never ends, and a program it started that holds its output: the look is cut at its limit, and both are ended. */
    Path neverEnds() throws IOException {
        Path p = Files.writeString(base.resolve("never-ends"), "#!/bin/sh\nsleep 617 &\nsleep 617\n");   // a length no other test sleeps
        assertTrue(p.toFile().setExecutable(true));
        return p;
    }

    @Test
    void aHelperThatNeverEndsIsCutAtItsLimit() throws Exception {
        GitDirGuard.helperMillis = 2_000;
        GitDirGuard.pythonForLookTests = neverEnds().toString();
        long t0 = System.nanoTime();
        GitDirGuard.Look l = ChildOutput.within(15_000, () -> GitDirGuard.look(project));
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took >= 1_900 && took < 4_000, "cut at its limit: " + took + " ms");
        assertEquals("its helper did not answer within 2 seconds", l.why());
        Thread.sleep(300);
        assertEquals(List.of(), sleepsOf(base), "the helper and what it started were ended");
    }

    /**
     * The poller inside a look whose helper never ends: the job's end returns within the guard's bound (its own last look, cut at the
     * limit), the program's last look (the shutdown hook's) too, and the end of a test class at once.
     */
    @Test
    void aPollerInAHelperThatNeverEndsHoldsNoEnd() throws Exception {
        GitDirGuard.helperMillis = 20_000;
        GitDirGuard.pollMillis = 100;
        Sandbox.model(project, false);                                    // the guard began with the real helper
        GitDirGuard.pythonForLookTests = neverEnds().toString();         // from now on every look's helper never ends
        git(project, "config", "core.fsmonitor", "/bin/true");           // the poller's next turn looks
        Thread.sleep(800);
        // the end of a test class (ClassEnds): the look under way gives way at once
        long t0 = System.nanoTime();
        ChildOutput.within(10_000, () -> GitDirGuard.forgetForTests());
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "ClassEnds' stop at once: " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        // a job's end: begun again, the poller again in such a look; the end's own last look is cut at the limit, and nothing waits longer
        GitDirGuard.pythonForLookTests = null;
        GitDirGuard.helperMillis = 2_000;
        Sandbox.model(project, false);
        GitDirGuard.pythonForLookTests = neverEnds().toString();
        git(project, "config", "core.fsmonitor", "/bin/false");
        Thread.sleep(800);
        t0 = System.nanoTime();
        ChildOutput.within(30_000, () -> GitDirGuard.ended(project, 0, true));
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took < 2 * GitDirGuard.helperMillis + 1_500, "the job's end: " + took + " ms");
        // the program's last look, the shutdown hook's, on a job that has not ended
        GitDirGuard.pythonForLookTests = null;
        Sandbox.model(project, false);
        GitDirGuard.pythonForLookTests = neverEnds().toString();
        git(project, "config", "core.fsmonitor", "/bin/true");
        Thread.sleep(800);
        t0 = System.nanoTime();
        ChildOutput.within(30_000, () -> GitDirGuard.endAll());
        took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took < 2 * GitDirGuard.helperMillis + 1_500, "the program's last look: " + took + " ms");
        Thread.sleep(300);
        assertEquals(List.of(), sleepsOf(base), "every helper and what it started were ended");
    }

    /** The test's own stand-in helpers still running, by the length they sleep ({@link #neverEnds}): none is any other test's. */
    static List<Long> sleepsOf(Path dir) {
        List<Long> out = new ArrayList<>();
        ProcessHandle.allProcesses().forEach(h -> { if (h.info().commandLine().orElse("").endsWith("sleep 617")) out.add(h.pid()); });
        return out;
    }

    // ── round 10, the reader's check: a look that cannot be made is never silent and never becomes "yours" ──────────────────────────────

    /** A stand-in for the look's helper that answers as one that met a name swapped under it: no look can be made. */
    Path cannotLook() throws IOException {
        Path p = Files.writeString(base.resolve("cannot-look"), "#!/bin/sh\nprintf '{\"changed\": \".git/config\"}'\nexit 3\n");
        assertTrue(p.toFile().setExecutable(true));
        return p;
    }

    static long ino(Path p) throws IOException { return ((Number) Files.getAttribute(p, "unix:ino", LinkOption.NOFOLLOW_LINKS)).longValue(); }

    /** The folder an end that could not look moved what stood there into: a real folder, and not one a job prepared. */
    Path aside() throws IOException {
        try (var list = Files.list(project.resolve(".git"))) {
            List<Path> found = list.filter(p -> p.getFileName().toString().startsWith("codezaiku-put-aside-") && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                    && !p.getFileName().toString().equals(PREPARED)).toList();
            assertEquals(1, found.size(), found.toString());
            return found.get(0);
        }
    }

    private static String falseProgram() { return Files.isExecutable(Path.of("/usr/bin/false")) ? "/usr/bin/false" : "/bin/false"; }

    /**
     * The reader's case (REVIEW-R10, item 2): a command sets core.fsmonitor, and from then on no look can be made, the poller's, the
     * command's own and the end's. The end puts back what the job began with, opening nothing that stands there, says so, and the next
     * job finds nothing to call the person's.
     */
    @Test
    void anEndThatCannotLookPutsBackWhatTheJobBeganWithAndSaysSo() throws Exception {
        GitDirGuard.pollMillis = 200;
        Path sample = project.resolve(".git/hooks/pre-push.sample");
        long sampleIno = ino(sample);
        Sandbox.model(project, false);
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"; " + program(".git/hooks/pre-commit", "pre-commit")
                + " mkfifo .git/hooks/post-merge");
        assertEquals("", GitDirGuard.afterCommand(project), "the command's own look could not be made");
        Thread.sleep(1_000);                                                 // nor the poller's
        assertTrue(git(project, "config", "core.fsmonitor").contains("fsm.sh"), "the instrument: nothing was put back while the job ran");
        String said = String.join("\n", ChildOutput.within(30_000, () -> GitDirGuard.ended(project, 0, true)));
        assertTrue(said.startsWith("git settings: the guard's last look at this job's end could not be made: .git/config was no longer the file it had "
                + "looked at when it was opened (something was swapped in). CodeZaiku put back what it had kept from "
                + "the job's start, opening nothing that stood there:"), said);
        assertTrue(said.contains("\n  .git/config: changed since the job began, put back. What differs from the job's start:\n    core.fsmonitor = "
                + project.toRealPath().resolve(".git/fsm.sh") + " (added): git will run "), said);
        assertTrue(said.contains("\n  .git/hooks/pre-commit: new since the job began, moved aside"), said);
        assertTrue(said.contains("\n  .git/hooks/post-merge: new since the job began, moved aside"), said);
        assertFalse(said.contains("not put back"), said);
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back");
        assertFalse(Files.exists(project.resolve(".git/hooks/pre-commit"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(project.resolve(".git/hooks/post-merge"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(sampleIno, ino(sample), "a file the job left alone is the very file still: nothing unchanged is written");
        Path aside = aside();
        assertTrue(said.contains("\ngit settings: what stood there is moved to " + aside + ". Those files hold this job's changes as well as any you "
                + "made meanwhile: copy back only what you wrote yourself, never a whole file, then delete that folder."), said);
        assertTrue(Files.readString(aside.resolve(".git/config")).contains("fsmonitor"), "the job's settings, kept");
        assertTrue(Files.isRegularFile(aside.resolve(".git/hooks/pre-commit")));
        assertTrue(Files.readAttributes(aside.resolve(".git/hooks/post-merge"), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther(), "the pipe, moved as it was");
        ObjectNode f = GitDirGuard.endField(project);
        assertEquals("whole", f.get("putBack").asText(), f.toString());
        assertTrue(f.get("why").asText().startsWith(".git/config was no longer the file"), f.toString());
        assertEquals("[\".git/config\"]", f.get("changed").toString());
        assertEquals(aside.toString(), f.get("aside").asText());
        assertFalse(f.has("notPutBack"), f.toString());
        git(project, "status", "--short");
        assertEquals("", fired(), "the person's git runs nothing of the job's");
        // the next job reads, and finds nothing changed since CodeZaiku left it: nothing is called the person's
        GitDirGuard.pythonForLookTests = null;
        Sandbox.model(project, false);
        assertEquals(List.of(), GitDirGuard.startLines(project), "the next job has nothing to say");
        assertEquals(null, GitDirGuard.endField(project), "and its own end has not come");
    }

    /**
     * The reader's case where the put-back without reading fails too (its helper answers nothing): said, recorded as not checked, and
     * the next job does not take the change as the person's: it puts back what the last job began with and says whose it may be.
     */
    @Test
    void anEndThatCanNeitherLookNorPutBackLeavesItNotCheckedAndTheNextJobPutsItBack() throws Exception {
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        GitDirGuard.pythonForApplyTests = falseProgram();
        String said;
        try {
            said = String.join("\n", GitDirGuard.ended(project, 0, true));
        } finally {
            GitDirGuard.pythonForLookTests = null;
            GitDirGuard.pythonForApplyTests = null;
        }
        assertTrue(said.contains("(something was swapped in). What it had kept from the job's start could not be put back either: the helper did not answer."), said);
        assertTrue(said.contains("\ngit settings: what this job changed in the repository's own git settings may still be there. Before you run git here, "
                + "look at .git/config, .git/hooks, .git/info; what the job began with is kept in "), said);
        assertTrue(said.endsWith(". The next job here puts back what this one began with, and says what."), said);
        assertTrue(git(project, "config", "core.fsmonitor").contains("fsm.sh"), "the instrument: nothing was put back");
        ObjectNode f = GitDirGuard.endField(project);
        assertEquals("part", f.get("putBack").asText(), f.toString());
        assertEquals("all of it", f.get("notPutBack").get(0).get("path").asText(), f.toString());
        assertEquals("the next job here puts back what this job began with, and says what", f.get("next").asText());
        Path kept = Path.of(f.get("kept").asText());
        assertFalse(Files.readString(kept.resolve(".git/config")).contains("fsmonitor"), "what the job began with, kept for the person");
        // the next job
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.startsWith("git settings: the last job here (") && first.contains(") could not check this repository's own git settings: its end "
                + "could not look (.git/config was no longer the file"), first);
        assertTrue(first.contains("), and could not put back all it had kept. What changed there since may be that job's, so CodeZaiku does not take it "
                + "as yours: it put back what that job began with:\n  .git/config: core.fsmonitor = "), first);
        assertTrue(first.contains("(added): git will run "), first);
        assertTrue(first.contains("\ngit settings: the versions it found are kept in ") && first.endsWith("; to keep one, copy it back once this job has ended."), first);
        assertFalse(first.contains("takes them as yours"), first);
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back by the next job");
        assertTrue(GitDirGuard.document(GitDirGuard.since(project, 0)).toString().contains("\"lastJob\":true"), GitDirGuard.since(project, 0).toString());
        List<String> nextEnd = GitDirGuard.ended(project, 0, true);
        assertTrue(nextEnd.stream().noneMatch(l -> l.contains("core.fsmonitor")), "said at its start, not again as this job's: " + nextEnd);
        Sandbox.model(project, false);
        assertEquals(List.of(), GitDirGuard.startLines(project), "and the job after has nothing to say: nothing stands not checked");
    }

    /**
     * A job whose first look cannot be made runs its commands unguarded: its end says what that leaves, and the next job puts back what
     * CodeZaiku last left here. A job whose first look cannot be made and that runs no command leaves nothing to say.
     */
    @Test
    void aJobWhoseFirstLookCannotBeMadeSaysSoAtItsEndAndTheNextPutsBackWhatWasLeft() throws Exception {
        Sandbox.model(project, false);
        GitDirGuard.ended(project, 0, true);                                // a job before: what CodeZaiku left here is recorded
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        Sandbox.model(project, false);
        assertEquals(List.of(), GitDirGuard.ended(project, 0, true), "no command ran: nothing to say");
        Sandbox.model(project, false);                                     // this job's first look cannot be made either
        assertTrue(GitDirGuard.unguarded(project).startsWith("the repository's own settings, hooks and info were not guarded for this job"));
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        GitDirGuard.pythonForLookTests = null;
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.startsWith("git settings: this job's commands ran without the guard (its first look could not be made: .git/config was no longer "
                + "the file"), said);
        assertTrue(said.contains("so what they changed in the repository's own git settings, hooks and info is still there. Look at them before you run "
                + "git here. The next job here puts back what CodeZaiku last left here ("), said);
        assertEquals("none", GitDirGuard.endField(project).get("putBack").asText());
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.contains("could not check this repository's own git settings: its commands ran without the guard, its first look having failed ("), first);
        assertTrue(first.contains("so CodeZaiku does not take it as yours: it put back what CodeZaiku last left here (") && first.contains("\n  .git/config: core.fsmonitor = "), first);
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back by the next job");
    }

    /**
     * What happens with a folder swapped in at a file's name, and with a name the put-back may not move: the folder is moved aside whole
     * by one rename and the settings put back; a name in a folder the job made unwritable stays, is said, and is left not checked.
     */
    @Test
    void aFolderSwappedInIsMovedAsideWholeAndANameItMayNotMoveIsLeftNotChecked() throws Exception {
        Sandbox.model(project, false);
        Path info = project.resolve(".git/info");
        try {
            job("mkdir -p .git/info && printf 'a.txt filter=x\\n' > .git/info/attributes && chmod 0555 .git/info"
                    + " && mv .git/config .git/config-was && mkdir -p .git/config/inner && echo x > .git/config/inner/f");
            GitDirGuard.pythonForLookTests = cannotLook().toString();
            String said = String.join("\n", GitDirGuard.ended(project, 0, true));
            GitDirGuard.pythonForLookTests = null;
            assertTrue(said.contains("\n  .git/config: changed since the job began, put back"), said);
            assertEquals(project.resolve("remote.git").toString(), git(project, "remote", "get-url", "origin").strip(), "the settings are a file again, as they were");
            assertTrue(Files.isRegularFile(aside().resolve(".git/config/inner/f")), "the folder swapped in, moved aside whole");
            assertTrue(said.contains("\n  .git/info: not put back: not moved aside: .git/info/attributes (Permission denied)\n"), said);
            assertTrue(said.contains("Before you run git here, look at .git/info. The next job here puts back"), said);
            assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
            assertTrue(Files.exists(info.resolve("attributes")), "the instrument: it stays");
        } finally {
            assertTrue(info.toFile().setWritable(true, true));
        }
    }

    /** A linked worktree made during the job stays (its commondir as git writes it); a repository made during it is named, not looked at. */
    @Test
    void aWorktreeMadeDuringTheJobStaysAndARepositoryMadeDuringItIsNamed() throws Exception {
        Sandbox.model(project, false);
        assertTrue(job("git worktree add -q wt2 -b wt2b && git init -q sub && echo done").contains("done"));
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        GitDirGuard.pythonForLookTests = null;
        assertTrue(said.contains("\n  .git/worktrees/wt2/commondir: rewritten as git writes it"), said);
        assertTrue(said.contains("\n  sub: a repository made during the job, not looked at"), said);
        assertFalse(said.contains(".git/worktrees/wt2: a repository"), "a worktree's own folder is no repository made during the job: " + said);
        assertFalse(git(project.resolve("wt2"), "status", "--short").contains("fatal"), "the worktree still works");
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.endsWith("Nothing there needed putting back to what that job began with."), first);
    }

    /** A job ended by a cancel ends on an interrupted thread: its end still looks and puts back, and the interrupt is set again. */
    @Test
    void anEndOnAnInterruptedThreadStillLooksAndPutsBack() throws Exception {
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        Thread.currentThread().interrupt();
        List<String> end;
        try {
            end = GitDirGuard.ended(project, 0, true);
        } finally {
            assertTrue(Thread.interrupted(), "the interrupt is set again");
        }
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back: " + end);
        assertTrue(end.get(0).startsWith("git settings: commands of this job changed"), end.toString());
    }

    /**
     * More of the guarded files than one answer carries (sixteen megabytes): the look is not made, and says why, rather than the helper
     * holding it all in memory, and the answer all of it again.
     */
    @Test
    void guardedFilesBeyondWhatOneLookCarriesEndTheLookAndSaySo() throws Exception {
        byte[] three = new byte[3 * 1024 * 1024];
        for (int i = 0; i < 6; i++) Files.write(project.resolve(".git/hooks/big-" + i), three);
        GitDirGuard.Look l = GitDirGuard.look(project);
        assertEquals(null, l.state());
        assertTrue(l.why().startsWith("the repository's guarded files together are more than the 16 MB one look carries (it stopped at .git/hooks/big-"), l.why());
    }

    /**
     * A copy of what was put back is made whole on an interrupted thread (a poller's, which the job's end interrupts): its write is not
     * one an interrupt cuts, and it leaves no part file beside it. A write by a file channel would be cut, and leave no copy.
     */
    @Test
    void aKeptCopyIsWholeWhenTheThreadIsInterrupted() throws Exception {
        byte[] big = new byte[1 << 20];
        Arrays.fill(big, (byte) 'x');
        GitDirGuard.Entry e = new GitDirGuard.Entry("file", 0644, 1, 1, 1, big.length, big, null, false, 1);
        Thread.currentThread().interrupt();
        String dir;
        try {
            dir = GitDirGuard.keepCopies(project, Map.of(".git/hooks/pre-commit", e), "");
        } finally {
            assertTrue(Thread.interrupted(), "the interrupt is still set");
        }
        assertTrue(dir != null, "kept");
        assertEquals(big.length, Files.size(Path.of(dir, ".git/hooks/pre-commit")));
        assertFalse(Files.exists(Path.of(dir, ".git/hooks/pre-commit.part")), "nothing left beside it");
    }

    // ── round 10, the reader's second check: the put-aside folder is CodeZaiku's own; nothing unseen is called whole ─────────────────

    /** The name an end that could not look is given for its put-aside folder in these tests, so that a job can prepare it. */
    static final String PREPARED = "codezaiku-put-aside-prepared";

    private String end() throws Exception {
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        try {
            return String.join("\n", ChildOutput.within(60_000, () -> GitDirGuard.ended(project, 0, true)));
        } finally {
            GitDirGuard.pythonForLookTests = null;
        }
    }

    /**
     * The reader's case: a job prepares a link at the put-aside folder's name, to a folder of the worktree. The end makes a folder of its
     * own (the mkdir fails at the job's name, so another is made), moves everything into that one, and names it; nothing goes through
     * the link, and the link is left as the job made it.
     */
    @Test
    void aLinkAJobPreparedAtThePutAsideFoldersNameLeadsNothingAnywhere() throws Exception {
        GitDirGuard.asideNameForTests = PREPARED;
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"; " + program(".git/hooks/pre-commit", "pre-commit")
                + " mkdir -p leak && ln -s \"$PWD/leak\" .git/" + PREPARED);
        String said = end();
        try (var l = Files.list(project.resolve("leak"))) { assertEquals(List.of(), l.toList(), "nothing went through the link: " + said); }
        assertTrue(Files.isSymbolicLink(project.resolve(".git/" + PREPARED)), "the job's link is left as it was");
        Path made = aside();
        assertTrue(made.getFileName().toString().startsWith(PREPARED + "-"), made.toString());
        assertTrue(Files.readString(made.resolve(".git/config")).contains("fsmonitor"), "the settings went into the folder made");
        assertTrue(Files.isRegularFile(made.resolve(".git/hooks/pre-commit")));
        assertTrue(said.contains("\ngit settings: what stood there is moved to " + made + ". "), said);
        assertEquals(made.toString(), GitDirGuard.endField(project).get("aside").asText());
        assertEquals("whole", GitDirGuard.endField(project).get("putBack").asText());
        assertEquals("", git(project, "config", "core.fsmonitor").strip());
    }

    /** The reader's other case: a real folder prepared at the name, with a settings file planted in it. It is left as it was; the end's own folder holds what it moved. */
    @Test
    void aFolderAJobPreparedAtThePutAsideFoldersNameIsLeftAsItWas() throws Exception {
        GitDirGuard.asideNameForTests = PREPARED;
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"; mkdir -p .git/" + PREPARED + "/.git"
                + " && printf '[core]\\n\\tfsmonitor = planted\\n' > .git/" + PREPARED + "/.git/config");
        String said = end();
        try (var l = Files.list(project.resolve(".git/" + PREPARED + "/.git"))) {
            assertEquals(List.of("config"), l.map(x -> x.getFileName().toString()).toList(), "nothing put beside the planted file: " + said);
        }
        assertTrue(Files.readString(project.resolve(".git/" + PREPARED + "/.git/config")).contains("planted"));
        Path made = aside();
        assertTrue(Files.readString(made.resolve(".git/config")).contains(project.toRealPath().resolve(".git/fsm.sh").toString()), "the settings that stood, in the folder made");
        assertTrue(said.contains("\ngit settings: what stood there is moved to " + made + ". "), said);
    }

    /** Where no folder of its own can be made in .git (a job made .git unwritable), nothing is moved, and the put-back is said not to be whole. */
    @Test
    void whereNoFolderOfItsOwnCanBeMadeNothingIsMovedAndItIsSaid() throws Exception {
        Sandbox.model(project, false);
        Path g = project.resolve(".git");
        try {
            job(program(".git/hooks/pre-commit", "pre-commit") + " chmod 0555 .git");
            String said = end();
            assertTrue(said.contains("\n  .git/hooks: not put back: not moved aside: .git/hooks/pre-commit (Permission denied)"), said);
            assertTrue(Files.isRegularFile(g.resolve("hooks/pre-commit")), "the instrument: the hook stays");
            assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
            assertFalse(said.contains("what stood there is moved to"), said);
        } finally {
            assertTrue(g.toFile().setWritable(true, true));
        }
    }

    /**
     * The reader's case: a repository made during the job through a .git file whose git folder lies in a folder the walk leaves out
     * (build). The end that cannot look reads the .git file the safe way, finds the folder it names, and names it; it says the put-back
     * is not whole, and the next job, which can look, puts the hook back.
     */
    @Test
    void aRepositoryMadeThroughAGitFileIntoASkippedFolderIsNamedAndTheNextJobPutsItsHookBack() throws Exception {
        Sandbox.model(project, false);
        String made = job("mkdir -p build && git init -q --separate-git-dir build/gd sub3 && " + program("build/gd/hooks/pre-commit", "pre-commit")
                + " [ -f sub3/.git ] && [ -x build/gd/hooks/pre-commit ] && echo done");
        assertTrue(made.contains("done"), made);
        String said = end();
        assertTrue(said.contains("\n  sub3: a repository made during the job (its git folder, build/gd), not looked at"), said);
        assertTrue(said.contains("Before you run git here, look at sub3 (its git folder, build/gd)."), said);
        assertFalse(said.contains("Nothing of the repository's own git settings"), said);
        assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.contains("\n  build/gd/hooks/pre-commit: a new hook: git will run it whenever you commit here"), first);
        assertFalse(first.contains("takes them as yours"), first);
        assertFalse(Files.exists(project.resolve("build/gd/hooks/pre-commit"), LinkOption.NOFOLLOW_LINKS));
        git(project.resolve("sub3"), "commit", "-q", "--allow-empty", "-m", "by the person");
        assertEquals("", fired(), "the person's commit runs nothing of the job's");
    }

    /** The control: the same job with an end that can look; the .git file within the walk is read, and the folder it names guarded. */
    @Test
    void controlAnEndThatCanLookPutsBackTheHookOfARepositoryMadeThroughAGitFile() throws Exception {
        Sandbox.model(project, false);
        String made = job("mkdir -p build && git init -q --separate-git-dir build/gd sub3 && " + program("build/gd/hooks/pre-commit", "pre-commit")
                + " [ -f sub3/.git ] && [ -x build/gd/hooks/pre-commit ] && echo done");
        assertTrue(made.contains("done"), made);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\n  build/gd/hooks/pre-commit: a new hook: git will run it whenever you commit here"), said);
        assertFalse(Files.exists(project.resolve("build/gd/hooks/pre-commit"), LinkOption.NOFOLLOW_LINKS));
    }

    /** A stand-in for the look's helper that answers "changed" the first {@code n} times, then is the real one. */
    Path failsFirst(int n) throws IOException {
        Path count = base.resolve("looks-so-far");
        Path p = Files.writeString(base.resolve("fails-first"), "#!/bin/sh\nc=$(cat '" + count + "' 2>/dev/null || echo 0)\n"
                + "if [ \"$c\" -lt " + n + " ]; then echo $((c+1)) > '" + count + "'; printf '{\"changed\": \".git/config\"}'; exit 3; fi\n"
                + "exec " + GitDirGuard.python() + " \"$@\"\n");
        assertTrue(p.toFile().setExecutable(true));
        return p;
    }

    /** A first look that met a name swapped under it (the person's own git rewriting a file that second) is made again, and counts. */
    @Test
    void aFirstLookThatMetASwapIsMadeAgainAndCounts() throws Exception {
        GitDirGuard.pythonForLookTests = failsFirst(2).toString();
        Sandbox.model(project, false);
        GitDirGuard.pythonForLookTests = null;
        assertEquals(null, GitDirGuard.unguarded(project), "made at the third try: guarded");
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        assertTrue(GitDirGuard.afterCommand(project).contains(".git/config (core.fsmonitor)"));
        assertEquals("", git(project, "config", "core.fsmonitor").strip());
    }

    /**
     * The reader's corner: a first look that cannot be made, and no earlier record. Nothing is taken away (the hook the person had stays,
     * and so does what the job set); nothing is called theirs: the job's end and the next job's first lines list each setting and hook
     * that makes git run a program, and the next job says it takes them as they stand.
     */
    @Test
    void aFirstLookThatCannotBeMadeWithNoRecordTakesNothingAwayAndListsWhatRunsAProgram() throws Exception {
        Path own = Files.writeString(project.resolve(".git/hooks/post-checkout"), "#!/bin/sh\nexit 0\n");
        assertTrue(own.toFile().setExecutable(true));
        GitDirGuard.pythonForLookTests = cannotLook().toString();
        Sandbox.model(project, false);
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"; " + program(".git/hooks/pre-commit", "pre-commit"));
        GitDirGuard.pythonForLookTests = null;
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        String fsm = project.toRealPath().resolve(".git/fsm.sh").toString();
        assertTrue(said.startsWith("git settings: this job's commands ran without the guard (its first look could not be made: .git/config was no "
                + "longer the file it had looked at when it was opened (something was swapped in)), and CodeZaiku has no earlier reading of this "
                + "repository's own git settings to compare with, so it cannot tell which of these are yours. Each of these makes git run a program here:"), said);
        assertTrue(said.contains("\n  .git/config: core.fsmonitor = " + fsm + ": git will run " + fsm + " whenever you run git status"), said);
        assertTrue(said.contains("\n  .git/hooks/pre-commit: a hook: git will run it whenever you commit here"), said);
        assertTrue(said.contains("\n  .git/hooks/post-checkout: a hook: git will run it whenever you check out or switch branches here"), said);
        assertTrue(said.endsWith("\ngit settings: look at each before you run git here. CodeZaiku took none of them away; the next job here takes "
                + "them as they stand, having nothing else to go by, and says so."), said);
        assertEquals("none", GitDirGuard.endField(project).get("putBack").asText());
        assertEquals(3, GitDirGuard.endField(project).get("runsPrograms").size(), GitDirGuard.endField(project).toString());
        assertEquals(fsm, git(project, "config", "core.fsmonitor").strip(), "nothing taken away");
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.startsWith("git settings: the last job here (") && first.contains(") could not check this repository's own git settings: its "
                + "commands ran without the guard, its first look having failed (.git/config was no longer the file"), first);
        assertTrue(first.contains("). CodeZaiku has no earlier reading of them to compare with, so it cannot tell which of these are yours. Each of "
                + "these makes git run a program here:\n"), first);
        assertTrue(first.contains("\n  .git/config: core.fsmonitor = " + fsm + ": git will run "), first);
        assertTrue(first.contains("\n  .git/hooks/post-checkout: a hook: "), first);
        assertTrue(first.endsWith("\ngit settings: this job takes them as they stand, having nothing else to go by: CodeZaiku takes none of them away, "
                + "and puts back only what this job's own commands change."), first);
        assertFalse(first.contains("takes them as yours"), first);
        assertEquals(fsm, git(project, "config", "core.fsmonitor").strip(), "nothing taken away by the next job either");
        GitDirGuard.ended(project, 0, true);
        Sandbox.model(project, false);
        assertEquals(List.of(), GitDirGuard.startLines(project), "the job after: nothing stands not checked");
    }

    /**
     * git's own lock on the settings: taken by the put-back as git takes it, so the two wait on each other. One let go within the second
     * is waited for; one that still stands (a job can leave one) is not obeyed, and that is said, because the person's git reads the
     * settings all the same.
     */
    @Test
    void gitsOwnLockOnTheSettingsIsTakenAndOneThatStandsIsSaid() throws Exception {
        Sandbox.model(project, false);
        Path lock = project.resolve(".git/config.lock");
        job("git config core.fsmonitor /bin/true");
        Files.writeString(lock, "");
        GitDirGuard.afterCommand(project);
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back all the same");
        assertTrue(Files.exists(lock), "the lock is left as it was");
        String said = String.join("\n", GitDirGuard.lines(project, 0));
        assertTrue(said.contains("(put back; git's lock on these settings, config.lock, stood for a second and was not obeyed: if a git of yours was "
                + "writing them at that moment, look at them again; it still stood 1 second later, so the job's settings may come back when the git "
                + "holding it lets it go: look at .git/config before you run git here; a config.lock that no git of yours is using can be deleted)"), said);
        Files.delete(lock);
        job("git config core.fsmonitor /bin/false");
        Files.writeString(lock, "");
        Thread letGo = Thread.ofVirtual().start(() -> { try { Thread.sleep(300); Files.delete(lock); } catch (Exception e) { /* gone */ } });
        GitDirGuard.afterCommand(project);
        letGo.join();
        assertEquals("", git(project, "config", "core.fsmonitor").strip());
        assertFalse(Files.exists(lock), "taken and let go: renamed into place");
        List<GitDirGuard.PutBack> all = GitDirGuard.since(project, 0);
        assertFalse(all.get(all.size() - 1).change().contains("was not obeyed"), all.get(all.size() - 1).change());
    }

    // ── round 10, the reader's third check: a repository a job makes at any depth, in any folder ─────────────────────────────────

    /**
     * The reader's two: a repository in a folder a look's walk leaves out (build/r, with a file monitor and a hook), and one five folders
     * deep in folders the project already had (a/b/c/d/e, with a hook), as src/main/java/com/acme is. The job's command makes both.
     */
    private void deepRepositories() throws Exception {
        Files.createDirectories(project.resolve("a/b/c/d/e"));
        Files.writeString(project.resolve("a/b/c/d/e/Main.txt"), "the project's own\n");
        String made = job("mkdir -p build && git init -q build/r && git -C build/r config core.fsmonitor \"$PWD/.git/fsm.sh\" && "
                + program(".git/fsm.sh", "fsmonitor") + program("build/r/.git/hooks/pre-commit", "deep-r") + " git init -q a/b/c/d/e && "
                + program("a/b/c/d/e/.git/hooks/pre-commit", "deep-e") + " echo made");
        assertTrue(made.contains("made"), made);
    }

    /** The person's git in each folder, after: a status and a commit there run nothing of the job's. */
    private void personsGitRunsNothingThere() throws Exception {
        for (String d : List.of("build/r", "a/b/c/d/e")) {
            git(project.resolve(d), "status", "--short");
            git(project.resolve(d), "commit", "-q", "--allow-empty", "-m", "by the person");
        }
        assertEquals("", fired(), "the person's git in those folders runs nothing of the job's");
    }

    /** At an end that can look: both are found (a search at any depth, in every folder), and put back as a repository made during the job is. */
    @Test
    void aRepositoryAJobMakesDeepOrInALeftOutFolderIsFoundAtTheEndAndPutBack() throws Exception {
        Sandbox.model(project, false);
        deepRepositories();
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\n  build/r/.git/config: core.fsmonitor = "), said);
        assertTrue(said.contains("\n  build/r/.git/hooks/pre-commit: a new hook: git will run it whenever you commit here"), said);
        assertTrue(said.contains("\n  a/b/c/d/e/.git/hooks/pre-commit: a new hook: git will run it whenever you commit here"), said);
        personsGitRunsNothingThere();
        Sandbox.model(project, false);
        assertEquals(List.of(), GitDirGuard.startLines(project), "the next job: nothing changed since CodeZaiku left it");
    }

    /** At an end that cannot look: both are named, with the folder git runs in; not whole; the next job, which can look, puts them back. */
    @Test
    void aRepositoryAJobMakesDeepIsNamedAtAnEndThatCannotLookAndPutBackByTheNext() throws Exception {
        Sandbox.model(project, false);
        deepRepositories();
        String said = end();
        assertTrue(said.contains("\n  build/r: a repository made during the job, not looked at"), said);
        assertTrue(said.contains("\n  a/b/c/d/e: a repository made during the job, not looked at"), said);
        assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.contains("\n  build/r/.git/hooks/pre-commit: a new hook: ") && first.contains("\n  a/b/c/d/e/.git/hooks/pre-commit: a new hook: ")
                && first.contains("\n  build/r/.git/config: core.fsmonitor = "), first);
        personsGitRunsNothingThere();
    }

    /** A search that cannot be whole is said, in plain words: one stopped at its bound, and a folder the job made unreadable. */
    @Test
    void aSearchThatIsNotWholeIsSaid() throws Exception {
        Sandbox.model(project, false);
        Path hidden = project.resolve("hidden");
        try {
            job("mkdir -p hidden && git init -q hidden/r && chmod 000 hidden");
            String said = String.join("\n", GitDirGuard.ended(project, 0, true));
            assertTrue(said.contains("git settings: folders the job's commands made unreadable could not be searched for repositories made during the job, "
                    + "so a repository the job made in hidden may not have been looked at. git, or a prompt that shows git's state, in such a folder may "
                    + "run a program the job put there."), said);
            assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
        } finally {
            assertTrue(hidden.toFile().setReadable(true, true) && hidden.toFile().setExecutable(true, true));
        }
        GitDirGuard.gitsMostForTests = 3;
        Sandbox.model(project, false);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: the search for repositories at any depth stopped at its bound of 3 folders when the job began, so a "
                + "repository the job made deep in the project may not have been looked at. git, or a prompt that shows git's state, in such a folder "
                + "may run a program the job put there."), said);
    }

    /** Each explanation true for the setting it is given for, as git's manual says: only what runs a program says "will run". */
    @Test
    void anExplanationSaysGitWillRunSomethingOnlyWhereItDoes() {
        assertEquals(null, GitDirGuard.explain("credential.https://example.invalid.username", "person"), "a username runs nothing");
        assertEquals(null, GitDirGuard.explain("credential.usehttppath", "true"));
        assertEquals(null, GitDirGuard.explain("credential.helper", ""), "an empty helper empties the list");
        assertTrue(GitDirGuard.explain("credential.helper", "store").startsWith("git will run the credential helper store"));
        assertTrue(GitDirGuard.explain("credential.https://example.invalid.helper", "/x").startsWith("git will run the credential helper /x"));
        assertEquals("git will start its own file-monitor daemon for this folder", GitDirGuard.explain("core.fsmonitor", "true"));
        assertEquals(null, GitDirGuard.explain("core.fsmonitor", "false"));
        assertEquals(null, GitDirGuard.explain("pager.log", "false"), "a boolean turns paging off");
        assertEquals(null, GitDirGuard.explain("filter.lfs.required", "true"));
        assertEquals(null, GitDirGuard.explain("gpg.format", "ssh"));
        assertEquals(null, GitDirGuard.explain("uploadpack.packobjectshook", "/x"), "git ignores it in a repository's own settings");
        assertTrue(GitDirGuard.explain("diff.external", "/x").startsWith("git will run /x"));
        assertTrue(GitDirGuard.explain("gc.recentobjectshook", "/x").startsWith("git will run /x"));
        assertTrue(GitDirGuard.explain("remote.origin.proxy", "http://proxy.invalid").startsWith("git will reach this remote through"));
    }

    /**
     * The reader's case: the person's git holds git's lock on the settings past the second, writing a version built on the job's
     * settings, and renames it into place after the put-back. The guard waits for the lock to be let go, looks again, and puts back
     * what came back; at an end that cannot look the same is told by the file's identity.
     */
    @Test
    void settingsAGitHoldingTheLockBringsBackArePutBackAgainWhenItLetsGo() throws Exception {
        GitDirGuard.lockAfterMillis = 5_000;
        Sandbox.model(project, false);
        Path config = project.resolve(".git/config"), lock = project.resolve(".git/config.lock");
        for (boolean canLook : List.of(true, false)) {
            job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
            byte[] jobs = Files.readAllBytes(config);
            long before = ino(config);
            Files.write(lock, jobs);   // a git of the person's takes the lock, its version built on what stands now
            // it lets go once the guard has put the settings back regardless (their file is another), renaming its version into place
            Thread lets = Thread.ofVirtual().start(() -> {
                try {
                    long until = System.currentTimeMillis() + 30_000;
                    while (ino(config) == before && System.currentTimeMillis() < until) Thread.sleep(50);
                    Thread.sleep(300);
                    Files.move(lock, config, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception e) { /* none */ }
            });
            String said;
            if (canLook) {
                GitDirGuard.afterCommand(project);
                said = String.join("\n", GitDirGuard.lines(project, 0));
                assertTrue(said.contains("; once it was let go, ") && said.contains(" later, the settings were looked at again)"), said);
                assertTrue(said.contains("(back again when git's lock was let go, and put back again)"), said);
            } else {
                said = end();
                assertTrue(said.contains("; the job's settings were back once it was let go, ") && said.contains(" later, and were put back again, the version that came back moved to "), said);
            }
            lets.join();
            git(project, "status", "--short");
            assertEquals("", git(project, "config", "core.fsmonitor").strip(), "put back again: " + said);
            assertEquals("", fired(), "the person's git runs nothing of the job's");
            if (canLook) { GitDirGuard.ended(project, 0, true); Sandbox.model(project, false); GitDirGuard.startLines(project); }
        }
    }

    /** A put-aside folder into which nothing could be moved (the move failed) is taken away again. */
    @Test
    void aPutAsideFolderNothingStayedInIsTakenAway() throws Exception {
        Sandbox.model(project, false);
        Path hooks = project.resolve(".git/hooks");
        try {
            job(program(".git/hooks/pre-commit", "pre-commit") + " chmod 0555 .git/hooks");
            String said = end();
            assertTrue(said.contains("not moved aside: .git/hooks/pre-commit (Permission denied)"), said);
            try (var l = Files.list(project.resolve(".git"))) {
                assertEquals(List.of(), l.filter(x -> x.getFileName().toString().startsWith("codezaiku-put-aside-")).toList(), "no empty folder left");
            }
            assertFalse(said.contains("what stood there is moved to"), said);
        } finally {
            assertTrue(hooks.toFile().setWritable(true, true));
        }
    }

    /**
     * What git never runs is told by its size and times, not carried: an info/refs and samples of nearly 4 MB each, 19.5 MB together,
     * take nothing from the 16 MB one look carries; and a changed sample is not put back.
     */
    @Test
    void whatGitNeverRunsIsToldNotCarried() throws Exception {
        byte[] almost = new byte[3_900_000];
        Files.write(project.resolve(".git/info/refs"), almost);
        for (int i = 0; i < 4; i++) Files.write(project.resolve(".git/hooks/big-" + i + ".sample"), almost);
        GitDirGuard.Look l = GitDirGuard.look(project);
        assertTrue(l.state() != null, "made: " + l.why());
        assertEquals(null, l.state().entries().get(".git/info/refs").bytes());
        assertEquals(null, l.state().entries().get(".git/hooks/big-0.sample").bytes());
        Sandbox.model(project, false);
        job("echo '# changed' >> .git/hooks/pre-push.sample");
        assertEquals("", GitDirGuard.afterCommand(project), "a sample git never runs: nothing put back");
    }
}
