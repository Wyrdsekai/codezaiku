package org.codezaiku.subagent;

import org.codezaiku.Config;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.loop.CodeMode;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 tests verifying the upgraded {@code ui-designer} skill, bundled {@code ui-critic}
 * multimodal vision subagent routing, and {@link CodeMode} UI-skill classification.
 */
class UiDesignerVisionTest {

    @AfterEach
    void cleanup() throws Exception {
        Config.unset("CODEZAIKU_VISION_DRIVE");
        Config.unset("CODEZAIKU_VISION_MODEL");
        for (String name : List.of("vlocal", "vhosted")) {
            try { SavedModels.remove(name); } catch (Exception ignored) { }
        }
        Config.unset("CODEZAIKU_KEY_OPENROUTER_AI");
        Config.invalidate();
    }

    @Test
    void bundledUiDesignerAndUiCriticSkillsEncodeDarkModeAndRubric(@TempDir Path root) {
        Skill designer = SkillRegistry.find(root, "ui-designer").orElseThrow();
        assertEquals("worker", designer.defaultMode());
        assertTrue(designer.body().contains("DESIGN.md"));
        assertTrue(designer.body().contains("[data-theme=\"dark\"]"));
        assertTrue(designer.body().contains("data-theme-toggle"));
        assertTrue(designer.body().contains("ui_inspect"));
        assertTrue(designer.body().contains("ui-critic"));

        Skill critic = SkillRegistry.find(root, "ui-critic").orElseThrow();
        assertEquals("explore", critic.defaultMode());
        assertEquals("vision", critic.modelHint());
        assertTrue(critic.body().contains("Check 0"));
        assertTrue(critic.body().contains("disposition: recapture"));
        assertTrue(critic.body().contains("desktop-dark"));
        assertTrue(critic.body().contains("read_image"));
    }

    @Test
    void uiCriticAutoRoutesToSeeingModelAndRespectsPrivateProjects(@TempDir Path root) throws Exception {
        SavedModels.put("vlocal", "http://127.0.0.1:8212", "qwen3.8-27b", null, null, null, null);
        SavedModels.putSees("vlocal", true);
        SavedModels.put("vhosted", "openrouter", "anthropic/claude-sonnet-4-6", "3/15", null, null, null);
        SavedModels.putSees("vhosted", true);
        Config.set("CODEZAIKU_KEY_OPENROUTER_AI", "test-placeholder-token");
        Config.set("CODEZAIKU_VISION_DRIVE", "https://openrouter.ai/api/v1");
        Config.set("CODEZAIKU_VISION_MODEL", "anthropic/claude-sonnet-4-6");

        AtomicReference<SubagentRunner.ExecutionContext> seen = new AtomicReference<>();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            seen.set(ctx);
            return new SubagentRunner.LoopOutcome(true, 2, "disposition: pass", 0.0);
        });

        SubagentRunner.Result r = runner.run(new SubagentRunner.Request(
                root, "Audit the rendered screenshots in .codezaiku/ui-audit/",
                null, "ui-critic", "UI visual critique", null, 8,
                "http://127.0.0.1:8200", "plain-coder-7b", null, true));
        assertTrue(r.ok());
        assertEquals(SubagentMode.EXPLORE, r.mode());
        assertEquals("anthropic/claude-sonnet-4-6", seen.get().model());

        // Mark project private: ui-critic must switch automatically to the local vision model!
        Path priv = root.resolve(".codezaiku/private");
        Files.createDirectories(priv.getParent());
        Files.writeString(priv, "private\n");

        SubagentRunner.Result rPriv = runner.run(new SubagentRunner.Request(
                root, "Audit private project screenshots",
                null, "ui-critic", "Private UI visual critique", null, 8,
                "http://127.0.0.1:8200", "plain-coder-7b", null, true));
        assertTrue(rPriv.ok());
        assertEquals("qwen3.8-27b", seen.get().model());
        assertEquals("http://127.0.0.1:8212", seen.get().driveUrl());
    }

    @Test
    void uiCriticDegradesGracefullyWhenNoVisionModelConfigured(@TempDir Path root) throws Exception {
        Config.set("CODEZAIKU_MODEL", "plain-coder-7b");
        SavedModels.putSees("default", false);

        AtomicReference<SubagentRunner.ExecutionContext> seen = new AtomicReference<>();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            seen.set(ctx);
            return new SubagentRunner.LoopOutcome(true, 1, "disposition: revise", 0.0);
        });

        SubagentRunner.Result r = runner.run(new SubagentRunner.Request(
                root, "Review screenshots", null, "ui-critic", "critic", null, 6,
                "http://127.0.0.1:8200", "plain-coder-7b", null, true));
        assertTrue(r.ok());
        assertEquals("plain-coder-7b", seen.get().model());
        assertTrue(seen.get().fullTask().contains("No dedicated vision-capable model was found"));
    }

    @Test
    void codeModeDoesNotFlipUiDesignPromptsToRepairOnErrorStates(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("App.tsx"), "export function App() { return <main>hello world app</main>; }\n");

        CodeMode uiDesign = CodeMode.resolve(root,
                "Redesign the admin UI with light/dark mode, styled loading/empty/error states, and error banners.",
                null, "ui-designer");
        assertEquals(CodeMode.MAINTAIN, uiDesign);

        CodeMode criticWithError = CodeMode.resolve(root,
                "Inspect screenshots and evaluate [P0] SyntaxError: Unexpected token 'export' and 500 crash.",
                null, "ui-critic");
        assertEquals(CodeMode.MAINTAIN, criticWithError);

        CodeMode verifierWithError = CodeMode.resolve(root,
                "Verify cold-start boot does not fail with connection error or exception.",
                null, "verifier");
        assertEquals(CodeMode.MAINTAIN, verifierWithError);

        CodeMode realBug = CodeMode.resolve(root,
                "Fix the login 500 crash when submitting blank email",
                null, null);
        assertEquals(CodeMode.REPAIR, realBug);
    }
}
