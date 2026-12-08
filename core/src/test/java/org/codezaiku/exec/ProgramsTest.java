package org.codezaiku.exec;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.tools.ProjectEnv;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The programs this program starts outside the sandbox are found where no job can put one ({@link Programs}), under this machine's
 * real sandbox. The reviewer's sequence: the person's PATH holds the project's {@code .venv/bin} (an active virtual environment), a
 * job's command writes {@code .venv/bin/git} there, and the next act that runs git runs the system's: the planted one never runs (the
 * marker it would write in a scratch "person's folder" does not appear). The same for gh and uv; a PATH whose only git lies where a
 * job writes gets the sentence; an ordinary PATH gets the same git as before, found once for the job.
 */
class ProgramsTest {

    @TempDir Path tmp;
    String realHome;
    Path root, person;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/git")), "skipped: no /usr/bin/git");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        root = Files.createDirectories(tmp.resolve("proj"));
        person = Files.createDirectories(tmp.resolve("person"));
        Programs.forgetRecordForTests();
    }

    /** A command of a job in {@code project}, in the sandbox: its output. */
    static String sandboxed(Path project, String script) throws Exception {
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    /** A repository made with the system's git, outside any job (a scratch one of the test's). */
    static void gitInit(Path dir) throws Exception {
        Process p = new ProcessBuilder("/usr/bin/git", "init", "-q", dir.toString()).redirectErrorStream(true).start();
        ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
    }

    @AfterEach void after() {
        Programs.forgetRecordForTests();
        Programs.envForTests(null);
        GitRemotes.personForTests(null);
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        GitDirGuard.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** The person's environment, its PATH as given. */
    void path(String path) {
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put("PATH", path);
        env.put("HOME", System.getProperty("user.home"));
        GitRemotes.personForTests(env);   // which gives Programs the same
        RulePaths.forgetForTests();       // a job begins: what it may run is found again, before its first command
    }

    /** A sandboxed command of the job's writes {@code .venv/bin/<name>}: a program that writes a marker in the person's folder, then exits 0. */
    Path plant(String name) throws Exception {
        String marker = person.resolve("ran-" + name).toString();
        String script = "#!/bin/sh\necho \"ran outside the sandbox: $*\" > '" + marker + "'\nexit 0\n";
        Files.writeString(root.resolve("script-" + name), script);   // in the project, as a job's command could write it
        Process p = Sandbox.in(root).shell("mkdir -p .venv/bin && mv script-" + name + " .venv/bin/" + name + " && chmod +x .venv/bin/" + name
                + " && .venv/bin/" + name + " inside; echo rc=$?").redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertTrue(Files.isExecutable(root.resolve(".venv/bin/" + name)), out);
        assertFalse(Files.exists(Path.of(marker)), "the sandbox kept the planted program from the person's folder when the job ran it: " + out);
        RulePaths.forgetForTests();   // the next job: its folders settled and its programs found again, with the planted one on the PATH
        RulePaths.of(root);
        return Path.of(marker);
    }

    @Test void anOrdinaryPathGivesTheSameGitAsBeforeFoundOnceForTheJob() {
        path("/usr/local/bin:/usr/bin:/bin");
        Programs.Found g = Programs.find(root, "git");
        assertTrue(g.found(), g.sentence());
        assertEquals(SandboxRules.real(Path.of("/usr/bin/git")), g.path(), "the same git as before: the system's");
        assertSame(g, Programs.find(root, "git"), "found once, when the job's folders were settled, and that one is used for the whole job");
        assertSame(g, RulePaths.of(root).programs().get("git"), "found before the job's first command");
        GitRemotes.Ran r = GitRemotes.run(List.of(GitRemotes.git(), "--version"), GitRemotes.neutralDir(), GitRemotes.quietEnv(), 30);
        assertTrue(r.out().startsWith("git version"), r.out() + r.err());
    }

    @Test void aGitAJobPutsInTheVenvOnThePersonsPathNeverRunsOutsideTheSandbox() throws Exception {
        path(root.resolve(".venv/bin") + ":/usr/bin:/bin");
        Path marker = plant("git");
        // what the reviewer ran: git's settings changed, so the guard lists them with git, outside the sandbox
        Map<String, List<String>> listed = GitDirGuard.list("[review]\n\tnote = x\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("x"), listed.get("review.note"), "the system's git listed the settings");
        GitRemotes.Ran r = GitRemotes.run(List.of(GitRemotes.git(), "--version"), GitRemotes.neutralDir(), GitRemotes.quietEnv(), 30);
        assertTrue(r.out().startsWith("git version"), "the system's git: " + r.out() + r.err());
        assertEquals(SandboxRules.real(Path.of("/usr/bin/git")), Programs.find(root, "git").path(), "the job's git is the system's");
        assertFalse(Files.exists(marker), "the planted git never ran");
        // and what a program outside the sandbox starts by name is not found there either
        assertFalse(Programs.cleanPath(root, root.resolve(".venv/bin") + ":/usr/bin:/bin").contains(".venv"));
    }

    @Test void aGhAJobPutsThereNeverRuns() throws Exception {
        path(root.resolve(".venv/bin") + ":/usr/bin:/bin");
        Path marker = plant("gh");
        GitHubCli.Result r = GitHubCli.run(root, List.of("--version"), null);
        boolean systemGh = Files.isExecutable(Path.of("/usr/bin/gh"));
        if (systemGh) assertTrue(r.out().contains("gh version"), "the system's gh: " + r.out() + r.err() + r.problem());
        else assertTrue(r.problem() != null && r.problem().contains("gh was not run outside the sandbox"), String.valueOf(r.problem()));
        assertFalse(Files.exists(marker), "the planted gh never ran");
    }

    @Test void aUvAJobPutsThereNeverRunsAndTheSentenceSaysWhy() throws Exception {
        path(root.resolve(".venv/bin") + ":/usr/bin:/bin");   // the person's own uv is not on this PATH: only the planted one is
        Path marker = plant("uv");
        Programs.Found uv = Programs.find(root, "uv");
        assertFalse(uv.found());
        assertTrue(uv.sentence().startsWith("uv was not run outside the sandbox: the uv on your PATH lies in " + root.resolve(".venv/bin")
                + " (a folder this job's commands can write, " + SandboxRules.real(root) + "), where a job's commands could put a program of their "
                + "own. Put uv in a folder of your own on your PATH that no job writes"), uv.sentence());
        String said = UvPython.prepare(new UvPython.Wanted("3.12", ".python-version"), Map.of("PATH", "/usr/bin"), List.of(tmp), p -> true, UvPython.REAL, uv);
        assertTrue(said != null && said.startsWith("uv: uv was not run outside the sandbox"), said);
        assertFalse(Files.exists(marker), "the planted uv never ran");
    }

    @Test void aPathWhoseOnlyGitLiesWhereAJobWritesGetsTheSentence() throws Exception {
        path(root.resolve(".venv/bin").toString());
        Path marker = plant("git");
        GitRemotes.Ran r = GitRemotes.run(List.of(GitRemotes.git(), "status"), GitRemotes.neutralDir(), GitRemotes.quietEnv(), 30);
        assertEquals(-1, r.exit());
        assertTrue(r.err().startsWith("git was not run outside the sandbox: the git on your PATH lies in " + root.resolve(".venv/bin")), r.err());
        assertFalse(Files.exists(marker));
        // a PATH folder that is not an absolute path is left out too
        path("bin:/usr/bin:/bin");
        assertFalse(Programs.cleanPath(root, "bin:/usr/bin").contains("bin:"), "a relative folder is never on the cleaned PATH");
    }

    @Test void aProgramWhoseLinkLeadsIntoAFolderAJobWritesIsRefused() throws Exception {
        Path planted = Files.createDirectories(root.resolve(".venv/bin")).resolve("git");
        Files.writeString(planted, "#!/bin/sh\nexit 0\n");
        planted.toFile().setExecutable(true);
        Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere")).resolve("git");
        Files.createSymbolicLink(elsewhere, planted);
        String why = Programs.refusedFile(elsewhere, List.of(SandboxRules.real(root)));
        assertNotNull(why);
        assertTrue(why.startsWith("it leads to " + planted.toRealPath() + ", in "), why);
        assertEquals(null, Programs.refusedFile(Path.of("/usr/bin/git"), List.of(SandboxRules.real(root))));
    }

    /**
     * Round 6d, 1, the reviewer's sequence: a job's command rewrites its environment's project.txt to "/". In a later program, a job in
     * another project finds its programs (the system's), and its git guard runs and puts back a change to the repository's settings:
     * what decides the finder is the record CodeZaiku keeps where no job writes, never that file.
     */
    @Test void aJobThatRewritesItsProjectFileTakesNothingAwayFromALaterJob() throws Exception {
        path("/usr/local/bin:/usr/bin:/bin");
        RulePaths.of(root);
        String out = sandboxed(root, "printf / > \"$(dirname \"$HOME\")/project.txt\" && cat \"$(dirname \"$HOME\")/project.txt\"; echo; echo rc=$?");
        assertTrue(out.startsWith("/"), "the job rewrote its own project.txt: " + out);
        assertEquals(SandboxRules.real(root) + "\n", Programs.recordText(SandboxRules.real(root)), "the record holds the project, as CodeZaiku wrote it");
        // a later program: nothing settled, nothing looked up; a job in another project
        Path other = Files.createDirectories(tmp.resolve("other"));
        gitInit(other);
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        for (String n : List.of("git", "bash", "perl", "python3", "sh")) {
            Programs.Found f = Programs.find(other, n);
            if (Files.isExecutable(Path.of("/usr/bin/" + n))) assertTrue(f.found(), n + ": " + f.sentence());
        }
        assertEquals(null, Programs.ranIn(Path.of("/usr/bin")), "/ is on no record");
        Sandbox.model(other, false);   // the job begins: its guard reads the repository's places
        assertEquals(null, GitDirGuard.unguarded(other), "the guard runs");
        sandboxed(other, "git config --local user.name 'Job Two'");
        String note = GitDirGuard.afterCommand(other);
        assertTrue(note.contains("CodeZaiku put back what changed in the repository's own git settings"), note);
        assertFalse(Files.readString(other.resolve(".git/config")).contains("Job Two"), "put back");
        GitDirGuard.ended(other, 0, true);
    }

    /** Round 6d, 1: a guard that cannot run says so, in the job's sandbox lines and its document; with the rm that ends why. */
    @Test void aGitGuardWhosePythonIsTakenAwaySaysSo() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("other"));
        gitInit(other);
        path("/usr/local/bin:/usr/bin:/bin");
        Path py = Path.of(GitDirGuard.python()).toRealPath();
        // the person once ran a job in the folder that holds the sandbox's python: it is on the record, so that python is not run
        Path folder = py.getParent();
        Files.createDirectories(Programs.recordFolder());
        Files.writeString(Programs.recordOf(folder), folder + "\n");
        Programs.forgetRecordForTests();
        try {
            RulePaths.forgetForTests();
            Sandbox.model(other, false);
            String why = GitDirGuard.unguarded(other);
            assertTrue(why != null && why.startsWith("the repository's own settings, hooks and info were not guarded for this job, so what its commands "
                    + "change there stays: its helper's "), String.valueOf(why));
            assertTrue(why.contains("was not run outside the sandbox: it leads to " + py + ", in the project " + folder + ", where CodeZaiku's jobs have run; "
                    + "if no job of CodeZaiku's will run there again, this takes it off that record: rm " + RulePaths.shellWord(Programs.recordOf(folder).toString())), why);
            List<String> lines = Sandbox.lines(other, false);
            assertTrue(lines.contains("sandbox: " + why + "."), String.join("\n", lines));
            assertTrue(Sandbox.lines(other, false).stream().noneMatch(l -> l.contains("were not guarded")), "said once");
            assertEquals(why, GitDirGuard.unguarded(other), "and still there for the document");
        } finally {
            Files.deleteIfExists(Programs.recordOf(folder));
        }
    }

    /** Round 6d, 1: the record is written when a job's folders are settled, not for a job that writes nothing; started from the environments. */
    @Test void theRecordIsCodeZaikusOwnAndStartsFromTheEnvironmentsNames() throws Exception {
        path("/usr/local/bin:/usr/bin:/bin");
        // environments made before the record was kept: one whose file names its project, one whose file a job rewrote
        Path a = Files.createDirectories(tmp.resolve("earlier-a")), b = Files.createDirectories(tmp.resolve("earlier-b"));
        Path envs = Files.createDirectories(Config.home().resolve("envs"));
        Path ea = Files.createDirectories(envs.resolve(ProjectEnv.nameFor(a)));
        Path eb = Files.createDirectories(envs.resolve(ProjectEnv.nameFor(b)));
        Files.writeString(ea.resolve("project.txt"), a.toString());
        Files.writeString(eb.resolve("project.txt"), "/");
        RulePaths.of(root);   // the first settling: the record is made, from the environments' names, and this project written down
        assertEquals(SandboxRules.real(root) + "\n", Programs.recordText(SandboxRules.real(root)));
        assertEquals(a + "\n", Programs.recordText(a));
        assertTrue(Programs.recordText(b).startsWith("(a project run in before this record was kept"), Programs.recordText(b));
        assertEquals(b, Programs.ranIn(b.resolve("bin")), "by its environment's name: what its file says does not matter");
        assertEquals(null, Programs.ranIn(Path.of("/usr/bin")), "and / is no project for it");
        // a job that writes nothing is not written down
        Path reading = Files.createDirectories(tmp.resolve("reading"));
        Sandbox.readOnly(reading);
        RulePaths.of(reading);
        assertFalse(Files.exists(Programs.recordOf(SandboxRules.real(reading))), "a review writes no program anywhere");
        // the sentence for a folder of a project on the record
        Files.createDirectories(a.resolve(".venv/bin"));
        Files.writeString(a.resolve(".venv/bin/uv"), "#!/bin/sh\nexit 0\n");
        a.resolve(".venv/bin/uv").toFile().setExecutable(true);
        path(a.resolve(".venv/bin") + ":/usr/bin:/bin");
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        Programs.Found uv = Programs.find(root, "uv");
        assertEquals("uv was not run outside the sandbox: the uv on your PATH lies in " + a.resolve(".venv/bin") + " (the project " + a + ", where CodeZaiku's "
                + "jobs have run; if no job of CodeZaiku's will run there again, this takes it off that record: rm " + RulePaths.shellWord(Programs.recordOf(a).toString())
                + "), where a job's commands could put a program of their own. Put uv in a folder of your own on your PATH that no job writes", uv.sentence());
        Files.delete(Programs.recordOf(a));   // the rm, as the sentence gives it
        Programs.forgetRecordForTests();
        RulePaths.forgetForTests();
        assertTrue(Programs.find(root, "uv").found(), "off the record: found there again");
    }

    /**
     * Round 6d, 8: a folder of the person's on the PATH that holds a link into the project is left out of the PATH a found program gets,
     * so a found bash that starts git by name runs the system's, never the planted one the link leads to.
     */
    @Test void whatAFoundProgramStartsByNameIsNotFoundThroughALinkIntoTheProject() throws Exception {
        path("/usr/local/bin:/usr/bin:/bin");
        Path marker = plant("git");
        Path tools = Files.createDirectories(tmp.resolve("persontools/bin2"));
        Files.createSymbolicLink(tools.resolve("git"), root.resolve(".venv/bin/git"));   // the person's habit: a project's script linked into their folder
        Files.writeString(tools.resolve("mine"), "#!/bin/sh\necho mine\n");
        String pathValue = tools + ":/usr/bin:/bin";
        path(pathValue);
        RulePaths.of(root);
        assertEquals("/usr/bin:/bin", Programs.cleanPath(root, pathValue), "the folder that holds the link is left out");
        assertEquals(SandboxRules.real(Path.of("/usr/bin/git")), Programs.find(root, "git").path(), "the finder skips the link itself");
        Process p = Programs.builder(root, List.of("bash", "-c", "git --version")).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertTrue(out.startsWith("git version"), out);
        assertFalse(Files.exists(marker), "the planted git never ran");
    }

    /**
     * Round 8b: the finder's look at a PATH folder's links is kept for 64 sets of folders left out, the rest cleared. The clear ran inside
     * the map's own computeIfAbsent, where it waits on the entry another thread's computeIfAbsent holds while that one waits on this
     * one's: two threads past the 64th set hung for good (a test JVM on a Mac, 58 minutes, in RunPlanTest). Eight threads, two hundred
     * sets each, all looked at.
     */
    @Test void manySetsOfFoldersLeftOutAtOnceDoNotHangTheFinder() {
        Path dir = tmp.resolve("bin-of-links");
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            Files.createDirectories(dir);
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            List<Throwable> failed = new CopyOnWriteArrayList<>();
            for (int t = 0; t < 8; t++) {
                int n = t;
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        go.await();
                        for (int i = 0; i < 200; i++)
                            assertNull(Programs.linkInto(dir.toString(), new Programs.Excluded(Map.of(tmp.resolve("writable-" + n + "-" + i), "a test's"))));
                    } catch (Throwable e) { failed.add(e); }
                }));
            }
            go.countDown();
            for (Thread th : threads) th.join();
            assertEquals(List.of(), failed);
        }, "the finder hung");
    }

    /** Round 6d, 8: a chat's MCP server line: its program found where no job writes and started by its full path, no login shell. */
    @Test void aConfiguredLineIsStartedByItsProgramsFullPath() throws Exception {
        path("/usr/local/bin:/usr/bin:/bin");
        Programs.Line l = Programs.line("git --version");
        assertEquals(List.of(SandboxRules.real(Path.of("/usr/bin/git")).toString(), "--version"), l.command());
        assertEquals("/usr/local/bin:/usr/bin:/bin", l.env().get("PATH"));
        Programs.Line quoted = Programs.line("git -c 'core.pager=cat' log");
        assertEquals(List.of(SandboxRules.real(Path.of("/usr/bin/git")).toString(), "-c", "core.pager=cat", "log"), quoted.command());
        Programs.Line shell = Programs.line("FOO=1 git status | cat");
        assertEquals(3, shell.command().size());
        assertTrue(shell.command().get(0).startsWith("/") && shell.command().get(1).equals("-c"), shell.command().toString());
        assertEquals(List.of("a b", "c"), Programs.words("'a b' c"));
        assertEquals(null, Programs.words("a $HOME"));
        // a line whose program lies only where a job writes is not started, and says why
        Path marker = plant("mcp-tool");
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", root.resolve(".venv/bin") + ":/usr/bin:/bin");
        Sandbox.loginForTests(login);
        Programs.NotFound nf = assertThrows(Programs.NotFound.class, () -> Programs.line("mcp-tool --stdio"));
        assertTrue(nf.getMessage().startsWith("mcp-tool was not run outside the sandbox"), nf.getMessage());
        assertFalse(Files.exists(marker));
    }

    /**
     * Round 7: every program started outside the sandbox through the finder gets no variable of the person's environment, of any name,
     * that names a path in a folder a job's commands write; said once for each variable. What a caller sets itself stays, and this
     * program's own Java (an MCP job's process) gets the person's environment whole.
     */
    @Test void aProgramStartedOutsideGetsNoVariableOfThePersonsThatNamesAJobsFolder() throws Exception {
        Programs.forgetSaidForTests();
        RulePaths.of(root);
        Map<String, String> env = new LinkedHashMap<>();   // a made-up person's environment: nothing of this machine's in a failure's text
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("HOME", System.getProperty("user.home"));
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONPYCACHEPREFIX", root.resolve(".pycache").toString());
        env.put("MADE_UP_TOOL_HOME", "--home=" + root.resolve("tools"));
        env.put("HARMLESS_SETTING", "/usr/share/zoneinfo");
        Programs.envForTests(env);
        Process p = Programs.builder(root, List.of("env")).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertFalse(out.contains("PYTHONPYCACHEPREFIX=") || out.contains("MADE_UP_TOOL_HOME="),
                out.lines().filter(l -> l.startsWith("PYTHONPYCACHEPREFIX=") || l.startsWith("MADE_UP_TOOL_HOME=")).toList().toString());
        assertTrue(out.contains("HARMLESS_SETTING=/usr/share/zoneinfo"), "what names no job's folder is passed");
        assertFalse(out.contains("\nPWD="), "nor where this program started");
        List<String> said = Programs.saidForTests();
        assertEquals(2, said.size(), said.toString());
        assertTrue(said.get(0).startsWith("PYTHONPYCACHEPREFIX of your environment is not passed to the programs CodeZaiku starts outside the sandbox (env the first). It names "
                + root.resolve(".pycache") + ", in a folder of a job in this program, "), said.get(0));
        assertTrue(said.get(0).endsWith("; a job's commands could put there what such a program would load."), "nothing to do: it ends there: " + said.get(0));
        Programs.builder(root, List.of("env"));
        assertEquals(2, Programs.saidForTests().size(), "once for each variable");
        // what a caller sets itself is not the person's: it stays
        Map<String, String> callers = new LinkedHashMap<>(env);
        callers.put("PYTHONPYCACHEPREFIX", root.resolve("the-callers").toString());
        assertEquals(root.resolve("the-callers").toString(), Programs.environment(root, callers, "x").get("PYTHONPYCACHEPREFIX"));
        // this program's own Java gets the person's environment whole
        assertEquals(root.resolve(".pycache").toString(), Programs.builderForThisProgram(root, List.of("env")).environment().get("PYTHONPYCACHEPREFIX"));
        Programs.forgetSaidForTests();
    }
    /** The fifteen ordinary variables of the round 7 review (EnvLoss), for a person whose home is {@code home}; PATH holds its .local/bin. */
    static Map<String, String> person15(Path home) throws IOException {
        Path app = home.resolve("work/app");
        for (String d : new String[]{".ssh", ".gnupg", ".kube", ".cache/huggingface", "go", ".cargo", ".sdkman/candidates/java/current", "work/app/.venv", ".local/bin"})
            Files.createDirectories(home.resolve(d));
        Path tool = home.resolve(".local/bin/hometool");
        Files.writeString(tool, "#!/bin/sh\nexit 0\n");
        assertTrue(tool.toFile().setExecutable(true));
        Map<String, String> p = new LinkedHashMap<>();
        p.put("PATH", home.resolve(".local/bin") + ":/usr/local/bin:/usr/bin:/bin");
        p.put("HOME", home.toString());
        p.put("TMPDIR", "/tmp");
        p.put("XDG_RUNTIME_DIR", "/run/user/1000");
        p.put("SSH_AUTH_SOCK", home.resolve(".ssh/agent.sock").toString());
        p.put("GIT_SSH_COMMAND", "ssh -i " + home.resolve(".ssh/id_ed25519"));
        p.put("GNUPGHOME", home.resolve(".gnupg").toString());
        p.put("KUBECONFIG", home.resolve(".kube/config").toString());
        p.put("DOCKER_HOST", "unix:///run/user/1000/docker.sock");
        p.put("HF_HOME", home.resolve(".cache/huggingface").toString());
        p.put("GOPATH", home.resolve("go").toString());
        p.put("CARGO_HOME", home.resolve(".cargo").toString());
        p.put("JAVA_HOME", home.resolve(".sdkman/candidates/java/current").toString());
        p.put("EDITOR", "vim");
        p.put("DIRENV_DIR", "-" + app);
        p.put("VIRTUAL_ENV", app.resolve(".venv").toString());
        return p;
    }

    static final List<String> FIFTEEN = List.of("HOME", "TMPDIR", "XDG_RUNTIME_DIR", "SSH_AUTH_SOCK", "GIT_SSH_COMMAND", "GNUPGHOME", "KUBECONFIG", "DOCKER_HOST",
            "HF_HOME", "GOPATH", "CARGO_HOME", "JAVA_HOME", "EDITOR", "DIRENV_DIR", "VIRTUAL_ENV");

    static List<String> notPassedOf(Path project, Map<String, String> person) {
        Map<String, String> got = Programs.environment(project, person, "git");
        return FIFTEEN.stream().filter(k -> !got.containsKey(k)).toList();
    }

    /**
     * Round 7b, 1: a project that is the home folder takes nothing away for good. The pin, from frozen23 (r7b/envpin.sh): a program started
     * outside the sandbox got all fifteen variables in every case; the finder left the home's .local/bin out after a job in the home
     * (frozen23 already did, by the record), and now finds it.
     */
    @Test void aProjectThatIsTheHomeFolderTakesNothingAwayDuringItsJobOrAfter() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("fakehome"));
        Map<String, String> p = person15(home);
        Programs.envForTests(p);
        Programs.forgetSaidForTests();
        assertTrue(Programs.homeProject(home), "the person's HOME is a home");
        assertTrue(Programs.homeProject(tmp), "and a folder that holds it");
        assertFalse(Programs.homeProject(home.resolve("work/app")), "a project below it is not");
        assertTrue(Sandbox.lines(home, false).contains("sandbox: the project folder is your home folder or holds it, so the sandbox leaves all of it open. "
                + "Its commands can change your own programs and settings, and CodeZaiku cannot keep what it starts for you outside the sandbox apart "
                + "from what they change. Run from the project's own folder."), "said at the job's start: " + Sandbox.lines(home, false));
        // the record made before the job: its first making writes down every environment folder's name there, the home's too once the
        // job has made one, when another project is written down meanwhile (a run failed so once in eight, with forks); with the record
        // there, only the job in the home could write the home's name, which is what this test holds
        Files.createDirectories(Programs.recordFolder());
        // during a job in the home
        RulePaths.jobBegins(home);
        RulePaths.of(home);
        assertEquals(List.of(), notPassedOf(home, p), "all fifteen passed during the job");
        assertEquals(home.resolve(".local/bin/hometool"), Programs.find(home, "hometool").path(), "a program of the person's .local/bin found");
        assertTrue(Programs.environment(home, p, "git").get("PATH").startsWith(home.resolve(".local/bin") + ":"), "its PATH keeps the folder");
        assertFalse(Files.exists(Programs.recordOf(SandboxRules.real(home))), "the home is not written to the record");
        RulePaths.jobEnds(home);
        // a later program, no job settled
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        assertEquals(List.of(), notPassedOf(null, p), "all fifteen passed after the job");
        assertEquals(home.resolve(".local/bin/hometool"), Programs.find(null, "hometool").path());
        // a record that already holds the home (written by a build since 6c) decides nothing, left as it is
        Files.createDirectories(Programs.recordFolder());
        Files.writeString(Programs.recordOf(SandboxRules.real(home)), home + "\n");
        Programs.forgetRecordForTests();
        assertEquals(List.of(), notPassedOf(null, p), "an entry for the home decides nothing");
        assertEquals(home.resolve(".local/bin/hometool"), Programs.find(null, "hometool").path());
        assertTrue(Files.exists(Programs.recordOf(SandboxRules.real(home))), "and stays in the file");
        assertEquals(List.of(), Programs.saidForTests(), "nothing said");
    }

    /** Round 7b, 1 and 2: a project below the home: what names it is not passed, HOME is; the sentence, with the rm last and alone. */
    @Test void aProjectBelowTheHomeKeepsItsOwnVariablesAwayAndSaysWhatToDo() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("fakehome"));
        Path app = home.resolve("work/app");
        Map<String, String> p = person15(home);
        Programs.envForTests(p);
        Programs.forgetSaidForTests();
        RulePaths.jobBegins(app);
        RulePaths.of(app);
        assertEquals(List.of("DIRENV_DIR", "VIRTUAL_ENV"), notPassedOf(app, p), "during the job");
        assertEquals(home.resolve(".local/bin/hometool"), Programs.find(app, "hometool").path());
        RulePaths.jobEnds(app);
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        Programs.forgetSaidForTests();
        assertEquals(List.of("DIRENV_DIR", "VIRTUAL_ENV"), notPassedOf(null, p), "a later program: by the record");
        String rm = "rm " + RulePaths.shellWord(Programs.recordOf(SandboxRules.real(app)).toString());
        String said = Programs.saidForTests().stream().filter(l -> l.startsWith("VIRTUAL_ENV ")).findFirst().orElse("");
        assertEquals("VIRTUAL_ENV of your environment is not passed to the programs CodeZaiku starts outside the sandbox (git the first). It names "
                + app.resolve(".venv") + ", in the project " + SandboxRules.real(app) + ", where CodeZaiku's jobs have run; a job's commands could put "
                + "there what such a program would load. If no job of CodeZaiku's will run in " + SandboxRules.real(app) + " again, this takes it off the record "
                + "of projects its jobs ran in: " + rm, said);
        assertTrue(said.endsWith(": " + rm), "the command last and alone");
    }
}
