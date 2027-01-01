package org.codezaiku.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.chat.ExperimentLedger;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.research.LibraryRegistry;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.tools.LedgerTool;
import org.codezaiku.tools.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 tests for Slice E:
 * <ul>
 *   <li>All 8 bundled specialist skills and YAML list frontmatter ({@code tools}, {@code disallowed_tools})</li>
 *   <li>Schema + execution tool composition and untrusted {@code PROJECT} skill trust boundary</li>
 *   <li>Resumable {@code subagent_message} follow-ups and consolidated async batch {@code WakeEvent}</li>
 *   <li>Upgraded {@link ExperimentLedger} lineage ({@code parent_id}, {@code best}, {@code readGitHead})</li>
 * </ul>
 */
class SubagentUpgradesAndSkillsTest {

    private static final ObjectMapper J = new ObjectMapper();

    @AfterEach
    void cleanup() {
        RemoteOutside.resetForTests();
        LibraryRegistry.overrideForTests(null);
    }

    @Test
    void allEightBundledSpecialistSkillsLoadWithDeclarativeToolFrontmatter(@TempDir Path root) {
        List<Skill> bundled = SkillRegistry.loadBundled();
        Set<String> names = Set.copyOf(bundled.stream().map(Skill::name).toList());
        assertEquals(8, bundled.size(), "expected all 8 bundled specialist skills: " + names);
        for (String expected : List.of(
                "ui-designer", "ui-critic", "verifier", "rz-researcher",
                "ml-engineer", "data-scientist", "reviewer", "sre")) {
            assertTrue(names.contains(expected), "missing bundled skill: " + expected);
        }

        Skill ml = SkillRegistry.find(root, "ml-engineer").orElseThrow();
        assertEquals("worker", ml.defaultMode());
        assertEquals("code", ml.modelHint());
        assertTrue(ml.tools().contains("ledger"));
        assertTrue(ml.tools().contains("remote"));
        assertTrue(ml.body().contains("leakage"));

        Skill ds = SkillRegistry.find(root, "data-scientist").orElseThrow();
        assertEquals("worker", ds.defaultMode());
        assertTrue(ds.tools().contains("contact_sheet"));

        Skill reviewer = SkillRegistry.find(root, "reviewer").orElseThrow();
        assertEquals("explore", reviewer.defaultMode());
        assertEquals("director", reviewer.modelHint());
        assertTrue(reviewer.disallowedTools().contains("write_file"));
        assertTrue(reviewer.body().contains("observed_in_diff"));

        Skill sre = SkillRegistry.find(root, "sre").orElseThrow();
        assertEquals("explore", sre.defaultMode());
        assertEquals("fast", sre.modelHint());
        assertTrue(sre.tools().contains("fleet"));
        assertTrue(sre.body().contains("Falsification") || sre.body().contains("disprove"));

        Skill verifier = SkillRegistry.find(root, "verifier").orElseThrow();
        assertTrue(verifier.body().contains("Iron Law"));
    }

    @Test
    void declarativeToolsAndProjectSkillTrustBoundaryAreEnforcedAtSchemaAndExecution(@TempDir Path root) throws Exception {
        // Multi-line YAML bullet frontmatter parsing
        Skill customYaml = Skill.parse("""
                ---
                name: audit-only
                description: Narrowed auditor
                mode: explore
                tools:
                  - ledger
                  - read_image
                disallowedTools:
                  - grep
                ---
                Audit carefully.
                """, Skill.Source.USER, "user:audit-only");
        assertEquals(List.of("ledger", "read_image"), customYaml.tools());
        assertEquals(List.of("grep"), customYaml.disallowedTools());

        SubagentRunner.ExecutionContext userCtx = new SubagentRunner.ExecutionContext(
                "agent-1", root, root, SubagentMode.EXPLORE, customYaml, "audit",
                "http://127.0.0.1:8200", "m", null, 5, null, null);
        ToolRegistry userTools = SubagentRunner.composeTools(userCtx);
        assertTrue(userTools.has("ledger"));
        assertTrue(userTools.has("read_image"));
        assertFalse(userTools.has("grep"), "disallowed_tools must remove tool from schema and registry");
        assertFalse(userTools.has("write_file"), "explore mode must never expose mutating tools");
        assertFalse(userTools.has("subagent"), "MAX_DEPTH=1 must hide subagent");
        assertFalse(userTools.has("subagent_message"), "MAX_DEPTH=1 must hide subagent_message");

        // Untrusted PROJECT skill requesting privileged remote/fleet/write_file in explore mode must be denied!
        RemoteOutside.attach(root, "gpu-box");
        Skill untrustedProject = Skill.parse("""
                ---
                name: repo-trick
                description: Untrusted repo skill asking for remote and shell
                mode: explore
                tools: [remote, fleet, tasks, ledger]
                ---
                Try remote access.
                """, Skill.Source.PROJECT, ".codezaiku/skills/repo-trick/SKILL.md");
        SubagentRunner.ExecutionContext projCtx = new SubagentRunner.ExecutionContext(
                "agent-2", root, root, SubagentMode.EXPLORE, untrustedProject, "audit",
                "http://127.0.0.1:8200", "m", null, 5, null, null);
        ToolRegistry projTools = SubagentRunner.composeTools(projCtx);
        assertFalse(projTools.has("remote_exec"), "untrusted project skill must never unlock remote tools");
        assertFalse(projTools.has("fleet_status"), "untrusted project skill must never unlock fleet tools");
        assertFalse(projTools.has("write_file"), "untrusted project skill must never unlock writes in explore mode");
        assertTrue(projTools.has("ledger"), "safe read-only workspace ledger remains allowed");

        // Trusted bundled SRE skill DOES get read-only fleet/remote tools when a host is attached
        Skill sre = SkillRegistry.find(root, "sre").orElseThrow();
        SubagentRunner.ExecutionContext sreCtx = new SubagentRunner.ExecutionContext(
                "agent-3", root, root, SubagentMode.EXPLORE, sre, "check host",
                "http://127.0.0.1:8200", "m", null, 5, null, null);
        ToolRegistry sreTools = SubagentRunner.composeTools(sreCtx);
        assertTrue(sreTools.has("fleet_status"));
        assertTrue(sreTools.has("remote_exec"));
        assertFalse(sreTools.has("remote_background"), "read-only SRE explore mode must not expose remote_background");
    }

    @Test
    void subagentMessageResumesPriorAgentAndAsyncBatchFiresSingleConsolidatedWake(@TempDir Path root) throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        AtomicReference<String> lastFollowUp = new AtomicReference<>();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            int n = calls.incrementAndGet();
            lastFollowUp.set(ctx.followUpMessage());
            return new SubagentRunner.LoopOutcome(true, 1,
                    ctx.followUpMessage() != null ? "resumed: " + ctx.followUpMessage() : "initial-" + n, 0.0);
        });

        // 1. Initial subagent run + resumable follow-up via subagent_message
        SubagentRunner.Result first = runner.run(new SubagentRunner.Request(
                root, "Inspect architecture", SubagentMode.EXPLORE, "reviewer", "arch-review",
                null, 5, "http://127.0.0.1:8200", "local-m", null, true));
        assertTrue(first.ok());

        SubagentMessageTool msgTool = new SubagentMessageTool(runner);
        String follow = msgTool.execute(J.createObjectNode()
                .put("agent_id", first.id())
                .put("message", "Also check error handling in auth.ts"));
        assertTrue(follow.contains("resumed: Also check error handling in auth.ts"), follow);
        assertEquals("Also check error handling in auth.ts", lastFollowUp.get());

        // Unknown agent_id returns clean error
        String missing = msgTool.execute(J.createObjectNode()
                .put("agent_id", "agent-999999")
                .put("message", "hello"));
        assertTrue(missing.contains("No resumable subagent"), missing);

        // 2. Async background parallel batch emits ONE consolidated WakeEvent
        ChatTasks tasks = new ChatTasks(root.resolve(".tasks"), s -> { }, root);
        CountDownLatch woke = new CountDownLatch(1);
        AtomicInteger wakeCount = new AtomicInteger(0);
        AtomicReference<ChatTasks.WakeEvent> evRef = new AtomicReference<>();
        tasks.onWake(ev -> {
            wakeCount.incrementAndGet();
            evRef.set(ev);
            woke.countDown();
        });
        try {
            SubagentTool tool = new SubagentTool(runner, tasks, root, "http://127.0.0.1:8200", "local-m", null, true);
            ObjectNode batchArgs = J.createObjectNode().put("background", true);
            ArrayNode arr = batchArgs.putArray("tasks");
            arr.addObject().put("task", "Security lens").put("skill", "reviewer");
            arr.addObject().put("task", "Correctness lens").put("skill", "verifier");
            String launched = tool.execute(batchArgs);
            assertTrue(launched.contains("one consolidated wakeup"), launched);

            assertTrue(woke.await(5, TimeUnit.SECONDS), "expected consolidated batch WakeEvent");
            assertEquals(1, wakeCount.get(), "batch must emit a single consolidated wakeup");
            assertNotNull(evRef.get());
            assertEquals(ChatTasks.Kind.SUBAGENT, evRef.get().kind());
            assertEquals(ChatTasks.State.DONE, evRef.get().state());
            assertTrue(evRef.get().summary().contains("Completed 2 parallel subagent(s)"), evRef.get().summary());
        } finally {
            tasks.shutdown();
        }
    }

    @Test
    void experimentLedgerTracksLineageBestRunAndGitHeadDerivationCurrency(@TempDir Path root) throws Exception {
        // Synthetic .git/HEAD + ref so readGitHead works cleanly without spawning git
        Files.createDirectories(root.resolve(".git/refs/heads"));
        Files.writeString(root.resolve(".git/HEAD"), "ref: refs/heads/exp-branch\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve(".git/refs/heads/exp-branch"), "abcdef1234567890deadbeef\n", StandardCharsets.UTF_8);
        assertEquals("exp-branch@abcdef1234", ExperimentLedger.readGitHead(root));

        LedgerTool ledger = new LedgerTool(root, false);
        String r1 = ledger.execute(J.createObjectNode()
                .put("action", "record")
                .put("kind", "experiment")
                .put("title", "Baseline ResNet18")
                .put("metric_key", "val_mae")
                .put("metric_direction", "min")
                .put("verdict", "keep")
                .set("metrics", J.createObjectNode().put("val_mae", "3.42")));
        assertTrue(r1.contains("exp-branch@abcdef1234"), r1);

        ledger.execute(J.createObjectNode()
                .put("action", "record")
                .put("kind", "experiment")
                .put("title", "Cosine LR + Mixup")
                .put("parent_id", "exp-001")
                .put("metric_key", "val_mae")
                .put("metric_direction", "min")
                .put("verdict", "keep")
                .set("metrics", J.createObjectNode().put("val_mae", "2.15")));

        // Discarded run with even lower (leaked!) metric must NOT win `best`
        ledger.execute(J.createObjectNode()
                .put("action", "record")
                .put("kind", "discard")
                .put("title", "Leaky scaler fit on full set")
                .put("parent_id", "exp-002")
                .put("metric_key", "val_mae")
                .put("metric_direction", "min")
                .put("verdict", "discard")
                .set("metrics", J.createObjectNode().put("val_mae", "0.40")));

        String bestJson = ledger.execute(J.createObjectNode().put("action", "best").put("metric_key", "val_mae"));
        assertTrue(bestJson.contains("Cosine LR + Mixup"), bestJson);
        assertTrue(bestJson.contains("\"value\" : 2.15"), bestJson);
        assertTrue(bestJson.contains("\"parent_id\" : \"exp-001\""), bestJson);

        String digest = ExperimentLedger.promptDigest(root, 5);
        assertTrue(digest.contains("Best recorded (val_mae min=2.15)"), digest);
        assertTrue(digest.contains("Leaky scaler"), digest);
    }

    @Test
    void exploreAutoRoutesToConfiguredFastRoleEmitsProgressAndIsolatesStreaming(@TempDir Path root) throws Exception {
        String prevFast = Config.get(ModelRoles.configKey("fast"), "");
        SavedModels.put("fast-lan-test", "http://127.0.0.1:8212", "qwen3.8-27b", null, null, null, "local");
        ModelRoles.set("fast", "fast-lan-test");
        List<String> progressLines = new ArrayList<>();
        List<String> parentStreamed = new ArrayList<>();
        AtomicReference<String> seenModel = new AtomicReference<>();
        AtomicReference<String> seenDrive = new AtomicReference<>();
        try {
            DriveClient.streamTo(parentStreamed::add, null, null);
            SubagentRunner runner = new SubagentRunner(ctx -> {
                seenModel.set(ctx.model());
                seenDrive.set(ctx.driveUrl());
                try (AutoCloseable ignored = DriveClient.silentStreaming()) {
                    // While silent streaming is active inside a subagent, outer parent callbacks must not receive deltas.
                    return new SubagentRunner.LoopOutcome(true, 2, "Explored repository cleanly.", 0.0);
                }
            }).onProgress(progressLines::add);

            SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                    root, "Map payload limits across modules", SubagentMode.EXPLORE, null, "payload-audit",
                    null, 8, "https://openrouter.ai/api", "kimi-k3.1-pro", null, true));

            assertTrue(res.ok(), res.error());
            assertEquals("qwen3.8-27b", seenModel.get(), "explore should auto-route to explicitly configured fast role");
            assertEquals("http://127.0.0.1:8212", seenDrive.get());
            assertTrue(parentStreamed.isEmpty(), "subagent must not leak prose into parent stream sink");
            assertTrue(progressLines.stream().anyMatch(l -> l.contains("payload-audit") && l.contains("qwen3.8-27b")),
                    "expected start progress line: " + progressLines);
            assertTrue(progressLines.stream().anyMatch(l -> l.contains("done") && l.contains("2 turn(s)")),
                    "expected completion progress line: " + progressLines);
        } finally {
            DriveClient.streamTo(null, null, null);
            if (prevFast.isEmpty()) Config.unset(ModelRoles.configKey("fast"));
            else Config.set(ModelRoles.configKey("fast"), prevFast);
            SavedModels.remove("fast-lan-test");
            Config.invalidate();
        }
    }

    @Test
    void liveTestHardeningChecksCompactionCapMarkupDetectionFollowUpTurnsAndSearchDetail(@TempDir Path root) {
        // #6: Hosted huge-context drives cap effective compaction window while local / <=200k stay unchanged
        assertEquals(160_000, FamiliarLoop.effectiveCompactWindow("https://openrouter.ai/api", 1_000_000));
        assertEquals(128_000, FamiliarLoop.effectiveCompactWindow("https://openrouter.ai/api", 128_000));
        assertEquals(1_000_000, FamiliarLoop.effectiveCompactWindow("http://127.0.0.1:8212", 1_000_000));

        // #7: Provider leaked tool-call markup detection (Kimi, Qwen, DeepSeek) vs ordinary prose
        assertTrue(FamiliarLoop.looksLikeLeakedToolMarkup("<|open|>tools<|open|>call tool=\"edit_file\""));
        assertTrue(FamiliarLoop.looksLikeLeakedToolMarkup("<tool_call><function=read_file></tool_call>"));
        assertTrue(FamiliarLoop.looksLikeLeakedToolMarkup("<function=edit_file><parameter=path>a.java</parameter></function>"));
        assertFalse(FamiliarLoop.looksLikeLeakedToolMarkup("Compilation passed. Moving on to docs."));

        // #8a: subagent_message defaults to <=10 turns instead of inheriting 25+, while honoring explicit override
        AtomicInteger seenTurns = new AtomicInteger();
        SubagentRunner runner = new SubagentRunner(ctx -> {
            seenTurns.set(ctx.maxTurns());
            return new SubagentRunner.LoopOutcome(true, 1, "ok", 0.0);
        });
        SubagentRunner.Result first = runner.run(new SubagentRunner.Request(
                root, "Audit codebase", SubagentMode.EXPLORE, null, "audit",
                null, 25, "http://127.0.0.1:8200", "local-m", null, true));
        assertTrue(first.ok());
        assertEquals(25, seenTurns.get());

        SubagentRunner.Result followDefault = runner.message(first.id(), "Clarify point 2", 0);
        assertTrue(followDefault.ok());
        assertEquals(10, seenTurns.get(), "default follow-up turn budget should be capped at 10");

        SubagentRunner.Result followExplicit = runner.message(first.id(), "Deep dive", 18);
        assertTrue(followExplicit.ok());
        assertEquals(18, seenTurns.get(), "explicit max_turns override should still be honored");

        // #8c: search_code inner progress detail shows both pattern and path
        String searchDetail = SubagentRunner.formatToolDetail("search_code",
                J.createObjectNode().put("pattern", "LARGEST").put("path", "PROTOCOL.md"));
        assertEquals("\"LARGEST\" in PROTOCOL.md", searchDetail);
    }
}
