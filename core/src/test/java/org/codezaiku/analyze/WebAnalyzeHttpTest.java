package org.codezaiku.analyze;

import org.codezaiku.chat.ChatConsent;
import org.codezaiku.chat.WebChat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tier-2 live HTTP security and functional tests for {@link WebAnalyze} standalone and mounted inside {@link WebChat}.
 */
class WebAnalyzeHttpTest {

    @Test
    void standaloneExplorerServesStrictCspDataExportsAndBlocksCrossSitePosts(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("webdemo");
        Files.createDirectories(repo.resolve("src/engine"));
        Files.writeString(repo.resolve("src/engine/Core.java"),
                "package demo.engine; public class Core { public String run() { return \"<script>alert(1)</script>\"; } }\n",
                StandardCharsets.UTF_8);

        int rc = AnalyzeCli.run(new String[]{repo.toString(), "--depth", "static", "--yes"},
                new BufferedReader(new StringReader("")),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                false, null);
        assertEquals(0, rc);

        WebAnalyze web = new WebAnalyze(null);
        web.startStandalone("127.0.0.1", 0);
        try {
            String base = "http://127.0.0.1:" + web.port();
            HttpClient http = HttpClient.newHttpClient();

            // 1. HTML page has strict CSP without unsafe-inline scripts
            HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            String csp = page.headers().firstValue("Content-Security-Policy").orElse("");
            assertTrue(csp.contains("script-src 'self'"), "CSP was: " + csp);
            assertTrue(csp.contains("frame-ancestors 'none'"), "CSP must block framing: " + csp);
            assertFalse(csp.contains("script-src 'self' 'unsafe-inline'"), "CSP must not allow unsafe-inline scripts");

            // 2. External JS script served cleanly
            HttpResponse<String> js = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/explorer.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, js.statusCode());
            assertTrue(js.body().contains("renderMapTab"));

            // 3. Data endpoint returns workspace, snapshot JSON, and Repo->Module cluster metadata
            HttpResponse<String> data = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/data?project=" + repo)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, data.statusCode());
            assertTrue(data.body().contains("\"empty\":false"));
            assertTrue(data.body().contains("webdemo"));
            assertTrue(data.body().contains("\"clusters\""));

            // 3a. Lazy on-demand component detail endpoint returns full component payload and validates input
            HttpResponse<String> compOk = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?project=" + repo + "&component=engine")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, compOk.statusCode());
            assertTrue(compOk.body().contains("\"id\":\"engine\""));
            assertTrue(compOk.body().contains("\"findings\""));
            assertTrue(compOk.body().contains("\"answers\""));
            HttpResponse<String> compBad = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?project=" + repo)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, compBad.statusCode());
            HttpResponse<String> compMissing = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?project=" + repo + "&component=nope")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, compMissing.statusCode());

            // 3b. Products topology endpoint returns detected products cleanly
            HttpResponse<String> prods = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/products")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, prods.statusCode());
            assertTrue(prods.body().contains("\"products\""));
            assertTrue(prods.body().contains("webdemo"));

            // 4. Offline HTML export works and has strict zero-JS CSP + nosniff
            HttpResponse<String> exp = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/export?format=html&project=" + repo)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, exp.statusCode());
            assertTrue(exp.body().contains("default-src 'none'"));
            assertEquals("nosniff", exp.headers().firstValue("X-Content-Type-Options").orElse(""));
            assertTrue(exp.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));

            // 5. Same-origin POST /analyze/ask works; cross-site POST is blocked 403 by OwnPage CSRF!
            HttpResponse<String> okAsk = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/ask"))
                    .header("Content-Type", "application/json")
                    .header("Sec-Fetch-Site", "same-origin")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"parts\",\"project\":\"" + repo.toString().replace("\\", "\\\\") + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okAsk.statusCode());
            assertTrue(okAsk.body().contains("engine"));

            HttpResponse<String> csrfBlocked = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/ask"))
                    .header("Content-Type", "application/json")
                    .header("Sec-Fetch-Site", "cross-site")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"parts\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, csrfBlocked.statusCode());
        } finally {
            web.stop();
        }

        // 6. Standalone server refuses non-loopback bind (no unauthenticated network exposure)
        WebAnalyze netRefused = new WebAnalyze(null);
        boolean threw = false;
        try {
            netRefused.startStandalone("0.0.0.0", 0);
        } catch (IllegalArgumentException expected) {
            threw = true;
        } finally {
            netRefused.stop();
        }
        assertTrue(threw, "Standalone analyze serve must refuse non-loopback bind");
    }

    @Test
    void webChatMountedAnalyzeRoutesEnforceTokenAuthAndProjectScoping(@TempDir Path dir) throws Exception {
        Path repoAllowed = dir.resolve("proj-allowed");
        Path repoPrivate = dir.resolve("proj-private");
        Files.createDirectories(repoAllowed.resolve("src/a"));
        Files.createDirectories(repoPrivate.resolve("src/b"));
        Files.writeString(repoAllowed.resolve("src/a/A.java"), "package a; class A {}\n", StandardCharsets.UTF_8);
        Files.writeString(repoPrivate.resolve("src/b/B.java"), "package b; class B {}\n", StandardCharsets.UTF_8);

        // Save analyses for BOTH repos, but register ONLY repoAllowed in WebChat
        for (Path r : List.of(repoAllowed, repoPrivate)) {
            int rc = AnalyzeCli.run(new String[]{r.toString(), "--depth", "static", "--yes"},
                    new BufferedReader(new StringReader("")),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    false, null);
            assertEquals(0, rc);
        }

        WebChat wc = new WebChat(List.of(repoAllowed), "http://127.0.0.1:9", "local-model", null, ChatConsent.Mode.ASK, 5, null)
                .token("secret-test-token-12345");
        wc.start("127.0.0.1", 0);
        try {
            String base = "http://127.0.0.1:" + wc.port();
            HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

            // Unauthenticated API request -> 401
            HttpResponse<String> unauthApi = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/workspaces")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthApi.statusCode());

            // Unauthenticated page -> 303 redirect to /login
            HttpResponse<String> unauthPage = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(303, unauthPage.statusCode());

            // Authenticated request returns ONLY registered repoAllowed, never unrelated repoPrivate
            HttpResponse<String> authApi = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/workspaces"))
                    .header("Cookie", "cz=secret-test-token-12345")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authApi.statusCode());
            assertTrue(authApi.body().contains("\"chatEnabled\":true"));
            assertTrue(authApi.body().contains("proj-allowed"));
            assertFalse(authApi.body().contains("proj-private"), "Mounted WebChat must not expose unregistered workspaces");

            // /analyze/products enforces auth and strictly scopes to allowed projects
            HttpResponse<String> unauthProds = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/products")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthProds.statusCode());
            HttpResponse<String> authProds = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/products"))
                    .header("Cookie", "cz=secret-test-token-12345")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authProds.statusCode());
            assertTrue(authProds.body().contains("proj-allowed"));
            assertFalse(authProds.body().contains("proj-private"), "Mounted /analyze/products must not expose unregistered repos");

            // /analyze/component enforces auth and strictly scopes to allowed projects
            HttpResponse<String> unauthComp = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?component=a")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthComp.statusCode());
            HttpResponse<String> authCompOk = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?project=" + repoAllowed + "&component=a"))
                    .header("Cookie", "cz=secret-test-token-12345")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, authCompOk.statusCode());
            assertTrue(authCompOk.body().contains("\"id\":\"a\""));
            HttpResponse<String> authCompPrivate = http.send(HttpRequest.newBuilder(URI.create(base + "/analyze/component?project=" + repoPrivate + "&component=b"))
                    .header("Cookie", "cz=secret-test-token-12345")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, authCompPrivate.statusCode(), "Mounted /analyze/component must refuse unregistered private workspace");
        } finally {
            wc.stop();
        }
    }
}
