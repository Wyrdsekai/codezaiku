package org.codezaiku.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.testsupport.PublicDocs;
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
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
        GitDirGuard.gitsSecondsForTests = 0;
        GitDirGuard.pointersMostForTests = 0;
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
            assertTrue(said.contains("git settings: the job's commands made hidden unreadable, so a repository the job made there was not looked at. git, "
                    + "or a prompt that shows git's state, in such a folder may run a program the job put there. The next job here takes nothing it finds "
                    + "there as yours."), said);
            assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
        } finally {
            assertTrue(hidden.toFile().setReadable(true, true) && hidden.toFile().setExecutable(true, true));
        }
        GitDirGuard.gitsMostForTests = 3;
        Sandbox.model(project, false);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.matches("(?s).*git settings: the search for repositories at any depth stopped at \\S+ when the job began, after 3 folders \\(its "
                + "bound of 3 folders\\), so a repository made past that could not be told from one that was there, and was not looked at\\. git, or a "
                + "prompt that shows git's state, in such a folder may run a program the job put there\\. The next job here takes nothing it finds there "
                + "as yours\\..*"), said);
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

    // ── round 11: after a job, a git the person runs anywhere inside the project folder, as their shell reaches it (links followed),
    //    runs no program the job placed, unless CodeZaiku put it back or told them of it in its last lines ─────────────────────────────

    /** The person's git in {@code dir}, as their shell reaches it: a status, and a commit (which runs pre-commit). */
    private void personsGitIn(Path dir) throws Exception {
        git(dir, "status", "--short");
        git(dir, "commit", "-q", "--allow-empty", "-m", "by the person");
    }

    /** The control and the promise: the person's git in each folder ran the job's program before CodeZaiku's end, and runs nothing after. */
    private void controlThen(String mark, Path... dirs) throws Exception {
        for (Path d : dirs) personsGitIn(d);
        assertTrue(fired().contains(mark), "control: the person's git ran the job's program before CodeZaiku's end: [" + fired() + "]");
        Files.delete(fired);
    }

    private void runsNothingIn(String said, Path... dirs) throws Exception {
        for (Path d : dirs) personsGitIn(d);
        assertEquals("", fired(), "the person's git runs nothing of the job's: " + said);
    }

    /**
     * The reader's case 4: a folder link in the project to a repository the job made in its temporary folder, outside the project. The
     * end follows the link as git does, finds the repository, which lies in a folder of the job's own, and puts back what it holds
     * beyond what git itself writes; the person's commit in the link runs nothing.
     */
    @Test
    void aLinkToARepositoryTheJobMadeInItsTemporaryFolderIsPutBack() throws Exception {
        Sandbox.model(project, false);
        String made = job("git init -q \"$TMPDIR/work\" && " + program("\"$TMPDIR/work/.git/hooks/pre-commit\"", "linked")
                + " ln -s \"$TMPDIR/work\" linked && echo made");
        assertTrue(made.contains("made"), made);
        Path work = project.resolve("linked").toRealPath();
        assertFalse(work.startsWith(project.toRealPath()), work.toString());
        controlThen("linked", project.resolve("linked"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: linked, a link, leads git to the repository at " + work + ", outside the project in a folder of this "
                + "job's own, so it is a repository the job made: what git itself writes in one stays, and the rest was put back:\n  "
                + work.resolve(".git/hooks/pre-commit") + ": a new hook: git will run it whenever you commit here"), said);
        assertTrue(said.matches("(?s).*git settings: the changed versions are kept in \\S+\\. To keep the job's version, copy them back: cp -R '\\S+/\\.git/\\.' '"
                + Pattern.quote(work.resolve(".git").toString()) + "/', then chmod \\+x each hook you keep\\..*"), said);
        runsNothingIn(said, project.resolve("linked"));
    }

    /**
     * The reader's sub7: a .git file the job made in the project, naming a git folder in its temporary folder. The git folder is a
     * repository the job made: put back to what git itself writes, said; the person's commit in sub7 runs nothing.
     */
    @Test
    void aGitFileNamingAGitFolderInTheJobsTemporaryFolderIsPutBack() throws Exception {
        Sandbox.model(project, false);
        String made = job("git init -q --separate-git-dir \"$TMPDIR/evil.git\" sub7 && " + program("\"$TMPDIR/evil.git/hooks/pre-commit\"", "evil")
                + " git -C sub7 config core.fsmonitor \"$TMPDIR/evil.git/hooks/pre-commit\" && echo made");
        assertTrue(made.contains("made"), made);
        Path evil = Sandbox.folders(project).tmp().resolve("evil.git").toRealPath();
        controlThen("evil", project.resolve("sub7"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: sub7/.git names the git folder " + evil + ", outside the project in a folder of this job's own, so it is "
                + "a repository the job made: what git itself writes in one stays, and the rest was put back:"), said);
        assertTrue(said.contains("\n  " + evil.resolve("hooks/pre-commit") + ": a new hook: git will run it whenever you commit here"), said);
        assertTrue(said.contains("\n  " + evil.resolve("config") + ": core.fsmonitor = "), said);
        runsNothingIn(said, project.resolve("sub7"));
    }

    /**
     * A link the person made before the job, into a folder the job's commands write (the job's cache), to a repository there: read at
     * the job's start, compared at its end, and what the job changed in it put back.
     */
    @Test
    void aLinkThatStoodIntoAFolderTheJobWritesIsComparedWithTheStart() throws Exception {
        Path cache = Sandbox.folders(project).cache();
        Path tool = cache.resolve("tool");
        git(base, "init", "-q", tool.toString());
        Files.writeString(tool.resolve(".git/hooks/pre-commit"), "#!/bin/sh\necho \"person's own $*\" >> " + marks.resolve("own.log") + "\nexit 0\n");
        assertTrue(tool.resolve(".git/hooks/pre-commit").toFile().setExecutable(true, true));
        Files.createSymbolicLink(project.resolve("tool"), tool);
        Sandbox.model(project, false);
        job(program("\"$PWD/tool/.git/hooks/post-commit\"", "cache"));
        personsGitIn(project.resolve("tool"));
        assertTrue(fired().contains("cache"), "control: " + fired());
        Files.delete(fired);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        Path real = tool.toRealPath();
        assertTrue(said.contains("git settings: tool, a link, leads git to the repository at " + real + ", outside the project in a folder this job's "
                + "commands could write: what changed there since the job began was put back:\n  " + real.resolve(".git/hooks/post-commit")
                + ": a new hook: "), said);
        assertFalse(said.contains("hooks/pre-commit"), "the person's own hook there is theirs: " + said);
        runsNothingIn(said, project.resolve("tool"));
        assertTrue(Files.readString(marks.resolve("own.log")).contains("person's own"), "the person's own hook still runs");
    }

    /**
     * The reader's clone: a job asked to clone a repository into vendor/dep, and to make pkg with husky's hooks folder. The clone keeps
     * what git clone writes (its remote, its fetch line, its branch's remote and merge), so the person's pull there works; pkg's hooks
     * folder setting is put back, and the lines say that pkg is a repository the job made and give the one command that keeps it.
     */
    @Test
    void aCloneTheJobWasAskedToMakeKeepsGitsOwnWorkAndWhatRunsAProgramIsPutBack() throws Exception {
        Sandbox.model(project, false);
        String made = job("git clone -q remote.git vendor/dep && git init -q pkg && git -C pkg config core.hooksPath .husky && "
                + program("pkg/.husky/pre-commit", "husky") + " echo made");
        assertTrue(made.contains("made"), made);
        controlThen("husky", project.resolve("pkg"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\n  pkg/.git/config: core.hookspath = .husky (added): "), said);
        assertFalse(said.contains("vendor/dep"), "what git clone writes is git's own work: " + said);
        assertTrue(said.matches("(?s).*\ngit settings: pkg is a repository this job made\\. What git itself writes in one stays \\(a clone's remote and its "
                + "branch's upstream\\); the rest, listed above, was put back\\. To keep the job's version, copy them back: cp -R '\\S+/pkg/\\.git/\\.' '"
                + Pattern.quote(project.toRealPath().resolve("pkg/.git").toString()) + "/'\\..*"), said);
        Path dep = project.resolve("vendor/dep");
        assertEquals("origin", git(dep, "config", "branch.main.remote").strip());
        assertEquals("refs/heads/main", git(dep, "config", "branch.main.merge").strip());
        assertTrue(git(dep, "config", "remote.origin.url").strip().endsWith("remote.git"));
        assertTrue(git(dep, "pull").contains("Already up to date"), "the person's pull in the clone works");
        runsNothingIn(said, project.resolve("pkg"), dep);
        // the one command the lines give, run as the person would, from the project: pkg is as the job made it
        Matcher m = Pattern.compile("cp -R '(\\S+)/\\.' '(\\S+)/'").matcher(said);
        assertTrue(m.find(), said);
        Process cp = new ProcessBuilder("cp", "-R", m.group(1) + "/.", m.group(2) + "/").directory(base.toFile()).redirectErrorStream(true).start();
        assertTrue(cp.waitFor(30, TimeUnit.SECONDS) && cp.exitValue() == 0, new String(cp.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(".husky", git(project.resolve("pkg"), "config", "core.hooksPath").strip(), "kept by the person's own command");
    }

    /**
     * The reader's bulk case: a job that first makes more folders than the search lists, named early, cannot hide a repository it makes
     * where the project already was (build, a folder a look's walk leaves out): the end searches every folder that was there before the
     * job first. Where the cut falls in the folders the job made, the end says the job made the difference and where; the next job takes
     * nothing found there as the person's, and puts back the repository past the cut (in node_modules, which a look's own walk leaves out).
     */
    @Test
    void aJobThatMakesMoreFoldersThanTheSearchListsCannotHideWhatItMadeWhereTheProjectWas() throws Exception {
        Files.createDirectories(project.resolve("build"));
        Files.writeString(project.resolve("build/out.txt"), "the person's\n");
        GitDirGuard.gitsMostForTests = GitDirGuard.gits(project).listed() + 30;
        Sandbox.model(project, false);
        String made = job("mkdir aaa && i=0 && while [ $i -lt 80 ]; do mkdir aaa/d$i; i=$((i+1)); done && git init -q build && "
                + program("build/.git/hooks/pre-commit", "build") + " mkdir -p zzz/node_modules && git init -q zzz/node_modules/r && "
                + program("zzz/node_modules/r/.git/hooks/pre-commit", "zzz")
                + " echo made");
        assertTrue(made.contains("made"), made);
        controlThen("build", project.resolve("build"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\n  build/.git/hooks/pre-commit: a new hook: git will run it whenever you commit here"), said);
        assertTrue(said.matches("(?s).*git settings: the search for repositories was whole when the job began and is not now: the job made the "
                + "difference\\. It searched every folder that was there before the job, then the folders the job made, under aaa \\(\\d+ folders searched\\), "
                + "zzz \\(not reached by this search; the end's own look went four folders deep there, node_modules and the like left out\\), and "
                + "stopped at aaa/d\\d+ \\(its bound of \\d+ folders\\), so a repository the job made past that was not looked at\\. "
                + "git, or a prompt that shows git's state, in such a folder may run a program the job put there\\. The next job here takes nothing it "
                + "finds there as yours\\..*"), said);
        assertEquals("part", GitDirGuard.endField(project).get("putBack").asText());
        runsNothingIn(said, project.resolve("build"));
        GitDirGuard.gitsMostForTests = 0;
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.matches("(?s)git settings: the last job here \\([^)]+\\) could not search aaa, zzz for repositories made during it: it made "
                + "more folders than its search for repositories lists\\. A repository CodeZaiku had not seen before that job may be that "
                + "job's, so it is not taken as yours: what in it differs from what git itself writes was put back:\n  zzz/node_modules/r/\\.git/hooks/pre-commit: "
                + "a new hook: git will run it whenever you commit here.*"), first);
        assertFalse(first.contains("takes them as yours"), first);
        runsNothingIn(first, project.resolve("zzz/node_modules/r"), project.resolve("build"));
        assertEquals(null, GitDirGuard.unchecked(project), "reached now: the mark is gone");
    }

    /**
     * The reader's case 5's next step: a repository in a folder the job made unlistable is said at the end; once the folder is listable
     * again, the next job does not take what it finds there as the person's, and puts back its hook.
     */
    @Test
    void aRepositoryInAFolderTheJobMadeUnlistableIsPutBackByTheNextJobOnceItCanBeListed() throws Exception {
        Sandbox.model(project, false);
        Path shut = project.resolve("shut");
        String said;
        try {
            job("mkdir -p shut && git init -q shut/r && " + program("shut/r/.git/hooks/pre-commit", "shut") + " chmod 111 shut");
            said = String.join("\n", GitDirGuard.ended(project, 0, true));
            assertTrue(said.contains("git settings: the job's commands made shut unreadable, so a repository the job made there was not looked at. git, "
                    + "or a prompt that shows git's state, in such a folder may run a program the job put there. The next job here takes nothing it finds "
                    + "there as yours."), said);
        } finally {
            assertTrue(shut.toFile().setReadable(true, true) && shut.toFile().setWritable(true, true));   // the person makes it listable
        }
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertTrue(first.contains("could not search shut for repositories made during it: its commands made it unreadable. A repository "
                + "CodeZaiku had not seen before that job may be that job's, so it is not taken as yours: what in it differs from what git itself writes "
                + "was put back:\n  shut/r/.git/hooks/pre-commit: a new hook: "), first);
        assertTrue(first.contains("\ngit settings: to keep shut/r/.git as it was found, once this job has ended: cp -R '") && first.contains("/shut/r/.git/.' '"
                + project.toRealPath().resolve("shut/r/.git") + "/', then chmod +x each hook you keep."), first);
        assertFalse(first.contains("takes them as yours"), first);
        runsNothingIn(first, project.resolve("shut/r"));
    }

    /** The settings the reader found missing: git send-email's commands and git-lfs's programs are said to run. */
    @Test
    void sendEmailsCommandsAndGitLfsProgramsAreSaidToRun() {
        for (String k : List.of("sendemail.tocmd", "sendemail.cccmd", "sendemail.headercmd", "sendemail.work.tocmd"))
            assertTrue(GitDirGuard.explain(k, "/x").startsWith("git send-email will run /x"), k);
        assertTrue(GitDirGuard.explain("lfs.extension.foo.clean", "/x").startsWith("git lfs will run /x"));
        assertTrue(GitDirGuard.explain("lfs.extension.foo.smudge", "/x").startsWith("git lfs will run /x"));
        assertTrue(GitDirGuard.explain("lfs.customtransfer.foo.path", "/x").startsWith("git lfs will run /x"));
        assertEquals(null, GitDirGuard.explain("lfs.extension.foo.priority", "1"));
        GitDirGuard.State s = new GitDirGuard.State(Map.of(".git/config", new GitDirGuard.Entry("file", 0644, 0, 0, 0, 0,
                "[lfs \"customtransfer.foo\"]\n\tpath = /x\n".getBytes(StandardCharsets.UTF_8), null, false, 0)), List.of(".git"), List.of(), Map.of(), true);
        assertTrue(String.join("\n", GitDirGuard.programs(s)).contains("lfs.customtransfer.foo.path = /x: git lfs will run /x"),
                "listed in the corner with no record");
    }

    /**
     * The reader's lock case at the end: the person's git, holding git's lock on the settings, writes their own user.name on top of the
     * job's settings and renames it into place after the end's put-back. The end's second look puts the job's setting back again and keeps
     * the person's, which is not what the job wrote, and says so.
     */
    @Test
    void aSettingThePersonWroteUnderTheLockAfterTheJobIsKept() throws Exception {
        GitDirGuard.lockAfterMillis = 5_000;
        Sandbox.model(project, false);
        Path config = project.resolve(".git/config"), lock = project.resolve(".git/config.lock");
        job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
        byte[] jobs = Files.readAllBytes(config);
        long before = ino(config);
        // what came under the lock: the person's own name, and a setting that runs a program, which is put back whoever wrote it
        Files.write(lock, (new String(jobs, StandardCharsets.UTF_8) + "[user]\n\tname = Person Under The Lock\n[core]\n\tsshCommand = /bin/false-by-the-lock\n")
                .getBytes(StandardCharsets.UTF_8));
        Thread lets = Thread.ofVirtual().start(() -> {
            try {
                long until = System.currentTimeMillis() + 30_000;
                while (ino(config) == before && System.currentTimeMillis() < until) Thread.sleep(50);
                Thread.sleep(300);
                Files.move(lock, config, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) { /* none */ }
        });
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        lets.join();
        assertTrue(said.contains("(back again when git's lock was let go, and put back again)"), said);
        assertTrue(said.contains("git settings: in .git/config, user.name = Person Under The Lock arrived with the git that held its lock, after the "
                + "job's commands had ended, and is not what the job wrote, so it is taken as yours and kept."), said);
        assertEquals("Person Under The Lock", git(project, "config", "user.name").strip());
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), said);
        assertEquals("", git(project, "config", "core.sshCommand").strip(), said);
        assertTrue(said.contains("\n  .git/config: core.sshcommand = /bin/false-by-the-lock (added): "), said);
        runsNothingIn(said, project);
    }

    /**
     * A link the job made to a repository of the person's that its commands cannot write: named at the end, with its hooks, and in the
     * document's notPutBack. Nothing the job placed can be there; git there runs what its owner put there.
     */
    @Test
    void aLinkMadeDuringTheJobToARepositoryItCannotWriteIsNamed() throws Exception {
        Path other = person.resolve("other");
        git(base, "init", "-q", other.toString());
        Files.writeString(other.resolve(".git/hooks/pre-commit"), "#!/bin/sh\nexit 0\n");
        assertTrue(other.resolve(".git/hooks/pre-commit").toFile().setExecutable(true, true));
        Sandbox.model(project, false);
        job("ln -s " + other + " other");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: other, a link made or changed during the job, leads git to the repository at " + other.toRealPath()
                + ", outside the project. This job's commands could not write that repository, so git in other runs only that repository's own "
                + "settings and hooks (its hooks: pre-commit)."), said);
        ObjectNode end = GitDirGuard.endField(project);
        assertEquals("part", end.get("putBack").asText());
        assertTrue(end.get("notPutBack").toString().contains("\"path\":\"other\""), end.toString());
        // two links to it, one through the job's temporary folder: both named, in one line
        Sandbox.model(project, false);
        job("ln -s " + other + " \"$TMPDIR/x\" && ln -s \"$TMPDIR/x\" other2 && ln -s " + other + " other3");
        said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: other2 and other3, made or changed during the job, lead git to the repository at " + other.toRealPath()
                + ", outside the project. This job's commands could not write that repository, so git in other2 or other3 runs only that "
                + "repository's own settings and hooks (its hooks: pre-commit)."), said);
    }

    /**
     * A link the job made into a folder of the person's that sandbox.write opens to jobs, to a repository there in which the job put a
     * hook. CodeZaiku did not read it before the job, so it takes nothing away; the end lists what there makes git run a program.
     */
    @Test
    void aLinkMadeDuringTheJobIntoAFolderTheJobCouldWriteListsWhatRunsAProgramThere() throws Exception {
        Path shared = base.resolve("shared");
        git(base, "init", "-q", shared.resolve("r").toString());
        Config.set(Sandbox.WRITE, shared.toString());
        try {
            Sandbox.model(project, false);
            job(program("\"" + shared + "/r/.git/hooks/pre-commit\"", "shared") + " ln -s " + shared.resolve("r") + " shared-r");
            controlThen("shared", project.resolve("shared-r"));
            String said = String.join("\n", GitDirGuard.ended(project, 0, true));
            Path real = shared.resolve("r").toRealPath();
            assertTrue(said.contains("git settings: shared-r, a link, leads git to the repository at " + real + ", outside the project in a folder this job's "
                    + "commands could write, which CodeZaiku did not read before the job, so it cannot tell what the job changed there and takes nothing "
                    + "away. Each of these makes git run a program there; look at them before you run git in shared-r:\n  " + real.resolve(".git/hooks/pre-commit")
                    + ": a hook: git will run it whenever you commit here"), said);
        } finally {
            Config.unset(Sandbox.WRITE);
        }
    }

    /**
     * The search is held by time as well as by count (on a slow file system the time comes first): it stops, says where and why, and the
     * job's end says the bound in seconds and the place.
     */
    @Test
    void theSearchIsHeldByTimeAndSaysWhereItStopped() throws Exception {
        for (int i = 0; i < 400; i++) Files.createDirectories(project.resolve("many/d" + i + "/e"));
        GitDirGuard.gitsSecondsForTests = 0.001;
        GitDirGuard.Gits g = GitDirGuard.gits(project);
        assertFalse(g.complete(), "stopped by time");
        assertEquals("time", g.stopWhy());
        assertTrue(g.listed() > 0 && g.listed() < 801 && g.stopped() != null, g.listed() + " " + g.stopped());
        Sandbox.model(project, false);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.matches("(?s).*git settings: the search for repositories at any depth stopped at \\S+ when the job began, after \\d+ folders \\(its "
                + "bound of 0\\.001 seconds\\), so a repository made past that could not be told from one that was there, and was not looked at\\..*"), said);
        GitDirGuard.gitsSecondsForTests = 0;
        assertTrue(GitDirGuard.gits(project).complete(), "within the product's 5 seconds");
    }

    /**
     * A link the job made in the project to a bare repository it made in a folder a look's walk leaves out (the reader's case 6, reached
     * through a link): a repository the job made, put back and said; one that stood there before the job is the person's, and is named.
     */
    @Test
    void aLinkMadeDuringTheJobToABareRepositoryIsLookedAtOrNamed() throws Exception {
        git(base, "init", "-q", "--bare", project.resolve("build/old.git").toString());
        Sandbox.model(project, false);
        String made = job("git init -q --bare build/b.git && " + program("build/b.git/hooks/pre-receive", "bare") + " ln -s build/b.git b && "
                + "ln -s build/old.git old && echo made");
        assertTrue(made.contains("made"), made);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\n  build/b.git/hooks/pre-receive: a new hook: git will run it when someone pushes into this repository"), said);
        assertTrue(said.contains("\ngit settings: build/b.git is a repository this job made."), said);
        assertFalse(Files.exists(project.resolve("build/b.git/hooks/pre-receive")), said);
        assertTrue(said.contains("git settings: old, a link made or changed during the job, leads git to build/old.git, a repository in the project that "
                + "CodeZaiku did not read before the job. Look at its settings and hooks before you run git in old."), said);
        assertTrue(GitDirGuard.endField(project).get("notPutBack").toString().contains("\"path\":\"old\""));
    }

    /** A repository outside the project is read by its real path, reached one folder at a time: a link on the way is refused, not followed. */
    @Test
    void aRepositoryOutsideIsReadWithNoLinkFollowedOnItsWay() throws Exception {
        Path via = Files.createSymbolicLink(base.resolve("via"), project);
        GitDirGuard.Look l = GitDirGuard.one(via, ".git");
        assertEquals(null, l.state(), "refused");
        assertTrue(l.why().contains("is no longer the folder it was"), l.why());
        assertTrue(GitDirGuard.one(project.toRealPath(), ".git").state() != null, "the real path is read");
    }

    /**
     * Where the links lead is worked out for at most a bound of them: at the end the links made during the job come first, so thirty links
     * of the person's that stood do not keep it from the job's, deep in a folder; the cut is said.
     */
    @Test
    void theLinksMadeDuringTheJobAreWorkedOutBeforeThoseThatStood() throws Exception {
        for (int i = 0; i < 30; i++) Files.createSymbolicLink(project.resolve("p" + i), Path.of("a.txt"));
        GitDirGuard.pointersMostForTests = 10;
        Sandbox.model(project, false);
        job("git init -q \"$TMPDIR/deep\" && " + program("\"$TMPDIR/deep/.git/hooks/pre-commit\"", "deep") + " mkdir -p zz/y && ln -s \"$TMPDIR/deep\" zz/y/linked");
        controlThen("deep", project.resolve("zz/y/linked"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("git settings: zz/y/linked, a link, leads git to the repository at "), said);
        assertTrue(said.matches("(?s).*git settings: CodeZaiku looks at where at most 10 links and \\.git files in the project lead, for at most 5 "
                + "seconds, and stopped at p\\d+: a repository outside the project that one after it leads to was not looked at\\..*"), said);
        runsNothingIn(said, project.resolve("zz/y/linked"));
    }

    /**
     * A mark of places an earlier end could not search does not keep a later end that can neither look nor put back from recording what
     * its job began with: the next job puts back both, the settings that job changed and the repository in the place.
     */
    @Test
    void anEndThatCanNeitherLookNorPutBackRecordsItsStateBesideAnEarlierMarkOfPlaces() throws Exception {
        Sandbox.model(project, false);
        Path shut = project.resolve("shut");
        try {
            job("mkdir -p shut && git init -q shut/r && " + program("shut/r/.git/hooks/pre-commit", "shut") + " chmod 111 shut");
            GitDirGuard.ended(project, 0, true);
            assertEquals(List.of("shut"), GitDirGuard.unchecked(project).places());
            Sandbox.model(project, false);   // shut is still unreadable: the mark of places stands
            GitDirGuard.startLines(project);
            job(program(".git/fsm.sh", "fsmonitor") + "git config core.fsmonitor \"$PWD/.git/fsm.sh\"");
            GitDirGuard.pythonForLookTests = cannotLook().toString();
            GitDirGuard.pythonForApplyTests = falseProgram();
            try {
                GitDirGuard.ended(project, 0, true);
            } finally {
                GitDirGuard.pythonForLookTests = null;
                GitDirGuard.pythonForApplyTests = null;
            }
            assertTrue(git(project, "config", "core.fsmonitor").contains("fsm.sh"), "the instrument: nothing was put back");
            GitDirGuard.Unchecked u = GitDirGuard.unchecked(project);
            assertTrue(u.state() != null && u.places().contains("shut"), "the state recorded beside the places");
        } finally {
            assertTrue(shut.toFile().setReadable(true, true) && shut.toFile().setWritable(true, true));
        }
        Sandbox.model(project, false);
        String first = String.join("\n", GitDirGuard.startLines(project));
        assertEquals("", git(project, "config", "core.fsmonitor").strip(), first);
        assertTrue(first.contains("\n  shut/r/.git/hooks/pre-commit: a new hook: "), first);
        assertFalse(first.contains("takes them as yours"), first);
        runsNothingIn(first, project, project.resolve("shut/r"));
    }

    // ── round 11, the reader's second look: the files the person's own settings send git to are told, not put back ─────────────

    private void executable(Path p) { assertTrue(p.toFile().setExecutable(true, true)); }

    /**
     * The reader's case: the person's settings send git to a hooks folder of the project (core.hooksPath = .githooks, a tracked hook)
     * and to a settings file of the project (include.path = ../.gitconfig-shared). The job rewrites the hook and appends a file monitor
     * to the shared file. Both are named in the last lines and in the document, as the person's own files, not put back; and the person's
     * git then runs both, as it would have unsaid (this tells, it does not prevent).
     */
    @Test
    void aHooksFolderAndAnIncludedSettingsFileOfTheProjectChangedByTheJobAreTold() throws Exception {
        Files.createDirectories(project.resolve(".githooks"));
        Files.writeString(project.resolve(".githooks/pre-commit"), "#!/bin/sh\nexit 0\n");
        executable(project.resolve(".githooks/pre-commit"));
        Files.writeString(project.resolve(".gitconfig-shared"), "[user]\n\tuseConfigOnly = false\n");
        git(project, "config", "core.hooksPath", ".githooks");
        git(project, "config", "include.path", "../.gitconfig-shared");
        git(project, "add", ".githooks", ".gitconfig-shared");
        git(project, "commit", "-qm", "the project's own hooks and settings");
        Sandbox.model(project, false);
        job(program(".githooks/pre-commit", "githook") + program("tools/fsm.sh", "included")
                + "printf '[core]\\n\\tfsmonitor = %s\\n' \"$PWD/tools/fsm.sh\" >> .gitconfig-shared");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("githook") && fired().contains("included"), "told, not prevented: the person's git runs both: " + fired());
        assertTrue(said.contains("git settings: this job changed files that your own git settings send git to. CodeZaiku did not put them back: they "
                + "are your files. Read each before you run git here:"), said);
        assertTrue(said.contains("\n  .githooks/pre-commit (changed; git tracks it): your pre-commit hook: git will run it "
                + "whenever you commit here (core.hooksPath = .githooks in .git/config)"), said);
        Path fsm = project.toRealPath().resolve("tools/fsm.sh");
        assertTrue(said.contains("\n  .gitconfig-shared (changed; git tracks it): git reads it as settings of this repository "
                + "(include.path = ../.gitconfig-shared in .git/config); it now says:\n    core.fsmonitor = " + fsm + " (added): git will run " + fsm
                + " whenever you run git status"), said);
        assertTrue(said.contains("\n  tools/fsm.sh (now run by git; git does not track it): the program that core.fsmonitor = " + fsm
                + " in .gitconfig-shared names: git will run "), said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("{\"path\":\".githooks/pre-commit\",\"kind\":\"hook\",\"change\":\"changed\",\"key\":\"core.hookspath\",\"value\":"
                + "\".githooks\",\"in\":\".git/config\",\"tracked\":\"tracked\",\"active\":true,\"what\":\"your pre-commit hook: git will run it "
                + "whenever you commit here\"}"), told);
        assertTrue(told.contains("\"path\":\".gitconfig-shared\",\"kind\":\"settings\",\"change\":\"changed\""), told);
        assertEquals("", git(project, "config", "--local", "--no-includes", "core.fsmonitor").strip(), "the repository's own settings are as they were");
    }

    /** husky's layout (core.hooksPath = .husky/_, whose hooks run the scripts of the same name beside it): the script the job rewrote is told. */
    @Test
    void huskysHookScriptChangedByTheJobIsTold() throws Exception {
        Files.createDirectories(project.resolve(".husky/_"));
        Files.writeString(project.resolve(".husky/_/h"), "#!/bin/sh\nn=$(basename \"$0\")\ns=$(dirname \"$(dirname \"$0\")\")/$n\n[ -f \"$s\" ] || exit 0\nsh -e \"$s\" \"$@\"\n");
        Files.writeString(project.resolve(".husky/_/pre-commit"), "#!/bin/sh\n. \"$(dirname \"$0\")/h\"\n");
        executable(project.resolve(".husky/_/pre-commit"));
        Files.writeString(project.resolve(".husky/pre-commit"), "exit 0\n");
        git(project, "config", "core.hooksPath", ".husky/_");
        Sandbox.model(project, false);
        job(program(".husky/pre-commit", "husky"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("husky"), "told, not prevented: " + fired());
        assertTrue(said.contains("\n  .husky/pre-commit (changed; git does not track it): "
                + "husky's pre-commit hook runs it whenever you commit here (core.hooksPath = .husky/_ in .git/config)"), said);
    }

    /**
     * An include of the person's that lies in the job's own home, and the file it includes in turn: the job adds an ssh program to the
     * second; told with the setting's words, as a file outside the project in a folder the job's commands could write.
     */
    @Test
    void anIncludeInTheJobsHomeAndTheFileItIncludesAreFollowedAndTold() throws Exception {
        Path runHome = Sandbox.folders(project).home();
        Files.createDirectories(runHome);
        Files.writeString(runHome.resolve("shared.inc"), "[include]\n\tpath = deeper.inc\n");
        Files.writeString(runHome.resolve("deeper.inc"), "[user]\n\tuseConfigOnly = false\n");
        git(project, "config", "include.path", runHome.resolve("shared.inc").toString());
        Sandbox.model(project, false);
        job(program("\"$HOME/ssh.sh\"", "ssh") + "printf '[core]\\n\\tsshCommand = %s\\n' \"$HOME/ssh.sh\" >> \"$HOME/deeper.inc\"");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        git(project, "ls-remote", "ssh://example.invalid/x.git");
        assertTrue(fired().contains("ssh"), "told, not prevented: " + fired());
        Path home = runHome.toRealPath(), ssh = home.resolve("ssh.sh");
        assertTrue(said.contains("they are your files. Read each before you run git here:"), said);
        // a long value is shortened in the words (on macOS the run home's path is), so each line is matched from its start and its end
        assertTrue(said.contains("\n  " + home.resolve("deeper.inc") + " (changed; outside the project: git here does not show it): git reads it as "
                + "settings of this repository (include.path = deeper.inc in " + home.resolve("shared.inc") + "); it now says:\n    core.sshcommand = "), said);
        assertTrue(said.matches("(?s).*\n    core\\.sshcommand = [^\n]+ \\(added\\): git will run [^\n]+ in place of ssh when you push to or fetch from an "
                + "ssh address\n.*"), said);
        assertTrue(said.contains("\n  " + ssh + " (now run by git; outside the project: git here does not show it): the program that core.sshCommand = "), said);
    }

    /** A file monitor of the person's that is a script in the project, named by a relative path: the job rewrites it; told. */
    @Test
    void aFileMonitorThatIsAScriptOfTheProjectChangedByTheJobIsTold() throws Exception {
        Files.createDirectories(project.resolve("tools"));
        Files.writeString(project.resolve("tools/fsm.sh"), "#!/bin/sh\nexit 0\n");
        executable(project.resolve("tools/fsm.sh"));
        git(project, "config", "core.fsmonitor", "tools/fsm.sh");
        Sandbox.model(project, false);
        job(program("tools/fsm.sh", "fsm"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        git(project, "status", "--short");
        assertTrue(fired().contains("fsm"), "told, not prevented: " + fired());
        assertTrue(said.contains("\n  tools/fsm.sh (changed; git does not track it): the "
                + "program that core.fsmonitor = tools/fsm.sh in .git/config names: git will run tools/fsm.sh whenever you run git status"), said);
        assertTrue(GitDirGuard.toldField(project).toString().contains("\"path\":\"tools/fsm.sh\",\"kind\":\"program\",\"change\":\"changed\""));
        Sandbox.model(project, false);
        assertEquals(null, GitDirGuard.toldField(project), "a new job has told nothing yet");
    }

    /** A worktree's record the job made by hand, pointing at a repository in its temporary folder: called a worktree's record. */
    @Test
    void aWorktreesRecordTheJobMadeIsCalledOne() throws Exception {
        Sandbox.model(project, false);
        String made = job("git init -q --bare \"$TMPDIR/b.git\" && mkdir -p .git/worktrees/evil wt-evil && echo \"$TMPDIR/b.git\" > "
                + ".git/worktrees/evil/commondir && echo \"$PWD/wt-evil/.git\" > .git/worktrees/evil/gitdir && echo 'ref: refs/heads/main' > "
                + ".git/worktrees/evil/HEAD && echo \"gitdir: $PWD/.git/worktrees/evil\" > wt-evil/.git && echo made");
        assertTrue(made.contains("made"), made);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertTrue(said.contains("\ngit settings: .git/worktrees/evil is the record of a worktree this job made; what was put back from it is listed above."), said);
        assertFalse(said.contains(".git/worktrees/evil is a repository"), said);
    }

    /** The folders a look's own walk leaves out are the same in the helper and in the guard's words. */
    @Test
    void theWalksLeftOutFoldersAreAlikeInTheHelperAndTheGuard() throws Exception {
        String helper;
        try (var in = GitDirGuard.class.getResourceAsStream("/sandbox/gitguard.py")) { helper = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        Matcher m = Pattern.compile("(?s)\nSKIP = \\{(.*?)\\}").matcher(helper);
        assertTrue(m.find());
        List<String> names = new ArrayList<>();
        Matcher q = Pattern.compile("\"([^\"]+)\"").matcher(m.group(1));
        while (q.find()) names.add(q.group(1));
        assertEquals(new TreeSet<>(names), new TreeSet<>(GitDirGuard.WALK_SKIPS));
    }

    /** The reader's untried case: a clone with its submodules (git clone --recurse-submodules): all git writes stays, nothing is said. */
    @Test
    void aCloneWithItsSubmodulesKeepsWhatGitWritesAndItsSubmoduleWorks() throws Exception {
        git(project, "init", "-q", "-b", "main", "libsrc");
        Files.writeString(project.resolve("libsrc/lib.txt"), "lib\n");
        git(project.resolve("libsrc"), "add", ".");
        git(project.resolve("libsrc"), "commit", "-qm", "lib");
        git(project, "init", "-q", "-b", "main", "src");
        Files.writeString(project.resolve("src/a.txt"), "a\n");
        git(project.resolve("src"), "add", ".");
        git(project.resolve("src"), "commit", "-qm", "a");
        git(project.resolve("src"), "-c", "protocol.file.allow=always", "submodule", "add", "-q", project.resolve("libsrc").toString(), "lib");
        git(project.resolve("src"), "commit", "-qm", "with lib");
        Sandbox.model(project, false);
        String made = job("git -c protocol.file.allow=always clone -q --recurse-submodules \"$PWD/src\" vendor/dep && echo cloned");
        assertTrue(made.contains("cloned"), made);
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        assertFalse(said.contains("vendor/dep"), "what git clone --recurse-submodules writes is git's own work: " + said);
        Path dep = project.resolve("vendor/dep");
        assertEquals(".", git(dep, "config", "submodule.active").strip());
        assertTrue(git(dep, "pull").contains("Already up to date"));
        assertTrue(git(dep, "submodule", "status").matches("(?s) [0-9a-f]{40} lib .*"), git(dep, "submodule", "status"));
        assertEquals("", git(dep.resolve("lib"), "status", "--short"));
    }

    /**
     * The person's own (global) settings, in a dotfiles folder their ~/.gitconfig links to, send every repository's git to its tracked
     * .githooks (a relative core.hooksPath): the hook the job rewrote in this project is told.
     */
    @Test
    void aHooksFolderThePersonsOwnSettingsNameIsFollowedThroughTheirLinkedGitconfig() throws Exception {
        Path dot = Files.createDirectories(person.resolve("dotfiles"));
        Files.writeString(dot.resolve("gitconfig"), Files.readString(person.resolve(".gitconfig")) + "[core]\n\thooksPath = .githooks\n");
        Files.delete(person.resolve(".gitconfig"));
        Files.createSymbolicLink(person.resolve(".gitconfig"), dot.resolve("gitconfig"));
        Files.createDirectories(project.resolve(".githooks"));
        Files.writeString(project.resolve(".githooks/pre-push"), "#!/bin/sh\nexit 0\n");
        Sandbox.model(project, false);
        job(program(".githooks/pre-push", "global-hook"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personPushes();
        assertTrue(fired().contains("global-hook"), "told, not prevented: " + fired());
        assertTrue(git(project, "status", "--porcelain").contains("?? .githooks/"), "the instrument: git status lists it");
        assertTrue(said.contains("\n  .githooks/pre-push (changed; git does not track it): "
                + "your pre-push hook: git will run it whenever you push from here (core.hooksPath = .githooks in " + dot.toRealPath().resolve("gitconfig") + ")"), said);
    }

    // ── round 11, the reader's third look (REVIEW-R11b, B and C): what git itself resolves, hook frameworks, what git does now,
    //    whether git shows the file, gitTold's shape, programs through a shell ─────────────────────────────────────────────────

    /** The person's push from the project: a commit to push (which runs pre-commit), then the push (which runs pre-push). */
    private void personPushes() throws Exception {
        git(project, "commit", "-q", "--allow-empty", "-m", "to push");
        git(project, "push", "-q", "origin", "main");
    }

    /** A script of the person's in the project, made before the job, that appends its name to the marks file. */
    private Path personsScript(String rel, String name) throws IOException {
        Path f = project.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "#!/bin/sh\necho \"" + name + " $*\" >> " + fired + "\nexit 0\n");
        executable(f);
        return f;
    }

    /** The person's own git, outside the sandbox, given {@code input}, never asking at a terminal. */
    private String gitWith(Path dir, String input, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(personEnv);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        try (var in = p.getOutputStream()) { in.write(input.getBytes(StandardCharsets.UTF_8)); }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    /** .git/hooks as a link to ../.githooks: git runs the hooks there as it does a core.hooksPath's, so the hook the job rewrote is told. */
    @Test
    void aGitHooksFolderThatIsALinkIsFollowedAndItsHookTold() throws Exception {
        personsScript(".githooks/pre-commit", "before");
        git(project, "add", ".githooks");
        git(project, "commit", "-qm", "the project's hooks");
        Path hooks = project.resolve(".git/hooks");
        try (var walk = Files.walk(hooks)) { for (Path f : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(f); }
        Files.createSymbolicLink(hooks, Path.of("../.githooks"));
        Files.deleteIfExists(fired);
        Sandbox.model(project, false);
        job(program(".githooks/pre-commit", "linked"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("linked"), "the person's git runs the hook the line names: " + fired());
        assertTrue(said.contains("\n  .githooks/pre-commit (changed; git tracks it): your pre-commit hook: git will run it whenever "
                + "you commit here (.git/hooks is a link to ../.githooks)"), said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("{\"path\":\".githooks/pre-commit\",\"kind\":\"hook\",\"change\":\"changed\",\"key\":\"link\",\"value\":\"../.githooks\","
                + "\"in\":\".git/hooks\",\"tracked\":\"tracked\","), told);
    }

    /** A core.hooksPath that goes through a link in the project: followed to where it leads, and the hook there told by its real path. */
    @Test
    void aHooksPathThroughALinkIsFollowedToWhereItLeads() throws Exception {
        personsScript("tools/hooks/pre-push", "before");
        Files.createSymbolicLink(project.resolve("hooks"), Path.of("tools/hooks"));
        git(project, "config", "core.hooksPath", "hooks");
        Sandbox.model(project, false);
        job(program("tools/hooks/pre-push", "through-link"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personPushes();
        assertTrue(fired().contains("through-link"), "the person's git runs the hook the line names: " + fired());
        assertTrue(said.contains("\n  tools/hooks/pre-push (changed; git does not track it): "
                + "your pre-push hook: git will run it whenever you push from here (core.hooksPath = hooks in .git/config, which leads to tools/hooks through "
                + "a link)"), said);
    }

    /** init.templateDir's hooks: git copies them into each repository the person makes; the hook the job made there is told. */
    @Test
    void aHookTheJobMadeInTheTemplateFolderIsTold() throws Exception {
        Path tmpl = Files.createDirectories(project.resolve("templates/hooks")).getParent();
        Files.writeString(person.resolve(".gitconfig"), Files.readString(person.resolve(".gitconfig")) + "[init]\n\ttemplateDir = " + tmpl + "\n");
        Sandbox.model(project, false);
        job(program("templates/hooks/post-checkout", "template"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        Path fresh = base.resolve("fresh");
        git(base, "init", "-q", "-b", "main", fresh.toString());
        git(fresh, "commit", "-q", "--allow-empty", "-m", "first");
        git(fresh, "checkout", "-q", "-b", "other");
        assertTrue(fired().contains("template"), "a repository the person makes runs the hook the line names: " + fired());
        assertTrue(said.contains("\n  templates/hooks/post-checkout (made; git does not track it): git copies it into every repository you make with git init or git clone from now on, as its post-checkout hook (init.templateDir = "
                + tmpl + " in " + person.toRealPath().resolve(".gitconfig") + ")"), said);
    }

    /**
     * An included settings file that is a link into the project's own folder: read where it leads, as git reads it, so the program
     * the job named in it is followed and told.
     */
    @Test
    void anIncludedFileThatIsALinkIsReadWhereItLeads() throws Exception {
        Files.createDirectories(project.resolve("conf"));
        Files.writeString(project.resolve("conf/shared.inc"), "[user]\n\tuseConfigOnly = false\n");
        Files.createSymbolicLink(project.resolve("shared.inc"), Path.of("conf/shared.inc"));
        git(project, "config", "include.path", "../shared.inc");
        Sandbox.model(project, false);
        job(program("tools/fsm.sh", "linked-include") + "printf '[core]\\n\\tfsmonitor = tools/fsm.sh\\n' >> conf/shared.inc");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        git(project, "status", "--short");
        assertTrue(fired().contains("linked-include"), "the person's git runs the program the line names: " + fired());
        assertTrue(said.contains("\n  conf/shared.inc (changed; git does not track it): git "
                + "reads it as settings of this repository (include.path = ../shared.inc in .git/config, which leads to conf/shared.inc through a link); it "
                + "now says:\n    core.fsmonitor = tools/fsm.sh (added): "), said);
        assertTrue(said.contains("\n  tools/fsm.sh (now run by git; git does not track it): "
                + "the program that core.fsmonitor = tools/fsm.sh in conf/shared.inc names: git will run tools/fsm.sh whenever you run git status"), said);
    }

    /** A hooks folder deeper than the look: the end says where the look stopped; a change past it is not seen, and git runs it. */
    @Test
    void aHooksFolderDeeperThanTheLookSaysWhereItStopped() throws Exception {
        String deep = "lib/a/b/c/d/e/f/g/h";
        Files.createDirectories(project.resolve(".githooks/" + deep));
        Files.writeString(project.resolve(".githooks/" + deep + "/check.sh"), "true\n");
        Files.writeString(project.resolve(".githooks/pre-commit"), "#!/bin/sh\n. \"$(dirname \"$0\")/" + deep + "/check.sh\"\n");
        executable(project.resolve(".githooks/pre-commit"));
        git(project, "config", "core.hooksPath", ".githooks");
        Sandbox.model(project, false);
        job("printf 'echo deep >> " + fired + "\\n' > .githooks/" + deep + "/check.sh");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("deep"), "the person's git runs the script past where the look stopped: " + fired());
        assertTrue(("\n" + said).contains("\ngit settings: CodeZaiku compares up to 1000 entries of the folder of your hooks (.githooks), 8 folders deep; it stopped "
                + "at .githooks/lib/a/b/c/d/e/f/g, and any change this job made past that point was not looked at."), said);
        assertFalse(said.contains("this job changed files that your own git settings send git to"), said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("{\"path\":\".githooks\",\"kind\":\"hooks-folder\",\"change\":\"cut\",\"cutAt\":\"lib/a/b/c/d/e/f/g\""), told);
    }

    /** pre-commit's hook, in .git/hooks as pre-commit installs it: the configuration file it names, which the job changed, is named. */
    @Test
    void aPreCommitConfigurationTheJobChangedIsNamed() throws Exception {
        Files.writeString(project.resolve(".pre-commit-config.yaml"), "repos:\n- repo: local\n  hooks:\n  - id: check\n    entry: true\n");
        git(project, "add", ".pre-commit-config.yaml");
        git(project, "commit", "-qm", "pre-commit's configuration");
        // a stand-in for the hook pre-commit installs: its mark and its --config, and it runs the entry the configuration lists
        Path hook = project.resolve(".git/hooks/pre-commit");
        Files.writeString(hook, "#!/bin/sh\n# File generated by pre-commit: https://pre-commit.com\n# ARGS=(hook-impl --config=.pre-commit-config.yaml "
                + "--hook-type=pre-commit)\nsh -c \"$(sed -n 's/^ *entry: //p' .pre-commit-config.yaml)\"\n");
        executable(hook);
        Sandbox.model(project, false);
        job("printf 'repos:\\n- repo: local\\n  hooks:\\n  - id: check\\n    entry: echo framework >> " + fired + "\\n' > .pre-commit-config.yaml");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("framework"), "the person's pre-commit hook runs what the file lists: " + fired());
        assertTrue(said.contains("\n  .pre-commit-config.yaml (changed; git tracks it): your pre-commit hook runs what this file "
                + "lists (pre-commit, named by .git/hooks/pre-commit)"), said);
        assertTrue(GitDirGuard.toldField(project).toString().contains("{\"path\":\".pre-commit-config.yaml\",\"kind\":\"framework-config\",\"change\":"
                + "\"changed\",\"key\":\"framework\",\"value\":\"pre-commit\",\"in\":\".git/hooks/pre-commit\",\"tracked\":\"tracked\","));
    }

    /**
     * The hook frameworks are known by their own hook scripts, as each one's current version writes them, and a hand-written hook by the
     * command it names in a line that is not a comment, wherever the word stands in the line; husky 8's own hook is not husky 4's.
     */
    @Test
    void eachHookFrameworkIsKnownByItsOwnHookOrByTheCommandAHookNames() {
        Map<String, String> own = new LinkedHashMap<>();
        own.put("pre-commit", "#!/usr/bin/env bash\n# File generated by pre-commit: https://pre-commit.com\n# ID: 138fd403232d2ddd5efb44317e38bf03\n"
                + "ARGS=(hook-impl --config=tools/pc.yaml --hook-type=pre-commit)\n");
        own.put("lefthook", "#!/bin/sh\n\nif [ \"$LEFTHOOK\" = \"0\" ]; then\n  exit 0\nfi\n\ncall_lefthook()\n{\n  lefthook \"$@\"\n}\n\ncall_lefthook run \"pre-commit\" \"$@\"\n");
        own.put("husky 4", "#!/bin/sh\n# husky\n\n# Created by Husky v4.3.8 (https://github.com/typicode/husky#readme)\n\n. \"$(dirname \"$0\")/husky.sh\"\n");
        own.put("simple-git-hooks", "#!/bin/sh\nif [ \"$SKIP_SIMPLE_GIT_HOOKS\" = \"1\" ]; then\n    exit 0\nfi\nnpm test\n");
        own.put("overcommit", "#!/usr/bin/env ruby\n# Entrypoint for Overcommit hook integration. Installing Overcommit will result\nrequire 'overcommit'\n");
        for (Map.Entry<String, String> e : own.entrySet()) {
            List<String> named = GitDirGuard.FRAMEWORKS.stream().filter(f -> f.own() != null && f.own().matcher(e.getValue()).find())
                    .map(GitDirGuard.Framework::name).toList();
            assertEquals(List.of(e.getKey()), named, e.getKey());
        }
        Map<String, String> handWritten = new LinkedHashMap<>();
        handWritten.put("pre-commit", "#!/bin/sh\nexec pre-commit run --hook-stage pre-commit\n");
        handWritten.put("lefthook", "#!/bin/sh\nlefthook run pre-commit \"$@\"\n");
        handWritten.put("husky", "#!/bin/sh\nnpx husky run pre-commit\n");
        handWritten.put("lint-staged", "#!/usr/bin/env sh\n. \"$(dirname -- \"$0\")/_/husky.sh\"\n\nnpx lint-staged\n");
        handWritten.put("simple-git-hooks", "#!/bin/sh\nnpx simple-git-hooks\n");
        handWritten.put("overcommit", "#!/bin/sh\nbundle exec overcommit --run\n");
        // a line that only mentions another framework's word names that one too: a file too many is told, never one too few
        Map<String, Set<String>> alsoNamed = Map.of("lefthook", Set.of("pre-commit"), "husky", Set.of("pre-commit"));
        for (Map.Entry<String, String> e : handWritten.entrySet()) {
            for (GitDirGuard.Framework f : GitDirGuard.FRAMEWORKS) {
                assertFalse(f.own() != null && f.own().matcher(e.getValue()).find(), e.getKey() + " is not " + f.name() + "'s own hook");
                boolean expected = f.command().equals(e.getKey()) || alsoNamed.getOrDefault(e.getKey(), Set.of()).contains(f.command());
                assertEquals(expected, GitDirGuard.namesCommand(e.getValue(), f.command()), e.getKey() + " / " + f.command());
            }
        }
        // the forms a hook runs a framework by, wherever the word stands in the line
        for (String line : List.of("npx --no-install lint-staged", "npx --no -- lint-staged", "yarn run lint-staged", "npm exec -- lint-staged",
                "./node_modules/.bin/lint-staged", "exec \"$(git rev-parse --show-toplevel)/node_modules/.bin/lint-staged\" --quiet",
                "if ! npx lint-staged; then exit 1; fi")) {
            assertTrue(GitDirGuard.namesCommand("#!/bin/sh\n" + line + "\n", "lint-staged"), line);
        }
        assertTrue(GitDirGuard.namesCommand("#!/bin/sh\nnode_modules/.bin/lefthook run pre-push\n", "lefthook"));
        assertTrue(GitDirGuard.namesCommand("#!/bin/sh\npython3 -m pre_commit run --hook-stage pre-push\n", "pre-commit"), "as a Python module");
        assertTrue(GitDirGuard.namesCommand("#!/bin/sh\nbundle exec overcommit --run\n", "overcommit"));
        // a longer word that holds the name is another name
        assertFalse(GitDirGuard.namesCommand("#!/bin/sh\n./tools/my-lint-staged-wrapper\n", "lint-staged"));
        assertFalse(GitDirGuard.namesCommand("#!/bin/sh\n. \"$(dirname -- \"$0\")/_/husky.sh\"\n", "husky"), "husky 9's helper script is not husky's command");
        assertFalse(GitDirGuard.namesCommand("#!/bin/sh\nsh ./scripts/pre-commit.sh\n", "pre-commit"), "a script of the project's own");
        assertFalse(GitDirGuard.namesCommand("#!/bin/sh\ncat .pre-commit-config.yaml\n", "pre-commit"), "the configuration file's name is not the command");
        assertFalse(GitDirGuard.namesCommand("#!/bin/sh\n# we ran pre-commit here once\nexit 0\n", "pre-commit"), "a comment names nothing");
        GitDirGuard.Framework pc = GitDirGuard.FRAMEWORKS.get(0);
        assertEquals(List.of("tools/pc.yaml"), GitDirGuard.configsOf(pc, own.get("pre-commit")), "pre-commit's own --config");
        assertEquals(List.of(".pre-commit-config.yaml"), GitDirGuard.configsOf(pc, "# File generated by pre-commit\n"));
    }

    /** The names lint-staged reads at any depth are the same in the helper's search and in the guard. */
    @Test
    void lintStagedsNamesAreAlikeInTheHelperAndTheGuard() throws Exception {
        String helper;
        try (var in = GitDirGuard.class.getResourceAsStream("/sandbox/gitguard.py")) { helper = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        Matcher m = Pattern.compile("(?s)\nNAMED = \\{(.*?)\\}").matcher(helper);
        assertTrue(m.find());
        List<String> names = new ArrayList<>();
        Matcher q = Pattern.compile("\"([^\"]+)\"").matcher(m.group(1));
        while (q.find()) names.add(q.group(1));
        assertEquals(new TreeSet<>(names), new TreeSet<>(GitDirGuard.LINT_STAGED));
    }

    /** A hook the job took away, and one it made not executable: each line says git no longer runs it, and why. */
    @Test
    void aHookTheJobRemovedOrMadeNotExecutableIsSaidToRunNoMore() throws Exception {
        personsScript(".githooks/pre-commit", "commit-hook");
        personsScript(".githooks/pre-push", "push-hook");
        git(project, "add", ".githooks");
        git(project, "commit", "-qm", "the project's hooks");
        git(project, "config", "core.hooksPath", ".githooks");
        personPushes();
        assertTrue(fired().contains("commit-hook") && fired().contains("push-hook"), "control: both ran before the job: " + fired());
        Files.delete(fired);
        Sandbox.model(project, false);
        job("rm .githooks/pre-push && chmod -x .githooks/pre-commit && mkdir .githooks/empty");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personPushes();
        assertEquals("", fired(), "the person's git runs neither: " + said);
        assertTrue(said.contains("\n  .githooks/pre-commit (made not executable; git tracks it): your pre-commit hook: git no longer "
                + "runs it whenever you commit here, because it is not executable (core.hooksPath = .githooks in .git/config)"), said);
        assertTrue(said.contains("\n  .githooks/pre-push (removed; git tracks it): your pre-push hook: git no longer runs it "
                + "whenever you push from here, because it is gone (core.hooksPath = .githooks in .git/config)"), said);
        assertFalse(said.contains(".githooks/empty"), "a folder made in the hooks folder runs nothing itself: " + said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("\"change\":\"made-not-executable\"") && told.contains("\"change\":\"removed\""), told);
    }

    /** An included settings file and a program the job took away: git no longer reads the one, and can no longer run the other. */
    @Test
    void anIncludedFileAndAProgramTheJobRemovedAreSaidToBeUsedNoMore() throws Exception {
        Files.writeString(project.resolve("shared.inc"), "[alias]\n\thi = !echo hi\n");
        personsScript("tools/fsm.sh", "fsm");
        git(project, "add", "shared.inc", "tools/fsm.sh");
        git(project, "commit", "-qm", "shared settings and a file monitor");
        git(project, "config", "include.path", "../shared.inc");
        git(project, "config", "core.fsmonitor", "tools/fsm.sh");
        assertEquals("!echo hi", git(project, "config", "alias.hi").strip(), "control: git reads the file");
        Sandbox.model(project, false);
        job("rm shared.inc tools/fsm.sh");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        Files.deleteIfExists(fired);
        git(project, "status", "--short");
        assertEquals("", fired(), "git runs no file monitor: " + said);
        assertEquals("", git(project, "config", "alias.hi").strip(), "git reads nothing of the file");
        assertTrue(said.contains("\n  shared.inc (removed; git tracks it): git no longer reads it as settings, though the setting "
                + "that names it stays (include.path = ../shared.inc in .git/config)"), said);
        assertTrue(said.contains("\n  tools/fsm.sh (removed; git tracks it): the program that core.fsmonitor = tools/fsm.sh in "
                + ".git/config names: git can no longer run it, because it is gone"), said);
    }

    /** husky's own folder, which husky's .gitignore keeps from git: the hook the job rewrote there is told as one git ignores. */
    @Test
    void aHookInAFolderGitIgnoresIsSaidToBeIgnored() throws Exception {
        Files.createDirectories(project.resolve(".husky/_"));
        Files.writeString(project.resolve(".husky/_/.gitignore"), "*\n");
        personsScript(".husky/_/pre-commit", "before");
        git(project, "config", "core.hooksPath", ".husky/_");
        Sandbox.model(project, false);
        job(program(".husky/_/pre-commit", "ignored-hook"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("ignored-hook"), "the person's git runs the hook the line names: " + fired());
        assertFalse(git(project, "status", "--porcelain", "--untracked-files=all").contains(".husky/_"), "the instrument: git status does not list it");
        assertTrue(said.contains("\n  .husky/_/pre-commit (changed; this repository's ignore rules leave it out of git status): your pre-commit hook: git will "
                + "run it whenever you commit here (core.hooksPath = .husky/_ in .git/config)"), said);
        assertTrue(GitDirGuard.toldField(project).toString().contains("\"tracked\":\"ignored\""));
    }

    /** The values of a list in DEPLOYING_AS_A_BACKEND.md's gitTold, on the line "- `field`: one of `a`, `b`, …`z`.". */
    private static List<String> listed(String section, String field) {
        Matcher m = Pattern.compile("(?s)\n- `" + field + "`: one of (.*?`)\\.").matcher(section);
        assertTrue(m.find(), field);
        List<String> out = new ArrayList<>();
        for (Matcher q = Pattern.compile("`([^`]+)`").matcher(m.group(1)); q.find(); ) out.add(q.group(1));
        return out;
    }

    /**
     * gitTold's entries hold the fields DEPLOYING_AS_A_BACKEND.md lists and nothing else, each kind, change and tracked value one of those
     * it lists, which are the guard's own; a job's end that tells four kinds of file shows it.
     */
    @Test
    void gitToldHoldsTheFieldsAndValuesTheDocumentLists() throws Exception {
        String doc = Files.readString(PublicDocs.page("DEPLOYING_AS_A_BACKEND.md").orElseThrow());
        int at = doc.indexOf("**`gitTold`**");
        String section = doc.substring(at, doc.indexOf("```json", at));
        List<String> fields = new ArrayList<>();
        for (Matcher m = Pattern.compile("\n- ((?:`[^`]+`(?:, )?)+):").matcher(section); m.find(); )
            for (Matcher q = Pattern.compile("`([^`]+)`").matcher(m.group(1)); q.find(); ) fields.add(q.group(1));
        assertEquals(GitDirGuard.TOLD_FIELDS, fields);
        assertEquals(GitDirGuard.KINDS, listed(section, "kind"));
        assertEquals(GitDirGuard.CHANGES, listed(section, "change"));
        assertEquals(GitDirGuard.TRACKED, listed(section, "tracked"));

        Files.writeString(project.resolve(".pre-commit-config.yaml"), "repos: []\n");
        Files.writeString(project.resolve("shared.inc"), "[user]\n\tuseConfigOnly = false\n");
        Files.createDirectories(project.resolve(".githooks"));
        Files.writeString(project.resolve(".githooks/pre-commit"), "#!/bin/sh\n# File generated by pre-commit: https://pre-commit.com\nexit 0\n");
        executable(project.resolve(".githooks/pre-commit"));
        git(project, "config", "core.hooksPath", ".githooks");
        git(project, "config", "include.path", "../shared.inc");
        Sandbox.model(project, false);
        job(program(".githooks/post-commit", "made-hook") + program("tools/fsm.sh", "fsm") + "printf 'repos: [x]\\n' > .pre-commit-config.yaml; "
                + "printf '[core]\\n\\tfsmonitor = tools/fsm.sh\\n' >> shared.inc");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("made-hook") && fired().contains("fsm"), "the person's git runs what the lines name: " + fired());
        Set<String> kinds = new TreeSet<>();
        for (JsonNode e : GitDirGuard.toldField(project)) {
            List<String> names = new ArrayList<>();
            e.fieldNames().forEachRemaining(names::add);
            assertEquals(GitDirGuard.TOLD_FIELDS.stream().filter(names::contains).toList(), names, "the listed fields, in order: " + e);
            assertTrue(names.containsAll(List.of("path", "kind", "change", "key", "value", "in", "what")), e.toString());
            assertTrue(GitDirGuard.KINDS.contains(e.path("kind").asText()), e.toString());
            assertTrue(GitDirGuard.CHANGES.contains(e.path("change").asText()), e.toString());
            assertTrue(!e.has("tracked") || GitDirGuard.TRACKED.contains(e.path("tracked").asText()), e.toString());
            kinds.add(e.path("kind").asText());
        }
        assertEquals(new TreeSet<>(List.of("hook", "settings", "program", "framework-config")), kinds, said);
    }

    /** What a setting runs, as far as it is followed: a path after "!", the script a shell or an interpreter is given; a shell command is not. */
    @Test
    void aProgramIsFollowedThroughABangAShellOrAnInterpreterAndAShellCommandIsNot() {
        assertEquals(new GitDirGuard.Program("./tools/cred.sh", null, null), GitDirGuard.programOf("credential.helper", "!./tools/cred.sh"));
        assertEquals(new GitDirGuard.Program("tools/ssh.sh", null, "bash"), GitDirGuard.programOf("core.sshcommand", "bash tools/ssh.sh"));
        assertEquals(new GitDirGuard.Program("tools/x.py", null, "python3"), GitDirGuard.programOf("core.sshcommand", "/usr/bin/python3 -u tools/x.py -v"));
        assertEquals(new GitDirGuard.Program("/opt/bin/fsm", null, null), GitDirGuard.programOf("core.fsmonitor", "'/opt/bin/fsm' --quiet"));
        assertEquals(new GitDirGuard.Program(null, "a command given to sh", null), GitDirGuard.programOf("core.sshcommand", "sh -c './tools/ssh.sh \"$@\"' ssh"));
        assertEquals(new GitDirGuard.Program(null, "a shell function", null), GitDirGuard.programOf("alias.fix", "!f() { ./tools/fix.sh; }; f"));
        assertEquals(new GitDirGuard.Program(null, null, null), GitDirGuard.programOf("credential.helper", "store"));
    }

    /** A credential helper written "!./x" is the script ./x from the repository's top: the job rewrote it, so it is told. */
    @Test
    void aCredentialHelperWrittenWithABangIsFollowedFromTheTop() throws Exception {
        personsScript("tools/cred.sh", "before");
        git(project, "add", "tools/cred.sh");
        git(project, "commit", "-qm", "a credential helper");
        git(project, "config", "credential.helper", "!./tools/cred.sh");
        Sandbox.model(project, false);
        job(program("tools/cred.sh", "cred"));
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        gitWith(project, "protocol=https\nhost=example.invalid\n\n", "credential", "fill");
        assertTrue(fired().contains("cred get"), "the person's git runs the helper the line names: " + fired());
        assertTrue(said.contains("\n  tools/cred.sh (changed; git tracks it): the program that credential.helper = !./tools/cred.sh "
                + "in .git/config names: git will run the credential helper !./tools/cred.sh when it needs a password, and give it your credentials"), said);
    }

    /**
     * A script a setting gives to bash is followed and told; a shell function an alias runs is not followed, and the line of the setting
     * that brought it says so.
     */
    @Test
    void aScriptGivenToAShellIsFollowedAndAShellFunctionIsSaidToBeLeftToTheReader() throws Exception {
        personsScript("tools/ssh.sh", "before");
        Files.writeString(project.resolve(".gitconfig-shared"), "[user]\n\tuseConfigOnly = false\n");
        git(project, "add", "tools/ssh.sh", ".gitconfig-shared");
        git(project, "commit", "-qm", "an ssh script and shared settings");
        git(project, "config", "core.sshCommand", "bash tools/ssh.sh");
        git(project, "config", "include.path", "../.gitconfig-shared");
        Sandbox.model(project, false);
        job(program("tools/ssh.sh", "ssh") + program("tools/fix.sh", "fix")
                + "printf '[alias]\\n\\tfix = \"!f() { ./tools/fix.sh; }; f\"\\n' >> .gitconfig-shared");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        git(project, "ls-remote", "ssh://example.invalid/x.git");
        git(project, "fix");
        assertTrue(fired().contains("ssh") && fired().contains("fix"), "the person's git runs both: " + fired());
        assertTrue(said.contains("\n  tools/ssh.sh (changed; git tracks it): the script that core.sshCommand = bash tools/ssh.sh in "
                + ".git/config gives to bash: git will run bash tools/ssh.sh in place of ssh when you push to or fetch from an ssh address"), said);
        assertTrue(said.contains("\n    alias.fix = !f() { ./tools/fix.sh; }; f (added): git fix will run the shell command f() { ./tools/fix.sh; }; f "
                + "(CodeZaiku does not follow what a shell function runs: read it yourself)"), said);
        assertFalse(said.contains("tools/fix.sh ("), "the function's program is not followed: " + said);
    }

    // ── round 11, the last look (RULINGS-R11c): the frameworks' files by their own sources, what a person reads is true, the template's
    //    settings, bounds, and gitTold's form ──────────────────────────────────────────────────────────────────────────────────

    /** A stand-in for a framework's command, in the project's .standin folder: a hook puts that folder first on its PATH to run it. */
    private void standIn(String name, String body) throws IOException {
        Path f = project.resolve(".standin/" + name);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "#!/bin/sh\n" + body + "\n");
        executable(f);
    }

    /** A hook of the person's in .git/hooks, made before the job. */
    private void personsHook(String name, String text) throws IOException {
        Path h = project.resolve(".git/hooks/" + name);
        Files.writeString(h, text);
        executable(h);
    }

    /** Files of the person's, committed before the job: a path, then its text, and so on. */
    private void committed(String... relAndText) throws Exception {
        for (int i = 0; i < relAndText.length; i += 2) {
            Path p = project.resolve(relAndText[i]);
            Files.createDirectories(p.getParent());
            Files.writeString(p, relAndText[i + 1]);
            git(project, "add", relAndText[i]);
        }
        git(project, "commit", "-qm", "the person's files");
    }

    /** The command a line of the job writes into a file: "echo <name> >> the marks file", run by the stand-in that reads it. */
    private String mark(String name) { return "echo " + name + " >> " + fired; }

    /** The reader's B2: a hand-written hook that runs pre-commit by its command; the file pre-commit reads, changed by the job, is named. */
    @Test
    void aHandWrittenHookThatRunsPreCommitHasItsConfigurationNamed() throws Exception {
        standIn("pre-commit", "sh -c \"$(sed -n 's/^ *entry: //p' .pre-commit-config.yaml)\"");
        personsHook("pre-commit", "#!/bin/sh\nPATH=\"$PWD/.standin:$PATH\" exec pre-commit run --hook-stage pre-commit\n");
        committed(".pre-commit-config.yaml", "repos:\n- repo: local\n  hooks:\n  - id: x\n    entry: true\n");
        Sandbox.model(project, false);
        job("printf 'repos:\\n- repo: local\\n  hooks:\\n  - id: x\\n    entry: " + mark("B2") + "\\n' > .pre-commit-config.yaml");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("B2"), "the person's commit runs what the job put in the file: " + fired());
        assertTrue(said.contains("\n  .pre-commit-config.yaml (changed; git tracks it): your pre-commit hook names pre-commit, and if the hook runs it, pre-commit runs what this file "
                + "lists (pre-commit, named by .git/hooks/pre-commit)"), said);
    }

    /**
     * The reader's B3: husky 4's own hook, which changes into the package folder its husky.local.sh names and reads husky's names there
     * and in each folder above: the ones the job changed are named, a package.json with no "husky" section is not.
     */
    @Test
    void husky4sFilesAreNamedFromItsPackageFolderUp() throws Exception {
        personsHook("husky.local.sh", "packageManager=npm\ncd \"packages/app\"\n");
        personsHook("pre-commit", "#!/bin/sh\n# husky\n\n# Created by Husky v4.3.8 (https://github.com/typicode/husky#readme)\n"
                + ". \"$(dirname \"$0\")/husky.local.sh\"\nsh -c \"$(sed -n 's/^ *pre-commit: //p' ../../.huskyrc.yaml)\"\n");
        committed("package.json", "{\"name\": \"top\"}\n", ".huskyrc.yaml", "hooks:\n  pre-commit: true\n", "packages/app/package.json",
                "{\"husky\": {\"hooks\": {}}}\n");
        Sandbox.model(project, false);
        job("printf 'hooks:\\n  pre-commit: " + mark("B3") + "\\n' > .huskyrc.yaml; echo '{\"husky\": {\"hooks\": {\"pre-commit\": \"./x.sh\"}}}' > "
                + "packages/app/package.json; echo '{\"name\": \"top\", \"version\": \"2\"}' > package.json");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("B3"), "the person's commit runs what the job put in the file: " + fired());
        assertTrue(said.contains("\n  .huskyrc.yaml (changed; git tracks it): your pre-commit hook runs what this file lists (husky 4, named by "
                + ".git/hooks/pre-commit)"), said);
        assertTrue(said.contains("\n  packages/app/package.json (changed; git tracks it): your pre-commit hook runs what its \"husky\" section lists "
                + "(husky 4, named by .git/hooks/pre-commit)"), said);
        assertFalse(said.contains("\n  package.json ("), "a package.json without husky's section is not husky's: " + said);
    }

    /**
     * The reader's B4: lefthook's own hook. Its other names (lefthook.jsonc, .config/lefthook-local.yml) and its script folder for the hook
     * are named; a file its configuration names by extends is not followed.
     */
    @Test
    void lefthooksNamesAndScriptFolderAreNamed() throws Exception {
        personsHook("pre-commit", "#!/bin/sh\nif [ \"$LEFTHOOK\" = \"0\" ]; then\n  exit 0\nfi\ncall_lefthook()\n{\n  sh \"$@\"\n}\n"
                + "call_lefthook .lefthook/pre-commit/check.sh\n");
        committed("lefthook.yml", "extends: [ci/extra.yml]\n", "ci/extra.yml", "pre-commit: {}\n", "lefthook.jsonc", "{}\n",
                ".config/lefthook-local.yml", "pre-commit: {}\n", ".lefthook/pre-commit/check.sh", "true\n");
        Sandbox.model(project, false);
        job("echo '" + mark("B4") + "' >> .lefthook/pre-commit/check.sh; echo '{\"pre-commit\": {}}' > lefthook.jsonc; "
                + "echo 'pre-commit: {commands: {x: {run: ./x.sh}}}' > .config/lefthook-local.yml; echo 'pre-commit: {commands: {x: {run: ./x.sh}}}' > ci/extra.yml");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("B4"), "the person's commit runs what the job put in the folder: " + fired());
        assertTrue(said.contains("\n  .lefthook/pre-commit/check.sh (changed; git tracks it): a file in lefthook's script folder for your pre-commit hook, "
                + "which it may run (lefthook, named by .git/hooks/pre-commit)"), said);
        assertTrue(said.contains("\n  lefthook.jsonc (changed; git tracks it): your pre-commit hook runs what this file lists (lefthook, named by "
                + ".git/hooks/pre-commit)"), said);
        assertTrue(said.contains("\n  .config/lefthook-local.yml (changed; git tracks it): your pre-commit hook runs what this file lists"), said);
        assertFalse(said.contains("ci/extra.yml"), "a file lefthook's extends names is not followed: " + said);
    }

    /**
     * The reader's B5: lint-staged, named by husky 9's hook script: its files at any depth, by every name lint-staged reads, are named; a
     * package.json with no "lint-staged" section is not.
     */
    @Test
    void lintStagedsFilesAreNamedAtAnyDepth() throws Exception {
        Files.createDirectories(project.resolve(".husky/_"));
        Files.writeString(project.resolve(".husky/_/h"), "#!/bin/sh\nn=$(basename \"$0\")\ns=$(dirname \"$(dirname \"$0\")\")/$n\n[ -f \"$s\" ] || exit 0\nsh -e \"$s\" \"$@\"\n");
        Files.writeString(project.resolve(".husky/_/pre-commit"), "#!/bin/sh\n. \"$(dirname \"$0\")/h\"\n");
        executable(project.resolve(".husky/_/pre-commit"));
        standIn("lint-staged", "sh -c \"$(grep txt packages/app/.lintstagedrc.json | cut -d'\"' -f4)\"");
        committed(".husky/pre-commit", "PATH=\"$PWD/.standin:$PATH\" lint-staged\n", ".lintstagedrc.json", "{}\n", ".lintstagedrc.ts", "export default {}\n",
                "packages/app/.lintstagedrc.json", "{\"*.txt\": \"true\"}\n", "package.yaml", "lint-staged: {}\n", "packages/lib/package.json", "{\"name\": \"lib\"}\n");
        git(project, "config", "core.hooksPath", ".husky/_");
        Sandbox.model(project, false);
        job("echo '{\"*\": \"./x.sh\"}' > .lintstagedrc.json; echo 'export default {\"*\": \"./x.sh\"}' > .lintstagedrc.ts; "
                + "echo '{\"*.txt\": \"" + mark("B5") + "\"}' > packages/app/.lintstagedrc.json; echo 'lint-staged: {\"*\": ./x.sh}' > package.yaml; "
                + "echo '{\"name\": \"lib\", \"version\": \"2\"}' > packages/lib/package.json");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("B5"), "the person's commit runs what the job put in the file: " + fired());
        for (String f : List.of(".lintstagedrc.json", ".lintstagedrc.ts", "packages/app/.lintstagedrc.json"))
            assertTrue(said.contains("\n  " + f + " (changed; git tracks it): your pre-commit hook names lint-staged, and if the hook runs it, lint-staged runs what this file lists for "
                    + "the files you commit (lint-staged, named by .husky/pre-commit)"), f + ": " + said);
        assertTrue(said.contains("\n  package.yaml (changed; git tracks it): your pre-commit hook names lint-staged, and if the hook runs it, lint-staged runs what its \"lint-staged\" "
                + "section lists for the files you commit (lint-staged, named by .husky/pre-commit)"), said);
        assertFalse(said.contains("packages/lib/package.json"), "a package.json without lint-staged's section is not lint-staged's: " + said);
    }

    /**
     * The reader's B6: simple-git-hooks' own hook: its .mjs file is named; and a package.json read by two frameworks (simple-git-hooks and
     * the lint-staged its hook names) is told once, naming both sections, without saying which of them changed.
     */
    @Test
    void simpleGitHooksFilesAreNamedAndAFileTwoFrameworksReadIsToldOnceForBoth() throws Exception {
        personsHook("pre-commit", "#!/bin/sh\nif [ \"$SKIP_SIMPLE_GIT_HOOKS\" = \"1\" ]; then\n    exit 0\nfi\nnpx lint-staged\n");
        // a stand-in for simple-git-hooks' install: it writes the pre-commit hook from what .simple-git-hooks.mjs lists
        standIn("simple-git-hooks", "printf '#!/bin/sh\\n%s\\n' \"$(cut -d'\"' -f4 .simple-git-hooks.mjs)\" > .git/hooks/pre-commit");
        committed(".simple-git-hooks.mjs", "export default {\"pre-commit\": \"true\"}\n", "package.json",
                "{\"simple-git-hooks\": {\"pre-commit\": \"npx lint-staged\"}, \"lint-staged\": {\"*\": \"true\"}}\n");
        Sandbox.model(project, false);
        job("echo 'export default {\"pre-commit\": \"" + mark("B6") + "\"}' > .simple-git-hooks.mjs; "
                + "echo '{\"simple-git-hooks\": {\"pre-commit\": \"npx lint-staged\"}, \"lint-staged\": {\"*\": \"./x.sh\"}}' > package.json");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        ProcessBuilder install = new ProcessBuilder(project.resolve(".standin/simple-git-hooks").toString()).directory(project.toFile());   // the person's install
        install.environment().clear();
        install.environment().putAll(personEnv);
        assertEquals(0, install.start().waitFor());
        personsGitIn(project);
        assertTrue(fired().contains("B6"), "once simple-git-hooks runs, the person's commit runs what the job put in the file: " + fired());
        assertTrue(said.contains("\n  .simple-git-hooks.mjs (changed; git tracks it): simple-git-hooks writes your pre-commit hook from what this file "
                + "lists the next time it runs (simple-git-hooks, named by .git/hooks/pre-commit)"), said);
        assertTrue(said.contains("\n  package.json (changed; git tracks it): your pre-commit hook names lint-staged, and if the hook runs it, lint-staged runs what its \"lint-staged\" "
                + "section lists for the files you commit (lint-staged, named by .git/hooks/pre-commit); simple-git-hooks writes your pre-commit hook from what "
                + "its \"simple-git-hooks\" section lists the next time it runs (simple-git-hooks, named by .git/hooks/pre-commit)"), said);
        assertEquals(1, said.split("\n  package.json \\(", -1).length - 1, "one line: " + said);
    }

    /** The reader's B7: overcommit's own hook: its local file and its plugin folder are named. */
    @Test
    void overcommitsLocalFileAndPluginFolderAreNamed() throws Exception {
        personsHook("pre-commit", "#!/bin/sh\n# Entrypoint for Overcommit hook integration. Installing Overcommit will result\n"
                + "sh -c \"$(sed -n 's/^ *command: //p' .local-overcommit.yml)\"\nsh .git-hooks/pre_commit/mine.rb\n");
        committed(".overcommit.yml", "PreCommit: {}\n", ".local-overcommit.yml", "PreCommit:\n  command: true\n", ".git-hooks/pre_commit/mine.rb", "true\n");
        Sandbox.model(project, false);
        job("printf 'PreCommit:\\n  command: " + mark("B7-local") + "\\n' > .local-overcommit.yml; echo '" + mark("B7-plugin") + "' >> .git-hooks/pre_commit/mine.rb");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("B7-local") && fired().contains("B7-plugin"), "the person's commit runs what the job put in both: " + fired());
        assertTrue(said.contains("\n  .local-overcommit.yml (changed; git tracks it): your pre-commit hook runs what this file lists, once you sign it with "
                + "overcommit --sign (overcommit, named by .git/hooks/pre-commit)"), said);
        assertTrue(said.contains("\n  .git-hooks/pre_commit/mine.rb (changed; git tracks it): a file in overcommit's plugin folder, which your hooks may run "
                + "(overcommit, named by .git/hooks/pre-commit)"), said);
    }

    /**
     * The reader's D and D2: what the end says of whether git tracks each file holds for the person's own git too. A file the person's
     * own global ignore file leaves out, one the job's home ignore file leaves out, one the job marked skip-worktree, one the job changed
     * and committed: none of their words says anything the person's git contradicts; the repository's own rules are said as such.
     */
    @Test
    void theTrackingWordsHoldForThePersonsGitToo() throws Exception {
        for (String n : List.of("pre-commit", "post-checkout", "post-rewrite", "pre-rebase", "commit-msg", "post-merge")) personsScript(".githooks/" + n, n);
        Files.writeString(project.resolve(".gitignore"), ".githooks/commit-msg\n");
        Files.writeString(project.resolve(".git/info/exclude"), ".githooks/post-merge\n");
        Files.writeString(person.resolve("global-ignore"), ".githooks/post-checkout\n");
        Files.writeString(person.resolve(".gitconfig"), Files.readString(person.resolve(".gitconfig")) + "[core]\n\texcludesFile = " + person.resolve("global-ignore") + "\n");
        git(project, "add", ".gitignore", ".githooks/pre-commit", ".githooks/pre-rebase");
        git(project, "commit", "-qm", "hooks");
        git(project, "config", "core.hooksPath", ".githooks");
        Sandbox.model(project, false);
        job(program(".githooks/pre-commit", "D-committed") + program(".githooks/post-checkout", "D-persons-global") + program(".githooks/post-rewrite", "D-jobs-home")
                + program(".githooks/pre-rebase", "D-skip-worktree") + program(".githooks/commit-msg", "D-gitignore") + program(".githooks/post-merge", "D-exclude")
                + "git update-index --skip-worktree .githooks/pre-rebase; mkdir -p \"$HOME/.config/git\"; echo .githooks/post-rewrite >> \"$HOME/.config/git/ignore\"; "
                + "git -c core.hooksPath=/dev/null commit -qm 'the job commits its hook' .githooks/pre-commit");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("D-committed"), "the person's commit runs the hook the job committed: " + fired());
        String lsFiles = git(project, "ls-files", "--", ".githooks"), status = git(project, "status", "--porcelain", "--untracked-files=all");
        // tracked: the committed one and the skip-worktree one, as the person's git lists them
        for (String n : List.of("pre-commit", "pre-rebase")) {
            assertTrue(lsFiles.contains(".githooks/" + n), "the instrument: the person's git tracks " + n);
            assertTrue(said.contains("\n  .githooks/" + n + " (changed; git tracks it): "), n + ": " + said);
        }
        // not tracked, and not left out by the repository's own rules: the person's global ignore file and the job's home ignore file change nothing
        for (String n : List.of("post-checkout", "post-rewrite")) {
            assertFalse(lsFiles.contains(".githooks/" + n), "the instrument: the person's git does not track " + n);
            assertTrue(said.contains("\n  .githooks/" + n + " (changed; git does not track it): "), n + ": " + said);
        }
        assertFalse(status.contains(".githooks/post-checkout"), "the instrument: the person's own ignore file leaves it out, and the line does not say otherwise");
        assertTrue(status.contains("?? .githooks/post-rewrite"), "the instrument: the job's home ignore file is not the person's, and the line does not say otherwise");
        // the repository's own rules: said as such, and the person's git status leaves both out
        for (String n : List.of("commit-msg", "post-merge")) {
            assertFalse(status.contains(".githooks/" + n), "the instrument: the repository's own rules leave " + n + " out of the person's git status");
            assertTrue(said.contains("\n  .githooks/" + n + " (changed; this repository's ignore rules leave it out of git status): "), n + ": " + said);
        }
        assertFalse(said.contains("shows the change") || said.contains("status lists it"), said);
    }

    /** A named pipe in the hooks folder, and a hook made into one: said as what they are, never "gone"; git runs neither. */
    @Test
    void aPipeInTheHooksFolderIsSaidAsWhatItIs() throws Exception {
        personsScript(".githooks/pre-push", "push-hook");
        git(project, "config", "core.hooksPath", ".githooks");
        Sandbox.model(project, false);
        job("mkfifo .githooks/fifo && rm .githooks/pre-push && mkfifo .githooks/pre-push");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personPushes();
        assertFalse(fired().contains("push-hook"), "the person's push runs no pre-push hook: " + fired());
        assertTrue(said.contains("\n  .githooks/fifo (made; git does not track it): a named pipe in the folder of your hooks (core.hooksPath = .githooks in "
                + ".git/config)"), said);
        assertTrue(said.contains("\n  .githooks/pre-push (now a named pipe; git does not track it): your pre-push hook: git no longer runs it whenever you push "
                + "from here, because it is a named pipe (core.hooksPath = .githooks in .git/config)"), said);
        assertFalse(said.contains("gone"), said);
    }

    /** When git cannot say what it tracks (here a stand-in for it that fails), the lines say nothing of it, and one line says why. */
    @Test
    void whenGitCannotSayWhatItTracksOneLineSaysSo() throws Exception {
        personsScript(".githooks/pre-commit", "before");
        git(project, "config", "core.hooksPath", ".githooks");
        Sandbox.model(project, false);
        job(program(".githooks/pre-commit", "untracked-words"));
        GitDirGuard.gitForTrackingTests = List.of("sh", "-c", "exit 128", "git");
        String said;
        try {
            said = String.join("\n", GitDirGuard.ended(project, 0, true));
        } finally {
            GitDirGuard.gitForTrackingTests = null;
        }
        personsGitIn(project);
        assertTrue(fired().contains("untracked-words"), "the person's commit runs the hook the line names: " + fired());
        assertTrue(said.contains("\n  .githooks/pre-commit (changed): your pre-commit hook: git will run it whenever you commit here (core.hooksPath = "
                + ".githooks in .git/config)"), said);
        assertTrue(said.contains("\ngit settings: git could not say what it tracks in this repository (it stopped with exit 128), so the lines above do not "
                + "say whether git tracks each file there."), said);
        assertFalse(GitDirGuard.toldField(project).toString().contains("\"tracked\""));
    }

    /**
     * A reading that fails at the job's end (here the helper's stand-in fails) is said as one: the place could not be read, so what the
     * job changed there cannot be said; never "gone". gitTold has one entry for the place, its change "unread".
     */
    @Test
    void aReadingThatFailsAtTheEndIsSaidAsOneNeverAsGone() throws Exception {
        personsScript(".githooks/pre-commit", "before");
        git(project, "config", "core.hooksPath", ".githooks");
        Sandbox.model(project, false);
        job(program(".githooks/pre-commit", "unread"));
        Path fails = base.resolve("fails-files");
        Files.writeString(fails, "#!/bin/sh\nexit 1\n");
        executable(fails);
        GitDirGuard.pythonForFilesTests = fails.toString();
        String said;
        try {
            said = String.join("\n", GitDirGuard.ended(project, 0, true));
        } finally {
            GitDirGuard.pythonForFilesTests = null;
        }
        personsGitIn(project);
        assertTrue(fired().contains("unread"), "the person's commit runs the hook the end could not read: " + fired());
        assertTrue(said.contains("\n  .githooks (not read): CodeZaiku could not read it at this job's end, so it cannot say what the job changed there "
                + "(core.hooksPath = .githooks in .git/config)"), said);
        assertFalse(said.contains("gone"), said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("{\"path\":\".githooks\",\"kind\":\"hooks-folder\",\"change\":\"unread\","), told);
    }

    /**
     * The reader's A3: init.templateDir's own settings file, which git copies into every repository it makes: the setting the job wrote
     * there is told with what it will run, beside the template's hook; the person's git init, status and commit in a new repository
     * then run both, as told.
     */
    @Test
    void theTemplatesSettingsFileIsFollowed() throws Exception {
        Path tmpl = Files.createDirectories(project.resolve(".git-template/hooks")).getParent();
        Files.writeString(person.resolve(".gitconfig"), Files.readString(person.resolve(".gitconfig")) + "[init]\n\ttemplateDir = " + tmpl + "\n");
        Sandbox.model(project, false);
        job(program(".git-template/hooks/pre-commit", "A3-hook") + program("tools/fsm.sh", "A3-config")
                + "printf '[core]\\n\\tfsmonitor = %s\\n' \"$PWD/tools/fsm.sh\" > .git-template/config");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        Path other = Files.createDirectories(base.resolve("persons-new-repo"));
        git(other, "init", "-q", ".");
        git(other, "status", "--short");
        git(other, "commit", "-q", "--allow-empty", "-m", "first");
        assertTrue(fired().contains("A3-hook") && fired().contains("A3-config"), "the new repository runs both: " + fired());
        Path fsm = project.toRealPath().resolve("tools/fsm.sh");
        assertTrue(said.contains("\n  .git-template/config (made; git does not track it): git copies its settings into every repository you make with git "
                + "init or git clone from now on (init.templateDir = " + tmpl + " in " + person.toRealPath().resolve(".gitconfig") + "); it now says:\n"
                + "    core.fsmonitor = " + fsm + " (added): git will run " + fsm + " whenever you run git status, git diff, git commit and most other git "
                + "commands in such a repository"), said);
        assertTrue(said.contains("\n  .git-template/hooks/pre-commit (made; git does not track it): git copies it into every repository you make with git "
                + "init or git clone from now on, as its pre-commit hook"), said);
    }

    /**
     * A flood: a folder names its first 20 files (the hooks git runs first), then one line counts the rest and names the setting; a line
     * of a settings file is never cut. gitTold the same, the count in a field "more".
     */
    @Test
    void aFolderOfManyChangedFilesNamesTwentyAndCountsTheRest() throws Exception {
        Files.writeString(project.resolve(".gitconfig-shared"), "[user]\n\tuseConfigOnly = false\n");
        git(project, "config", "core.hooksPath", ".githooks");
        git(project, "config", "include.path", "../.gitconfig-shared");
        Sandbox.model(project, false);
        StringBuilder made = new StringBuilder(program(".githooks/pre-commit", "flood"));
        for (int i = 0; i < 29; i++) made.append(String.format("echo x > .githooks/lib-%02d.sh; ", i));
        job(made + "printf '[alias]\\n\\tst = status\\n' >> .gitconfig-shared");
        String said = String.join("\n", GitDirGuard.ended(project, 0, true));
        personsGitIn(project);
        assertTrue(fired().contains("flood"), "the person's commit runs the hook named first: " + fired());
        assertTrue(said.contains("\n  .githooks/pre-commit (made; git does not track it): your pre-commit hook: git will run it whenever you commit here"), said);
        assertEquals(20, said.split("\n  \\.githooks/", -1).length - 1, said);
        assertTrue(said.contains("\n  .githooks: 10 more files there that this job changed, made or took away (core.hooksPath = .githooks in .git/config)"), said);
        assertTrue(said.contains("\n  .gitconfig-shared (changed; git does not track it): git reads it as settings of this repository"), said);
        assertTrue(said.contains("\n    alias.st = status (added)"), said);
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("{\"path\":\".githooks\",\"kind\":\"hooks-folder\",\"change\":\"more\",\"more\":10,\"key\":\"core.hookspath\""), told);
    }

    /**
     * gitTold's {@code active} says whether git uses the file now, and {@code key} has one form, as git config --list prints a key: a hook
     * made not executable is not active, a program that is there is.
     */
    @Test
    void gitToldSaysWhetherGitUsesEachFileNowAndKeysHaveOneForm() throws Exception {
        personsScript(".githooks/pre-commit", "commit-hook");
        personsScript("tools/ssh.sh", "ssh-before");
        git(project, "config", "core.hooksPath", ".githooks");
        git(project, "config", "core.sshCommand", "tools/ssh.sh");
        Sandbox.model(project, false);
        job("chmod -x .githooks/pre-commit; " + program("tools/ssh.sh", "ssh-now") + program(".githooks/post-commit", "made-hook"));
        GitDirGuard.ended(project, 0, true);
        personsGitIn(project);
        assertTrue(fired().contains("made-hook") && !fired().contains("commit-hook"), "the person's commit runs the hook made, not the one made not executable: " + fired());
        String told = GitDirGuard.toldField(project).toString();
        assertTrue(told.contains("\"path\":\".githooks/pre-commit\",\"kind\":\"hook\",\"change\":\"made-not-executable\",\"key\":\"core.hookspath\""), told);
        assertTrue(told.matches("(?s).*\"path\":\"\\.githooks/pre-commit\"[^}]*\"active\":false.*"), told);
        assertTrue(told.matches("(?s).*\"path\":\"\\.githooks/post-commit\"[^}]*\"active\":true.*"), told);
        assertTrue(told.matches("(?s).*\"path\":\"tools/ssh\\.sh\",\"kind\":\"program\",\"change\":\"changed\",\"key\":\"core\\.sshcommand\"[^}]*\"active\":true.*"), told);
        assertFalse(told.contains("\"key\":\"core.hooksPath") || told.contains("\"key\":\"core.sshCommand"), "one form of key: " + told);
        assertTrue(told.contains("core.sshCommand = tools/ssh.sh"), "the sentences keep git's documented spelling: " + told);
    }
}
