package org.codezaiku.chat;

import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The one line for the person at the top of every page of the web app, the chat page too, with its button: only for the one who keeps
 * the app (a viewer can act on none of it), and the button only from the app's own page. The line here is a newer version this install
 * does not take by itself (check), known from the day's ask; the home is the test's own and nothing is asked of anyone.
 */
class WebNoticeTest {
    static final HttpClient H = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    @TempDir Path tmp;
    final String realHome = System.getProperty("user.home");

    @BeforeEach void checkModeWithANewerReleaseKnown() throws Exception {
        System.setProperty("user.home", tmp.toString());
        Path cz = Files.createDirectories(tmp.resolve(".codezaiku"));
        Files.writeString(cz.resolve("config"), "update = check\n");
        Path latest = cz.resolve("codezaiku-latest.txt");
        Files.writeString(latest, "9.9.9");
        Files.setLastModifiedTime(latest, FileTime.from(Instant.now()));   // the day's ask was made: nothing is asked now
        Config.invalidate();
    }

    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); }

    static HttpResponse<String> get(int port, String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (cookie != null) b.header("Cookie", "cz=" + cookie);
        return H.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void everyPageOfTheOwnerCarriesTheLineUntilTheButtonIsPressed() throws Exception {
        Path a = Files.createDirectories(tmp.resolve("alpha"));
        WebChat web = new WebChat(List.of(a), "http://127.0.0.1:9", "local-model", null, ChatConsent.Mode.ASK, 5, null);
        web.start("127.0.0.1", 0);
        int port = web.port();
        String own = "http://127.0.0.1:" + port;
        try {
            for (String page : List.of("/", "/chat?project=alpha", "/people", "/logout")) {
                String body = get(port, page, null).body();
                assertTrue(body.contains("<div id=\"notice\" role=\"status\"><span>CodeZaiku 9.9.9 is available (this is "), page + ": " + body);
                assertTrue(body.contains("<button>I have read this</button>"), page);
                assertTrue(body.indexOf("id=\"notice\"") < Math.max(body.indexOf("<nav"), body.indexOf("<main")), "above the menu and the page: " + page);
            }
            // the button from another site is refused, and nothing is read
            assertEquals(403, OwnPageTest.post(port, "/notice/read", "key=version+9.9.9&back=%2Fpeople", "Origin", "https://elsewhere.example").statusCode());
            assertTrue(get(port, "/", null).body().contains("id=\"notice\""));
            // from the app's own page: read, and the page it was pressed on comes back
            HttpResponse<String> pressed = OwnPageTest.post(port, "/notice/read", "key=version+9.9.9&back=%2Fchat%3Fproject%3Dalpha", "Origin", own);
            assertEquals(303, pressed.statusCode());
            assertEquals("/chat?project=alpha", pressed.headers().firstValue("Location").orElse(""));
            for (String page : List.of("/", "/chat?project=alpha", "/people")) assertFalse(get(port, page, null).body().contains("id=\"notice\""), page);
        } finally { WebChats.end(web); }
    }

    @Test
    void theButtonLeadsBackOnlyToAPageOfTheApp() {
        assertEquals("/chat?project=alpha", WebChat.back("/chat?project=alpha"));
        for (String elsewhere : List.of("//elsewhere.example/", "/\\elsewhere.example", "https://elsewhere.example/", "javascript:alert(1)", "/a b", ""))
            assertEquals("/", WebChat.back(elsewhere), elsewhere);
        assertEquals("/", WebChat.back(null));
    }

    @Test
    void aLinkInTheLineLeadsOnlyToTheProjectsSiteAndMarkupStaysText() {
        assertEquals("From the CodeZaiku project: &lt;b&gt;see&lt;/b&gt; <a href=\"https://codezaiku.org/news.html\" rel=\"noopener noreferrer\" target=\"_blank\">https://codezaiku.org/news.html</a>",
                WebChat.linked("From the CodeZaiku project: <b>see</b> https://codezaiku.org/news.html"));
        assertEquals("see https://elsewhere.example/", WebChat.linked("see https://elsewhere.example/"));
        assertEquals("<code>codezaiku update now</code> installs it", WebChat.linked("`codezaiku update now` installs it"));
    }

    @Test
    void aViewerSeesNoLineAndCannotPressTheButton() throws Exception {
        Path a = Files.createDirectories(tmp.resolve("alpha"));
        WebChat web = new WebChat(List.of(a), "http://127.0.0.1:9", "local-model", null, ChatConsent.Mode.ASK, 5, null).token("open-sesame");
        web.accounts(tmp.resolve("web"));
        web.accounts().put("ana", "a-long-password", WebAccounts.VIEWER);
        String viewer = web.accounts().session(new WebAccounts.Person("ana", WebAccounts.VIEWER), 1);
        web.start("127.0.0.1", 0);
        int port = web.port();
        try {
            assertTrue(get(port, "/", "open-sesame").body().contains("id=\"notice\""), "the owner's page");
            for (String page : List.of("/", "/chat?project=alpha")) {
                String body = get(port, page, viewer).body();
                assertTrue(body.contains("<main"), page + ": " + body);
                assertFalse(body.contains("id=\"notice\""), "a viewer's page: " + page);
            }
            HttpRequest press = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/notice/read")).header("Cookie", "cz=" + viewer)
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("key=version+9.9.9")).build();
            assertEquals(403, H.send(press, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertTrue(get(port, "/", "open-sesame").body().contains("id=\"notice\""), "still the owner's to read");
            assertFalse(get(port, "/login", null).body().contains("id=\"notice\""), "before anyone signs in, nobody's line");
        } finally { WebChats.end(web); }
    }
}
