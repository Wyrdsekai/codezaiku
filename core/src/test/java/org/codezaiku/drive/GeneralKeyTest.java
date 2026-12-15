package org.codezaiku.drive;

import com.fasterxml.jackson.databind.node.ArrayNode;
import org.codezaiku.Config;
import org.codezaiku.Models;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 13: the one general key ({@code CODEZAIKU_API_KEY}, {@code api.key}) goes only to the host of the model server the settings name
 * ({@code CODEZAIKU_DRIVE}). It went to any address that had no key of its own: a saved model, an overseer, a fallback, a drive given
 * with {@code --drive} or by an MCP caller, each on another host, was sent the person's key as a bearer token (found 2026-12-15). Shown
 * on real requests to a stand-in on this machine's loopback, whose host is {@code 127.0.0.1}; the setting names {@code localhost},
 * another host, where nothing is asked.
 */
class GeneralKeyTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
    }

    @AfterEach void back() {
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static final String GENERAL = "general-key-of-the-test", OWN = "own-key-of-the-test";
    static final String ELSEWHERE = "http://localhost:9";

    /** One chat request and one read of its models, as a job and `model detect` send them; the keys the stand-in was sent by them. */
    static List<String> asked(RecordingModel m) {
        int before = m.keysSent().size();
        ArrayNode messages = RecordingModel.J.createArrayNode();
        messages.addObject().put("role", "user").put("content", "Say hello.");
        new DriveClient(m.url(), "stand-in").chat(messages, RecordingModel.J.createArrayNode(), 16);
        Models.offered(m.url());
        List<String> sent = m.keysSent();
        return sent.subList(before, sent.size());
    }

    @Test void theGeneralKeyGoesOnlyToTheHostOfTheModelServerSetting() throws Exception {
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "Hello."))) {
            Config.set("CODEZAIKU_API_KEY", GENERAL);
            // the setting names another host: this one has no key of its own, and is sent none
            Config.set("CODEZAIKU_DRIVE", ELSEWHERE);
            List<String> elsewhere = asked(m);
            assertTrue(elsewhere.size() >= 2, "the chat and the models were asked: " + elsewhere);
            for (String k : elsewhere) assertEquals("", k, "a host that is not the model server setting's is sent no key: " + elsewhere);
            assertNull(DriveClient.keyFor(m.url() + "/v1/chat/completions"));
            // the positive control: the setting names this host, which is sent the key
            Config.set("CODEZAIKU_DRIVE", m.url());
            List<String> drive = asked(m);
            assertFalse(drive.isEmpty());
            for (String k : drive) assertEquals("Bearer " + GENERAL, k, "the model server setting's host is sent the general key: " + drive);
            // a key kept for a host goes to that host, whatever the setting names
            Config.set("CODEZAIKU_DRIVE", ELSEWHERE);
            Config.set(DriveClient.hostKeySetting("127.0.0.1"), OWN);
            List<String> own = asked(m);
            assertFalse(own.isEmpty());
            for (String k : own) assertEquals("Bearer " + OWN, k, "a host's own key: " + own);
        }
    }

    /** The rule by itself: by host, never by address; the setting's own host alone; no setting, no host. */
    @Test void theRuleByItself() throws Exception {
        Config.set("CODEZAIKU_API_KEY", GENERAL);
        assertNull(DriveClient.keyFor("https://api.example.test/v1"), "no model server is set: no host gets the general key");
        Config.set("CODEZAIKU_DRIVE", "https://api.example.test/api/v1");
        assertEquals(GENERAL, DriveClient.keyFor("https://api.example.test/v1/chat/completions"), "the setting's host, whatever the path");
        assertEquals(GENERAL, DriveClient.keyFor("https://API.example.test:443/v1"), "the host as a host: case and port aside");
        assertNull(DriveClient.keyFor("https://other.example.test/v1"), "another host");
        assertNull(DriveClient.keyFor("https://api.example.test.other.example.test/v1"), "a host that only begins with the setting's");
        assertNull(DriveClient.keyFor("not an address"));
        Config.set(DriveClient.hostKeySetting("other.example.test"), OWN);
        assertEquals(OWN, DriveClient.keyFor("https://other.example.test/v1"), "a key kept for a host");
        assertEquals(GENERAL, DriveClient.keyFor("https://api.example.test/v1"), "and the general key where it went before");
    }
}
