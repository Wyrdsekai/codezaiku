package org.codezaiku.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Background jobs: complete, notify once, digest once, artifacts kept. */
class ChatTasksTest {

    @Test
    void aJobRunsNotifiesAndDigestsExactlyOnce(@TempDir Path tmp) throws Exception {
        List<String> notes = new ArrayList<>();
        ChatTasks t = new ChatTasks(tmp, notes::add);
        ChatTasks.Job j = t.startShell("echo done-marker; exit 0", "quick echo");
        j.runner.join(10_000);
        assertEquals(ChatTasks.State.DONE, j.state);
        assertEquals(1, notes.size(), "one console notification");
        assertTrue(notes.get(0).contains("task " + j.id));
        assertTrue(Files.readString(j.outFile).contains("done-marker"), "output is the artifact");

        String d1 = t.digestInto();
        assertTrue(d1.contains("task " + j.id) && d1.contains("DONE"), d1);
        assertEquals("", t.digestInto(), "a completion is digested once, not every turn");
    }

    @Test
    void failureIsAFailureNotASilence(@TempDir Path tmp) throws Exception {
        List<String> notes = new ArrayList<>();
        ChatTasks t = new ChatTasks(tmp, notes::add);
        ChatTasks.Job j = t.startShell("echo boom >&2; exit 3", "failing job");
        j.runner.join(10_000);
        assertEquals(ChatTasks.State.FAILED, j.state);
        assertEquals(3, j.exit);
        assertTrue(t.digestInto().contains("FAILED"));
    }

    /** Round 6b: a link a task of an earlier session left at a log's name (the folder was open to tasks then) is removed as itself. */
    @Test
    void aLinkLeftAtALogsNameIsRemovedNotWrittenThrough(@TempDir Path tmp) throws Exception {
        Path person = Files.writeString(tmp.resolve("persons-file"), "the person's own\n");   // a scratch "person's file"
        Path logs = Files.createDirectories(tmp.resolve("tasks"));
        Files.createSymbolicLink(logs.resolve("task-1.log"), person);
        ChatTasks t = new ChatTasks(logs, line -> { });
        ChatTasks.Job j = t.startShell("echo the-task-output", "echo");
        j.runner.join(10_000);
        assertEquals("the person's own\n", Files.readString(person), "the person's file as it was");
        assertFalse(Files.isSymbolicLink(j.outFile));
        assertTrue(Files.readString(j.outFile).contains("the-task-output"));
        assertTrue(j.result.contains("the-task-output"), j.result);
    }

    /** The end of a log is read without reading the whole of it: a task may write any amount. */
    @Test
    void theTailIsTheEndOfTheLog(@TempDir Path tmp) throws Exception {
        Path log = Files.writeString(tmp.resolve("big.log"), "x".repeat(200_000) + "\nthe end\n");
        assertTrue(ChatTasks.tail(log, 50).endsWith("the end"), ChatTasks.tail(log, 50));
    }

    @Test
    void externalJobsCompleteThroughTheCallback(@TempDir Path tmp) {
        List<String> notes = new ArrayList<>();
        ChatTasks t = new ChatTasks(tmp, notes::add);
        ChatTasks.Job j = t.startExternal("delegated sub-task", tmp.resolve("sub.log"),
                Thread.currentThread());
        assertTrue(t.anyRunning());
        t.complete(j, true, "12 turns, tests green");
        assertFalse(t.anyRunning());
        assertTrue(t.digestInto().contains("12 turns, tests green"));
        assertEquals(1, notes.size());
    }
}
