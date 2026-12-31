package org.codezaiku.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.tools.VisionAttachments;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 unit tests for multimodal vision model resolution ({@link SavedModels#seeing}),
 * {@link DriveClient#PICTURE_CHARS} request-size accounting, and {@link VisionAttachments}.
 */
class VisionModelsTest {

    private static final ObjectMapper J = new ObjectMapper();

    @AfterEach
    void cleanup() throws Exception {
        VisionAttachments.clear();
        Config.unset("CODEZAIKU_VISION_DRIVE");
        Config.unset("CODEZAIKU_VISION_MODEL");
        for (String name : List.of("vlocal", "vhosted", "textonly", "vision")) {
            try { SavedModels.remove(name); } catch (Exception ignored) { }
        }
        Config.unset("CODEZAIKU_KEY_OPENROUTER_AI");
        Config.invalidate();
    }

    @Test
    void savedModelsSeesFlagAndResolutionPrecedence() throws Exception {
        SavedModels.put("textonly", "http://127.0.0.1:8201", "plain-coder-7b", null, null, null, null);
        SavedModels.putSees("textonly", false);
        SavedModels.put("vlocal", "http://127.0.0.1:8212", "qwen3.8-27b", null, null, null, null);
        SavedModels.putSees("vlocal", true);
        SavedModels.put("vhosted", "openrouter", "openai/gpt-5", "1/2", null, null, null);
        SavedModels.putSees("vhosted", true);
        Config.set("CODEZAIKU_KEY_OPENROUTER_AI", "test-placeholder-token");

        SavedModels.Entry entry = SavedModels.get("vlocal");
        assertNotNull(entry);
        assertEquals(Boolean.TRUE, entry.sees());
        assertTrue(entry.line().contains(", vision"));

        SavedModels.Entry textEntry = SavedModels.get("textonly");
        assertNotNull(textEntry);
        assertEquals(Boolean.FALSE, textEntry.sees());
        assertTrue(textEntry.line().contains(", text-only"));

        // Explicit CODEZAIKU_VISION_DRIVE takes precedence on non-private projects
        Config.set("CODEZAIKU_VISION_DRIVE", "http://127.0.0.1:8299");
        Config.set("CODEZAIKU_VISION_MODEL", "gemma-4-e4b");
        SavedModels.Entry explicit = SavedModels.seeing(false);
        assertNotNull(explicit);
        assertEquals("http://127.0.0.1:8299", explicit.drive());
        assertEquals("gemma-4-e4b", explicit.model());

        // Hosted vision drive is skipped when localOnly=true (private project)
        Config.set("CODEZAIKU_VISION_DRIVE", "https://openrouter.ai/api/v1");
        Config.set("CODEZAIKU_VISION_MODEL", "anthropic/claude-sonnet");
        SavedModels.Entry localOnly = SavedModels.seeing(true);
        assertNotNull(localOnly);
        assertEquals("vlocal", localOnly.name());
        assertFalse(localOnly.hosted());

        // Clearing vision settings falls back cleanly to saved models marked --vision on
        Config.unset("CODEZAIKU_VISION_DRIVE");
        Config.unset("CODEZAIKU_VISION_MODEL");
        SavedModels.Entry saved = SavedModels.seeing(true);
        assertNotNull(saved);
        assertEquals("vlocal", saved.name());
    }

    @Test
    void likelyMultimodalFamiliesRecognized() {
        assertTrue(SavedModels.likelyMultimodalModel("qwen3.8-27b"));
        assertTrue(SavedModels.likelyMultimodalModel("gemma-4-e4b"));
        assertTrue(SavedModels.likelyMultimodalModel("moonshotai/kimi-k3.1-pro"));
        assertTrue(SavedModels.likelyMultimodalModel("anthropic/claude-sonnet-4-6"));
        assertFalse(SavedModels.likelyMultimodalModel("codellama-7b"));
        assertFalse(SavedModels.likelyMultimodalModel("deepseek-coder-6.7b"));
    }

    @Test
    void pictureCharsPreventsBase64TimeoutInflation() {
        byte[] hugePng = new byte[120_000];
        for (int i = 0; i < hugePng.length; i++) hugePng[i] = (byte) (i % 251);

        ArrayNode messages = J.createArrayNode();
        ObjectNode user = messages.addObject().put("role", "user");
        ArrayNode parts = user.putArray("content");
        parts.addObject().put("type", "text").put("text", "Inspect this screenshot");
        parts.add(DriveClient.imageUrlPart(J, "image/png", hugePng));

        assertTrue(DriveClient.carriesPicture(messages));
        int rawChars = messages.toString().length();
        int counted = DriveClient.messagesChars(messages);
        assertTrue(rawChars > 150_000, "raw JSON should contain full base64 payload");
        assertTrue(counted < 8_000, "counted chars should use PICTURE_CHARS (~4500), got " + counted);
        assertTrue(counted >= DriveClient.PICTURE_CHARS);
    }

    @Test
    void visionAttachmentsRespectsCapMimeAndDrain() {
        byte[] sample = "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
        assertFalse(VisionAttachments.attach("bad", "application/pdf", sample));
        assertFalse(VisionAttachments.attach("empty", "image/png", new byte[0]));
        for (int i = 1; i <= VisionAttachments.MAX_PER_TURN; i++) {
            assertTrue(VisionAttachments.attach("shot-" + i, "image/png", sample));
        }
        assertFalse(VisionAttachments.attach("overflow", "image/png", sample));

        List<VisionAttachments.Attachment> drained = VisionAttachments.drain();
        assertEquals(VisionAttachments.MAX_PER_TURN, drained.size());
        assertEquals("shot-1", drained.get(0).label());
        assertTrue(VisionAttachments.drain().isEmpty());
    }

    @Test
    void privateProjectReturnsNullWhenOnlyHostedVisionExists() throws Exception {
        SavedModels.put("vhosted", "openrouter", "openai/gpt-5", "1/2", null, null, null);
        SavedModels.putSees("vhosted", true);
        Config.set("CODEZAIKU_KEY_OPENROUTER_AI", "test-placeholder-token");
        Config.set("CODEZAIKU_MODEL", "plain-local-7b");
        SavedModels.putSees("default", false);

        assertNotNull(SavedModels.seeing(false));
        assertNull(SavedModels.seeing(true));
    }
}
