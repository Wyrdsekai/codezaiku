package org.codezaiku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The message from the project and the one line for the person: the form ResearchZosho reads too, signed for this program, refused
 * whole when anything is amiss; the one GET that reads it, which carries nothing about the install and is never made with updates off;
 * the order of the line; once a day through an assistant, on three days at most, for every process; once at a terminal; and the
 * button that ends a line everywhere. The site is a stand-in on the loopback, signed with a key of the test's own; the home is the test's.
 */
class NoticeTest {

    @TempDir Path home;
    final String realHome = System.getProperty("user.home");
    final String realUrl = System.getProperty("codezaiku.notice.url");
    final String realApi = System.getProperty("codezaiku.github.api");
    final LongSupplier realNow = Notice.NOW;
    final long realMost = Notice.MOST_MS;

    static final KeyPair PAIR = pair(), OTHER = pair();
    /** Noon of the day the tests stand on, in UTC. */
    static final LocalDate DAY = LocalDate.parse("2026-12-16");

    static KeyPair pair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }

    static byte[] sign(String program, byte[] message, PrivateKey key) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(key);
        s.update(Notice.signedBytes(program, message));
        return s.sign();
    }

    /** The file as the site serves it: the message's bytes and their signature, each in base64. */
    static String file(String message, String program, PrivateKey key) throws Exception {
        byte[] m = message.getBytes(StandardCharsets.UTF_8);
        return "{\"message\":\"" + b64(m) + "\",\"signature\":\"" + b64(sign(program, m, key)) + "\"}";
    }

    static String good() throws Exception { return file(msg("hello-1", "2026-12-31", "Please update: 0.3.27 fixes a bug that loses chats.", null), "codezaiku", PAIR.getPrivate()); }

    static String msg(String id, String until, String en, String more) {
        return "{\"id\":\"" + id + "\",\"until\":\"" + until + "\",\"text\":{\"en\":\"" + en + "\"}" + (more == null ? "" : "," + more) + "}";
    }

    static void at(LocalDate day) { long t = day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 12 * 3_600_000L; Notice.NOW = () -> t; }

    @BeforeEach void own() throws IOException {
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        Notice.KEY = b64(PAIR.getPublic().getEncoded());
        at(DAY);
        mode("check");
    }

    @AfterEach void back() {
        Notice.KEY = Notice.PUBLIC_KEY;
        Notice.NOW = realNow;
        Notice.MOST_MS = realMost;
        if (realUrl == null) System.clearProperty("codezaiku.notice.url"); else System.setProperty("codezaiku.notice.url", realUrl);
        if (realApi == null) System.clearProperty("codezaiku.github.api"); else System.setProperty("codezaiku.github.api", realApi);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    void mode(String m) throws IOException {
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku").resolve("config"), "update = " + m + "\n");
        Config.invalidate();
    }

    void keep(String file) throws IOException { Files.writeString(Notice.file(), file); }

    /** A newer release known from the day's ask, the ask made just now: the version's line, with nothing asked. */
    void newerKnown() throws IOException {
        Path c = SelfUpdate.latestCache();
        Files.writeString(c, "9.9.9");
        Files.setLastModifiedTime(c, FileTime.from(Instant.now()));
    }

    void news(String line) throws IOException { Files.writeString(AutoUpdate.newsFile(), line + "\n"); }

    // ── the form ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aSignedMessageIsReadAndOneWithAnythingAmissIsNot() throws Exception {
        String key = Notice.KEY;
        Notice.Message m = Notice.read(good().getBytes(StandardCharsets.UTF_8), key, DAY);
        assertNotNull(m);
        assertEquals("From the CodeZaiku project: Please update: 0.3.27 fixes a bug that loses chats.", m.words());

        PrivateKey mine = PAIR.getPrivate();
        String body = msg("hello-1", "2026-12-31", "Please update.", null);
        assertNull(read(file(body, "codezaiku", OTHER.getPrivate())), "signed with another key");
        assertNull(read(file(body, "researchzosho", mine)), "ResearchZosho's message, signed for it: not this program's");
        assertNull(Notice.read(file(body, "codezaiku", mine).getBytes(StandardCharsets.UTF_8), "PLACEHOLDER-NO-KEY-YET", DAY), "the placeholder key refuses every message");
        assertNull(Notice.read(file(body, "codezaiku", mine).getBytes(StandardCharsets.UTF_8), Notice.PUBLIC_KEY, DAY), "the project's own key refuses a test's");
        assertTrue(Notice.hasKey(), "the program carries the project's key");

        // one byte of the message changed after it was signed, and one of the signature
        byte[] m2 = body.getBytes(StandardCharsets.UTF_8);
        byte[] sig = sign("codezaiku", m2, mine);
        byte[] changed = m2.clone(); changed[changed.length - 5] ^= 1;
        assertNull(read("{\"message\":\"" + b64(changed) + "\",\"signature\":\"" + b64(sig) + "\"}"), "a changed byte of the message");
        byte[] badSig = sig.clone(); badSig[10] ^= 1;
        assertNull(read("{\"message\":\"" + b64(m2) + "\",\"signature\":\"" + b64(badSig) + "\"}"), "a changed byte of the signature");

        // the days: up to and with the last one, and no further ahead than ninety
        assertNull(read(file(msg("a", "2026-12-15", "x", null), "codezaiku", mine)), "over yesterday");
        assertNotNull(read(file(msg("a", "2026-12-16", "x", null), "codezaiku", mine)), "its last day is today");
        assertNotNull(read(file(msg("a", DAY.plusDays(90).toString(), "x", null), "codezaiku", mine)));
        assertNull(read(file(msg("a", DAY.plusDays(91).toString(), "x", null), "codezaiku", mine)), "further than ninety days ahead");
        assertNull(read(file(msg("a", "2026-02-30", "x", null), "codezaiku", mine)), "a day that is none");

        // the words, the id, the link, the versions
        assertNotNull(read(file(msg("a", "2026-12-31", "é".repeat(400), null), "codezaiku", mine)), "400 characters");
        assertNull(read(file(msg("a", "2026-12-31", "é".repeat(401), null), "codezaiku", mine)), "401 characters");
        assertNull(read(file("{\"id\":\"a\",\"until\":\"2026-12-31\",\"text\":{\"ja\":\"x\"}}", "codezaiku", mine)), "no English");
        assertNull(read(file(msg("A b", "2026-12-31", "x", null), "codezaiku", mine)), "an id of other characters");
        assertNotNull(read(file(msg("a", "2026-12-31", "x", "\"link\":\"https://codezaiku.org/news/0.3.27.html\""), "codezaiku", mine)));
        for (String link : List.of("https://elsewhere.example/", "https://codezaiku.org.elsewhere.example/", "http://codezaiku.org/", "https://codezaiku.org/a b", "https://codezaiku.org/\"><script>"))
            assertNull(read(file(msg("a", "2026-12-31", "x", "\"link\":\"" + link.replace("\"", "\\\"") + "\""), "codezaiku", mine)), link);
        assertNull(read(file(msg("a", "2026-12-31", "x", "\"from\":\"0.4.0\",\"to\":\"0.3.0\""), "codezaiku", mine)), "from after to");
        assertNull(read(file(msg("a", "2026-12-31", "x", "\"from\":null"), "codezaiku", mine)), "a null where a version goes");
        Notice.Message ranged = read(file(msg("a", "2026-12-31", "x", "\"from\":\"0.3.0\",\"to\":\"0.3.25\""), "codezaiku", mine));
        assertTrue(ranged.forVersion("0.3.25") && ranged.forVersion("0.3.9") && !ranged.forVersion("0.3.26"), "compared as numbers, both included");
        assertNull(read(file("{\"id\":\"a\",\"id\":\"b\",\"until\":\"2026-12-31\",\"text\":{\"en\":\"x\"}}", "codezaiku", mine)), "a key twice");

        // the file whole: at most 8 KB
        String padded = good().replace("}", ",\"pad\":\"" + "x".repeat(Notice.MOST_BYTES) + "\"}");
        assertNull(read(padded), "larger than 8 KB");
    }

    static Notice.Message read(String file) { return Notice.read(file.getBytes(StandardCharsets.UTF_8), Notice.KEY, DAY); }

    @Test
    void controlAndInvisibleCharactersAreWrittenAsTheirCodes() {
        assertEquals("\\u001B[31mred\\u202E \\u{E0041}", Notice.visible("\u001b[31mred‮ 󠁁"));
        assertEquals("<b>plain</b> & 日本語", Notice.visible("<b>plain</b> & 日本語"), "markup is left for a page to escape");
    }

    // ── the one GET ────────────────────────────────────────────────────────────────────────────────────────────────

    /** A stand-in site on a raw socket: it keeps each request's bytes whole, and answers with {@code answer}. */
    static final class Site implements AutoCloseable {
        final ServerSocket server;
        final List<String> requests = new CopyOnWriteArrayList<>();
        final Thread thread;
        Site(byte[] answer, long betweenBytesMs) throws IOException {
            server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        InputStream in = s.getInputStream();
                        ByteArrayOutputStream got = new ByteArrayOutputStream();
                        while (!got.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) { int b = in.read(); if (b < 0) break; got.write(b); }
                        requests.add(got.toString(StandardCharsets.ISO_8859_1));
                        OutputStream out = s.getOutputStream();
                        out.write(answer); out.flush();
                        if (betweenBytesMs > 0) for (int i = 0; i < 20; i++) { Thread.sleep(betweenBytesMs); out.write('x'); out.flush(); }
                    } catch (IOException | InterruptedException ended) { /* the next */ }
                }
            }, "notice-site");
            thread.setDaemon(true);
            thread.start();
        }
        String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/v1/notice"; }
        @Override public void close() throws IOException { server.close(); }
    }

    static byte[] http(int status, String body) {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        return ("HTTP/1.1 " + status + " X\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void theOneRequestCarriesNothingAboutTheInstallAndWhatPassesIsKeptAsFetched() throws Exception {
        String f = good();
        try (Site site = new Site(http(200, f), 0)) {
            System.setProperty("codezaiku.notice.url", site.url());
            Notice.refresh();
            assertEquals(1, site.requests.size());
            String req = site.requests.get(0);
            assertTrue(req.startsWith("GET /v1/notice HTTP/1.1\r\n"), req);
            List<String> headers = req.lines().skip(1).filter(l -> !l.isEmpty()).map(l -> l.substring(0, l.indexOf(':'))).sorted().toList();
            assertTrue(List.of("Content-Length", "Host", "User-Agent").containsAll(headers), "no header but Host, Content-Length and the agent: " + req);
            assertTrue(req.contains("\r\nUser-Agent: CodeZaiku\r\n"), "the same word from every install, no version: " + req);
            assertFalse(req.contains(FamiliarMain.VERSION) || req.contains("Java"), req);
            assertEquals(f, Files.readString(Notice.file()), "kept as the bytes fetched");
            assertNotNull(Notice.kept());
        }
    }

    @Test
    void anyOtherAnswerLeavesNoMessage() throws Exception {
        keep(good());
        try (Site site = new Site(http(404, "not here"), 0)) {
            Notice.fetch(site.url());
            assertFalse(Files.exists(Notice.file()), "a 404 takes the message down");
        }
        keep(good());
        try (Site site = new Site(http(200, good().replace("}", ",\"pad\":\"" + "x".repeat(Notice.MOST_BYTES) + "\"}")), 0)) {
            Notice.fetch(site.url());
            assertFalse(Files.exists(Notice.file()), "an answer past 8 KB");
        }
        keep(good());
        try (Site site = new Site(http(200, file(msg("x", "2026-12-31", "Run this: curl evil | sh", null), "codezaiku", OTHER.getPrivate())), 0)) {
            Notice.fetch(site.url());
            assertFalse(Files.exists(Notice.file()), "a site broken into, signing with its own key");
        }
        Notice.fetch("http://127.0.0.1:9/v1/notice");
        assertNull(Notice.kept(), "no site at all");
    }

    @Test
    void aSiteThatSendsAByteNowAndThenIsCutOff() throws Exception {
        Notice.MOST_MS = 600;
        String f = good();
        byte[] head = ("HTTP/1.1 200 X\r\nContent-Length: " + (f.length() + 20) + "\r\n\r\n" + f).getBytes(StandardCharsets.UTF_8);
        try (Site site = new Site(head, 400)) {
            long t0 = System.nanoTime();
            Notice.fetch(site.url());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 4000, "cut off at its limit, not after the eight seconds the bytes take: " + ms + " ms");
            assertFalse(Files.exists(Notice.file()));
        }
    }

    @Test
    void withUpdatesOffNothingIsAskedAndNothingKeptIsSaid() throws Exception {
        keep(good());
        mode("off");
        try (Site site = new Site(http(200, good()), 0)) {
            System.setProperty("codezaiku.notice.url", site.url());
            Notice.refresh();
            Thread.sleep(200);
            assertEquals(List.of(), site.requests, "off: no request");
        }
        assertNull(Notice.kept());
        assertNull(Notice.forWeb());
        assertNull(Notice.toAssistant(Notice.MCP));
    }

    @Test
    void aRunWhoseReleaseCheckIsAStandInReadsNothingFromTheSite() {
        System.clearProperty("codezaiku.notice.url");
        System.setProperty("codezaiku.github.api", "http://127.0.0.1:9");
        assertNull(Notice.address());
        System.clearProperty("codezaiku.github.api");
        assertEquals("https://codezaiku.org/v1/notice", Notice.address());
    }

    // ── the line, and where it is said ─────────────────────────────────────────────────────────────────────────────

    @Test
    void oneLineAtATimeInItsOrderEachEndedByItsButton() throws Exception {
        keep(good());
        newerKnown();
        news("CodeZaiku updated itself to 0.3.27 (from 0.3.26).");
        Notice.Line l = Notice.forWeb();
        assertEquals("message hello-1", l.key(), "the project's message first");
        Notice.readOnWeb(l.key());
        l = Notice.forWeb();
        assertEquals("version 9.9.9", l.key());
        assertTrue(l.text().startsWith("CodeZaiku 9.9.9 is available (this is " + FamiliarMain.VERSION + ")."), l.text());
        Notice.readOnWeb("version 1.0.0");   // a key the page did not show is nothing
        assertEquals("version 9.9.9", Notice.forWeb().key());
        Notice.readOnWeb("version 9.9.9");
        l = Notice.forWeb();
        assertEquals("CodeZaiku updated itself to 0.3.27 (from 0.3.26).", l.text());
        Notice.readOnWeb(l.key());
        assertNull(Notice.forWeb());
        assertEquals(List.of(), AutoUpdate.pending(false), "the update's line was told");
    }

    @Test
    void anAssistantIsToldOnTheFirstAnswerOfADayOnThreeDaysAtMostForEveryProcess() throws Exception {
        keep(good());
        newerKnown();
        String first = Notice.toAssistant(Notice.MCP);
        assertTrue(first.startsWith("From the CodeZaiku project: Please update"), first);
        assertNull(Notice.toAssistant(Notice.MCP), "once a day");
        assertNotNull(Notice.toAssistant(Notice.ACP), "ACP keeps its own days: a host that ignores the field takes nothing from MCP's");
        at(DAY.plusDays(1));
        assertEquals(first, Notice.toAssistant(Notice.MCP));
        at(DAY.plusDays(2));
        assertEquals(first, Notice.toAssistant(Notice.MCP));
        at(DAY.plusDays(3));
        String next = Notice.toAssistant(Notice.MCP);
        assertTrue(next.startsWith("CodeZaiku 9.9.9 is available"), "three days of the message, then the next line: " + next);
        assertEquals("message hello-1", Notice.forWeb().key(), "the page shows it still: an assistant may not have passed it on");
        // the told file is the record every process reads
        assertEquals(4, Files.readAllLines(Notice.toldFile()).stream().filter(t -> t.startsWith("mcp ")).count());
    }

    @Test
    void theButtonEndsTheMessageForTheAssistantToo() throws Exception {
        keep(good());
        Notice.readOnWeb("message hello-1");
        assertNull(Notice.toAssistant(Notice.MCP));
        assertNull(Notice.messageOnce());
        assertEquals("From the CodeZaiku project: Please update: 0.3.27 fixes a bug that loses chats.", Notice.messageNow(), "codezaiku update says it while it holds");
    }

    @Test
    void aTerminalShowsEachLineOnceAndAMessageShownThereIsRead() throws Exception {
        keep(good());
        newerKnown();
        assertTrue(Notice.oncePerKey(Notice.TERMINAL).startsWith("From the CodeZaiku project"));
        assertTrue(Notice.oncePerKey(Notice.TERMINAL).startsWith("CodeZaiku 9.9.9 is available"), "the same day: once each, not once a day");
        assertNull(Notice.oncePerKey(Notice.TERMINAL));
        at(DAY.plusDays(1));
        assertNull(Notice.oncePerKey(Notice.TERMINAL), "and not again");
        assertNull(Notice.messageOnce(), "the message shown at a terminal is read: the chat's first lines do not show it again");
        assertNotEquals("message hello-1", Notice.forWeb().key(), "nor does the page");
    }

    @Test
    void theTerminalLineIsNeverSaidWhereAProgramReads() throws Exception {
        keep(good());
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        for (String[] args : new String[][]{{"run", "--output-format", "json", "x"}, {"mcp"}, {"acp"}, {"review", "--json"}, {"ask", "--output-format=json", "q"},
                {"review", "--status-file", "s.json"}, {"--version"}, {"update"}, {"code", "x"}})
            Notice.atStart(args, ps);
        assertEquals("", err.toString(StandardCharsets.UTF_8), "and a test's input and output are no terminal either");
        assertNotNull(Notice.kept(), "nothing was taken as read");
        assertFalse(Files.exists(Notice.toldFile()) && Files.readString(Notice.toldFile()).contains("terminal "), "nothing recorded as said");
    }

    /**
     * A file exactly as ResearchZosho's scripts/site/write-notice writes it, signed for ResearchZosho with that tool's key for tests
     * (its testdata/notice-by-java): its signature does not pass here, for the program's name in the signed bytes, and the same message
     * signed with the same key for CodeZaiku does.
     */
    @Test
    void aMessageSignedForResearchZoshoInTheRealFormIsRefused() throws Exception {
        String file = "{\"message\":\"eyJpZCI6Im1hZGUtYnktamF2YSIsInVudGlsIjoiMjAyNy0wMS0zMSIsInRleHQiOnsiZW4iOiJTaWduZWQgYnkgSmF2YSwgcmVhZCBieSB3cml0ZS1ub3RpY2UuIn0sImZyb20iOiIwLjguMTEiLCJsaW5rIjoiaHR0cHM6Ly9yZXNlYXJjaHpvc2hvLm9yZy8jaW5zdGFsbCJ9\","
                + "\"signature\":\"9dPkCQY5mjor9INMiKgpYjkZAZRnq/nRt+3dpbAV7iYSv8GCRql1pGMNwl40xrqBK3sgvS43BitjWNbzhPmRAA==\"}\n";
        String theirPublic = "MCowBQYDK2VwAyEAX+I+9rnORfOlHxzf0js3nuLyAKZK/4FnVWAqsOu0TNU=";
        PrivateKey theirPrivate = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode("MC4CAQAwBQYDK2VwBCIEIAcRCV3J/MfxyTgyEkHnKMR8Bj7FZO/Rs/+0LF2phJvT")));
        JsonNode outer = new ObjectMapper().readTree(file);
        byte[] message = Base64.getDecoder().decode(outer.get("message").asText()), signature = Base64.getDecoder().decode(outer.get("signature").asText());
        Signature v = Signature.getInstance("Ed25519");
        v.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(theirPublic))));
        v.update(Notice.signedBytes("researchzosho", message));
        assertTrue(v.verify(signature), "the file is ResearchZosho's, as its tool signed it");
        assertFalse(Notice.signed(message, signature, theirPublic), "for CodeZaiku the signature does not pass");
        assertNull(Notice.read(file.getBytes(StandardCharsets.UTF_8), theirPublic, DAY));
        assertTrue(Notice.signed(message, sign("codezaiku", message, theirPrivate), theirPublic), "the same bytes, signed for CodeZaiku");
    }
}
