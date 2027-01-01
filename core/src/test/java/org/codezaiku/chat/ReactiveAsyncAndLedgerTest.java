package org.codezaiku.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.tools.LedgerTool;
import org.codezaiku.tools.ManageTaskTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ScheduleTool;
import org.codezaiku.tools.UpdateStepsTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tier-1 hermetic tests for reactive tasks/schedules, wakeup policy, live steps, and experiment ledger. */
class ReactiveAsyncAndLedgerTest {

    private static final ObjectMapper J = new ObjectMapper();

    @Test
    void experimentLedgerPersistsSearchesAndPinsDiscards(@TempDir Path root) throws Exception {
        var e1 = ExperimentLedger.record(root, "discard", "Frame-level random split",
                "Split frames randomly across train/val", Map.of("val_acc", "0.99", "blind_acc", "0.42"),
                List.of("runs/exp1"), "discard", "Data leakage across adjacent video frames.");
        var e2 = ExperimentLedger.record(root, "experiment", "Location-grouped holdout v2",
                "Group split by range location", Map.of("mae", "2.03", "within_1mph", "88%"),
                List.of("models/v2.onnx"), "keep", "Clean gain on unseen outdoor locations.");

        assertEquals("dis-001", e1.id());
        assertEquals("exp-002", e2.id());
        assertTrue(Files.isRegularFile(root.resolve(ExperimentLedger.JSONL_REL)));
        assertTrue(Files.isRegularFile(root.resolve(ExperimentLedger.MARKDOWN_REL)));

        List<ExperimentLedger.Entry> all = ExperimentLedger.list(root);
        assertEquals(2, all.size());
        assertEquals(1, ExperimentLedger.search(root, "leakage").size());
        assertEquals(1, ExperimentLedger.search(root, "2.03").size());

        String digest = ExperimentLedger.promptDigest(root, 1);
        assertTrue(digest.contains("Tried & discarded"), digest);
        assertTrue(digest.contains("dis-001"), digest);
        assertTrue(digest.contains("exp-002"), digest);

        // Exercise LedgerTool record/search/summary
        LedgerTool tool = new LedgerTool(root, false);
        ObjectNode recArgs = J.createObjectNode()
                .put("action", "record")
                .put("kind", "decision")
                .put("title", "Use ONNX Runtime across Android and iOS")
                .put("verdict", "keep");
        String out = tool.execute(recArgs);
        assertTrue(out.contains("dec-003"), out);
        assertTrue(tool.execute(J.createObjectNode().put("action", "search").put("query", "ONNX")).contains("dec-003"));

        LedgerTool roTool = new LedgerTool(root, true);
        assertTrue(roTool.execute(recArgs).startsWith("ERROR:"));
    }

    @Test
    void liveStepsUpdatesCapsAndRenders() {
        LiveSteps steps = new LiveSteps();
        UpdateStepsTool tool = new UpdateStepsTool(steps);
        ObjectNode args = J.createObjectNode();
        ArrayNode arr = args.putArray("steps");
        arr.addObject().put("title", "Audit dataset").put("status", "done");
        arr.addObject().put("title", "Train baseline").put("status", "in_progress");
        arr.addObject().put("title", "Inspect contact sheets").put("status", "pending");

        String res = tool.execute(args);
        assertTrue(res.contains("1/3 done"), res);
        String term = steps.renderTerminal();
        assertTrue(term.contains("[x] Audit dataset"), term);
        assertTrue(term.contains("[>] Train baseline"), term);
        assertEquals(3, steps.toJson(J).path("total").asInt());
        assertEquals(1, steps.toJson(J).path("done").asInt());
    }

    @Test
    void wakeupPolicyRespectsLocalVsHostedAndWatchdogRouting() {
        WakeupPolicy policy = new WakeupPolicy(WakeupPolicy.Mode.AUTO).limits(5, 2, 1.00);
        ChatTasks.WakeEvent heartbeat = new ChatTasks.WakeEvent(1, ChatTasks.Kind.TIMER, "check gpu",
                ChatTasks.State.DONE, "check progress", "timer fired", true);
        ChatTasks.WakeEvent finished = new ChatTasks.WakeEvent(2, ChatTasks.Kind.REMOTE, "train v2",
                ChatTasks.State.DONE, "training finished", "exit 0", false);
        SavedModels.Entry localWatchdog = new SavedModels.Entry("local27", "http://127.0.0.1:8212", "qwen3.8-27b",
                null, null, 0.0, null);

        // Local drive: wakes director directly
        assertEquals(WakeupPolicy.Action.WAKE_DIRECTOR,
                policy.evaluate(heartbeat, "http://127.0.0.1:8212", 0.0, null, localWatchdog).action());

        // Hosted drive + routine heartbeat + free local watchdog: routes to watchdog
        policy.noteUserTurn(0.0);
        WakeupPolicy.Decision wd = policy.evaluate(heartbeat, "https://openrouter.ai/api/v1", 0.0, null, localWatchdog);
        assertEquals(WakeupPolicy.Action.WAKE_WATCHDOG, wd.action());
        assertEquals("local27", wd.watchdogEntry().name());

        // Hosted drive + real completion: wakes director, then pauses after hitting hosted cap (2)
        policy.noteUserTurn(0.0);
        assertEquals(WakeupPolicy.Action.WAKE_DIRECTOR,
                policy.evaluate(finished, "https://openrouter.ai/api/v1", 0.10, null, localWatchdog).action());
        assertEquals(WakeupPolicy.Action.WAKE_DIRECTOR,
                policy.evaluate(finished, "https://openrouter.ai/api/v1", 0.20, null, localWatchdog).action());
        assertEquals(WakeupPolicy.Action.PAUSE_FOR_USER,
                policy.evaluate(finished, "https://openrouter.ai/api/v1", 0.30, null, localWatchdog).action());

        // Spend-delta cap also pauses
        policy.noteUserTurn(1.00);
        assertEquals(WakeupPolicy.Action.PAUSE_FOR_USER,
                policy.evaluate(finished, "https://openrouter.ai/api/v1", 2.50, null, null).action());

        // Budget ceiling pauses even in ON mode
        policy.mode(WakeupPolicy.Mode.ON);
        Ceiling exhausted = new Ceiling(0.50);
        exhausted.spend(1.00);
        assertEquals(WakeupPolicy.Action.PAUSE_FOR_USER,
                policy.evaluate(finished, "https://openrouter.ai/api/v1", 1.00, exhausted, null).action());

        // OFF suppresses
        policy.mode(WakeupPolicy.Mode.OFF);
        assertEquals(WakeupPolicy.Action.SUPPRESS,
                policy.evaluate(finished, "http://127.0.0.1:8212", 0.0, null, null).action());
    }

    @Test
    void scheduleTimerEarlyCancelProbeTriggerAndManageTask(@TempDir Path root) throws Exception {
        int prevMin = ChatTasks.minScheduleSeconds;
        long prevProbe = ChatTasks.probeIntervalMillis;
        ChatTasks.minScheduleSeconds = 0;
        ChatTasks.probeIntervalMillis = 50L;
        ChatTasks tasks = new ChatTasks(root.resolve(".tasks"), s -> { }, root);
        try {
            CountDownLatch fired = new CountDownLatch(1);
            AtomicReference<ChatTasks.WakeEvent> seen = new AtomicReference<>();
            tasks.onWake(ev -> {
                seen.set(ev);
                if (ev.kind() == ChatTasks.Kind.TIMER) fired.countDown();
            });

            // 1. One-shot timer cancelled early when a managed job completes (cancel_on='any')
            ChatTasks.Job managed = tasks.startManaged(ChatTasks.Kind.REMOTE, "gpu train", null, null, null,
                    () -> "epoch 5/5");
            ScheduleTool sched = new ScheduleTool(tasks, new PathScope(root));
            String s1 = sched.execute(J.createObjectNode()
                    .put("duration_seconds", 30)
                    .put("cancel_on", "any")
                    .put("prompt", "fallback check"));
            assertTrue(s1.contains("scheduled one-shot timer"), s1);

            ManageTaskTool mgr = new ManageTaskTool(tasks, false);
            assertTrue(mgr.execute(J.createObjectNode().put("action", "status").put("task_id", "task-" + managed.id))
                    .contains("epoch 5/5"));

            tasks.complete(managed, true, "done cleanly");
            ChatTasks.Job timerJob = tasks.get(managed.id + 1);
            assertEquals(ChatTasks.State.CANCELLED, timerJob.state);

            // 2. One-shot timer with $0 probe_path wakes immediately when file appears
            Path marker = root.resolve("result.json");
            String s2 = sched.execute(J.createObjectNode()
                    .put("duration_seconds", 30)
                    .put("probe_path", "result.json")
                    .put("prompt", "read result.json"));
            assertTrue(s2.contains("probe_path=result.json"), s2);
            Files.writeString(marker, "{\"ok\":true}");

            assertTrue(fired.await(3, TimeUnit.SECONDS), "probe_path should trip timer early");
            assertNotNull(seen.get());
            assertFalse(seen.get().routineHeartbeat(), "probe trigger is a state change, not routine heartbeat");
            assertTrue(seen.get().prompt().contains("result.json"));

            // 3. Kill cancels active recurring schedule cleanly
            String s3 = sched.execute(J.createObjectNode()
                    .put("every_seconds", 60)
                    .put("max_iterations", 5)
                    .put("prompt", "hourly check"));
            assertTrue(s3.contains("recurring check-in"), s3);
            int recId = tasks.all().get(tasks.all().size() - 1).id;
            assertTrue(mgr.execute(J.createObjectNode().put("action", "kill").put("task_id", "task-" + recId))
                    .contains("Cancelled"));
            assertEquals(ChatTasks.State.CANCELLED, tasks.get(recId).state);
        } finally {
            tasks.shutdown();
            ChatTasks.minScheduleSeconds = prevMin;
            ChatTasks.probeIntervalMillis = prevProbe;
        }
    }

    @Test
    void webIoPrioritizesUserMessagesOverPendingWakeups() {
        WebIo io = new WebIo();
        LinkedBlockingQueue<ChatTasks.WakeEvent> q = new LinkedBlockingQueue<>();
        ChatTasks.WakeEvent ev = new ChatTasks.WakeEvent(1, ChatTasks.Kind.TIMER, "t",
                ChatTasks.State.DONE, "ping", "fired", true);
        q.offer(ev);
        io.signalWakeup();
        io.say("user takes priority");

        ChatIo.InputOrWake first = io.nextInput("ask > ", q);
        assertEquals("user takes priority", first.userLine());
        assertNull(first.wakeup());

        ChatIo.InputOrWake second = io.nextInput("ask > ", q);
        assertNull(second.userLine());
        assertEquals(ev, second.wakeup());
    }
}
