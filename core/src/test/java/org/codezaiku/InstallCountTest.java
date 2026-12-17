package org.codezaiku;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The day's check and the install count, as ResearchZosho's: codezaiku.org asked first with the version, the system and the processor;
 * GitHub when the site does not answer and once a week, never with the id; the id on three occasions only (install, update at once, a
 * month), owed until the site took it and tried at most once in 24 hours; never with a check asked by hand, nor with the setting off, nor
 * once DO_NOT_TRACK was seen; never from a program of a version the install no longer runs; never from the source tree or with updates off.
 * The site and GitHub are stand-ins on the loopback; the home is the test's; the clock is the test's.
 */
class InstallCountTest {

    @TempDir Path home;
    final String realHome = System.getProperty("user.home");
    final Map<String, String> props = new HashMap<>();
    final Function<String, String> realEnv = InstallCount.ENV;
    final Supplier<String> realCurrent = InstallCount.CURRENT;
    final BooleanSupplier realInstall = InstallCount.INSTALL;
    final LongSupplier realCountNow = InstallCount.NOW, realCheckNow = SelfUpdate.NOW;
    final Map<String, String> env = new HashMap<>();

    HttpServer site, github;
    /** The site's requests: the path and query whole, then the User-Agent. */
    final List<String> siteAsked = new CopyOnWriteArrayList<>(), githubAsked = new CopyOnWriteArrayList<>();
    volatile int siteStatus = 200;
    volatile boolean githubUp = true;
    volatile String siteSays = "{\"latest\":\"0.3.27\"}";
    volatile long now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli();
    static final String V = FamiliarMain.VERSION;

    @BeforeEach void standIns() throws IOException {
        for (String k : List.of("user.home", "codezaiku.site.url", "codezaiku.github.api", "codezaiku.notice.url")) props.put(k, System.getProperty(k));
        System.setProperty("user.home", home.toString());
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku/config"), "update = check\n");
        Config.invalidate();
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", x -> {
            if (x.getRequestURI().getPath().equals("/v1/latest")) siteAsked.add(x.getRequestURI().toString() + " " + x.getRequestHeaders().getFirst("User-Agent"));
            byte[] b = (x.getRequestURI().getPath().equals("/v1/latest") ? siteSays : "not here").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(x.getRequestURI().getPath().equals("/v1/latest") ? siteStatus : 404, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        site.start();
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", x -> {
            githubAsked.add(x.getRequestURI().toString());
            byte[] b = "{\"tag_name\":\"v0.3.28\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(githubUp ? 200 : 503, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        github.start();
        System.setProperty("codezaiku.site.url", "http://127.0.0.1:" + site.getAddress().getPort() + "/v1/latest");
        System.setProperty("codezaiku.github.api", "http://127.0.0.1:" + github.getAddress().getPort());
        System.setProperty("codezaiku.notice.url", "http://127.0.0.1:" + site.getAddress().getPort() + "/v1/notice");
        InstallCount.ENV = env::get;
        InstallCount.CURRENT = () -> V;
        InstallCount.INSTALL = () -> true;
        InstallCount.NOW = () -> now;
        SelfUpdate.NOW = () -> now;
        InstallCount.forget();
        SelfUpdate.forgetHere();
    }

    @AfterEach void back() {
        site.stop(0); github.stop(0);
        props.forEach((k, v) -> { if (v == null) System.clearProperty(k); else System.setProperty(k, v); });
        InstallCount.ENV = realEnv; InstallCount.CURRENT = realCurrent; InstallCount.INSTALL = realInstall;
        InstallCount.NOW = realCountNow; SelfUpdate.NOW = realCheckNow;
        InstallCount.forget();
        SelfUpdate.forgetHere();
        Config.invalidate();
    }

    void hours(double h) { now += (long) (h * 3_600_000); }

    static final Pattern QUERY = Pattern.compile("/v1/latest\\?v=(\\d+\\.\\d+\\.\\d+)&os=(linux|macos|windows|other)&arch=(x64|arm64|other)(?:&id=([0-9a-f]{32})&why=(install|update|month))? CodeZaiku/\\S+");

    /** The id and why the site's last request carried; [version, null, null] when none. */
    String[] last() {
        Matcher m = QUERY.matcher(siteAsked.get(siteAsked.size() - 1));
        assertTrue(m.matches(), "nothing but the version, the system and the processor, and the id with why: " + siteAsked);
        return new String[]{m.group(1), m.group(4), m.group(5)};
    }

    @Test
    void theFirstCheckCarriesTheIdOnceAndTheNextNotTillAMonth() throws Exception {
        assertEquals("0.3.27", SelfUpdate.askNow());
        assertEquals(1, siteAsked.size());
        String[] first = last();
        assertEquals("install", first[2]);
        assertEquals(first[1], Files.readString(InstallCount.idFile()).strip(), "the id is its own file's, 128 bits in hex");
        assertEquals(List.of(), githubAsked, "the site answered: GitHub is not asked, and never with the id");
        assertTrue(InstallCount.statusLine().startsWith("install count: on. The id made for this install was last sent on 2026-12-16, with " + V + "."), InstallCount.statusLine());

        SelfUpdate.askNow();
        assertEquals(1, siteAsked.size(), "once a day for the whole install");
        hours(24.1);
        SelfUpdate.askNow();
        assertNull(last()[1], "the next day: no id");
        hours(24 * 30);
        SelfUpdate.askNow();
        assertEquals("month", last()[2]);
        assertEquals(first[1], last()[1], "the same id");
    }

    @Test
    void anUpdateIsToldAtOnceWithTheVersionNowInstalled() throws Exception {
        SelfUpdate.askNow();
        hours(24.1);   // an id goes at most once a day: the update comes a day after the install's
        InstallCount.CURRENT = () -> "0.3.27";   // the pointer names the new version
        SelfUpdate.afterUpdate("0.3.27");
        String[] told = last();
        assertEquals("0.3.27", told[0]);
        assertEquals("update", told[2]);
        assertEquals(2, siteAsked.size());
        SelfUpdate.afterUpdate("0.3.27");
        assertEquals(2, siteAsked.size(), "told once: nothing owed now, no request at all");
        // the program of the version before, still running after the update (an MCP server its host keeps): it sends no id
        hours(24 * 31);
        SelfUpdate.askNow();
        assertNull(last()[1], "a program of " + V + ", which the install no longer runs, sends none: " + siteAsked);
    }

    @Test
    void anIdTheSiteDidNotTakeIsOwedAndTriedAtMostOnceIn24Hours() throws Exception {
        siteStatus = 503;
        githubUp = false;
        assertNull(SelfUpdate.askNow(), "nobody answered");
        assertEquals("install", last()[2]);
        assertEquals(1, githubAsked.size(), "the site did not answer: GitHub, without the id: " + githubAsked);
        assertFalse(githubAsked.get(0).contains("id="));
        assertTrue(InstallCount.statusLine().contains("has not been sent yet") && InstallCount.statusLine().contains("the site did not take it"), InstallCount.statusLine());
        hours(0.9);
        SelfUpdate.askNow();
        assertEquals(1, siteAsked.size(), "within the hour of the back-off: nothing");
        hours(0.11);   // the back-off: a check nobody answered is tried again after an hour
        siteStatus = 200;
        SelfUpdate.askNow();
        assertEquals(2, siteAsked.size(), "checked again after an hour: " + siteAsked);
        assertNull(last()[1], "the owed id waits for 24 hours from its try");
        hours(24.1);
        SelfUpdate.askNow();
        assertEquals("install", last()[2], "a day after its try, the owed id goes again, as an install's");
    }

    @Test
    void aCheckByHandNeverCarriesTheIdAndDoesNotPutOffTheDays() throws Exception {
        assertEquals("0.3.27", SelfUpdate.latestVersion());
        assertNull(last()[1], "by hand: no id");
        assertTrue(SelfUpdate.askDue(), "the day's check is still due");
        SelfUpdate.askNow();
        assertEquals("install", last()[2]);
    }

    @Test
    void githubIsAskedWhenTheSiteDoesNotAnswerAndOnceAWeekAndTheNewerAnswerIsKept() throws Exception {
        siteSays = "{\"latest\":\"0.3.27\",\"more\":1}";   // anything but exactly the one field: no answer
        assertEquals("0.3.28", SelfUpdate.askNow());
        assertEquals(1, githubAsked.size());
        siteSays = "{\"latest\":\"0.3.27\"}";
        hours(24.1);
        assertEquals("0.3.28", SelfUpdate.askNow(), "GitHub's answer of the week is newer than a site that is late with a release");
        assertEquals(1, githubAsked.size(), "the site answered: GitHub not asked again this week");
        for (int d = 0; d < 7; d++) { hours(24.1); SelfUpdate.askNow(); }
        assertEquals(2, githubAsked.size(), "and once a week besides: " + githubAsked);
    }

    @Test
    void doNotTrackOnceSeenKeepsTheCountOffForTheWholeInstallUntilItIsTurnedOn() throws Exception {
        env.put("DO_NOT_TRACK", "1");
        SelfUpdate.askNow();
        assertNull(last()[1], "no id");
        assertFalse(Files.exists(InstallCount.idFile()), "and none made");
        env.clear();   // another process, started without the person's shell
        InstallCount.forget();
        SelfUpdate.forgetHere();
        hours(24.1);
        SelfUpdate.askNow();
        assertNull(last()[1], "DO_NOT_TRACK was written down for the install");
        assertTrue(InstallCount.statusLine().startsWith("install count: off since 2026-12-16: DO_NOT_TRACK was set."), InstallCount.statusLine());
        InstallCount.settingSet("on");
        hours(24.1);
        SelfUpdate.askNow();
        assertEquals("install", last()[2], "the setting turned on takes it back");
    }

    @Test
    void theSettingTurnsTheCountOffAndNotTheUpdatesAndUpdatesOffTurnTheCheckOff() throws Exception {
        Files.writeString(home.resolve(".codezaiku/config"), "update = check\ninstall_count = off\n");
        Config.invalidate();
        assertEquals("0.3.27", SelfUpdate.askNow(), "the check goes on");
        assertNull(last()[1]);
        assertTrue(InstallCount.statusLine().startsWith("install count: off (install_count is off)."), InstallCount.statusLine());
        Files.writeString(home.resolve(".codezaiku/config"), "update = off\n");
        Config.invalidate();
        assertFalse(AutoUpdate.checksHere() || InstallCount.counts(), "off: no check, no count");
        assertNull(SelfUpdate.latestCached());
        InstallCount.INSTALL = () -> false;
        Files.writeString(home.resolve(".codezaiku/config"), "update = check\n");
        Config.invalidate();
        hours(24.1);
        SelfUpdate.askNow();
        assertEquals(1, siteAsked.size(), "the source tree asks GitHub alone: " + siteAsked);
        assertEquals("install count: none from here: this is a run from the source tree.", InstallCount.statusLine());
    }

    @Test
    void aMarkThatCannotBeWrittenSendsNoId() throws Exception {
        Files.createDirectories(home.resolve(".codezaiku/install-count"));   // a folder where the record goes: nothing can be written there
        SelfUpdate.askNow();
        assertNull(last()[1], "no mark, no id");
    }

    @Test
    void theSitesAnswerIsExactlyOneFieldAndTheBackOffDoublesToADay() {
        assertEquals("0.3.27", SelfUpdate.parseLatest("{\"latest\":\"0.3.27\"}\n"));
        for (String other : List.of("{\"latest\":\"0.3\"}", "{\"latest\":\"0.3.27\",\"x\":1}", "<html>", "{\"latest\":0.3}", ""))
            assertNull(SelfUpdate.parseLatest(other), other);
        assertEquals(List.of(3_600_000L, 7_200_000L, 14_400_000L, 28_800_000L, 86_400_000L, 86_400_000L),
                List.of(SelfUpdate.backOff(1), SelfUpdate.backOff(2), SelfUpdate.backOff(3), SelfUpdate.backOff(4), SelfUpdate.backOff(5), SelfUpdate.backOff(9)));
        assertEquals("linux", SelfUpdate.os("Linux")); assertEquals("macos", SelfUpdate.os("Mac OS X")); assertEquals("windows", SelfUpdate.os("Windows 11"));
        assertEquals("x64", SelfUpdate.arch("amd64")); assertEquals("arm64", SelfUpdate.arch("aarch64")); assertEquals("other", SelfUpdate.arch("riscv64"));
    }

    @Test
    void theNoticeIsShownOnceFirstOnThePagesAndItsWordsAreTheSameEverywhere() throws Exception {
        assertTrue(InstallCount.due());
        Notice.Line l = Notice.forWeb();
        assertEquals("count", l.key(), "the count's notice before every other line");
        assertTrue(l.text().endsWith("What is kept, and for how long: https://codezaiku.org/privacy.html"));
        Notice.readOnWeb("count");
        assertFalse(InstallCount.due());
        assertTrue(Files.readString(InstallCount.recordFile()).contains("told = 2026-12-16T12:00:00Z pages"), Files.readString(InstallCount.recordFile()));
        // the same words in the launcher and both installers
        Path root = Path.of(System.getProperty("user.dir")).getParent();
        String launcher = Files.readString(root.resolve("npm/bin/index.js"));
        Matcher m = Pattern.compile("const NOTICE = '(.*)';").matcher(launcher);
        assertTrue(m.find());
        assertEquals(InstallCount.NOTICE, m.group(1).replace("\\'", "'"), "the npm launcher");
        String sh = Files.readString(root.resolve("scripts/install-remote.sh"));
        String head = "cat <<'NOTICE'\n\n";
        String said = sh.substring(sh.indexOf(head) + head.length(), sh.indexOf("\nWhat is kept, and for how long"));
        assertEquals(InstallCount.NOTICE, said.replace('\n', ' '), "the installer");
        StringBuilder ps = new StringBuilder();
        Matcher w = Pattern.compile("(?m)^    Write-Host '(.*)'$").matcher(Files.readString(root.resolve("scripts/install.ps1")));
        while (w.find()) if (!w.group(1).isEmpty() && !w.group(1).startsWith("What is kept")) ps.append(ps.length() == 0 ? "" : " ").append(w.group(1).replace("''", "'"));
        assertTrue(ps.toString().endsWith(InstallCount.NOTICE), "the Windows installer: " + ps);
    }
}
