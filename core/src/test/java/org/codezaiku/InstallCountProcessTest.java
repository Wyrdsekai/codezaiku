package org.codezaiku;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The count as an install of this build makes it, each use a process of its own: the first use of an install, through `run` alone or
 * ACP alone, is counted by the update process beside it, and what `run` and ACP write is the same bytes as with updates off; an update by
 * hand tells the site at once, with the new version; DO_NOT_TRACK in a use's environment sends no id, and is kept for the install. The
 * site, GitHub, the release and the model are stand-ins on the loopback; the home is the test's.
 */
class InstallCountProcessTest {
    @TempDir Path tmp;
    Path home, root, work, release;
    FakeRelease.GitHub gh;
    HttpServer site, model;
    final List<String> siteAsked = new CopyOnWriteArrayList<>();
    /** What the site says is the latest release. */
    volatile String siteLatest = FamiliarMain.VERSION;
    static final String V = FamiliarMain.VERSION;

    @BeforeEach void install() throws Exception {
        Assumptions.assumeFalse(ResearchZoshoInstall.windows(), "the start script is the one for Linux and macOS");
        Assumptions.assumeTrue(System.getProperty("codezaiku.jar") != null && Files.isRegularFile(Path.of(System.getProperty("codezaiku.jar"))), "the build passes its own jar");
        home = Files.createDirectories(tmp.resolve("home"));
        work = Files.createDirectories(tmp.resolve("work"));
        root = tmp.toRealPath().resolve("prefix").resolve("share").resolve("codezaiku");
        release = tmp.resolve("release");
        FakeRelease.release(release, "99.0.0", false);
        gh = new FakeRelease.GitHub(release, "99.0.0");
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.createContext("/", x -> {
            if (x.getRequestURI().getPath().equals("/v1/latest")) siteAsked.add(x.getRequestURI().getRawQuery());
            byte[] b = (x.getRequestURI().getPath().equals("/v1/latest") ? "{\"latest\":\"" + siteLatest + "\"}" : "").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(x.getRequestURI().getPath().equals("/v1/latest") ? 200 : 404, b.length == 0 ? -1 : b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        site.start();
        model = ModelJobTest.answering(new ArrayList<>());
        AutoUpdateInstallTest.makeInstall(root, V);
        Files.createDirectories(home.resolve(".codezaiku"));
    }

    @AfterEach void stop() { if (gh != null) gh.close(); if (site != null) site.stop(0); if (model != null) model.stop(0); }

    void config(String more) throws IOException {
        Files.writeString(home.resolve(".codezaiku/config"), "drive = http://127.0.0.1:" + model.getAddress().getPort() + "\nmodel = fake-model\n" + more);
    }

    record Ran(int code, String out, String err) { }

    Ran run(String input, Map<String, String> extra, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(root.resolve("bin").resolve("codezaiku").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        Map<String, String> env = pb.environment();
        env.put("HOME", home.toString());
        env.put("CODEZAIKU_JAVA_OPTS", "-Duser.home=" + home + " -Dcodezaiku.github.api=" + gh.api() + " -Dcodezaiku.container=no"
                + " -Dcodezaiku.site.url=http://127.0.0.1:" + site.getAddress().getPort() + "/v1/latest -Dcodezaiku.notice.url=http://127.0.0.1:9");
        env.put("CODEZAIKU_DOWNLOAD_BASE", gh.base());
        env.put("JAVA_HOME", System.getProperty("java.home"));
        env.put("CODEZAIKU_LIBRARIAN_URL", "http://127.0.0.1:9");
        for (String k : List.of("CODEZAIKU_UPDATE", "CODEZAIKU_DRIVE", "DO_NOT_TRACK", "CODEZAIKU_INSTALL_COUNT")) env.remove(k);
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

    /** The site's requests, once the update process a use started has made its check. */
    List<String> asked(int atLeast) throws InterruptedException {
        long until = System.currentTimeMillis() + 60_000;
        while (siteAsked.size() < atLeast && System.currentTimeMillis() < until) Thread.sleep(200);
        Thread.sleep(1500);   // and nothing more comes
        return List.copyOf(siteAsked);
    }

    static List<String> alike(String s) { return s.lines().map(l -> l.replaceAll("\\d+", "0")).toList(); }

    static final String RUN[] = {"run", "--text", "Say hello.", "--output-format", "json", "--no-session", "-q"};

    @Test
    void theFirstUseThroughRunIsCountedBesideItAndRunWritesTheSameBytes() throws Exception {
        config("update = off\n");
        Ran off = run(null, Map.of(), RUN);
        assertEquals(List.of(), asked(0), "off: no check, no count");
        config("update = check\n");
        Ran first = run(null, Map.of(), RUN);
        assertEquals(off.code(), first.code(), first.err());
        assertEquals(off.out(), first.out(), "the document, byte for byte");
        assertEquals(alike(off.err()), alike(first.err()), "and nothing more on stderr");
        List<String> a = asked(1);
        assertEquals(1, a.size(), "the update process beside it made the day's check, once: " + a);
        assertTrue(a.get(0).matches("v=" + V.replace(".", "\\.") + "&os=\\w+&arch=\\w+&id=[0-9a-f]{32}&why=install"), a.get(0));
        assertTrue(Files.readString(home.resolve(".codezaiku/install-count")).contains("why = install"));
        Ran second = run(null, Map.of(), RUN);
        assertEquals(off.out(), second.out());
        assertEquals(1, asked(1).size(), "once a day for the whole install");
    }

    @Test
    void theFirstUseThroughAcpIsCountedAndAcpSaysTheSameBytes() throws Exception {
        String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"clientCapabilities\":{}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/new\",\"params\":{\"cwd\":\"" + work + "\",\"mcpServers\":[]}}\n";
        config("update = off\n");
        Ran off = run(init, Map.of(), "acp");
        config("update = check\n");
        Ran first = run(init, Map.of(), "acp");
        assertEquals(off.out(), first.out(), "the protocol, byte for byte");
        assertEquals(alike(off.err()), alike(first.err()));
        List<String> a = asked(1);
        assertEquals(1, a.size(), a.toString());
        assertTrue(a.get(0).endsWith("&why=install"), a.get(0));
    }

    @Test
    void doNotTrackInOneUsesEnvironmentKeepsTheCountOffForTheInstall() throws Exception {
        config("update = check\n");
        run(null, Map.of("DO_NOT_TRACK", "1"), RUN);
        List<String> a = asked(1);
        assertEquals(1, a.size());
        assertFalse(a.get(0).contains("id="), "no id: " + a.get(0));
        assertFalse(Files.exists(home.resolve(".codezaiku/install-id")), "none made");
        assertTrue(Files.readString(home.resolve(".codezaiku/install-count")).contains("DO_NOT_TRACK"), "written down for the install");
        String said = run(null, Map.of(), "update").out();
        assertTrue(said.contains("install count: off since ") && said.contains("DO_NOT_TRACK was set"), said);
    }

    @Test
    void anUpdateByHandTellsTheSiteAtOnceWithTheNewVersion() throws Exception {
        config("update = check\n");
        // the install was counted two days ago, with the version it runs
        String id = "0123456789abcdef0123456789abcdef";
        Files.writeString(home.resolve(".codezaiku/install-id"), id + "\n");
        String twoDaysAgo = Instant.now().minusSeconds(2 * 86_400).toString();
        Files.writeString(home.resolve(".codezaiku/install-count"), "told = " + twoDaysAgo + " terminal\nid = " + id + "\nversion = " + V
                + "\nsent = " + twoDaysAgo + "\nwhy = install\ntried = " + twoDaysAgo + "\n");
        siteLatest = "99.0.0";
        Ran now = run(null, Map.of(), "update", "now", "--json");
        assertEquals(0, now.code(), now.out() + now.err());
        assertTrue(now.out().contains("\"result\":\"updated\""), now.out());
        assertTrue(now.out().strip().startsWith("{") && now.out().strip().endsWith("}") && now.out().strip().lines().count() == 1, "one document: " + now.out());
        List<String> a = asked(1);
        assertTrue(a.contains("v=99.0.0&os=" + SelfUpdate.os(System.getProperty("os.name")) + "&arch=" + SelfUpdate.arch(System.getProperty("os.arch")) + "&id=" + id + "&why=update"),
                "told at once, by the update, with the version now installed: " + a);
        assertFalse(a.stream().anyMatch(q -> q.contains("id=") && !q.contains("why=update")), "and nothing else carried the id (the check by hand never does): " + a);
    }
}
