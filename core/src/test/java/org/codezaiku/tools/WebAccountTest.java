package org.codezaiku.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2b, item 8: the web account is taken where each request leaves: each backend a search is tried on, the resolve call, the scholar
 * search's two services, each host a page's redirects reach. Against stand-in servers on loopback: nothing here touches the web.
 */
class WebAccountTest {
    static final ObjectMapper M = new ObjectMapper();
    HttpServer server;
    String base, local, realHome;
    boolean loopbackWas;
    final Map<String, String> savedGoogle = new HashMap<>(), savedScholar = new HashMap<>();
    final AtomicInteger serperCalls = new AtomicInteger();

    static void invalidate() throws Exception { Method m = Config.class.getDeclaredMethod("invalidate"); m.setAccessible(true); m.invoke(null); }
    static void tallyAt(Path p) throws Exception { Field f = SearchTally.class.getDeclaredField("override"); f.setAccessible(true); f.set(null, p); }

    @BeforeEach void stub(@TempDir Path tmp) throws Exception {
        realHome = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); invalidate();
        loopbackWas = Fetch.allowLoopback; Fetch.allowLoopback = true; Fetch.ownHostsForTests = List.of(); tallyAt(tmp.resolve("tally.json"));
        savedGoogle.putAll(WebSearchTool.GOOGLE); savedScholar.putAll(ScholarSearch.BASE);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        base = "http://127.0.0.1:" + port;
        local = "http://localhost:" + port;
        // the first search: Google through Serper, two of whose links are redirects the resolve call turns into addresses; the second:
        // Serper fails, and the query is tried on the next backend that is set, SearXNG
        server.createContext("/serper/search", x -> {
            if (serperCalls.incrementAndGet() > 1) { send(x, 500, "{}"); return; }
            send(x, 200, "{\"organic\":[{\"position\":1,\"title\":\"One\",\"link\":\"https://one.example/a\",\"snippet\":\"s\"},"
                    + "{\"position\":2,\"title\":\"Two\",\"link\":\"https://www.google.com/goto?url=CAEStwo\",\"displayedLink\":\"https://two.example\",\"snippet\":\"s\"}],\"credits\":1}");
        });
        server.createContext("/serper/resolve", x -> send(x, 200, "{\"links\":[\"https://two.example/b\"],\"credits\":0}"));
        server.createContext("/searx/search", x -> send(x, 200, "{\"results\":[{\"url\":\"https://three.example/c\",\"title\":\"Three\",\"content\":\"text\"}]}"));
        server.createContext("/crossref/works", x -> send(x, 200, "{\"message\":{\"items\":[]}}"));
        server.createContext("/openalex/works", x -> send(x, 200, "{\"results\":[]}"));
        server.createContext("/moved", x -> { x.getResponseHeaders().add("Location", local + "/page"); x.sendResponseHeaders(302, -1); x.close(); });
        server.createContext("/page", x -> { x.getResponseHeaders().add("Content-Type", "text/html");
            byte[] b = "<html><body><p>The page's own words.</p></body></html>".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length); try (OutputStream o = x.getResponseBody()) { o.write(b); } });
        server.start();
        WebSearchTool.GOOGLE.put("serper", base + "/serper/search");
        WebSearchTool.GOOGLE.put("serper_resolve", base + "/serper/resolve");
        ScholarSearch.BASE.put("crossref", base + "/crossref");
        ScholarSearch.BASE.put("openalex", base + "/openalex");
        Config.set(WebSearchTool.SERPER_KEY, "serper-test-key");
        Config.set("CODEZAIKU_SEARXNG", base + "/searx");
        WebLedger.reset();
    }

    @AfterEach void restore() throws Exception {
        server.stop(0); WebSearchTool.GOOGLE.putAll(savedGoogle); ScholarSearch.BASE.putAll(savedScholar); Fetch.allowLoopback = loopbackWas;
        Fetch.ownHostsForTests = null; tallyAt(null); WebLedger.reset(); System.setProperty("user.home", realHome); invalidate();
    }

    static void send(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, b.length);
        try (OutputStream os = x.getResponseBody()) { os.write(b); }
    }

    @Test void everyRequestIsCountedWhereItLeaves() throws Exception {
        new WebSearchTool().execute(M.createObjectNode().put("query", "first question"));
        new WebSearchTool().execute(M.createObjectNode().put("query", "second question"));
        new ScholarSearchTool().execute(M.createObjectNode().put("query", "a scholarly question"));
        new WebFetchTool().execute(M.createObjectNode().put("url", base + "/moved"));
        WebLedger.Asked a = WebLedger.asked();
        assertEquals(List.of("first question", "second question", "a scholarly question"), a.queries(), "the searches as asked");
        assertEquals(List.of(base + "/moved"), a.addresses(), "the page as asked");
        List<WebLedger.Sent> sent = a.sent();
        assertEquals(List.of(
                new WebLedger.Sent("127.0.0.1", "first question", false),
                new WebLedger.Sent("127.0.0.1", "the addresses behind 1 result link: https://www.google.com/goto?url=CAEStwo", true),
                new WebLedger.Sent("127.0.0.1", "second question", false),
                new WebLedger.Sent("127.0.0.1", "second question", false)), sent.subList(0, 4),
                "Serper and its resolve call; then Serper again and SearXNG, each backend the query was tried on: " + sent);
        Set<String> scholar = new HashSet<>();
        for (WebLedger.Sent s : sent.subList(4, 6)) scholar.add(s.what().replaceFirst("\\?.*", ""));
        assertEquals(Set.of(base + "/crossref/works", base + "/openalex/works"), scholar, "the scholar search's two services: " + sent);
        assertTrue(sent.get(4).what().contains("query=a+scholarly+question") || sent.get(5).what().contains("query=a+scholarly+question"), sent.toString());
        assertEquals(List.of(new WebLedger.Sent("127.0.0.1", base + "/moved", true), new WebLedger.Sent("localhost", local + "/page", true)), sent.subList(6, 8),
                "each host the redirect reached: " + sent);
        assertEquals(8, sent.size(), sent.toString());
    }
}
