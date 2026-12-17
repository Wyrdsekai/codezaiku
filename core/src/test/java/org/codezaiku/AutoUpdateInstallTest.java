package org.codezaiku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.SelfUpdate.Layout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The built program, installed as the one-line installer lays it out (this build's jar, its start script, its libraries, in
 * versions/<this version>, with the launcher and the pointer), updating itself from a stand-in GitHub that serves a release
 * 99.0.0. Each run goes through the launcher a host or a person runs, with a home of the test's own given by
 * CODEZAIKU_JAVA_OPTS. What is shown: the default updates, check and off are kept, mcp, acp and run say exactly what they say
 * with updates off and end before the update does, a version that does not start is gone back from, two at once make one
 * update, and an install that cannot replace itself does nothing.
 */
class AutoUpdateInstallTest {

    @TempDir Path tmp;
    Path home, root, release, work;
    FakeRelease.GitHub gh;
    static final ObjectMapper JSON = new ObjectMapper();
    static final String V = FamiliarMain.VERSION;
    static final String GREETING = SelfUpdate.MCP_GREETING + "\n";

    @BeforeEach void install() throws Exception {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the stand-in release is a shell script; the start script is the one for Linux and macOS");
        Assumptions.assumeTrue(System.getProperty("codezaiku.jar") != null && Files.isRegularFile(Path.of(System.getProperty("codezaiku.jar"))), "the build passes its own jar");
        home = Files.createDirectories(tmp.resolve("home"));
        work = Files.createDirectories(tmp.resolve("work"));
        root = tmp.toRealPath().resolve("prefix").resolve("share").resolve("codezaiku");   // the real path: Java takes its class path's real path
        release = tmp.resolve("release");
        FakeRelease.release(release, "99.0.0", false);
        gh = new FakeRelease.GitHub(release, "99.0.0");
    }

    @AfterEach void stop() { if (gh != null) gh.close(); }

    /** An install of this build: versions/<version> holding the start script and every jar its class path names, the launcher, the pointer. */
    static void makeInstall(Path root, String version) throws IOException {
        Path v = root.resolve("versions").resolve(version);
        Files.createDirectories(v.resolve("bin"));
        Files.createDirectories(v.resolve("lib"));
        Path script = Path.of(System.getProperty("codezaiku.startScripts")).resolve("codezaiku");
        Files.copy(script, v.resolve("bin").resolve("codezaiku"));
        v.resolve("bin").resolve("codezaiku").toFile().setExecutable(true);
        Matcher m = Pattern.compile("(?m)^CLASSPATH=(.*)$").matcher(Files.readString(script));
        assertTrue(m.find(), "the start script names its class path");
        Map<String, Path> onClassPath = new HashMap<>();
        for (String e : System.getProperty("java.class.path").split(File.pathSeparator)) { Path p = Path.of(e); if (e.endsWith(".jar")) onClassPath.put(p.getFileName().toString(), p); }
        for (String entry : m.group(1).split(":")) {
            String name = entry.substring(entry.lastIndexOf('/') + 1);
            Path from = name.startsWith("core-") ? Path.of(System.getProperty("codezaiku.jar")) : onClassPath.get(name);
            assertNotNull(from, "the library " + name + " is on this test's class path");
            // a copy, not a link: Java takes a class path entry's real path, and a link would lead it out of the install
            Files.copy(from, v.resolve("lib").resolve(name), StandardCopyOption.COPY_ATTRIBUTES);
        }
        SelfUpdate.makeInUseFile(v);
        Layout l = new Layout(root, false);
        SelfUpdate.point(l, version);
        SelfUpdate.launchers(l);
    }

    record Ran(int code, String out, String err) { }

    /**
     * The launcher run with {@code args}, {@code input} on its standard input (then closed), the test's home and stand-ins. Its output is
     * read from pipes to their end, as a host reads it: a process the program left holding them would keep this waiting.
     */
    Ran run(String input, Map<String, String> extra, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(root.resolve("bin").resolve("codezaiku").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        Map<String, String> env = pb.environment();
        env.put("HOME", home.toString());
        env.put("CODEZAIKU_JAVA_OPTS", "-Duser.home=" + home + " -Dcodezaiku.github.api=" + gh.api() + " -Dcodezaiku.container=no");
        env.put("CODEZAIKU_DOWNLOAD_BASE", gh.base());
        env.put("JAVA_HOME", System.getProperty("java.home"));
        env.remove("CODEZAIKU_UPDATE");
        env.remove("CODEZAIKU_DRIVE");
        env.putAll(extra);
        Process p = pb.start();
        var out = new ByteArrayOutputStream(); var err = new ByteArrayOutputStream();
        Thread o = new Thread(() -> { try { p.getInputStream().transferTo(out); } catch (IOException ignored) { } });
        Thread e = new Thread(() -> { try { p.getErrorStream().transferTo(err); } catch (IOException ignored) { } });
        o.start(); e.start();
        try (var in = p.getOutputStream()) { if (input != null) in.write(input.getBytes(StandardCharsets.UTF_8)); }
        assertTrue(p.waitFor(180, TimeUnit.SECONDS), "it ended");
        o.join(180_000); e.join(180_000);
        return new Ran(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    Ran run(String input, String... args) throws Exception { return run(input, Map.of(), args); }

    void setting(String value) throws IOException {
        Files.createDirectories(home.resolve(".codezaiku"));
        Path c = home.resolve(".codezaiku").resolve("config");
        String kept = Files.exists(c) ? Files.readString(c).replaceAll("(?m)^update = .*\\n", "") : "";
        Files.writeString(c, kept + (value == null ? "" : "update = " + value + "\n"));
    }

    String current() { return new Layout(root, false).current(); }

    /** Waits for the update log to say an update came to an end, and returns the log. */
    String awaitUpdate(String words) throws Exception {
        Path log = home.resolve(".codezaiku").resolve("logs").resolve("update.log");
        long until = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < until) {
            String t = Files.exists(log) ? Files.readString(log) : "";
            if (t.contains(words)) return t;
            Thread.sleep(200);
        }
        fail("the update log never said \"" + words + "\": " + (Files.exists(log) ? Files.readString(log) : "(no log)"));
        return null;
    }

    /** What a run printed, with its numbers made alike: times and counts differ between two runs of the same thing. */
    static List<String> alike(String s) { return s.lines().map(l -> l.replaceAll("\\d+", "0")).toList(); }

    // ── the protocols and the document say exactly what they say with updates off ─────────────────────────────────

    @Test
    void mcpSaysExactlyWhatItSaysWithUpdatesOffEndsFirstAndTheInstallUpdatesBesideIt() throws Exception {
        makeInstall(root, V);
        setting("off");
        Ran off = run(GREETING, "mcp");
        assertEquals(0, off.code(), off.err());
        assertEquals(List.of(), gh.asked, "off asks nothing");
        assertEquals(V, current());

        setting(null);   // never set: the default
        gh.tarDelayMs = 4000;   // the release downloads slowly: the program ends long before the update does
        Ran auto = run(GREETING, Map.of("DO_NOT_TRACK", "1"), "mcp");   // no model set up, DO_NOT_TRACK set: neither turns updates off
        assertEquals(V, current(), "the program ended, and its output reached its end, while its update was still downloading: it waited for nothing and holds nothing open");
        assertEquals(off.code(), auto.code(), "the exit code is the same");
        assertEquals(off.out(), auto.out(), "stdout is the protocol, byte for byte the same");
        assertEquals(alike(off.err()), alike(auto.err()), "stderr says nothing more");
        assertTrue(auto.out().contains("\"serverInfo\":{\"name\":\"codezaiku\",\"version\":\"" + V + "\"}"), auto.out());

        String log = awaitUpdate("CodeZaiku was updated from " + V + " to 99.0.0");
        assertEquals("99.0.0", current(), log);
        assertTrue(Files.isRegularFile(root.resolve("versions").resolve(V).resolve("lib").resolve("core-" + V + ".jar")), "the version that ran is kept beside it");
        assertEquals("codezaiku 99.0.0", run(null, "--version").out().strip(), "the next start runs the new version");
        assertEquals(1, gh.apiAsks(), "GitHub was asked once");
    }

    @Test
    void acpSaysExactlyWhatItSaysWithUpdatesOff() throws Exception {
        makeInstall(root, V);
        String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"clientCapabilities\":{}}}\n";
        setting("off");
        Ran off = run(init, "acp");
        setting(null);
        gh.tarDelayMs = 4000;
        Ran auto = run(init, "acp");
        assertEquals(V, current(), "ended first");
        assertEquals(off.code(), auto.code());
        assertEquals(off.out(), auto.out(), "stdout is the protocol, byte for byte the same");
        assertEquals(alike(off.err()), alike(auto.err()));
        assertTrue(auto.out().startsWith("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\""), auto.out());
        awaitUpdate("CodeZaiku was updated from " + V + " to 99.0.0");
        assertEquals("99.0.0", current());
    }

    @Test
    void runGivesOneDocumentAndTheSameExitCodeAndUpdatesBesideIt() throws Exception {
        makeInstall(root, V);
        HttpServer model = ModelJobTest.answering(new ArrayList<>());
        try {
            Files.createDirectories(home.resolve(".codezaiku"));
            Files.writeString(home.resolve(".codezaiku").resolve("config"), "drive = http://127.0.0.1:" + model.getAddress().getPort() + "\nmodel = fake-model\n");
            setting("off");
            Ran off = run(null, "run", "--text", "Say hello.", "--output-format", "json", "--no-session", "-q");
            setting(null);
            gh.tarDelayMs = 4000;
            Ran auto = run(null, "run", "--text", "Say hello.", "--output-format", "json", "--no-session", "-q");
            assertEquals(V, current(), "the document came before the update ended");
            assertEquals(off.code(), auto.code(), "the same exit code: " + auto.err());
            JsonNode a = JSON.readTree(auto.out()), b = JSON.readTree(off.out());
            assertNotNull(a, auto.out());
            List<String> an = new ArrayList<>(), bn = new ArrayList<>();
            a.fieldNames().forEachRemaining(an::add); b.fieldNames().forEachRemaining(bn::add);
            assertEquals(bn, an, "the same document");
            assertEquals(b.path("status").asText(), a.path("status").asText());
            try (MappingIterator<JsonNode> docs = JSON.readerFor(JsonNode.class).readValues(auto.out())) {
                assertEquals(1, docs.readAll().size(), "one document on stdout, nothing beside it: " + auto.out());
            }
            assertEquals(alike(off.err()), alike(auto.err()), "and nothing more on stderr");
            awaitUpdate("CodeZaiku was updated from " + V + " to 99.0.0");
            assertEquals("99.0.0", current());
        } finally { model.stop(0); }
    }

    // ── the default, and a setting made ─────────────────────────────────────────────────────────────────────────────

    @Test
    void theDefaultIsAutoAndCheckAndOffAreKept() throws Exception {
        makeInstall(root, V);
        JsonNode st = JSON.readTree(run(null, "update", "--json").out());
        assertEquals("auto", st.path("mode").asText(), "nothing set: auto");
        assertTrue(st.path("canUpdate").asBoolean());
        String said = run(null, "update").out();
        assertTrue(said.contains(SelfUpdate.AUTO_SAID), said);

        assertEquals(0, run(null, "update", "auto", "off").code());
        assertEquals("check", JSON.readTree(run(null, "update", "--json").out()).path("mode").asText(), "update auto off writes check, kept");
        gh.asked.clear();
        run(GREETING, "mcp");
        Thread.sleep(3000);   // what a background update would have needed to start asking
        assertEquals(V, current(), "check: nothing installed");
        assertFalse(gh.asked.stream().anyMatch(a -> a.contains(".tar.gz")), "nothing downloaded: " + gh.asked);
        // the update process makes the day's check in check too (0.3.26): an install used only over MCP hears of a newer release, and the
        // project's message; it installs nothing and writes no log
        assertEquals(1, gh.asked.stream().filter(a -> a.contains("releases/latest")).count(), "the day's check, once: " + gh.asked);
        Path log = home.resolve(".codezaiku/logs/update.log");
        assertTrue(!Files.exists(log) || Files.readString(log).isEmpty(), "nothing logged: nothing was installed");
        run(GREETING, "mcp");
        Thread.sleep(3000);
        assertEquals(1, gh.asked.stream().filter(a -> a.contains("releases/latest")).count(), "once a day: " + gh.asked);
    }

    // ── a version that does not start, two at once, an install that cannot replace itself ────────────────────────

    @Test
    void aVersionThatDoesNotStartIsGoneBackFromAndTheProgramSaysSo() throws Exception {
        makeInstall(root, V);
        Files.delete(release.resolve("SHA256SUMS"));
        FakeRelease.release(release, "99.0.0", true);
        run(GREETING, "mcp");
        awaitUpdate("did not start here");
        assertEquals(V, current(), "the version before runs on");
        assertFalse(Files.exists(root.resolve("versions").resolve("99.0.0")));
        String said = run(null, "update").out();
        assertTrue(said.contains("held back: 99.0.0 did not start here"), said);
        assertTrue(said.contains("CodeZaiku 99.0.0 was downloaded but did not start here") && said.contains(V + " runs on"), "said once, where the person looks: " + said);
        assertFalse(run(null, "update").out().contains("was downloaded but did not start"), "once");
        assertTrue(run(GREETING, "mcp").out().contains("\"version\":\"" + V + "\""), "and the program runs as before");
    }

    @Test
    void twoStartsAtOnceMakeOneUpdate() throws Exception {
        makeInstall(root, V);
        gh.tarDelayMs = 3000;
        Thread other = new Thread(() -> { try { run(GREETING, "mcp"); } catch (Exception e) { throw new RuntimeException(e); } });
        other.start();
        run(GREETING, "mcp");
        other.join(180_000);
        String log = awaitUpdate("CodeZaiku was updated from " + V + " to 99.0.0");
        Thread.sleep(2000);   // the other update process, if it went on, would have said something by now
        log = Files.readString(home.resolve(".codezaiku/logs/update.log"));
        assertEquals(1, log.split("installing it beside", -1).length - 1, "one install: " + log);
        assertEquals(1, gh.asked.stream().filter(a -> a.startsWith("/store/") && a.endsWith(".tar.gz")).count(), "one download (each is a 302, then the store): " + gh.asked);
        assertEquals("99.0.0", current());
        assertEquals("codezaiku 99.0.0", run(null, "--version").out().strip());
    }

    @Test
    void anInstallThatCannotReplaceItselfSaysHowAndDoesNothingElse() throws Exception {
        makeInstall(root, V);
        Files.writeString(root.resolve(SelfUpdate.INSTALLED_BY), "deb\n");
        Ran mcp = run(GREETING, "mcp");
        assertEquals(0, mcp.code());
        Thread.sleep(3000);
        // what auto asks of an install that cannot replace itself is what check asks: the day's check (0.3.26), and nothing downloaded
        assertTrue(gh.asked.stream().allMatch(a -> a.contains("releases/latest")) && gh.asked.size() == 1, "the day's check only: " + gh.asked);
        assertEquals(V, current());
        String said = run(null, "update").out();
        assertTrue(said.contains(SelfUpdate.DEB), said);
        Ran now = run(null, "update", "now", "--json");
        assertEquals(3, now.code());
        assertEquals("not-here", JSON.readTree(now.out()).path("result").asText());
    }
}
