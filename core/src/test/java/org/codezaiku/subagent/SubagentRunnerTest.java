package org.codezaiku.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatConsent;
import org.codezaiku.chat.ChatPreview;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.run.RunVerb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubagentRunnerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void runsExploreAndSpecialistSkillAndInjectsPromptBlock(@TempDir Path project) {
        AtomicReference<SubagentRunner.ExecutionContext> captured = new AtomicReference<>();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            captured.set(ctx);
            return new SubagentRunner.LoopOutcome(true, 3, "Built accessible design tokens and onboarding form.", 0.04);
        });

        SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                project, "Polish the admin dashboard UI", null, "ui-designer",
                "ui-polish", null, 15, "http://127.0.0.1:8212", "qwen3.8-27b", null, true));

        assertTrue(res.ok());
        assertEquals(SubagentMode.WORKER, res.mode()); // inherited from ui-designer defaultMode
        assertEquals("ui-designer", res.skill());
        assertEquals(3, res.turns());
        assertNotNull(captured.get());
        assertTrue(captured.get().fullTask().contains("Visual Design System"));
        assertTrue(captured.get().fullTask().contains("Zero dead buttons"));
        assertEquals(1, runner.listRecords().size());
        assertEquals("done", runner.listRecords().get(0).status());
    }

    @Test
    void enforcesMaxDepthOnePreventsRecursiveSubagents(@TempDir Path project) {
        AtomicReference<SubagentRunner.Result> nested = new AtomicReference<>();
        SubagentRunner[] holder = new SubagentRunner[1];
        holder[0] = new SubagentRunner(ctx -> {
            assertTrue(SubagentRunner.inSubagent());
            nested.set(holder[0].run(new SubagentRunner.Request(
                    project, "Nested call", SubagentMode.EXPLORE, null, "nested",
                    null, 5, "http://127.0.0.1:8212", "qwen3.8-27b", null, true)));
            return new SubagentRunner.LoopOutcome(true, 1, "outer finished", 0.0);
        });

        SubagentRunner.Result outer = holder[0].run(new SubagentRunner.Request(
                project, "Outer explore", SubagentMode.EXPLORE, null, "outer",
                null, 5, "http://127.0.0.1:8212", "qwen3.8-27b", null, true));

        assertTrue(outer.ok());
        assertFalse(SubagentRunner.inSubagent());
        assertNotNull(nested.get());
        assertFalse(nested.get().ok());
        assertTrue(nested.get().error().contains("depth limit"));
    }

    @Test
    void blocksPrivateProjectDelegationToHostedModel(@TempDir Path project) throws Exception {
        Files.createDirectories(project.resolve(".codezaiku"));
        Files.writeString(project.resolve(".codezaiku/private"), "true\n");
        AtomicBoolean ran = new AtomicBoolean(false);
        SubagentRunner runner = new SubagentRunner(ctx -> {
            ran.set(true);
            return new SubagentRunner.LoopOutcome(true, 1, "should not run", 0.0);
        });

        SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                project, "Inspect code", SubagentMode.EXPLORE, null, "priv",
                null, 5, "https://openrouter.ai/api", "moonshotai/kimi-k3.1-pro", null, true));

        assertFalse(res.ok());
        assertFalse(ran.get());
        assertTrue(res.error().contains("private"));
    }

    @Test
    void respectsStoppedSessionCeiling(@TempDir Path project) {
        Ceiling ceiling = new Ceiling(0.01);
        try {
            ceiling.open(new double[]{100.0, 100.0}, 50_000, 10_000, 1024);
        } catch (Ceiling.Reached ignored) { }
        assertTrue(ceiling.stopped());

        SubagentRunner runner = new SubagentRunner(ctx -> new SubagentRunner.LoopOutcome(true, 1, "no", 0.0));
        SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                project, "Do work", SubagentMode.EXPLORE, null, "capped",
                null, 5, "http://127.0.0.1:8212", "qwen3.8-27b", ceiling, true));

        assertFalse(res.ok());
        assertTrue(res.error().toLowerCase().contains("budget"));
    }

    @Test
    void rejectsUnknownSkillWithAvailableList(@TempDir Path project) {
        SubagentRunner runner = new SubagentRunner(ctx -> new SubagentRunner.LoopOutcome(true, 1, "no", 0.0));
        SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                project, "Audit", SubagentMode.EXPLORE, "nonexistent-skill", "bad",
                null, 5, "http://127.0.0.1:8212", "qwen3.8-27b", null, true));

        assertFalse(res.ok());
        assertTrue(res.error().contains("Unknown skill"));
        assertTrue(res.error().contains("ui-designer"));
    }

    @Test
    void subagentToolSupportsParallelBatchAndEnforcesReadOnlyMode(@TempDir Path project) {
        AtomicInteger calls = new AtomicInteger();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            int n = calls.incrementAndGet();
            return new SubagentRunner.LoopOutcome(true, 2, "Found evidence #" + n + " for " + ctx.mode().id(), 0.01);
        });

        SubagentTool roTool = new SubagentTool(runner, null, project, "http://127.0.0.1:8212", "qwen3.8-27b", null, true);
        ObjectNode denied = JSON.createObjectNode().put("task", "Edit files").put("skill", "ui-designer");
        String deniedOut = roTool.execute(denied);
        assertTrue(deniedOut.startsWith("ERROR:"));
        assertTrue(deniedOut.contains("not permitted in read-only mode"));

        ObjectNode batch = JSON.createObjectNode();
        ArrayNode arr = batch.putArray("tasks");
        arr.addObject().put("task", "Inspect auth").put("mode", "explore").put("label", "auth");
        arr.addObject().put("task", "Audit startup").put("mode", "explore").put("skill", "verifier").put("label", "boot");

        String out = roTool.execute(batch);
        assertTrue(out.contains("Completed 2 parallel subagent(s)"));
        assertTrue(out.contains("skill=verifier"));
        assertEquals(2, calls.get());
    }

    @Test
    void enablesSubagentsForTierABAndHostedButNotSmallLocalModels() {
        assertTrue(SubagentRunner.enabledForModel("https://openrouter.ai/api", "any-hosted-model"));
        assertTrue(SubagentRunner.enabledForModel("http://127.0.0.1:8212", "qwen3.8-27b"));
        assertFalse(SubagentRunner.enabledForModel("http://127.0.0.1:8200", "tiny-7b-instruct"));
    }

    @Test
    void chatConsentAutoAllowsReadOnlyExploreButPromptsOnWorkerOrModelSwitch(@TempDir Path project) {
        AtomicInteger prompts = new AtomicInteger();
        ChatConsent consent = new ChatConsent(ChatConsent.Mode.ASK, (what, preview) -> {
            prompts.incrementAndGet();
            return ChatConsent.Answer.NO;
        });

        // Read-only explore subagent runs without prompting
        ObjectNode exploreArgs = JSON.createObjectNode().put("task", "Find auth routes").put("mode", "explore");
        assertEquals(null, consent.permit("subagent", exploreArgs));
        assertEquals(0, prompts.get());

        // Mutating worker subagent prompts for consent
        ObjectNode workerArgs = JSON.createObjectNode().put("task", "Build UI").put("mode", "worker").put("skill", "ui-designer");
        String denied = consent.permit("subagent", workerArgs);
        assertNotNull(denied);
        assertEquals(1, prompts.get());
        List<String> preview = ChatPreview.of("subagent", workerArgs);
        assertTrue(preview.stream().anyMatch(l -> l.contains("ui-designer")));
        assertTrue(preview.stream().anyMatch(l -> l.contains("git worktree")));
    }

    @Test
    void runVerbRefusesUnknownSkillBeforeModelCall(@TempDir Path project) {
        String err = RunVerb.refusal("run", new String[]{"-C", project.toString(), "--skill", "no-such-skill", "--text", "hi"});
        assertNotNull(err);
        assertTrue(err.contains("Unknown skill"));
        assertTrue(err.contains("ui-designer"));

        String ok = RunVerb.refusal("run", new String[]{"-C", project.toString(), "--skill", "ui-designer", "--text", "hi"});
        assertEquals(null, ok);
    }
}
