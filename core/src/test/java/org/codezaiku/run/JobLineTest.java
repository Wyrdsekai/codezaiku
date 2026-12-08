package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.JobLine;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 11: no more jobs at once on a model server than somebody asked for: a place in line, held by an operating-system file lock, taken only
 * where a number (or auto) is saved on the model or set in jobs_at_once.
 */
@Timeout(150)   // a wait that never ends is a failure here, not a hang
class JobLineTest extends JobLineTestBase {

    /** Where the line's folder cannot be made, the job says so once and runs without a place: never a place it does not hold, never a wait. */
    @Test void whereNoCountCanBeKeptTheJobRunsWithoutAPlace() throws Exception {
        Files.createDirectories(tmp.resolve("home/.codezaiku"));
        Files.writeString(tmp.resolve("home/.codezaiku/line"), "a file where the line's folder would be\n");
        Config.set(JobLine.SETTING, "1");
        Path proj = RunPins.project(tmp.resolve("w"));
        RunPins.gitInit(proj);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--wait", "0.01");
            assertEquals("untested", r.status(), r.doc().toString());
            JsonNode line = r.doc().path("line");
            assertFalse(line.path("counted").asBoolean(true), line.toString());
            assertTrue(line.path("note").asText().startsWith("no count of jobs could be kept, and the job ran without a place in line: the folder"), line.toString());
            assertFalse(line.has("place"), "no place it does not hold: " + line);
        }
    }

    /** Three jobs on a server of two places: two run, the third waits (on stderr once, in its status file) and starts when one ends. */
    @Test void threeJobsOnAServerOfTwo() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> two = Map.of(JobLine.SETTING, "2");
        // A and B are held at the model until C has stood in the line for more than a second. How long C waits is then this test's doing
        // and not the machine's: on a slower machine C started later, and A ended 0.4 s after C had begun to wait
        CountDownLatch cHasWaited = new CountDownLatch(1);
        try (RecordingModel m = pausing(cHasWaited, "(job A)", "(job B)")) {
            List<Process> ps = new ArrayList<>();
            List<Path> statuses = new ArrayList<>();
            for (String job : List.of("A", "B", "C")) {
                Path status = tmp.resolve("status-" + job + ".json");
                statuses.add(status);
                ps.add(start(home, proj(job), two, job(m, job, "stand-in", "--status-file", status.toString())));
                if (!job.equals("C")) until(stateIs(status, "running"), job + " running");
            }
            until(stateIs(statuses.get(2), "waiting"), "C waiting");
            JsonNode waiting = RecordingModel.J.readTree(Files.readString(statuses.get(2)));
            String server = "http://localhost:" + m.url().replaceAll(".*:(\\d+).*", "$1");
            assertEquals("a place on " + server, waiting.path("waiting").path("for").asText(), waiting.toString());
            assertFalse(waiting.path("waiting").path("since").asText().isEmpty());
            assertTrue(waiting.path("line").path("waiting").asBoolean() && waiting.path("line").path("place").isNull(), "the line so far: " + waiting.path("line"));
            Thread.sleep(1_200);
            cHasWaited.countDown();
            JsonNode a = finish(ps.get(0)), b = finish(ps.get(1)), c = finish(ps.get(2));
            for (JsonNode d : List.of(a, b, c)) assertEquals("untested", d.path("status").asText(), d.toString());
            assertEquals(2, c.path("line").path("jobsAtOnce").asInt(), c.path("line").toString());
            assertEquals("2", c.path("line").path("asked").asText());
            assertTrue(c.path("line").path("waitedSeconds").asDouble() > 0.5, "C waited: " + c.path("line"));
            assertTrue(a.path("line").path("waitedSeconds").asDouble() < 0.5 && b.path("line").path("waitedSeconds").asDouble() < 0.5, a.path("line") + " " + b.path("line"));
            assertEquals(2, Set.of(a.path("line").path("place").asInt(), b.path("line").path("place").asInt()).size(), "A and B in places 1 and 2");
            String err = Files.readString(Files.list(tmp).filter(f -> f.getFileName().toString().startsWith("stderr-")).sorted().toList().get(2));
            assertEquals(1, err.split("waiting for a place on", -1).length - 1, "said once on stderr: " + err);
        }
    }

    /** --wait that runs out: the job ends failed, with a sentence and what it waited for, and nothing of it is sent. */
    @Test void aWaitThatRunsOut() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> one = Map.of(JobLine.SETTING, "1");
        try (RecordingModel m = pausing("(job A)")) {
            Path sa = tmp.resolve("status-A.json");
            Process a = start(home, proj("A"), one, job(m, "A", "stand-in", "--status-file", sa.toString()));
            try {
                until(stateIs(sa, "running"), "A running");
                Process b = start(home, proj("B"), one, job(m, "B", "stand-in", "--wait", "0.03"));
                JsonNode d = finish(b);
                assertEquals(1, b.exitValue());
                assertEquals("failed", d.path("status").asText(), d.toString());
                assertTrue(d.path("error").asText().startsWith("no place on http://localhost:") && d.path("error").asText().endsWith("none of the job's work was sent"), d.path("error").asText());
                JsonNode line = d.path("line");
                assertTrue(line.path("place").isNull() && line.path("waitedSeconds").asDouble() >= 1.5 && line.path("jobsAtOnce").asInt() == 1, line.toString());
                assertFalse(line.has("waiting"), "the document says what it waited, not that it waits: " + line);
                assertTrue(m.requests().stream().anyMatch(q -> ofJob(q, "(job A)")), "the look finds a job's requests: A's");
                assertFalse(m.requests().stream().anyMatch(q -> ofJob(q, "(job B)")), "nothing of B was sent");
            } finally { a.destroyForcibly(); }
        }
    }

    /**
     * A job an MCP server started, its caller having given no wait, waits for a place no longer than that server's bound (mcp.line_wait,
     * given on its command line), and its document says so; --wait given wins over it.
     */
    @Test void aJobStartedOverMcpWaitsNoLongerThanItsServersBound() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> one = Map.of(JobLine.SETTING, "1");
        try (RecordingModel m = pausing("(job A)")) {
            Path sa = tmp.resolve("status-A.json");
            Process a = start(home, proj("A"), one, job(m, "A", "stand-in", "--status-file", sa.toString()));
            try {
                until(stateIs(sa, "running"), "A running");
                Process b = start(home, proj("B"), one, List.of("-Dcodezaiku.mcp.lineWait=0.01"), job(m, "B", "stand-in"));
                boolean ended;
                try { ended = b.waitFor(60, TimeUnit.SECONDS); } finally { if (b.isAlive()) { b.descendants().forEach(ProcessHandle::destroyForcibly); b.destroyForcibly(); } }
                assertTrue(ended, "B's wait ended within its bound, not when A ended");
                JsonNode d = finish(b);
                assertEquals("failed", d.path("status").asText(), d.toString());
                String e = d.path("error").asText();
                assertTrue(e.startsWith("no place on http://localhost:") && e.contains(" within 0.01 minutes (mcp.line_wait, the MCP server's bound when no "
                        + "wait was given): ") && e.endsWith("none of the job's work was sent"), e);
                assertFalse(m.requests().stream().anyMatch(q -> ofJob(q, "(job B)")), "nothing of B was sent");
                Process c = start(home, proj("C"), one, List.of("-Dcodezaiku.mcp.lineWait=600"), job(m, "C", "stand-in", "--wait", "0.01"));
                boolean cEnded;
                try { cEnded = c.waitFor(60, TimeUnit.SECONDS); } finally { if (c.isAlive()) { c.descendants().forEach(ProcessHandle::destroyForcibly); c.destroyForcibly(); } }
                assertTrue(cEnded, "C's wait ended within --wait");
                JsonNode dc = finish(c);
                assertTrue(dc.path("error").asText().contains(" within 0.01 minutes (--wait): "), "--wait given wins: " + dc.path("error"));
            } finally { a.destroyForcibly(); }
        }
    }

    /** A job ended while it waits says so: the document and the status file's last write have what it waited for, how long, and why it ended. */
    @Test void aJobEndedWhileItWaitsSaysSo() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "kill -TERM");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> one = Map.of(JobLine.SETTING, "1");
        try (RecordingModel m = pausing("(job A)")) {
            Path sa = tmp.resolve("status-A.json"), sb = tmp.resolve("status-B.json");
            Process a = start(home, proj("A"), one, job(m, "A", "stand-in", "--status-file", sa.toString()));
            Process b = null;
            try {
                until(stateIs(sa, "running"), "A running");
                b = start(home, proj("B"), one, job(m, "B", "stand-in", "--status-file", sb.toString()));
                until(stateIs(sb, "waiting"), "B waiting");
                Thread.sleep(1200);
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(b.pid())).start().waitFor());
                JsonNode d = finish(b);
                assertEquals("failed", d.path("status").asText(), d.toString());
                assertTrue(d.path("interrupted").asBoolean(), d.toString());
                String error = d.path("error").asText();
                assertTrue(error.startsWith("the job was ended after waiting ") && error.contains(" seconds for a place on http://localhost:")
                        && error.endsWith("(it takes 1 job at once, and that many were running): none of its work was sent"), error);
                JsonNode line = d.path("line");
                assertTrue(line.path("place").isNull() && line.path("waitedSeconds").asDouble() >= 1.0, line.toString());
                JsonNode end = RecordingModel.J.readTree(Files.readString(sb));
                assertEquals("ended", end.path("state").asText(), end.toString());
                assertEquals(error, end.path("error").asText(), "the status file's last write keeps it");
                assertEquals(line, end.path("line"));
                assertTrue(m.requests().stream().anyMatch(q -> ofJob(q, "(job A)")), "the look finds a job's requests: A's");
                assertFalse(m.requests().stream().anyMatch(q -> ofJob(q, "(job B)")), "nothing of B was sent");
            } finally { a.destroyForcibly(); if (b != null) b.destroyForcibly(); }
        }
    }

    /** auto on a server that says its number without loading anything: that number, asked before any model call. */
    @Test void autoGoesByTheServersOwnNumber() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        try (RecordingModel m = pausing().slots(2)) {
            SavedModels.put("coder", m.url(), "stand-in", null, null, null, null);
            SavedModels.putJobs("coder", "auto");
            RunPins.Ran r = RunPins.run(proj("A"), RunPins.TASK, "--model", "coder");
            JsonNode line = r.doc().path("line");
            assertFalse(line.has("model"), "auto, even saved on a model, is the server's count: " + line);
            assertEquals("auto", line.path("asked").asText());
            assertEquals(2, line.path("jobsAtOnce").asInt());
            assertEquals(1, line.path("place").asInt());
            assertEquals(List.of("GET /props", "GET /props"), m.paths().subList(0, 2), "the server's number, then the loop's window: " + m.paths());
            assertTrue(m.paths().get(2).startsWith("POST /v1/chat/completions"), m.paths().toString());
        }
    }

    /** A job frees its place when it ends: two jobs of one program, one after the other, on a server of one place. */
    @Test void aJobFreesItsPlaceWhenItEnds() throws Exception {
        Config.set(JobLine.SETTING, "1");
        try (RecordingModel m = RunPins.model()) {   // the jobs run one after another: a model that answers at once
            for (String job : List.of("A", "B")) {
                RunPins.Ran r = RunPins.run(proj(job), RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--wait", "0.02");
                assertEquals("untested", r.doc().path("status").asText(), job + ": " + r.doc());
                assertEquals(1, r.doc().path("line").path("place").asInt());
            }
        }
    }

    /** Two models, each with --jobs auto saved, on one server that loads on demand: one server, one count; their requests never overlap. */
    @Test void twoModelsOnOneOnDemandServerNeverLoadTogether() throws Exception {
        Path home = tmp.resolve("home");
        try (RecordingModel m = new RecordingModel(req -> {
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        }).swaps().slots(2)) {
            for (String model : List.of("alpha", "beta")) {
                SavedModels.put(model, m.url(), model, null, null, null, null);
                SavedModels.putJobs(model, "auto");
            }
            Process a = start(home, proj("A"), Map.of(), "--text", RunPins.TASK + " (job A)", "--output-format", "json", "-q", "--model", "alpha");
            Process b = start(home, proj("B"), Map.of(), "--text", RunPins.TASK + " (job B)", "--output-format", "json", "-q", "--model", "beta");
            JsonNode da = finish(a), db = finish(b);
            assertEquals("untested", da.path("status").asText(), da.toString());
            assertEquals("untested", db.path("status").asText(), db.toString());
            assertEquals(List.of(), m.overlaps(), "never a request for one model while one for the other was answered: " + m.paths());
            assertTrue(m.paths().contains("GET /upstream/alpha/props") && m.paths().contains("GET /upstream/beta/props"), m.paths().toString());
            assertFalse(da.path("line").has("model"), "the server's count, not the model's: " + da.path("line"));
            double waited = Math.max(da.path("line").path("waitedSeconds").asDouble(), db.path("line").path("waitedSeconds").asDouble());
            assertTrue(waited > 1, "one waited for the other: " + da.path("line") + " " + db.path("line"));
        }
    }

    // ── M0 (round 4): every job of an auto count through the door; the line's reads counted as the job's ─────────────────────────

    /** A job whose server said its number comes in through the door all the same: while a job holds it alone, it takes no place. */
    @Test void aJobWhoseServerSaidItsNumberComesInThroughTheDoor() throws Exception {
        String server = "http://127.0.0.1:16";
        try (JobLine.Held learner = JobLine.take(List.of(atDoor(server, "beta")), 0, null, null)) {
            assertTrue(learner.alone(atDoor(server, "beta").limit()), "beta holds the server alone while it loads");
            JobLine.Want said = new JobLine.Want(new JobLine.Limit(server, null, null), "alpha", 2);
            JobLine.NoPlace e = assertThrows(JobLine.NoPlace.class, () -> JobLine.take(List.of(said), 0.01, null, null),
                    "a job whose /props answered waits at the door, never taking a place beside the job that loads");
            assertTrue(e.getMessage().contains("other jobs were coming in there first the whole time"), e.getMessage());
        }
    }

    /** The line's reads of its server (the one-token request that loads a model) are the job's tokens, counted as the loop's were. */
    @Test void theLinesReadsAreTheJobsTokens() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Config.set(JobLine.SETTING, "auto");
        try (RecordingModel m = RunPins.model().swaps().loadsOnFirstChat().slots(2)) {
            RunPins.Ran r = RunPins.run(proj("A"), RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(2, r.doc().path("line").path("jobsAtOnce").asInt(), r.doc().path("line").toString());
            assertTrue(m.requests().get(0).path("max_tokens").asInt() == 1, "the first chat request loaded the model: " + m.requests().get(0));
            assertEquals(1000L * m.requests().size(), r.doc().path("usage").path("prompt").asLong(), "every request's tokens, the load's too: " + r.doc().path("usage"));
        }
    }
}
