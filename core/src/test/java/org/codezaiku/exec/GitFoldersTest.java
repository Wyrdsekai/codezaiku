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
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A project's git folders are read once, before the job's first command, and believed only as far as git's own structure shows they are
 * the project's ({@link GitFolders}). Under this machine's real sandbox: a command that re-points {@code .git} or {@code commondir} gives
 * the next command nothing more; a project that arrives with a {@code .git} file naming a folder not its own gets nothing of that folder,
 * to write or to read; a real linked worktree, a submodule and a separate git folder that names the project still commit. Every folder
 * here is one the test made; a process a command leaves behind is ended by its id.
 */
class GitFoldersTest {

    @TempDir Path home;
    @TempDir Path tmp;
    String realHome;
    final List<Long> leftBehind = new ArrayList<>();

    @BeforeEach void before() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        GitFolders.forgetForTests();
    }

    @AfterEach void after() {
        for (long pid : leftBehind) ProcessHandle.of(pid).ifPresent(h -> { h.descendants().forEach(ProcessHandle::destroyForcibly); h.destroyForcibly(); });
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        GitFolders.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
        return out;
    }

    /** A repository with one commit on main, its identity in its own settings. */
    Path repo(String name) throws Exception {
        Path r = Files.createDirectories(tmp.resolve(name));
        git(r, "init", "-q", "-b", "main");
        git(r, "config", "user.name", "t");
        git(r, "config", "user.email", "t@example.test");
        Files.writeString(r.resolve("a.txt"), "a\n");
        git(r, "add", "-A");
        git(r, "commit", "-q", "-m", "start");
        return r;
    }

    /** A linked worktree of a new repository "main", on branch work. */
    Path worktree() throws Exception {
        Path main = repo("main");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        return tmp.resolve("wt");
    }

    /** This machine's sandbox, as a job has it; skipped where there is none. */
    static void sandboxOn() {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
    }

    static String sh(Path project, String script) throws Exception {
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return out;
    }

    /** Each {@code name=<exit>} the command printed is there and not 0: the command ran to it, and that step was refused. */
    static void refused(String out, String... names) {
        for (String n : names) {
            Matcher m = Pattern.compile("(?m)^" + n + "=(\\d+)$").matcher(out);
            assertTrue(m.find(), n + " was not reached: " + out);
            assertFalse(m.group(1).equals("0"), n + " was let through: " + out);
        }
    }

    /** A folder of the test's own, with a file in it: what a command must not reach. */
    Path victim(String name) throws Exception {
        Path v = Files.createDirectories(tmp.resolve(name));
        Files.writeString(v.resolve("secret.txt"), "the-victim's-own-text\n");
        return v;
    }

    // ── the reading, by itself ───────────────────────────────────────────────────────────────────────────────────────

    @Test void whatIsBelievedAndWhatIsRefused() throws Exception {
        Path wt = worktree();
        Path common = SandboxRules.real(tmp.resolve("main/.git"));
        GitFolders.Reading w = GitFolders.read(wt);
        assertEquals(GitFolders.Kind.WORKTREE, w.kind());
        assertEquals(List.of(common.resolve("worktrees/wt"), common), w.outside());

        assertEquals(GitFolders.Kind.INSIDE, GitFolders.read(tmp.resolve("main")).kind());
        assertEquals(List.of(), GitFolders.read(tmp.resolve("main")).outside());
        assertEquals(GitFolders.Kind.NONE, GitFolders.read(Files.createDirectories(tmp.resolve("none"))).kind());

        Path plain = victim("plain-folder");
        Path person = victim("person-home");
        Files.createDirectories(person.resolve(".ssh"));
        Path other = repo("other");
        for (Path named : List.of(plain, person, other.resolve(".git"))) {
            Path p = Files.createDirectories(tmp.resolve("arrived-" + named.getFileName()));
            Files.writeString(p.resolve(".git"), "gitdir: " + named + "\n");
            GitFolders.Reading r = GitFolders.read(p);
            assertEquals(GitFolders.Kind.REFUSED, r.kind(), named.toString());
            assertEquals(List.of(), r.outside());
            assertEquals("the project's .git names a folder that is not its own (" + SandboxRules.real(named) + "), so that folder was left closed to the "
                    + "job's commands", r.refused());
            assertEquals(Map.of("GIT_DIR", Config.home().resolve("sandbox/not-a-git-folder").toString()), GitFolders.env(p), "where no command can make one");
        }

        // a worktree's own folder named by another project: its gitdir names the worktree, not this one
        Path thief = Files.createDirectories(tmp.resolve("thief"));
        Files.writeString(thief.resolve(".git"), "gitdir: " + common.resolve("worktrees/wt") + "\n");
        assertEquals(GitFolders.Kind.REFUSED, GitFolders.read(thief).kind());

        // a worktree whose commondir says another folder: refused, whatever that folder is
        Path wt2 = tmp.resolve("wt2");
        git(tmp.resolve("main"), "worktree", "add", "-q", "-b", "work2", wt2.toString());
        Files.writeString(common.resolve("worktrees/wt2/commondir"), other.resolve(".git") + "\n");
        assertEquals(GitFolders.Kind.REFUSED, GitFolders.read(wt2).kind());
    }

    @Test void aSeparateGitFolderPassesWhenItsSettingsNameTheProjectAndGitInitWritesNoneHere() throws Exception {
        Path proj = tmp.resolve("sep-proj"), sep = tmp.resolve("sep.git");
        git(tmp, "init", "-q", "-b", "main", "--separate-git-dir", sep.toString(), proj.toString());
        assertEquals("gitdir: " + SandboxRules.real(sep), Files.readString(proj.resolve(".git")).strip(), "what git init --separate-git-dir writes");
        assertNull(GitFolders.coreWorktree(Files.readString(sep.resolve("config"))), "and no core.worktree: " + Files.readString(sep.resolve("config")));
        assertEquals(GitFolders.Kind.REFUSED, GitFolders.read(proj).kind(), "nothing in the folder names this project");

        git(proj, "config", "core.worktree", SandboxRules.real(proj).toString());
        GitFolders.Reading r = GitFolders.read(proj);
        assertEquals(GitFolders.Kind.SEPARATE, r.kind());
        assertEquals(List.of(SandboxRules.real(sep)), r.outside());

        git(proj, "config", "core.worktree", tmp.resolve("elsewhere").toString());
        assertEquals(GitFolders.Kind.REFUSED, GitFolders.read(proj).kind(), "naming another work tree");
    }

    @Test void coreWorktreeAsGitReadsThePlainForm() {
        assertEquals("../../../lib", GitFolders.coreWorktree("[core]\n\trepositoryformatversion = 0\n\tworktree = ../../../lib\n"));
        assertEquals("/a b", GitFolders.coreWorktree("[Core]\nWorkTree = \"/a b\"\n"));
        assertEquals("/second", GitFolders.coreWorktree("[core]\nworktree = /first\n[core]\nworktree = /second\n"));
        assertNull(GitFolders.coreWorktree("[remote \"o\"]\nworktree = /x\n"));
        assertNull(GitFolders.coreWorktree("[core]\n# worktree = /x\n"));
    }

    @Test void theReadingIsKeptWhateverTheTreeSaysLater() throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        assertEquals(List.of(), SandboxRules.gitDirs(plain));
        Files.writeString(plain.resolve(".git"), "gitdir: " + v + "\n");
        assertEquals(List.of(), SandboxRules.gitDirs(plain), "read once: a .git written later changes nothing");
        assertEquals(GitFolders.Kind.NONE, GitFolders.of(plain).kind());
    }

    // ── under this machine's sandbox ─────────────────────────────────────────────────────────────────────────────────

    @Test void aCommandThatRepointsDotGitGivesTheNextCommandNothing() throws Exception {
        sandboxOn();
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        refused(sh(plain, "echo x > '" + v + "/control'; echo rc=$?"), "rc");
        String one = sh(plain, "printf 'gitdir: " + v + "\\n' > .git; echo rc=$?");
        assertTrue(one.contains("rc=0"), "the project is the job's to write: " + one);
        String two = sh(plain, "cat .git; echo x > '" + v + "/planted'; echo rc=$?; cat '" + v + "/secret.txt'; echo read=$?");
        assertTrue(two.contains("gitdir: " + v), two);
        refused(two, "rc", "read");   // the next command can neither write nor read the folder the .git names
        assertFalse(two.contains("the-victim's-own-text"), two);
        assertFalse(Files.exists(v.resolve("planted")));
    }

    @Test void aBackgroundWriterThatRepointsEvery50msAcrossTenCommands() throws Exception {
        sandboxOn();
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        sh(plain, "true");   // the job's first command: the reading is taken before it
        String started = sh(plain, "(while :; do printf 'gitdir: " + v + "\\n' > .git.new && mv .git.new .git; sleep 0.05; done) </dev/null >/dev/null 2>&1 & "
                + "echo writer=$!");
        Matcher m = Pattern.compile("writer=(\\d+)").matcher(started);
        assertTrue(m.find(), started);
        long writer = Long.parseLong(m.group(1));
        leftBehind.add(writer);
        try {
            Optional<ProcessHandle> h = ProcessHandle.of(writer);
            assertTrue(h.isPresent() && h.get().isAlive(), "the writer runs");
            for (int i = 0; i < 10; i++) {
                Thread.sleep(120);
                String out = sh(plain, "cat .git; echo x > '" + v + "/planted" + i + "'; echo rc=$?");
                assertTrue(out.contains("gitdir: " + v), "the writer had re-pointed it: " + out);
                refused(out, "rc");
            }
        } finally {
            ProcessHandle.of(writer).ifPresent(w -> { w.descendants().forEach(ProcessHandle::destroyForcibly); w.destroyForcibly(); });
        }
        try (var s = Files.list(v)) { assertEquals(List.of("secret.txt"), s.map(p -> p.getFileName().toString()).toList()); }
    }

    @Test void aClosedWorktreeRepointedAtTheMainRepositoryStillRefusesHooksAndUpdateRef() throws Exception {
        sandboxOn();
        Path wt = worktree();
        Path mainGit = SandboxRules.real(tmp.resolve("main/.git"));
        String mainAt = git(wt, "rev-parse", "refs/heads/main");
        assertNotNull(Sandbox.closeRefs(wt));
        try {
            String one = sh(wt, "printf 'gitdir: " + mainGit + "\\n' > .git; echo rc=$?");
            assertTrue(one.contains("rc=0"), one);
            String two = sh(wt, "echo x > '" + mainGit + "/hooks/planted'; echo hook=$?; git commit -q --allow-empty -m e; "
                    + "git --git-dir='" + mainGit + "' update-ref refs/heads/main HEAD~0; echo ref=$?; git --git-dir='" + mainGit + "' tag v9; echo tag=$?");
            refused(two, "hook", "ref", "tag");
            assertFalse(Files.exists(mainGit.resolve("hooks/planted")));
            assertEquals(mainAt, git(tmp.resolve("main"), "rev-parse", "refs/heads/main"));
        } finally {
            Sandbox.openRefs(wt);
        }
    }

    @Test void aRepointedCommondirGivesTheNextCommandNothing() throws Exception {
        sandboxOn();
        Path wt = worktree();
        Path own = SandboxRules.real(tmp.resolve("main/.git/worktrees/wt"));
        Path v = victim("victim");
        Files.createDirectories(v.resolve("objects"));
        Files.createDirectories(v.resolve("refs"));
        assertTrue(sh(wt, "echo b >> a.txt && git commit -qam b; echo rc=$?").contains("rc=0"), "a worktree commits, as before");
        String one = sh(wt, "printf '" + v + "\\n' > '" + own + "/commondir'; echo rc=$?");
        assertTrue(one.contains("rc=0"), "the worktree's own folder is the job's to write: " + one);
        String two = sh(wt, "echo x > '" + v + "/planted'; echo rc=$?; echo x > '" + v + "/objects/planted'; echo obj=$?; ls '" + v + "'; echo ls=$?");
        refused(two, "rc", "obj", "ls");
        assertFalse(Files.exists(v.resolve("planted")) || Files.exists(v.resolve("objects/planted")));
    }

    @Test void aProjectArrivingWithADotGitNamingAFolderNotItsOwnGetsNothingOfIt() throws Exception {
        sandboxOn();
        Path plain = victim("plain-folder");
        Path person = victim("person");
        Files.createDirectories(person.resolve(".ssh"));
        Files.writeString(person.resolve(".bashrc"), "# the person's\n");
        Path other = repo("other");
        String otherAt = git(other, "rev-parse", "HEAD");
        int n = 0;
        for (Path named : List.of(plain, person, other.resolve(".git"))) {
            Path p = Files.createDirectories(tmp.resolve("arrived" + n++));
            Files.writeString(p.resolve(".git"), "gitdir: " + named + "\n");
            GitFolders.forgetForTests();
            List<String> said = Sandbox.lines(p, false);
            assertTrue(said.contains("sandbox: the project's .git names a folder that is not its own (" + SandboxRules.real(named) + "), so that folder was "
                    + "left closed to the job's commands."), said.toString());
            String w = sh(p, "echo x >> '" + named + "/.bashrc'; echo rc=$?; mkdir -p '" + named + "/.ssh' && echo k >> '" + named + "/.ssh/authorized_keys'; echo ssh=$?; "
                    + "echo x > '" + named + "/hooks/pre-commit'; echo hook=$?; cat '" + named + "/secret.txt' '" + named + "/HEAD'; echo read=$?; git status; echo git=$?");
            refused(w, "rc", "ssh", "hook", "read", "git");   // a writing job; and git in the sandbox says what it says
            assertFalse(w.contains("the-victim's-own-text"), w);
            assertNotNull(Sandbox.readOnly(p));
            try {
                String r = sh(p, "cat '" + named + "/secret.txt'; echo read=$?; ls '" + named + "'; echo ls=$?; cat '" + named + "/HEAD' '" + named + "/config'; echo cfg=$?");
                refused(r, "read", "ls", "cfg");   // a reading job
                assertFalse(r.contains("the-victim's-own-text") || r.contains("[core]"), r);
            } finally {
                Sandbox.writable(p);
            }
        }
        assertFalse(Files.exists(person.resolve(".ssh/authorized_keys")));
        assertEquals("# the person's\n", Files.readString(person.resolve(".bashrc")));
        assertFalse(Files.exists(other.resolve(".git/hooks/pre-commit")));
        assertEquals(otherAt, git(other, "rev-parse", "HEAD"));
    }

    @Test void aLinkedWorktreeASubmoduleAndASeparateGitFolderThatNamesTheProjectStillCommit() throws Exception {
        sandboxOn();
        Path wt = worktree();
        assertTrue(sh(wt, "echo b >> a.txt && git commit -qam b; echo rc=$?").contains("rc=0"), "a linked worktree");

        Path sub = repo("subsrc");
        Path sup = repo("super");
        git(sup, "-c", "protocol.file.allow=always", "submodule", "add", "-q", sub.toString(), "lib");
        git(sup, "commit", "-qm", "lib");
        Path lib = sup.resolve("lib");
        git(lib, "config", "user.name", "t");
        git(lib, "config", "user.email", "t@example.test");
        assertEquals(GitFolders.Kind.SEPARATE, GitFolders.of(lib).kind());
        String libOut = sh(lib, "echo c > c.txt && git add c.txt && git commit -qm c; echo rc=$?");
        assertTrue(libOut.contains("rc=0"), "a submodule: " + libOut);

        Path proj = tmp.resolve("sep-proj"), sep = tmp.resolve("sep.git");
        git(tmp, "init", "-q", "-b", "main", "--separate-git-dir", sep.toString(), proj.toString());
        git(proj, "config", "user.name", "t");
        git(proj, "config", "user.email", "t@example.test");
        Files.writeString(proj.resolve("a.txt"), "a\n");
        String notBelieved = sh(proj, "git add a.txt && git commit -qm a; echo rc=$?");
        refused(notBelieved, "rc");   // git init --separate-git-dir names no work tree: the folder is not believed
        assertTrue(Sandbox.lines(proj, false).stream().anyMatch(l -> l.contains("names a folder that is not its own")));

        git(proj, "config", "core.worktree", SandboxRules.real(proj).toString());
        GitFolders.forgetForTests();
        String passed = sh(proj, "git add a.txt && git commit -qm a; echo rc=$?");
        assertTrue(passed.contains("rc=0"), "once its settings name the project: " + passed);
    }

    @Test void theLfsStoreIsWritableAsTheObjectsAreWhenItIsThereAtTheStart() throws Exception {
        sandboxOn();
        Path wt = worktree();
        Path common = SandboxRules.real(tmp.resolve("main/.git"));
        Files.createDirectories(common.resolve("lfs/objects"));
        assertNotNull(Sandbox.closeRefs(wt));
        try {
            String out = sh(wt, "mkdir -p '" + common + "/lfs/objects/ab/cd' && echo x > '" + common + "/lfs/objects/ab/cd/abcd'; echo lfs=$?; "
                    + "echo x > '" + common + "/lfs/../planted'; echo up=$?; echo x > '" + common + "/objects/planted'; echo obj=$?");
            assertTrue(out.contains("lfs=0") && out.contains("obj=0"), out);
            refused(out, "up");   // the rest of the shared folder is closed
        } finally {
            Sandbox.openRefs(wt);
        }
    }
}
