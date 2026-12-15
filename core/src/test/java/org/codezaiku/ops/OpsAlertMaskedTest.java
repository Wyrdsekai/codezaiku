package org.codezaiku.ops;

import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 13: an ops alert leaves the machine for the alert webhook ({@code CODEZAIKU_OPS_ALERT_WEBHOOK}) masked, as the audit line is.
 * The audit masked its own copy of the detail, and the alert then posted the detail as it came, and the event too (found 2026-12-15).
 * The webhook here is a stand-in on this machine's loopback.
 */
class OpsAlertMaskedTest {

    @TempDir Path tmp;
    String realHome;
    HttpServer hook;
    final LinkedBlockingQueue<String> posted = new LinkedBlockingQueue<>();

    @BeforeEach void standIn() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        hook = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hook.createContext("/", ex -> {
            posted.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        hook.start();
        Config.set("CODEZAIKU_OPS_ALERT_WEBHOOK", "http://127.0.0.1:" + hook.getAddress().getPort() + "/alert");
        Config.set("CODEZAIKU_OPS_AUDIT", tmp.resolve("audit.jsonl").toString());
    }

    @AfterEach void back() {
        hook.stop(0);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static final String MADE_UP_WORD = "opensesame-of-the-test";   // a made-up word that stands where a password would: what the masking must hide

    @Test void whatLeavesForTheWebhookIsMaskedAsTheAuditLineIs() throws Exception {
        OpsAuthority a = OpsAuthority.fromEnv();
        a.alert("rollback after redis-cli -a " + MADE_UP_WORD, "the fix `redis-cli -a " + MADE_UP_WORD + " CONFIG SET maxmemory 2gb` for cache failed verify and was rolled back");
        String body = posted.poll(10, TimeUnit.SECONDS);
        assertNotNull(body, "the alert was posted");
        assertFalse(body.contains(MADE_UP_WORD), "the webhook is sent no secret: " + body);
        assertTrue(body.contains("redis-cli -a ") && body.contains("CONFIG SET maxmemory 2gb"), "and the rest as it was: " + body);
        String audit = Files.readString(tmp.resolve("audit.jsonl"));
        assertFalse(audit.contains(MADE_UP_WORD), "nor the audit line, its event included: " + audit);
    }
}
