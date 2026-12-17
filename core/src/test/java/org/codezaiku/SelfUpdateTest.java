package org.codezaiku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.SelfUpdate.Layout;
import org.codezaiku.SelfUpdate.Outcome;
import org.codezaiku.SelfUpdate.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The self-update: the release's tarball is fetched, checked against SHA256SUMS, installed beside the version that runs, started
 * once, and named by the pointer; a bad checksum or a version that does not start leaves everything as it was. Each test has a
 * home of its own; the releases are stand-ins ({@link FakeRelease}) served on the loopback.
 */
class SelfUpdateTest {

    @TempDir Path home;
    final String realHome = System.getProperty("user.home");

    @BeforeEach void ownHome() {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the stand-in releases are shell scripts");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
    }

    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    static final PrintStream QUIET = new PrintStream(new ByteArrayOutputStream(), true);
    static final ObjectMapper JSON = new ObjectMapper();

    void setting(String value) throws Exception {
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku").resolve("config"), value == null ? "" : "update = " + value + "\n");
        Config.invalidate();
    }

    // ── the setting and its default ───────────────────────────────────────────────────────────────────────────────

    @Test
    void theDefaultIsAutoAndASettingMadeIsKept() throws Exception {
        assertNull(SelfUpdate.setting(), "nothing set here");
        assertEquals("auto", SelfUpdate.mode(), "an install whose setting was never made updates itself");
        setting("check");
        assertEquals("check", SelfUpdate.mode());
        setting("off");
        assertEquals("off", SelfUpdate.mode());
        assertFalse(SelfUpdate.checks());
        setting("manual");
        assertEquals("check", SelfUpdate.mode(), "a word this program does not know is check, as it always was: nobody asked for auto");
        setting("auto");
        assertEquals("auto", SelfUpdate.mode());
        setting(null);
        assertEquals("auto", SelfUpdate.mode());
    }

    @Test
    void aWebAppWithPeopleOfItsOwnDefaultsToCheckAndItsOperatorDecides() throws Exception {
        Path web = home.resolve(".codezaiku").resolve("web");
        Files.createDirectories(web);
        Files.writeString(web.resolve("accounts"), "");
        Config.invalidate();
        assertEquals("auto", SelfUpdate.mode(), "an empty people file is nobody");
        Files.writeString(web.resolve("accounts"), "viewer1\tviewer\t00\t00\n");
        assertEquals("check", SelfUpdate.mode(), "several people: the operator decides when it is updated");
        setting("auto");
        assertEquals("auto", SelfUpdate.mode(), "and the operator who sets auto has it");
    }

    @Test
    void updateAutoOffIsKeptForGood() throws Exception {
        var out = new ByteArrayOutputStream();
        assertEquals(0, UpdateCommand.run(new String[]{"update", "auto", "off"}, new PrintStream(out, true), QUIET, UpdateCommand.live()));
        Config.invalidate();
        assertEquals("check", SelfUpdate.setting(), "written to the settings: " + Files.readString(Config.userConfigPath()));
        assertEquals("check", SelfUpdate.mode());
        assertTrue(out.toString().contains("off, and stay off"), out.toString());
        assertEquals(0, UpdateCommand.run(new String[]{"update", "auto", "on"}, QUIET, QUIET, UpdateCommand.live()));
        Config.invalidate();
        assertEquals("auto", SelfUpdate.setting());
    }

    // ── the layout, the install beside, the pointer ─────────────────────────────────────────────────────────────────

    /** The trial that passes, for the tests that are not about it. */
    static final SelfUpdate.Trial STARTS = (h, v) -> null;

    @Test
    void aVerifiedReleaseGoesInBesideAndThePointerNamesIt() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            var out = new ByteArrayOutputStream();
            Layout l = new Layout(root, false);
            SelfUpdate.install(l, "0.1.1", "0.1.2", gh.base(), new PrintStream(out, true), STARTS, root.resolve("versions").resolve("0.1.1"));
            assertEquals("0.1.2", l.current(), "the pointer names the new version");
            assertEquals(Path.of("versions", "0.1.2"), Files.readSymbolicLink(root.resolve("current")), "relative: the install can be moved whole");
            assertTrue(Files.isRegularFile(root.resolve("versions/0.1.1/lib/core-0.1.1.jar")), "the version that ran is kept beside it, its files untouched");
            assertTrue(Files.isRegularFile(root.resolve("versions/0.1.2/lib/core-0.1.2.jar")));
            assertTrue(Files.isRegularFile(root.resolve("versions/0.1.2/.in-use")), "made with the version, for the programs that run from it");
            assertTrue(Files.readString(root.resolve("bin/codezaiku")).contains(SelfUpdate.LAUNCHER_MARK));
            assertEquals("0.1.2", SelfUpdate.installedVersion(l));
            assertTrue(out.toString().contains("checksum verified") && out.toString().contains("0.1.2 is in place"), out.toString());
            try (var s = Files.list(root)) { assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(".update-")), "no download folder is left behind"); }
            // and the launcher runs the version the pointer names
            Process p = new ProcessBuilder(root.resolve("bin/codezaiku").toString(), "--version").redirectErrorStream(true).start();
            assertEquals("codezaiku 0.1.2", new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
        }
    }

    @Test
    void anInstallOfTheFirstLayoutTakesTheNewOneAndKeepsTheOldNamesWhileTheyRun() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.firstLayout(root, "0.1.1");
        Files.createDirectories(root.resolve("ops-knowledge"));
        Files.writeString(root.resolve("ops-knowledge").resolve("card.md"), "a card of 0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        FakeRelease.release(release, "0.1.3", false);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Layout l = new Layout(root, false);
            assertFalse(l.versioned());
            assertEquals("0.1.1", SelfUpdate.installedVersion(l), "read off the jar at the root");
            // this program runs from the root, as a 0.3.26 from the first layout does
            SelfUpdate.install(l, "0.1.1", "0.1.2", gh.base(), QUIET, STARTS, root);
            assertTrue(l.versioned());
            assertEquals("0.1.2", l.current());
            Path kept = root.resolve("versions/0.1.1/ops-knowledge/card.md");
            assertEquals(Files.getAttribute(kept, "unix:ino"), Files.getAttribute(root.resolve("ops-knowledge/card.md"), "unix:ino"), "a hard link: nothing written twice");
            assertTrue(Files.isRegularFile(root.resolve("lib/core-0.1.1.jar")), "the names the running program uses stay while it runs");
            // the next update, from the new layout: the first layout's names go, and the version before the one before
            SelfUpdate.install(l, "0.1.2", "0.1.3", gh.base(), QUIET, STARTS, root.resolve("versions/0.1.2"));
            assertEquals("0.1.3", l.current());
            assertFalse(Files.exists(root.resolve("lib")), "nothing runs from the old names now: they are gone");
            assertFalse(Files.exists(root.resolve("ops-knowledge")));
            assertFalse(Files.exists(root.resolve("versions/0.1.1")), "two versions are kept: the new one and the one before");
            assertTrue(Files.isDirectory(root.resolve("versions/0.1.2")));
        }
    }

    @Test
    void aVersionSomethingRunsFromIsNotRemoved(@TempDir Path tmp) throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Layout l = new Layout(root, false);
        FakeRelease.version(root.resolve("versions/0.1.2"), "0.1.2", false);
        SelfUpdate.point(l, "0.1.2");
        FakeRelease.version(root.resolve("versions/0.1.3"), "0.1.3", false);
        SelfUpdate.point(l, "0.1.3");
        SelfUpdate.makeInUseFile(root.resolve("versions/0.1.1"));
        // another program runs from 0.1.1: it holds the shared lock a running CodeZaiku holds (AutoUpdate.holdInUse)
        Process other = holdShared(tmp, root.resolve("versions/0.1.1/.in-use"));
        try {
            SelfUpdate.prune(l, Set.of("0.1.3", "0.1.2"), root.resolve("versions/0.1.3"), QUIET);
            assertTrue(Files.isDirectory(root.resolve("versions/0.1.1")), "a version in use stays");
        } finally {
            other.getOutputStream().close();
            assertTrue(other.waitFor(30, TimeUnit.SECONDS));
        }
        SelfUpdate.prune(l, Set.of("0.1.3", "0.1.2"), root.resolve("versions/0.1.3"), QUIET);
        assertFalse(Files.exists(root.resolve("versions/0.1.1")), "and goes once nothing runs from it");
    }

    /** Another program that takes a shared lock on {@code file} and holds it until its input closes. */
    static Process holdShared(Path tmp, Path file) throws Exception {
        Path src = tmp.resolve("HoldShared.java");
        Files.writeString(src, """
                import java.nio.channels.FileChannel;
                import java.nio.file.Path;
                import java.nio.file.StandardOpenOption;
                public class HoldShared {
                    public static void main(String[] a) throws Exception {
                        try (FileChannel ch = FileChannel.open(Path.of(a[0]), StandardOpenOption.READ)) {
                            ch.lock(0, Long.MAX_VALUE, true);
                            System.out.println("held");
                            System.out.flush();
                            System.in.read();
                        }
                    }
                }
                """);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process p = new ProcessBuilder(java, src.toString(), file.toString()).redirectErrorStream(true).start();
        assertEquals("held", new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine());
        return p;
    }

    @Test
    void aBadChecksumIsRefusedAndNothingChanges() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        Files.writeString(release.resolve("SHA256SUMS"), "0000000000000000000000000000000000000000000000000000000000000000  codezaiku-0.1.2.tar.gz\n");
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Layout l = new Layout(root, false);
            var e = assertThrows(Exception.class, () -> SelfUpdate.install(l, "0.1.1", "0.1.2", gh.base(), QUIET, STARTS, null));
            assertTrue(e.getMessage().contains("checksum mismatch"), e.getMessage());
            assertEquals("0.1.1", l.current(), "the pointer is as it was");
            assertFalse(Files.exists(root.resolve("versions/0.1.2")));
        }
    }

    @Test
    void aVersionThatDoesNotStartIsGoneBackFromAndNotTakenAgainButANewerOneIs() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", true);
        Path lock = home.resolve("update.lock");
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Layout l = new Layout(root, false);
            Outcome o = SelfUpdate.guarded(lock, () -> SelfUpdate.nowLocked(l, null, () -> "0.1.2", gh.base(), false, QUIET, SelfUpdate::trial, null));
            assertEquals(Result.FAILED, o.result());
            assertEquals("0.1.1", l.current(), "the version before runs on");
            assertFalse(Files.exists(root.resolve("versions/0.1.2")), "the one that did not start is removed");
            assertEquals("0.1.2", SelfUpdate.held(), "and not taken again by itself");
            assertTrue(o.note().startsWith("CodeZaiku 0.1.2 was downloaded but did not start here (codezaiku --version ended with 1: Error: LinkageError")
                    && o.note().contains("0.1.1 runs on") && o.note().contains("a newer release is") && o.note().contains("codezaiku update now 0.1.2 tries it again"), o.note());
            assertTrue(SelfUpdate.status(root, null, "0.1.2", lock).contains("held back: 0.1.2 did not start here"), "update says so");
            assertTrue(SelfUpdate.heldBack("0.1.2", "0.1.2"));
            assertFalse(SelfUpdate.heldBack("0.1.3", "0.1.2"), "only the version gone back from is held back, never one after it");

            // a newer release is taken, and the hold goes with it
            FakeRelease.release(release, "0.1.3", false);
            gh.latest = "0.1.3";
            Outcome next = SelfUpdate.guarded(lock, () -> SelfUpdate.nowLocked(l, null, () -> "0.1.3", gh.base(), false, QUIET, SelfUpdate::trial, null));
            assertEquals(Result.UPDATED, next.result(), next.note());
            assertEquals("0.1.3", l.current());
            assertNull(SelfUpdate.held());
        }
    }

    @Test
    void aPersonsUpdateNowTriesAHeldVersionAgain() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        SelfUpdate.hold("0.1.2");
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Outcome o = SelfUpdate.now(root, null, false, home.resolve("update.lock"), "0.1.2", () -> "0.1.2", gh.base(), true, QUIET);
            assertEquals(Result.UPDATED, o.result(), o.note());
            assertNull(SelfUpdate.held());
        }
    }

    @Test
    void anInstallWithItsOwnRuntimeTakesTheNextVersionsPlatformBuild() throws Exception {
        Path root = home.resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Files.createDirectories(root.resolve("versions/0.1.1/jre/bin"));   // the mark of a build that carries its own Java
        Path release = home.resolve("release"); Files.createDirectories(release);
        Path stage = home.resolve("stage");
        FakeRelease.version(stage.resolve("codezaiku"), "0.1.2", false);
        Files.createDirectories(stage.resolve("codezaiku/jre/bin"));
        String asset = "codezaiku-0.1.2-" + SelfUpdate.platformTag() + ".tar.gz";
        assertEquals(0, new ProcessBuilder("tar", "czf", release.resolve(asset).toString(), "-C", stage.toString(), "codezaiku").inheritIO().start().waitFor());
        FakeRelease.release(release, "0.1.2", false);   // the plain tarball is there too, and must NOT be the one taken
        Files.writeString(release.resolve("SHA256SUMS"), SelfUpdate.sha256(release.resolve(asset)) + "  " + asset + "\n", StandardOpenOption.APPEND);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            SelfUpdate.install(new Layout(root, false), "0.1.1", "0.1.2", gh.base(), QUIET, STARTS, null);
            assertTrue(gh.asked.contains("/dl/" + asset), gh.asked.toString());
            assertFalse(gh.asked.contains("/dl/codezaiku-0.1.2.tar.gz"), "the plain tarball was not taken: " + gh.asked);
            assertTrue(Files.isDirectory(root.resolve("versions/0.1.2/jre")), "still carries its runtime");
        }
        assertTrue(SelfUpdate.platformTag().matches("(linux|macos|windows)-(x64|arm64)"), SelfUpdate.platformTag());
    }

    @Test
    void theInstallersWriteTheLaunchersTheUpdateWrites() throws Exception {
        Path scripts = Path.of("..").toAbsolutePath().normalize().resolve("scripts");
        String sh = Files.readString(scripts.resolve("install-remote.sh"));
        String heredoc = sh.substring(sh.indexOf("<<'LAUNCHER'\n") + "<<'LAUNCHER'\n".length(), sh.indexOf("\nLAUNCHER\n") + 1);
        assertEquals(SelfUpdate.unixLauncher(), heredoc, "the one-line installer for Linux and macOS");
        String ps = Files.readString(scripts.resolve("install.ps1"));
        assertEquals(SelfUpdate.windowsLauncher(), psLines(ps, "$launcher = @(", "\r\n"), "the Windows installer's codezaiku.bat");
        assertEquals(SelfUpdate.gitBashLauncher(), psLines(ps, "$sh = @(", "\n"), "and its launcher for Git Bash");
    }

    /** The lines of a PowerShell array of single-quoted strings that starts with {@code opening}, joined as the script joins them. */
    static String psLines(String ps, String opening, String newline) {
        String block = ps.substring(ps.indexOf(opening) + opening.length(), ps.indexOf(") -join", ps.indexOf(opening)));
        List<String> lines = new ArrayList<>();
        for (String l : block.split("\n")) {
            String t = l.strip();
            if (t.isEmpty()) continue;
            if (t.endsWith(",")) t = t.substring(0, t.length() - 1);
            lines.add(t.substring(1, t.length() - 1).replace("''", "'"));
        }
        return String.join(newline, lines);
    }

    // ── installs that do not replace themselves ─────────────────────────────────────────────────────────────────────

    @Test
    void anInstallThatCannotReplaceItselfSaysHowInOneLineEndsWithThreeAndTakesNoLock() throws Exception {
        Path root = home.resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        assertNull(SelfUpdate.notHere(root, false), "a one-line install of ours updates itself");
        assertEquals(SelfUpdate.SOURCE_TREE, SelfUpdate.notHere(null, false));
        for (String[] c : new String[][]{{"deb", SelfUpdate.DEB}, {"image", SelfUpdate.IMAGE}, {"source", SelfUpdate.BUILT}}) {
            Files.writeString(root.resolve(SelfUpdate.INSTALLED_BY), c[0] + "\n");
            assertEquals(c[1], SelfUpdate.notHere(root, false), c[0]);
        }
        Files.delete(root.resolve(SelfUpdate.INSTALLED_BY));
        String was = System.getProperty(SelfUpdate.CONTAINER_PROPERTY);
        try {
            System.setProperty(SelfUpdate.CONTAINER_PROPERTY, "yes");
            assertEquals(SelfUpdate.IMAGE, SelfUpdate.notHere(root, false), "an image built by someone else, without the mark");
        } finally { if (was == null) System.clearProperty(SelfUpdate.CONTAINER_PROPERTY); else System.setProperty(SelfUpdate.CONTAINER_PROPERTY, was); }
        Path npm = home.resolve(".codezaiku/launcher/codezaiku-0.1.1/codezaiku");
        FakeRelease.firstLayout(npm, "0.1.1");
        assertEquals(SelfUpdate.NPM, SelfUpdate.notHere(npm, false));
        Path flat = home.resolve("flat");
        FakeRelease.firstLayout(flat, "0.1.1");
        assertEquals(SelfUpdate.WINDOWS_FIRST, SelfUpdate.notHere(flat, true), "Windows: the first layout is replaced by the installer, once");
        assertNull(SelfUpdate.notHere(flat, false), "Linux and macOS take the new layout by themselves");
        for (String line : List.of(SelfUpdate.SOURCE_TREE, SelfUpdate.DEB, SelfUpdate.IMAGE, SelfUpdate.BUILT, SelfUpdate.NPM, SelfUpdate.WINDOWS_FIRST))
            assertFalse(line.contains("\n"), "one line: " + line);

        Path lock = home.resolve("update.lock");
        Supplier<String> latest = () -> { throw new AssertionError("nothing is asked of GitHub"); };
        Files.writeString(root.resolve(SelfUpdate.INSTALLED_BY), "deb\n");
        Outcome apt = SelfUpdate.now(root, SelfUpdate.notHere(root, false), false, lock, null, latest, null, true, QUIET);
        assertEquals(Result.NOT_HERE, apt.result());
        assertEquals(3, apt.result().code);
        assertEquals(SelfUpdate.DEB, apt.note());
        assertFalse(Files.exists(lock), "it took no lock");
        assertEquals("0.1.1", new Layout(root, false).current(), "and changed nothing");
        // this test runs from the classes folder, which is the source tree's case
        assertEquals(Result.NOT_HERE, SelfUpdate.now(null, QUIET).result());
    }

    // ── one update at a time, and the contract a program that updates CodeZaiku reads ─────────────────────────────

    static final Supplier<Outcome> NEVER = () -> { throw new AssertionError("the update ran although another held the lock"); };
    static final Outcome DONE = new Outcome(Result.CURRENT, "0.1.1", "0.1.1", "done");

    @Test
    void theExitCodesAndWordsAreResearchZoshosToo() {
        assertEquals(0, Result.UPDATED.code);
        assertEquals(0, Result.CURRENT.code);
        assertEquals(75, Result.BUSY.code);
        assertEquals(3, Result.NOT_HERE.code);
        assertEquals(1, Result.FAILED.code);
        assertEquals("not-here", Result.NOT_HERE.word());
        assertEquals(Result.BUSY, Result.of("busy"));
        assertNull(Result.of("sideways"));
    }

    @Test
    void anotherUpdateInThisProgramMakesItBusy() throws Exception {
        Path lock = home.resolve("state").resolve("update.lock");
        Files.createDirectories(lock.getParent());
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = ch.lock()) {
            Outcome o = SelfUpdate.guarded(lock, NEVER);
            assertEquals(Result.BUSY, o.result());
            assertEquals("CodeZaiku is being updated by another program now; nothing to do.", o.note());
        }
        var nested = new AtomicReference<Outcome>();
        SelfUpdate.guarded(lock, () -> { nested.set(SelfUpdate.guarded(lock, NEVER)); return DONE; });
        assertEquals(Result.BUSY, nested.get().result());
    }

    @Test
    void anotherProgramHoldingTheLockMakesItBusyUntilItEnds(@TempDir Path tmp) throws Exception {
        Path lock = tmp.resolve("update.lock");
        Path src = tmp.resolve("Hold.java");
        Files.writeString(src, """
                import java.nio.channels.FileChannel;
                import java.nio.file.Path;
                import java.nio.file.StandardOpenOption;
                public class Hold {
                    public static void main(String[] a) throws Exception {
                        try (FileChannel ch = FileChannel.open(Path.of(a[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                            ch.lock();
                            System.out.println("held");
                            System.out.flush();
                            System.in.read();
                        }
                    }
                }
                """);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process other = new ProcessBuilder(java, src.toString(), lock.toString()).redirectErrorStream(true).start();
        try {
            var said = new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("held", said.readLine(), "the other program took the lock");
            assertTrue(SelfUpdate.updating(lock), "the status says an update is running");
            assertEquals(Result.BUSY, SelfUpdate.guarded(lock, NEVER).result());
        } finally {
            other.getOutputStream().close();
            assertTrue(other.waitFor(30, TimeUnit.SECONDS));
        }
        var ran = new AtomicBoolean();
        Outcome o = SelfUpdate.guarded(lock, () -> { ran.set(true); return DONE; });
        assertTrue(ran.get());
        assertEquals(Result.CURRENT, o.result());
    }

    @Test
    void theWorkRunsUnderTheLockAndLetsGoAfter() {
        Path lock = home.resolve("state").resolve("update.lock");
        assertFalse(SelfUpdate.updating(lock));
        assertFalse(Files.exists(lock), "a check does not make the lock file");
        var during = new AtomicBoolean();
        SelfUpdate.guarded(lock, () -> { during.set(SelfUpdate.updating(lock)); return DONE; });
        assertTrue(during.get(), "while it runs, a check sees it");
        assertTrue(Files.exists(lock));
        assertFalse(SelfUpdate.updating(lock), "and after, nobody holds it");
    }

    @Test
    void theVersionIsCheckedAgainstTheFilesUnderTheLock() throws Exception {
        // another program has put 99.0.0 in place since this one started on the older version
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "99.0.0");
        try (var gh = new FakeRelease.GitHub(home.resolve("nothing"), "99.0.0")) {
            Outcome o = SelfUpdate.now(root, null, false, home.resolve("update.lock"), null, () -> "99.0.0", gh.base(), true, QUIET);
            assertEquals(Result.CURRENT, o.result());
            assertEquals("99.0.0", o.from());
            assertTrue(o.note().startsWith("CodeZaiku 99.0.0 is installed, the latest release; nothing to do.")
                    && o.note().contains("the next codezaiku start runs 99.0.0"), o.note());
            assertEquals(List.of(), gh.asked, "nothing was downloaded");
        }
    }

    @Test
    void aNewerReleaseIsInstalledUnderTheLockAndAFailureEndsWithOne() throws Exception {
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path lock = home.resolve("state").resolve("update.lock");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        Files.copy(release.resolve("codezaiku-0.1.2.tar.gz"), release.resolve("codezaiku-0.1.3.tar.gz"));
        Files.writeString(release.resolve("SHA256SUMS"), "0000000000000000000000000000000000000000000000000000000000000000  codezaiku-0.1.3.tar.gz\n", StandardOpenOption.APPEND);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            var progress = new ByteArrayOutputStream();
            Outcome o = SelfUpdate.now(root, null, false, lock, null, () -> "0.1.2", gh.base(), true, new PrintStream(progress, true));
            assertEquals(Result.UPDATED, o.result(), o.note());
            assertEquals("0.1.1", o.from());
            assertEquals("0.1.2", o.to());
            assertEquals("CodeZaiku was updated from 0.1.1 to 0.1.2. The next codezaiku start runs it; your settings and sessions stay.", o.note());
            assertTrue(progress.toString().contains("codezaiku: updating 0.1.1 to 0.1.2") && progress.toString().contains("0.1.2 started and answered"), progress.toString());
            assertEquals("0.1.2", new Layout(root, false).current());
            assertFalse(SelfUpdate.updating(lock), "the lock is let go");

            Outcome bad = SelfUpdate.now(root, null, false, lock, "0.1.3", () -> "0.1.3", gh.base(), true, QUIET);
            assertEquals(Result.FAILED, bad.result());
            assertEquals(1, bad.result().code);
            assertTrue(bad.note().startsWith("CodeZaiku was not updated: checksum mismatch") && bad.note().endsWith("The installed 0.1.2 stays."), bad.note());
            assertEquals("0.1.2", new Layout(root, false).current(), "the install is as it was");
        }
    }

    @Test
    void theJsonKeepsItsFieldsAndItsModeIsTheNewDefault() throws Exception {
        Path root = home.resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path lock = home.resolve("update.lock");
        JsonNode st = JSON.readTree(SelfUpdate.statusJson(root, null, "0.1.2", lock));
        List<String> names = new ArrayList<>(); st.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("program", "installed", "running", "latest", "newer", "mode", "root", "canUpdate", "updating"), names);
        assertEquals("codezaiku", st.get("program").asText());
        assertEquals("0.1.1", st.get("installed").asText(), "the version the pointer names");
        assertEquals(FamiliarMain.VERSION, st.get("running").asText());
        assertTrue(st.get("newer").asBoolean());
        assertEquals("auto", st.get("mode").asText(), "nothing set: the default, auto");
        assertEquals(root.toString(), st.get("root").asText());
        assertTrue(st.get("canUpdate").asBoolean());
        assertFalse(st.get("updating").asBoolean());
        setting("check");
        assertEquals("check", JSON.readTree(SelfUpdate.statusJson(root, null, "0.1.2", lock)).get("mode").asText(), "a setting made is what it says");
        assertFalse(JSON.readTree(SelfUpdate.statusJson(root, SelfUpdate.DEB, "0.1.2", lock)).get("canUpdate").asBoolean(), "a package manager's install");
        JsonNode unknown = JSON.readTree(SelfUpdate.statusJson(null, SelfUpdate.SOURCE_TREE, null, lock));
        assertTrue(unknown.get("latest").isNull() && !unknown.get("newer").asBoolean() && unknown.get("root").isNull() && !unknown.get("canUpdate").asBoolean(), unknown.toString());

        JsonNode oc = JSON.readTree(SelfUpdate.outcomeJson(new Outcome(Result.BUSY, "0.1.1", "0.1.1", "CodeZaiku is being updated by another program now; nothing to do.")));
        names.clear(); oc.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("result", "code", "from", "to", "finishesAfterExit", "note"), names);
        assertEquals("busy", oc.get("result").asText());
        assertEquals(75, oc.get("code").asInt());
        assertFalse(oc.get("finishesAfterExit").asBoolean(), "CodeZaiku puts a version in place before it ends, or not at all");
    }

    @Test
    void theStatusSaysWhatTheModeDoesAndHowToTurnItOff() throws Exception {
        Path root = home.resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        String st = SelfUpdate.status(root, null, "0.1.2", home.resolve("update.lock"));
        assertTrue(st.contains("mode:      auto (the default;"), st);
        assertTrue(st.contains(SelfUpdate.AUTO_SAID), st);
        assertTrue(st.contains("To turn this off: codezaiku update auto off"), st);
        assertTrue(st.contains("A newer release is out. CodeZaiku installs it by itself"), st);
        setting("check");
        st = SelfUpdate.status(root, null, "0.1.2", home.resolve("update.lock"));
        assertTrue(st.contains("mode:      check (your setting;") && !st.contains(SelfUpdate.AUTO_SAID), st);
        assertTrue(st.contains("A newer release is out. `codezaiku update now` installs it"), st);
        st = SelfUpdate.status(root, SelfUpdate.DEB, "0.1.2", home.resolve("update.lock"));
        assertTrue(st.contains("A newer release is out. " + SelfUpdate.DEB), st);
    }
}
