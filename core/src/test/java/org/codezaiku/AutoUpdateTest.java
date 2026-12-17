package org.codezaiku;

import org.codezaiku.AutoUpdate.Tried;
import org.codezaiku.SelfUpdate.Layout;
import org.codezaiku.SelfUpdate.Outcome;
import org.codezaiku.SelfUpdate.Result;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * When the automatic update happens and what it decides: every use of the program takes the day's turn, nothing but the update
 * setting turns it off, a version that did not start is not taken again (only that one), a failed download waits a day, GitHub
 * is asked at most once a day, and the person is told once. The home is the test's own; GitHub and the releases are stand-ins.
 */
class AutoUpdateTest {

    @TempDir Path home;
    final String realHome = System.getProperty("user.home");
    final String realApi = System.getProperty("codezaiku.github.api");

    @BeforeEach void ownHome() throws Exception {
        System.setProperty("user.home", home.toString());
        Files.createDirectories(home.resolve(".codezaiku"));
        Config.invalidate();
        SelfUpdate.forgetHere();   // a check an earlier test made in this program is not this home's day (0.3.26: the day is kept in memory too)
    }

    @AfterEach void back() {
        System.setProperty("user.home", realHome);
        if (realApi == null) System.clearProperty("codezaiku.github.api"); else System.setProperty("codezaiku.github.api", realApi);
        Config.invalidate();
    }

    static final PrintStream QUIET = new PrintStream(new ByteArrayOutputStream(), true);
    static final long NOW = 1_800_000_000_000L;

    @Test
    void everyUseOfTheProgramTakesTheTurnAndTheUpdateItselfAndTheSettingsDoNot() {
        for (String verb : List.of("chat", "web", "run", "code", "loop", "review", "ask", "fix", "serve", "watch", "mcp", "acp",
                "research", "decompose", "investigate", "secure", "triage", "doctor", "setup", "v1", "watch-machine", "model", "sessions"))
            assertTrue(AutoUpdate.aUse(new String[]{verb, "x"}), verb + " is a use of the program");
        for (String verb : List.of("update", "--version", "-v", "version", "help", "-h", "--help", "config", "init"))
            assertFalse(AutoUpdate.aUse(new String[]{verb}), verb + " is not");
        assertFalse(AutoUpdate.aUse(new String[0]), "the usage text is not");
        System.setProperty(AutoUpdate.MCP_JOB_PROPERTY, "/tmp/job");
        try { assertFalse(AutoUpdate.aUse(new String[]{"run"}), "a job the MCP server started: its server took the turn"); }
        finally { System.clearProperty(AutoUpdate.MCP_JOB_PROPERTY); }
    }

    @Test
    void theUpdateProcessGetsTheOptionsAStartScriptGaveThisOneWhole() {
        List<String> given = List.of("--add-opens", "java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED", "-Duser.home=/h",
                "-Dcodezaiku.github.api=http://127.0.0.1:1", "-Xmx2g", "-agentlib:jdwp=transport=dt_socket", "-classpath", "/i/versions/0.3.26/lib/core-0.3.26.jar",
                FamiliarMain.class.getName(), "mcp", "--add-opens", "x");
        assertEquals(List.of("--add-opens=java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED", "-Dcodezaiku.github.api=http://127.0.0.1:1", "-Xmx2g"),
                AutoUpdate.safeOptions(given), "a debugger stays with this program, the class path and the home are given apart, the program's own arguments are not options");
    }

    @Test
    void aNewerReleaseIsWantedUnlessItIsTheOneHeldBackOrFailedWithinTheDay() {
        assertTrue(AutoUpdate.wanted("0.3.27", "0.3.26", null, null, NOW));
        assertFalse(AutoUpdate.wanted("0.3.26", "0.3.26", null, null, NOW), "the same");
        assertFalse(AutoUpdate.wanted("0.3.25", "0.3.26", null, null, NOW), "older");
        assertFalse(AutoUpdate.wanted(null, "0.3.26", null, null, NOW), "unknown");
        assertFalse(AutoUpdate.wanted("0.3.27", "0.3.26", "0.3.27", null, NOW), "the version that did not start is not taken again");
        assertTrue(AutoUpdate.wanted("0.3.28", "0.3.26", "0.3.27", null, NOW), "only that one: the next release is taken");
        assertFalse(AutoUpdate.wanted("0.3.27", "0.3.26", null, new Tried("0.3.27", NOW - 3_600_000), NOW), "a failed download waits a day");
        assertTrue(AutoUpdate.wanted("0.3.27", "0.3.26", null, new Tried("0.3.27", NOW - SelfUpdate.DAY_MS - 1), NOW), "and is tried again after it");
        assertTrue(AutoUpdate.wanted("0.3.28", "0.3.26", null, new Tried("0.3.27", NOW), NOW), "a newer release is not held by an older failure");
        assertTrue(AutoUpdate.due(true, null, "0.3.26", null, null, NOW), "the day's ask is due");
        assertFalse(AutoUpdate.due(false, "0.3.26", "0.3.26", null, null, NOW), "asked today and current: nothing to start");
    }

    /**
     * Only the update setting turns automatic updates off (the owner's rule 8). Every other thing this program has that can be off,
     * paused, missing or never used is set here as off as it goes, and the mode stays auto: no model server, the ops level at its
     * lowest, a spending cap reached, ResearchZosho not installed nor any library set, a chat never opened, research before a plan,
     * the sandbox, the search server and the telemetry off. The test of the built program (AutoUpdateInstallTest) updates with no model at all and DO_NOT_TRACK set.
     */
    @Test
    void nothingButTheUpdateSettingTurnsItOff() throws Exception {
        Files.writeString(home.resolve(".codezaiku").resolve("config"), String.join("\n",
                "drive = off", "model = none", "ops.authority = observe", "librarian.url = off", "research_first = off", "sandbox = off",
                "embed = off", "rerank = off", "fallback = off", "ops.telemetry = off", "edit.telemetry = off", "searxng = off",
                "project_env = off", "enrich = off", "") + "\n");
        Config.invalidate();
        // a saved model whose monthly spending cap is reached
        SavedModels.Entry capped = SavedModels.put("capped", "http://127.0.0.1:9", "m", "100/200", null, "0.01", null);
        Spend.record("code", home, capped, new long[]{1000, 0, 0, 50}, 1.0);
        assertNotNull(Spend.capReached(SavedModels.get("capped")), "the cap is reached");
        assertFalse(Files.exists(home.resolve(".codezaiku").resolve("chat")), "no chat was ever opened here");
        assertNull(SelfUpdate.setting(), "none of those is the update setting");
        assertEquals("auto", SelfUpdate.mode());
        assertTrue(SelfUpdate.checks());
        assertTrue(AutoUpdate.wanted("0.3.27", "0.3.26", null, null, NOW), "and the decision reads none of them");
        // the control: the setting itself does turn it off
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "update = off\n", StandardOpenOption.APPEND);
        Config.invalidate();
        assertEquals("off", SelfUpdate.mode());
    }

    @Test
    void thePersonIsToldOnceThatItUpdatesItselfAndOnceWhatAnUpdateDid() throws Exception {
        assertTrue(AutoUpdate.toldDue(true), "nothing set, an install that updates itself, not told yet");
        List<String> first = AutoUpdate.sayOnce(true);
        assertEquals(List.of(SelfUpdate.AUTO_SAID), first);
        assertTrue(first.get(0).contains("To turn this off: codezaiku update auto off"), first.get(0));
        assertEquals(List.of(), AutoUpdate.sayOnce(true), "once");
        Files.delete(AutoUpdate.toldMark());
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "update = check\n");
        Config.invalidate();
        assertFalse(AutoUpdate.toldDue(true), "a person who set the setting chose; there is nothing to tell");
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "");
        Config.invalidate();
        assertFalse(AutoUpdate.toldDue(false), "an install that does not update itself (a package, an image) is told how it is updated instead");
        AutoUpdate.news("CodeZaiku updated itself to 0.3.27 (from 0.3.26).");
        assertEquals(List.of("CodeZaiku updated itself to 0.3.27 (from 0.3.26)."), AutoUpdate.sayOnce(false));
        assertEquals(List.of(), AutoUpdate.sayOnce(false), "and what an update did, once");
    }

    // ── the update process's own work ─────────────────────────────────────────────────────────────────────────────

    Outcome background(Layout l, FakeRelease.GitHub gh, ByteArrayOutputStream log) {
        System.setProperty("codezaiku.github.api", gh.api());
        Supplier<String> latest = SelfUpdate::latestDaily;
        return SelfUpdate.guarded(SelfUpdate.lockFile(), () -> AutoUpdate.backgroundLocked(l, new PrintStream(log, true), latest, gh.base(), SelfUpdate::trial, null, System.currentTimeMillis()));
    }

    @Test
    void theUpdateProcessInstallsANewerReleaseAsksGitHubOnceADayAndSaysWhatItDid() throws Exception {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the stand-in releases are shell scripts");
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", false);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Layout l = new Layout(root, false);
            var log = new ByteArrayOutputStream();
            Outcome o = background(l, gh, log);
            assertEquals(Result.UPDATED, o.result(), log.toString());
            assertEquals("0.1.2", l.current());
            assertTrue(log.toString().contains("0.1.2 is out; installing it beside 0.1.1") && log.toString().contains("CodeZaiku was updated from 0.1.1 to 0.1.2"), log.toString());
            assertEquals(List.of("CodeZaiku updated itself to 0.1.2 (from 0.1.1)."), AutoUpdate.sayOnce(false));
            assertEquals(1, gh.apiAsks());
            // the same day again: GitHub is not asked, and there is nothing to do
            gh.latest = "0.1.3";
            Outcome again = background(l, gh, new ByteArrayOutputStream());
            assertEquals(Result.CURRENT, again.result());
            assertEquals(1, gh.apiAsks(), "one ask a day");
        }
    }

    @Test
    void aFailedAskCountsAsTheDaysAsk() throws Exception {
        System.setProperty("codezaiku.github.api", "http://127.0.0.1:9");   // nothing listens there
        assertTrue(SelfUpdate.askDue());
        assertNull(SelfUpdate.latestDaily());
        assertFalse(SelfUpdate.askDue(), "the failed ask was the day's: the next start does not ask again (it did until now)");
    }

    @Test
    void aVersionThatDoesNotStartIsGoneBackFromSaidOnceAndNotTakenAgain() throws Exception {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the stand-in releases are shell scripts");
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        Path release = home.resolve("release");
        FakeRelease.release(release, "0.1.2", true);
        try (var gh = new FakeRelease.GitHub(release, "0.1.2")) {
            Layout l = new Layout(root, false);
            Outcome o = background(l, gh, new ByteArrayOutputStream());
            assertEquals(Result.FAILED, o.result());
            assertEquals("0.1.1", l.current(), "the version before runs on");
            assertEquals("0.1.2", SelfUpdate.held());
            List<String> said = AutoUpdate.sayOnce(false);
            assertEquals(1, said.size(), said.toString());
            assertTrue(said.get(0).startsWith("CodeZaiku 0.1.2 was downloaded but did not start here") && said.get(0).contains("0.1.1 runs on"), said.get(0));
            int asked = gh.asked.size();
            Files.deleteIfExists(SelfUpdate.checkFile());   // the next day: the day's check is due again
            Files.setLastModifiedTime(SelfUpdate.latestCache(), FileTime.fromMillis(0));
            SelfUpdate.forgetHere();
            assertEquals(Result.CURRENT, background(l, gh, new ByteArrayOutputStream()).result(), "not taken again");
            assertFalse(gh.asked.subList(asked, gh.asked.size()).stream().anyMatch(a -> a.contains(".tar.gz")), "nothing downloaded: " + gh.asked);
        }
    }

    @Test
    void aDownloadThatFailsIsSaidOnceAndTriedAgainTheNextDay() throws Exception {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the stand-in releases are shell scripts");
        Path root = home.resolve("share").resolve("codezaiku");
        FakeRelease.versioned(root, "0.1.1");
        try (var gh = new FakeRelease.GitHub(home.resolve("empty"), "0.1.2")) {   // the release's files are not there: 404
            Layout l = new Layout(root, false);
            assertEquals(Result.FAILED, background(l, gh, new ByteArrayOutputStream()).result());
            List<String> said = AutoUpdate.sayOnce(false);
            assertEquals(1, said.size(), said.toString());
            assertTrue(said.get(0).startsWith("CodeZaiku 0.1.2 is out and could not be installed by itself") && said.get(0).contains("tries again tomorrow"), said.get(0));
            assertNull(SelfUpdate.held(), "a download that failed holds nothing back");
            assertEquals("0.1.2", AutoUpdate.tried().version());
            assertEquals(Result.CURRENT, background(l, gh, new ByteArrayOutputStream()).result(), "not again the same day");
            AutoUpdate.markTried("0.1.2", System.currentTimeMillis() - SelfUpdate.DAY_MS - 1);
            assertEquals(Result.FAILED, background(l, gh, new ByteArrayOutputStream()).result(), "tried again the next day");
            assertEquals(List.of(), AutoUpdate.sayOnce(false), "and not said twice");
        }
    }
}
