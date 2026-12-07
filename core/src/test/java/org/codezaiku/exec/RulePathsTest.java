package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.tools.ProjectEnv;
import org.codezaiku.tools.ReadDepSourceTool;
import org.codezaiku.verify.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every path the sandbox's rules are made of is taken one way ({@link RulePaths}): the folders a job's commands can write are settled for
 * the job, a path inside them gets no rule of its own, and any other path is walked, a link inside one of those folders refusing it. Under
 * this machine's real sandbox, with folders the test made: a command that swaps one of CodeZaiku's own folders, or a folder on the way
 * to a toolchain, for a link opens nothing to the next command or to a reading job; a link left by an earlier job is removed at the next
 * job's start and said; a repository's worktree path made a link does not make that repository this project's; CodeZaiku's own writes in
 * those folders go through no such link; and an ordinary job's rules are what they were.
 */
class RulePathsTest {

    @TempDir Path tmp;
    String realHome, realTmpdir;
    Path home;
    Map<String, String> login;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        home = Files.createDirectories(tmp.resolve("home"));
        realHome = System.getProperty("user.home");
        realTmpdir = System.getProperty("java.io.tmpdir");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.gitIdentityForTests();
        login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        Sandbox.gitIdentityForTests();
        System.setProperty("java.io.tmpdir", realTmpdir);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    void sandboxOn() {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Sandbox.loginForTests(login);
    }

    static String sh(Path project, String script) throws Exception {
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return out;
    }

    /** Each {@code name=<exit>} the command printed is there and not 0. */
    static void refused(String out, String... names) {
        for (String n : names) {
            Matcher m = Pattern.compile("(?m)^" + n + "=(\\d+)$").matcher(out);
            assertTrue(m.find(), n + " was not reached: " + out);
            assertFalse(m.group(1).equals("0"), n + " was let through: " + out);
        }
    }

    static void allowed(String out, String... names) {
        for (String n : names) assertTrue(out.contains(n + "=0"), n + " was refused: " + out);
    }

    /** A folder of the test's own with a file in it: what a command must not reach. */
    Path victim(String name) throws IOException {
        Path v = Files.createDirectories(tmp.resolve(name));
        Files.writeString(v.resolve("secret.txt"), "the-victim's-own-text\n");
        return v;
    }

    static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
        Process p = pb.start();
        String out = ChildOutput.all(p, 60_000);
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
    }

    // ── the walk ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test void theWalkFollowsALinkOutsideTheWritableFoldersAndRefusesOneInside() throws Exception {
        Path w = Files.createDirectories(tmp.resolve("writable"));
        Path out = Files.createDirectories(tmp.resolve("outside/jdk-21/bin"));
        Files.createSymbolicLink(tmp.resolve("outside/jdk"), Path.of("jdk-21"));
        Files.createSymbolicLink(w.resolve(".venv"), out.getParent());
        assertEquals(out, RulePaths.walk(tmp.resolve("outside/jdk/bin"), List.of(w)).real(), "a link outside: followed");
        RulePaths.Walked r = RulePaths.walk(w.resolve(".venv/bin"), List.of(w));
        assertNull(r.real(), "a link inside a writable folder: refused");
        assertEquals(w.resolve(".venv"), r.link());
        Files.createSymbolicLink(tmp.resolve("outside/into"), w);
        assertNull(RulePaths.walk(tmp.resolve("outside/into/.venv/bin"), List.of(w)).real(), "into a writable folder by a link outside, then a link inside");
        assertEquals(w.resolve("not/there/yet"), RulePaths.walk(w.resolve("not/there/yet"), List.of(w)).real(), "what is not there is taken as written");
        assertEquals(out, RulePaths.walk(tmp.resolve("outside/jdk/bin/../bin"), List.of(w)).real(), "a .. after a link is the link's target's parent");
    }

    // ── B: CodeZaiku's own folders swapped for a link ─────────────────────────────────────────────────────────────

    @Test void theCacheSwappedForALinkGivesTheNextCommandNothingAndAReadingJobNothing() throws Exception {
        sandboxOn();
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        refused(sh(p, "echo x > '" + v + "/c0'; echo control=$?"), "control");
        String swap = sh(p, "rm -rf \"$HOME/../cache\" && ln -s '" + v + "' \"$HOME/../cache\"; echo rc=$?");
        allowed(swap, "rc");
        Sandbox.NotLaunched no = assertThrows(Sandbox.NotLaunched.class, () -> Sandbox.in(p).shell("echo x > '" + v + "/viaCache'"));
        assertEquals("This command was not run: a link to " + v + " stands where CodeZaiku's own folder " + RulePaths.of(p).folders().cache() + " belongs, "
                + "made by a command of this job; nothing was opened through it, and the next job here removes it and makes the folder again", no.getMessage());
        assertNotNull(Sandbox.readOnly(p));
        try {
            refused(sh(p, "cat '" + v + "/secret.txt'; echo read=$?; ls '" + v + "'; echo ls=$?"), "read", "ls");
        } finally { Sandbox.writable(p); }
        assertFalse(Files.exists(v.resolve("viaCache")));

        // the next job here: the link is found where CodeZaiku's own folder belongs, removed, the folder made again, and said
        RulePaths.jobBegins(p);
        try {
            Path cache = Sandbox.folders(p).cache();
            assertTrue(Files.isDirectory(cache, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(cache), "made again: " + cache);
            List<String> said = Sandbox.lines(p, false);
            assertTrue(said.contains("sandbox: a link to " + v + " stood where CodeZaiku's own folder " + cache + " belongs, left by a command of an "
                    + "earlier job: it was removed, and nothing was opened through it."), said.toString());
            refused(sh(p, "echo x > '" + v + "/next'; echo rc=$?"), "rc");
        } finally { RulePaths.jobEnds(p); }
        assertEquals(List.of("secret.txt"), names(v));
    }

    static List<String> names(Path dir) throws IOException {
        try (var s = Files.list(dir)) { return s.map(q -> q.getFileName().toString()).sorted().toList(); }
    }

    /**
     * A file or a named pipe a command leaves where CodeZaiku's own folder belongs (cache, home, the temporary folder kept in the
     * environment folder): within the job the next command is refused in a sentence that says what stands there; the next job removes it,
     * opening nothing, makes the folder, says so, and runs.
     */
    @Test void aFileOrAPipeAtOneOfCodeZaikusOwnNamesIsSaidAndRemoved() throws Exception {
        sandboxOn();
        Path notAFolder = Files.writeString(tmp.resolve("not-a-folder"), "");
        System.setProperty("java.io.tmpdir", notAFolder.toString());   // so the temporary folder is kept in the environment folder
        int n = 0;
        for (String name : List.of("cache", "home", "tmp")) {
            for (String kind : List.of("file", "pipe")) {
                Path p = Files.createDirectories(tmp.resolve("proj" + n++));
                Sandbox.Folders f = Sandbox.folders(p);
                Path own = switch (name) { case "cache" -> f.cache(); case "home" -> f.home(); default -> f.tmp(); };
                assertTrue(own.startsWith(f.dir()), own.toString());
                String make = kind.equals("file") ? "echo planted > '" + own + "'" : "mkfifo '" + own + "'";
                allowed(sh(p, "rm -rf '" + own + "' && " + make + "; echo rc=$?"), "rc");
                String what = kind.equals("file") ? "a file" : "a named pipe";
                Sandbox.NotLaunched no = assertThrows(Sandbox.NotLaunched.class, () -> Sandbox.in(p).shell("true"), name + " " + kind);
                assertEquals("This command was not run: " + what + " stands where CodeZaiku's own folder " + own + " belongs, made by a command of "
                        + "this job; nothing was opened through it, and the next job here removes it and makes the folder again", no.getMessage());
                RulePaths.jobBegins(p);   // the next job
                try {
                    allowed(sh(p, "echo x > '" + own + "/x'; echo rc=$?"), "rc");
                    assertTrue(Files.isDirectory(own, java.nio.file.LinkOption.NOFOLLOW_LINKS), own.toString());
                    assertTrue(RulePaths.said(p).contains(what + " stood where CodeZaiku's own folder " + own + " belongs, left by a command of an earlier "
                            + "job: it was removed, and nothing was opened through it"), RulePaths.said(p).toString());
                } finally { RulePaths.jobEnds(p); }
            }
        }
    }

    @Test void theTemporaryFolderKeptInTheEnvironmentFolderSwappedForALinkGivesNothing() throws Exception {
        sandboxOn();
        Path notAFolder = Files.writeString(tmp.resolve("not-a-folder"), "");
        System.setProperty("java.io.tmpdir", notAFolder.toString());   // the system's temporary folder cannot be had: the run's own is used
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        Path t = Sandbox.folders(p).tmp();
        assertTrue(t.startsWith(Sandbox.folders(p).dir()), "the temporary folder kept in the environment folder: " + t);
        allowed(sh(p, "echo x > \"$TMPDIR/own\"; echo own=$?"), "own");
        allowed(sh(p, "rm -rf \"$TMPDIR\" && ln -s '" + v + "' \"$TMPDIR\"; echo rc=$?"), "rc");
        assertThrows(Sandbox.NotLaunched.class, () -> Sandbox.in(p).shell("echo x > '" + v + "/viaTmp'"), "the next command: refused in a sentence");
        assertEquals(List.of("secret.txt"), names(v));
    }

    @Test void aLinkInTheCommandsHomeTurnsNoneOfCodeZaikusOwnWrites() throws Exception {
        sandboxOn();
        Path person = Files.createDirectories(tmp.resolve("person"));
        Files.writeString(person.resolve(".gitconfig"), "[user]\n\tname = Some One\n\temail = someone@example.test\n");
        login.put("HOME", person.toString());
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Path victimConfig = Files.createDirectories(tmp.resolve("victim-config/git"));
        Files.writeString(victimConfig.resolve("config"), "[credential]\n\thelper = store\n");
        Path victimM2 = Files.createDirectories(tmp.resolve("victim-m2"));
        Path v = victim("victim");
        Files.createDirectories(v.resolve("bin"));
        Files.writeString(v.resolve("bin/keep.txt"), "the person's\n");
        Path victimFile = Files.writeString(tmp.resolve("victim-file.txt"), "the person's file\n");
        Sandbox.Folders f = Sandbox.folders(p);
        // what an earlier job's commands leave: links in the commands' home, the temporary folder and the environment folder
        Files.createSymbolicLink(f.home().resolve(".config"), victimConfig.getParent());
        Files.createSymbolicLink(f.home().resolve(".m2"), victimM2);
        Files.createSymbolicLink(f.tmp().resolve("without"), v);
        Files.delete(f.dir().resolve(ProjectEnv.PROJECT_FILE));
        Files.createSymbolicLink(f.dir().resolve(ProjectEnv.PROJECT_FILE), victimFile);
        Sandbox.gitIdentityForTests();
        sh(p, "true");                                           // the identity is written at a launch
        SandboxEnv.mavenSettings(p, f, 4711);
        Without.begin(p, List.of("netfunnel"));
        Sandbox.folders(p);
        RulePaths.writeOwnFile(f.dir().resolve(ProjectEnv.PROJECT_FILE), p.toString(), true);
        assertEquals("[credential]\n\thelper = store\n", Files.readString(victimConfig.resolve("config")), "the person's git settings untouched");
        assertEquals(List.of(), names(victimM2), "no Maven settings written through the link");
        assertEquals(List.of("keep.txt"), names(v.resolve("bin")), "nothing emptied or written through the link");
        assertEquals("the person's file\n", Files.readString(victimFile));
        assertFalse(Files.isSymbolicLink(f.dir().resolve(ProjectEnv.PROJECT_FILE)), "the project file is CodeZaiku's own again");
        Without.end(p);
    }

    @Test void theDownloadsForAClosedNetworkGoThroughNoLinkInTheCache() throws Exception {
        sandboxOn();
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        Sandbox.Folders f = Sandbox.folders(p);
        Files.createDirectories(f.cache().resolve("gradle/wrapper"));
        Files.createSymbolicLink(f.cache().resolve("gradle/wrapper/dists"), v);
        String settings = "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.5-bin.zip\ndistributionSha256Sum=" + "a".repeat(64) + "\n";
        String said = GradleDistribution.prepareFrom(settings, f.cache().resolve("gradle"), uri -> { throw new IOException("no network in this test"); },
                q -> RulePaths.noLinkOnTheWay(p, q));
        assertTrue(said.startsWith("gradle: the folder for the Gradle gradle-8.5-bin.zip distribution is reached through a link"), said);
        assertEquals(List.of("secret.txt"), names(v), "nothing made in the folder the link names");

        Path data = Files.createDirectories(f.home().resolve(".local/share"));
        Files.createSymbolicLink(data.resolve("uv"), v);
        Path uvBin = Files.createDirectories(tmp.resolve("uvbin"));
        Files.writeString(uvBin.resolve("uv"), "#!/bin/sh\nexit 0\n");
        assertTrue(uvBin.resolve("uv").toFile().setExecutable(true));
        Map<String, String> env = new LinkedHashMap<>(Map.of("PATH", uvBin.toString(), "XDG_DATA_HOME", data.toString()));
        List<String> ran = new ArrayList<>();
        List<Map<String, String>> envs = new ArrayList<>();
        // round 7, F3: uv's Pythons go into CodeZaiku's own store, not the run's folder: the link a command left there is never reached
        String uv = UvPython.prepare(new UvPython.Wanted("3.12", ".python-version"), env, List.of(f.dir(), f.cache(), f.home()), q -> RulePaths.noLinkOnTheWay(p, q),
                (argv, e, cwd, s) -> { ran.add(String.join(" ", argv)); envs.add(e); return new UvPython.Result(0, ""); });
        assertEquals(null, uv, "found in the store as it is (the stand-in answers yes)");
        assertEquals(UvPython.store().toString(), envs.get(0).get("UV_PYTHON_INSTALL_DIR"));
        assertEquals(List.of("secret.txt"), names(v));
        // where the person named the run's own folder for them, as before: a link on the way refuses it, and uv is not run
        ran.clear();
        env.put("UV_PYTHON_INSTALL_DIR", data.resolve("uv/python").toString());
        uv = UvPython.prepare(new UvPython.Wanted("3.12", ".python-version"), env, List.of(f.dir(), f.cache(), f.home()), q -> RulePaths.noLinkOnTheWay(p, q),
                (argv, e, cwd, s) -> { ran.add(String.join(" ", argv)); return new UvPython.Result(0, ""); });
        assertTrue(uv.startsWith("uv: the folder for its Pythons is reached through a link a command left"), uv);
        assertEquals(List.of(), ran, "uv was not run");
        assertEquals(List.of("secret.txt"), names(v));
    }

    @Test void theDependencyReaderHandsTheModelNothingThroughALinkOutOfTheProject() throws Exception {
        sandboxOn();
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Path v = victim("victim");
        Files.writeString(v.resolve("index.js"), "export function personsSecret() {}\n");
        Files.createDirectories(p.resolve("node_modules"));
        Files.createSymbolicLink(p.resolve("node_modules/leftpad"), v);
        String out = new ReadDepSourceTool(p).execute(new ObjectMapper().createObjectNode().put("dependency", "leftpad"));
        assertFalse(out.contains("personsSecret"), out);
        assertTrue(out.startsWith("ERROR: could not find installed source for 'leftpad'"), out);
        // a package of the project's own, reached by a link inside it (as pnpm lays them out), is read
        Path own = Files.createDirectories(p.resolve("node_modules/.pnpm/rightpad/node_modules/rightpad"));
        Files.writeString(own.resolve("index.js"), "export function pad() {}\n");
        Files.createSymbolicLink(p.resolve("node_modules/rightpad"), own);
        String ownOut = new ReadDepSourceTool(p).execute(new ObjectMapper().createObjectNode().put("dependency", "rightpad"));
        assertTrue(ownOut.contains("export function pad"), ownOut);
    }

    // ── A: a repository's worktree path made a link ──────────────────────────────────────────────────────────────

    @Test void aLinkAtAnotherRepositorysWorktreePathDoesNotMakeItThisProjects() throws Exception {
        sandboxOn();
        Path j = Files.createDirectories(tmp.resolve("j"));
        Path vrepo = Files.createDirectories(tmp.resolve("v"));
        git(vrepo, "init", "-q", "-b", "main");
        git(vrepo, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "--allow-empty", "-m", "start");
        git(vrepo, "worktree", "add", "-q", "-b", "vw", j.resolve("vwt").toString());
        // what a job's commands do in j: the worktree's folder replaced by a link to j, and j's .git naming V's worktree folder
        Path vwt = j.resolve("vwt");
        git(vwt, "status");
        try (var w = Files.walk(vwt)) { for (Path q : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(q); }
        Files.createSymbolicLink(vwt, j);
        Files.writeString(j.resolve(".git"), "gitdir: " + vrepo.resolve(".git/worktrees/vwt") + "\n");
        RulePaths.forgetForTests();   // a fresh process: the host's next run here
        GitFolders.Reading r = GitFolders.of(j);
        assertEquals(GitFolders.Kind.REFUSED, r.kind(), r.toString());
        refused(sh(j, "echo x > '" + vrepo.resolve(".git/hooks/forged") + "'; echo hook=$?"), "hook");
        assertFalse(Files.exists(vrepo.resolve(".git/hooks/forged")));
    }

    /**
     * A worktree's shared objects folder made a link (by a job that had the refs open): the next job's reading takes no shared folder whose
     * objects are not a folder, so nothing of the repository is opened, and the link's target is not either.
     */
    @Test void aClosedWorktreesObjectsFolderMadeALinkOpensNothing() throws Exception {
        sandboxOn();
        Path main = Files.createDirectories(tmp.resolve("main"));
        git(main, "init", "-q", "-b", "main");
        git(main, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "--allow-empty", "-m", "start");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        Path wt = tmp.resolve("wt");
        Path v = victim("victim");
        Path objects = main.resolve(".git/objects");
        Files.move(objects, main.resolve(".git/objects.real"));
        Files.createSymbolicLink(objects, v);
        try {
            assertEquals(GitFolders.Kind.REFUSED, GitFolders.of(wt).kind());
            refused(sh(wt, "echo x > '" + v + "/viaObjects'; echo rc=$?; echo x > '" + main.resolve(".git/hooks/planted") + "'; echo hook=$?"), "rc", "hook");
        } finally {
            Files.delete(objects);
            Files.move(main.resolve(".git/objects.real"), objects);
        }
        assertEquals(List.of("secret.txt"), names(v));
    }

    // ── read rules made from PATH and the toolchain variables ─────────────────────────────────────────────────────

    /** A made-up ~/.local with bin, lib and share, outside every folder the job can write. */
    Path personsLocal() throws IOException {
        Path local = Files.createDirectories(tmp.resolve("person-local"));
        for (String d : List.of("bin", "lib", "share")) {
            Files.createDirectories(local.resolve(d));
            Files.writeString(local.resolve(d).resolve("secret.txt"), "the-victim's-own-text\n");
        }
        return local;
    }

    @Test void aVenvLinkInTheProjectOpensNothingOfItsTarget() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("proj"));
        Path local = personsLocal();
        Files.createSymbolicLink(p.resolve(".venv"), local);
        login.put("VIRTUAL_ENV", p.resolve(".venv").toString());
        login.put("PATH", p.resolve(".venv/bin") + ":/usr/local/bin:/usr/bin:/bin");
        sandboxOn();
        String out = sh(p, "cat '" + local.resolve("lib/secret.txt") + "'; echo lib=$?; ls '" + local.resolve("share") + "'; echo share=$?; cat '"
                + local.resolve("bin/secret.txt") + "'; echo bin=$?");
        refused(out, "lib", "share", "bin");
        assertTrue(RulePaths.said(p).contains("no rule was made for " + p.resolve(".venv") + ": the way to it passes a link inside a folder this job's "
                + "commands can write (" + p.resolve(".venv") + ", to " + local + "). If that link is yours, this opens what it points at for reading: "
                + "codezaiku config set sandbox.read " + local), RulePaths.said(p).toString());
    }

    /**
     * A person's own venv kept elsewhere and linked into the project, the venv activated: refused as any link a job could have left, said
     * with the exact command that opens it, once in the answer of the command refused under it; with that setting given, its Python runs.
     */
    @Test void aPersonsOwnVenvLinkIsRefusedAndTheSentenceGivesTheCommandThatOpensIt() throws Exception {
        Path central = tmp.resolve("central-venv");
        // the system's Python, whose own library lies in /usr (a Python in the person's home is not open to a command, as before)
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "skipped: no /usr/bin/python3");
        Process mk = new ProcessBuilder("/usr/bin/python3", "-m", "venv", "--copies", central.toString()).redirectErrorStream(true).start();
        ChildOutput.all(mk, 120_000);
        if (mk.waitFor() != 0) {
            // macOS's own Python (Xcode's) makes a venv only with links: "This build of python cannot create venvs without using symlinks"
            mk = new ProcessBuilder("/usr/bin/python3", "-m", "venv", central.toString()).redirectErrorStream(true).start();
            ChildOutput.all(mk, 120_000);
        }
        assumeTrue(mk.waitFor() == 0, "skipped: /usr/bin/python3 -m venv is not on this machine");
        Path p = Files.createDirectories(tmp.resolve("pyproj"));
        Files.createSymbolicLink(p.resolve(".venv"), central);
        login.put("VIRTUAL_ENV", p.resolve(".venv").toString());
        login.put("PATH", p.resolve(".venv/bin") + ":/usr/local/bin:/usr/bin:/bin");
        sandboxOn();
        String out = sh(p, "'" + p.resolve(".venv/bin/python") + "' -c 'print(6*7)'; echo rc=$?");
        refused(out, "rc");
        String sentence = "no rule was made for " + p.resolve(".venv") + ": the way to it passes a link inside a folder this job's commands can write ("
                + p.resolve(".venv") + ", to " + central + "). If that link is yours, this opens what it points at for reading: codezaiku config set "
                + "sandbox.read " + central;
        assertTrue(RulePaths.said(p).contains(sentence), RulePaths.said(p).toString());
        assertTrue(Sandbox.lines(p, false).contains("sandbox: " + sentence + "."), Sandbox.lines(p, false).toString());
        assertEquals("", RulePaths.noteFor(p, "cat: notes.txt: Permission denied"), "a refusal that names no path under the link");
        String note = RulePaths.noteFor(p, "bash: line 1: .venv/bin/python: Permission denied\nrc=126");   // named from the project, as a command does
        assertTrue(note.contains("If that link is yours, this opens what it points at for reading: codezaiku config set sandbox.read " + central), note);
        assertEquals("", RulePaths.noteFor(p, out), "once, whichever way the command names it");
        // the person gives the setting, as the sentence says (the value is the last word of the command)
        Config.set(Sandbox.READ, sentence.substring(sentence.lastIndexOf(' ') + 1));
        RulePaths.jobBegins(p);   // the next job
        try {
            String ran = sh(p, "'" + p.resolve(".venv/bin/python") + "' -c 'print(6*7)'; echo rc=$?");
            allowed(ran, "rc");
            assertTrue(ran.contains("42"), ran);
            assertFalse(RulePaths.said(p).stream().anyMatch(l -> l.contains(".venv")), "its target is open: nothing to say " + RulePaths.said(p));
        } finally { RulePaths.jobEnds(p); Config.unset(Sandbox.READ); }
    }

    @Test void aPathEntryInTheEnvironmentFolderThatIsALinkOpensNothing() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("proj"));
        Path local = personsLocal();
        Path dir = ProjectEnv.dirFor(p);
        Files.createDirectories(dir);
        Files.createSymbolicLink(dir.resolve("tools"), local);
        login.put("PATH", dir.resolve("tools/bin") + ":/usr/local/bin:/usr/bin:/bin");
        sandboxOn();
        refused(sh(p, "cat '" + local.resolve("lib/secret.txt") + "'; echo lib=$?; cat '" + local.resolve("bin/secret.txt") + "'; echo bin=$?"), "lib", "bin");
    }

    @Test void aLinkOutsideTheWritableFoldersOnTheWayToAToolchainIsStillFollowed() throws Exception {
        Path jdk21 = Files.createDirectories(tmp.resolve("toolchains/jdk-21/bin"));
        Files.writeString(jdk21.getParent().resolve("release"), "JAVA_VERSION=\"21\"\n");
        Files.createSymbolicLink(tmp.resolve("toolchains/jdk"), Path.of("jdk-21"));
        login.put("JAVA_HOME", tmp.resolve("toolchains/jdk").toString());
        Path p = Files.createDirectories(tmp.resolve("proj"));
        sandboxOn();
        String out = sh(p, "cat '" + tmp.resolve("toolchains/jdk/release") + "'; echo release=$?");
        allowed(out, "release");
        assertTrue(out.contains("JAVA_VERSION"), out);
    }

    @Test void aProjectOpenedThroughALinkStillRuns() throws Exception {
        Path realProj = Files.createDirectories(tmp.resolve("real-proj"));
        Path link = Files.createSymbolicLink(tmp.resolve("linked-proj"), realProj);
        sandboxOn();
        allowed(sh(link, "echo x > made.txt; echo rc=$?; git init -q && git -c user.name=t -c user.email=t@example.test commit -q --allow-empty -m x; echo git=$?"), "rc", "git");
        assertTrue(Files.exists(realProj.resolve("made.txt")));
        assertTrue(Sandbox.in(link).rules().readWrite().contains(realProj));
    }

    // ── the helper, as a second layer ─────────────────────────────────────────────────────────────────────────────

    @Test void theHelperOpensNoRuleThroughALinkAtItsLastName() throws Exception {
        sandboxOn();
        assumeTrue(Sandbox.found().kind() == Sandbox.Kind.LANDLOCK, "skipped: the helper is Landlock's, on Linux; on macOS the rules are sandbox-exec's "
                + "profile, which this test's launch cannot be given (a rule there is always a real path, taken by the walk that refuses a link)");
        Path p = Files.createDirectories(tmp.resolve("proj"));
        sh(p, "true");   // the helper is written out
        Path v = victim("victim");
        Path link = Files.createSymbolicLink(tmp.resolve("rule-link"), v);
        for (Path rule : List.of(link, v)) {   // the link, then the control: the folder itself
            List<String> cmd = new ArrayList<>(List.of(Sandbox.found().launcher(), "-I", "-S", Sandbox.helper().toString(), "--ro", "/usr", "--ro", "/etc",
                    "--rw", rule.toString(), "--", "sh", "-c", "echo x > '" + v + "/via'; echo rc=$?"));
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = ChildOutput.all(proc, 60_000);
            assertTrue(proc.waitFor(60, TimeUnit.SECONDS));
            if (rule.equals(link)) refused(out, "rc"); else allowed(out, "rc");
        }
    }

    // ── an ordinary job ───────────────────────────────────────────────────────────────────────────────────────────

    /** For a job that did nothing unusual, the rules are those of 01782379, path for path (by the old algorithm's own steps). */
    @Test void anOrdinaryJobsRulesAreAsTheyWere() throws Exception {
        Path tc = Files.createDirectories(tmp.resolve("tools/tc/bin"));
        Files.createDirectories(tmp.resolve("tools/tc/lib"));
        Path jdk = Files.createDirectories(tmp.resolve("tools/jdk-21/bin")).getParent();
        login.put("PATH", tc + ":/usr/local/bin:/usr/bin:/bin");
        login.put("JAVA_HOME", jdk.toString());
        sandboxOn();
        Path p = Files.createDirectories(tmp.resolve("plain"));
        Sandbox.Folders f = Sandbox.folders(p);
        SandboxRules r = Sandbox.in(p).rules();
        List<Path> rw = new ArrayList<>(List.of(p, f.dir(), f.tmp()));
        if (!Sandbox.isMac()) rw.add(Path.of("/dev/shm"));
        assertEquals(rw, r.readWrite());
        List<Path> ro = new ArrayList<>();
        if (Sandbox.isMac()) {
            // macOS's steps (as 0.3.21 gave them on a Mac, captured there in round 8): the system's folders by their real paths, as
            // the sandbox there matches a rule against the real path, and the Xcode the machine has selected
            for (String s : SandboxRules.SYSTEM_MAC) if (Files.exists(Path.of(s))) ro.add(SandboxRules.real(Path.of(s)));
            for (Path x = SandboxRules.real(Path.of("/private/var/db/xcode_select_link")); x != null && x.getFileName() != null; x = x.getParent())
                if (x.getFileName().toString().endsWith(".app") && Files.isDirectory(x)) { ro.add(SandboxRules.real(x)); break; }
        } else {
            for (String s : SandboxRules.SYSTEM_LINUX) if (Files.exists(Path.of(s))) ro.add(Path.of(s));
            Path resolv = SandboxRules.real(Path.of("/etc/resolv.conf"));
            if (!resolv.startsWith("/etc") && resolv.getParent() != null && Files.isRegularFile(resolv)) ro.add(resolv.getParent());
        }
        if (Files.isDirectory(Path.of("/usr/local/bin"))) ro.add(Path.of("/usr/local"));
        // round 8b: CodeZaiku's timeout, where the machine has none: first on the job's PATH, so opened as a folder on it is
        if (!Timeout.machineHasOne()) ro.add(SandboxRules.real(Config.home().resolve("job-bin")));
        ro.add(tc.getParent());
        ro.add(jdk);
        ro.add(SandboxRules.real(Path.of(System.getProperty("java.home"))));   // the JDK this program runs on
        List<Path> pruned = new ArrayList<>();
        for (Path q : ro) { boolean in = false; for (Path o : ro) if (!o.equals(q) && q.startsWith(o)) in = true; if (!in && !pruned.contains(q)) pruned.add(q); }
        assertEquals(pruned, r.readOnly());
        assertEquals(List.of(), RulePaths.said(p), "nothing said for an ordinary job");
    }

    // ── E: the settling taken again at a job's start ──────────────────────────────────────────────────────────────

    @Test void aLongLivedProcessSettlesAgainAtAJobsStartAndNeverWithinOne() throws Exception {
        Path main = Files.createDirectories(tmp.resolve("main"));
        git(main, "init", "-q", "-b", "main");
        git(main, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "--allow-empty", "-m", "start");
        Path p = Files.createDirectories(tmp.resolve("proj"));
        RulePaths.jobBegins(p);
        assertEquals(GitFolders.Kind.NONE, GitFolders.of(p).kind());
        git(main, "worktree", "add", "-q", "-b", "w2", tmp.resolve("wt2").toString());
        Files.writeString(p.resolve(".git"), Files.readString(tmp.resolve("wt2/.git")));   // the person points it elsewhere meanwhile
        RulePaths.jobBegins(p);                                                              // a second job of the same project, the first still running
        assertEquals(GitFolders.Kind.NONE, GitFolders.of(p).kind(), "within a job, never read again");
        RulePaths.jobEnds(p);
        RulePaths.jobEnds(p);
        RulePaths.jobBegins(p);
        try { assertEquals(GitFolders.Kind.REFUSED, GitFolders.of(p).kind(), "the next job reads it again (a worktree folder naming another .git back)"); }
        finally { RulePaths.jobEnds(p); }
    }

    // ── D: a refused .git ─────────────────────────────────────────────────────────────────────────────────────────

    @Test void aRefusedDotGitPointsTheProgramsGitWhereNoCommandCanMakeAFolder() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("proj"));
        Path other = Files.createDirectories(tmp.resolve("other"));
        Files.writeString(p.resolve(".git"), "gitdir: " + other + "\n");
        String gitDir = GitFolders.env(p).get("GIT_DIR");
        assertEquals(Config.home().resolve("sandbox/not-a-git-folder").toString(), gitDir);
        sandboxOn();
        for (Path w : Sandbox.writableBy(p)) assertFalse(Path.of(gitDir).startsWith(w), "a job's command can write " + w);
    }
}
