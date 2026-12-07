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
class JobLineTest {

    @TempDir Path tmp;
    String realHome;
    long lookWas;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); lookWas = JobLine.LOOK_MS; JobLine.LOOK_MS = 100; }
    @AfterEach void back() throws Exception {
        JobLine.LOOK_MS = lookWas;
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false;
        Config.unset(JobLine.SETTING);
        RunPins.homeBack(realHome);
    }

    static JobLine.Want want(String address, String model, Integer number) { return new JobLine.Want(new JobLine.Limit(address, model, number), "m", null); }

    /** What was asked: a number or auto saved on the model limits that model; the setting limits a server of this machine's network. */
    @Test void aPlaceIsTakenOnlyWhereSomebodyAskedForOne() throws Exception {
        String local = "http://127.0.0.1:8210";
        SavedModels.Entry e = SavedModels.put("coder", local, "coder-1", null, null, null, null);
        assertNull(JobLine.limitFor(e, local, "coder-1"), "nothing saved, nothing set: no limit");
        assertNull(JobLine.limitFor(null, local, "coder-1"), "no saved model, nothing set: no limit");
        SavedModels.putJobs("coder", "2");
        assertEquals(new JobLine.Limit(local, "coder-1", 2), JobLine.limitFor(SavedModels.get("coder"), local, "coder-1"), "the model's own number");
        SavedModels.putJobs("coder", "AUTO");
        assertEquals(new JobLine.Limit(local, "coder-1", null), JobLine.limitFor(SavedModels.get("coder"), local, "coder-1"), "auto: the server's own");
        assertTrue(SavedModels.get("coder").line().contains("as many jobs at once as its server says"), SavedModels.get("coder").line());
        Config.set(JobLine.SETTING, "3");
        SavedModels.putJobs("coder", "0");
        assertNull(JobLine.limitFor(SavedModels.get("coder"), local, "coder-1"), "0 on the model: no limit, whatever the setting says");
        SavedModels.putJobs("coder", "");
        assertEquals(new JobLine.Limit(local, null, 3), JobLine.limitFor(SavedModels.get("coder"), local, "coder-1"), "the setting limits the server");
        Config.set(JobLine.SETTING, "auto");
        assertEquals(new JobLine.Limit(local, null, null), JobLine.limitFor(null, local, "x"));
        assertNull(JobLine.limitFor(null, "https://openrouter.ai/api", "some/model"), "a hosted API: the setting does not limit it");
        SavedModels.Entry hosted = SavedModels.put("far", "https://openrouter.ai/api", "some/model", null, null, null, null);
        SavedModels.putJobs("far", "1");
        assertEquals(new JobLine.Limit("https://openrouter.ai/api", "some/model", 1), JobLine.limitFor(SavedModels.get("far"), hosted.drive(), "some/model"),
                "a hosted API: by a number saved on its model");
        Config.set(JobLine.SETTING, "two");
        assertNull(JobLine.limitFor(null, local, "x"), "a setting that is no number: no limit");
        assertThrows(IllegalArgumentException.class, () -> SavedModels.putJobs("coder", "many"));
    }

    /** One count per thing limited and per number; this machine by one name. */
    @Test void whatAPlaceCounts() {
        assertEquals(new JobLine.Limit("http://127.0.0.1:8210/v1", null, 2).key(), new JobLine.Limit("http://localhost:8210", null, 2).key(),
                "localhost and the loopback addresses are one server");
        assertEquals(new JobLine.Limit("http://[::1]:8210", null, 2).key(), new JobLine.Limit("http://127.0.0.2:8210", null, 2).key());
        assertNotEquals(new JobLine.Limit("http://localhost:8210", null, 2).key(), new JobLine.Limit("http://localhost:8210", null, 3).key(),
                "two numbers never share a count");
        assertNotEquals(new JobLine.Limit("http://localhost:8210", "a", 2).key(), new JobLine.Limit("http://localhost:8210", "b", 2).key(),
                "a number saved on a model counts that model");
        assertNotEquals(new JobLine.Limit("http://localhost:8210", "a", 2).key(), new JobLine.Limit("http://localhost:8210", null, 2).key());
        assertEquals("http://localhost:8210", JobLine.key("http://0.0.0.0:8210"));
    }

    @Test void countsAreTakenInOneOrder() {
        List<JobLine.Want> o = JobLine.order(List.of(want("http://zz.example:9000/v1", null, 1), want("http://aa.example:9000", null, 2),
                want("http://ZZ.example:9000", null, 1)));
        assertEquals(List.of(new JobLine.Limit("http://aa.example:9000", null, 2), new JobLine.Limit("http://zz.example:9000/v1", null, 1)),
                o.stream().map(JobLine.Want::limit).toList(), "by what they count, each once");
    }

    /** In one program: two places taken, a third waits; a bounded wait ends in a sentence; a freed place is taken. */
    @Test void aThirdWaitsAndABoundedWaitEnds() {
        List<JobLine.Want> one = List.of(want("http://127.0.0.1:9", null, 2));
        JobLine.Held a = JobLine.take(one, 0, null, null), b = JobLine.take(one, 0, null, null);
        assertEquals(1, a.places().get(0).place());
        assertEquals(2, b.places().get(0).place());
        List<String> said = new ArrayList<>();
        JobLine.NoPlace e = assertThrows(JobLine.NoPlace.class, () -> JobLine.take(one, 0.01, null, w -> said.add(w == null ? "over" : w.server() + " " + w.jobsAtOnce())));
        assertTrue(e.getMessage().startsWith("no place on http://localhost:9 within 0.01 minutes (--wait): it takes 2 jobs at once"), e.getMessage());
        assertEquals(List.of("http://localhost:9 2"), said, "told once what it waits for");
        a.close();
        JobLine.Held c = JobLine.take(one, 0.01, null, null);
        assertEquals(1, c.places().get(0).place(), "the freed place");
        b.close();
        c.close();
    }

    /** Two jobs on two counts of one place each, asking for them in opposite orders, both get both: neither holds one and waits. */
    @Test void twoCountsAreTakenInOneOrder() throws Exception {
        JobLine.Want s1 = want("http://127.0.0.1:11", null, 1), s2 = want("http://127.0.0.1:12", null, 1);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Runnable x = () -> { for (int i = 0; i < 20; i++) try (JobLine.Held h = JobLine.take(List.of(s2, s1), 0.2, null, null)) { Thread.sleep(5); } catch (Throwable t) { failed.set(t); } };
        Runnable y = () -> { for (int i = 0; i < 20; i++) try (JobLine.Held h = JobLine.take(List.of(s1, s2), 0.2, null, null)) { Thread.sleep(5); } catch (Throwable t) { failed.set(t); } };
        Thread tx = new Thread(x), ty = new Thread(y);
        tx.start(); ty.start(); tx.join(60_000); ty.join(60_000);
        assertNull(failed.get(), "no wait ran out");
    }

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

    // ── the same as programs of their own, on a stand-in model that pauses ──────────────────────────────────────────────────────

    Process start(Path home, Path proj, Map<String, String> settings, String... args) throws Exception {
        return start(home, proj, settings, List.of(), args);
    }

    /** As {@link #start(Path, Path, Map, String...)}, with {@code jvm} options of the job's own first. */
    Process start(Path home, Path proj, Map<String, String> settings, List<String> jvm, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(jvm);
        cmd.addAll(List.of(
                "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-Dcodezaiku.line.lookMs=200",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "run"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        pb.environment().remove("CODEZAIKU_CTX");   // the window is asked of the server, as on a person's machine
        pb.environment().putAll(settings);
        return pb.start();
    }

    static JsonNode finish(Process p) throws Exception {
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return RecordingModel.J.readTree(out);
    }

    static String state(Path status) throws Exception {
        try { return RecordingModel.J.readTree(Files.readString(status)).path("state").asText(); }
        catch (NoSuchFileException e) { return ""; }
    }

    static void until(BooleanSupplier ok, String what) throws Exception { until(ok, what, () -> ""); }

    static void until(BooleanSupplier ok, String what, Supplier<String> seen) throws Exception {
        long end = System.currentTimeMillis() + 60_000;
        while (!ok.getAsBoolean()) { if (System.currentTimeMillis() >= end) assertTrue(false, "waited a minute for " + what + ": " + seen.get()); Thread.sleep(50); }
    }

    /** What a status file and the program's stderr files say, for a failure's message. */
    String said(Path status) {
        StringBuilder sb = new StringBuilder();
        try { sb.append(Files.readString(status)); } catch (Exception e) { sb.append(e); }
        try (Stream<Path> l = Files.list(tmp)) {
            for (Path f : l.filter(f -> f.getFileName().toString().startsWith("stderr-")).sorted().toList()) sb.append("\n--- ").append(f.getFileName()).append('\n').append(Files.readString(f));
        } catch (Exception e) { sb.append(e); }
        return sb.toString();
    }

    static BooleanSupplier stateIs(Path status, String want) { return () -> { try { return state(status).equals(want); } catch (Exception e) { return false; } }; }

    /** Whether a request is of the job whose task ends with {@code mark}: the task is in the system message (the goal), not a user one. */
    static boolean ofJob(JsonNode req, String mark) { return (RecordingModel.systemText(req) + RecordingModel.userText(req)).contains(mark); }

    /** The model of these jobs: it writes calc.py and finishes, each answer after a pause; the job named holding is held instead. */
    static RecordingModel pausing(String... holding) throws Exception {
        return new RecordingModel(req -> {
            for (String h : holding) if (h != null && ofJob(req, h)) return null;
            try { Thread.sleep(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        });
    }

    /** As {@link #pausing(String...)}, but the jobs named are held only until {@code gate} opens, and are then answered as the others are. */
    static RecordingModel pausing(CountDownLatch gate, String... untilGate) throws Exception {
        return new RecordingModel(req -> {
            for (String h : untilGate) {
                if (!ofJob(req, h)) continue;
                try { gate.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            try { Thread.sleep(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        });
    }

    String[] job(RecordingModel m, String name, String model, String... more) {
        List<String> a = new ArrayList<>(List.of("--text", RunPins.TASK + " (job " + name + ")", "--output-format", "json", "-q", "--drive", m.url(), "--model", model));
        a.addAll(List.of(more));
        return a.toArray(new String[0]);
    }

    Path proj(String name) throws Exception {
        Path p = RunPins.project(tmp.resolve("w-" + name));
        RunPins.gitInit(p);
        return p;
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

    /** A job holding a place that is killed with SIGKILL frees it: the one waiting takes it. */
    @Test void aKilledHolderFreesItsPlace() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "kill -KILL");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> one = Map.of(JobLine.SETTING, "1");
        try (RecordingModel m = pausing("(job A)")) {
            Path sa = tmp.resolve("status-A.json"), sb = tmp.resolve("status-B.json");
            Process a = start(home, proj("A"), one, job(m, "A", "stand-in", "--status-file", sa.toString()));
            until(stateIs(sa, "running"), "A running");
            Process b = start(home, proj("B"), one, job(m, "B", "stand-in", "--status-file", sb.toString()));
            try {
                until(stateIs(sb, "waiting"), "B waiting");
                assertEquals(0, new ProcessBuilder("kill", "-KILL", String.valueOf(a.pid())).start().waitFor());
                JsonNode d = finish(b);
                assertEquals("untested", d.path("status").asText(), d.toString());
                assertEquals(1, d.path("line").path("place").asInt());
            } finally { a.destroyForcibly(); b.destroyForcibly(); }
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
                Process b = start(home, proj("B"), one, List.of("-Dcodezaiku.mcp.lineWait=0.03"), job(m, "B", "stand-in"));
                boolean ended;
                try { ended = b.waitFor(60, TimeUnit.SECONDS); } finally { if (b.isAlive()) { b.descendants().forEach(ProcessHandle::destroyForcibly); b.destroyForcibly(); } }
                assertTrue(ended, "B's wait ended within its bound, not when A ended");
                JsonNode d = finish(b);
                assertEquals("failed", d.path("status").asText(), d.toString());
                String e = d.path("error").asText();
                assertTrue(e.startsWith("no place on http://localhost:") && e.contains(" within 0.03 minutes (mcp.line_wait, the MCP server's bound when no "
                        + "wait was given): ") && e.endsWith("none of the job's work was sent"), e);
                assertFalse(m.requests().stream().anyMatch(q -> ofJob(q, "(job B)")), "nothing of B was sent");
                Process c = start(home, proj("C"), one, List.of("-Dcodezaiku.mcp.lineWait=600"), job(m, "C", "stand-in", "--wait", "0.03"));
                boolean cEnded;
                try { cEnded = c.waitFor(60, TimeUnit.SECONDS); } finally { if (c.isAlive()) { c.descendants().forEach(ProcessHandle::destroyForcibly); c.destroyForcibly(); } }
                assertTrue(cEnded, "C's wait ended within --wait");
                JsonNode dc = finish(c);
                assertTrue(dc.path("error").asText().contains(" within 0.03 minutes (--wait): "), "--wait given wins: " + dc.path("error"));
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

    /** With nothing asked and the window not set, on a server that says nothing: nothing taken, no file, no line. Auto there: one at once. */
    @Test void aServerThatSaysNothing() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Path proj = proj("A");
        try (RecordingModel m = pausing()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals("untested", r.doc().path("status").asText(), r.doc().toString());
            assertFalse(r.doc().has("line"), r.doc().toString());
            assertFalse(Files.exists(tmp.resolve("home/.codezaiku/line")), "no file made");
            assertEquals("GET /props", m.paths().get(0), "its window asked as before: " + m.paths());
            Config.set(JobLine.SETTING, "auto");
            RunPins.Ran alone = RunPins.run(proj("B"), RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            JsonNode line = alone.doc().path("line");
            assertEquals("auto", line.path("asked").asText(), line.toString());
            assertEquals(1, line.path("jobsAtOnce").asInt(), line.toString());
            assertEquals("the server did not say how many jobs it takes at once, so this job ran alone on it", line.path("note").asText());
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

    /**
     * On a server that loads models on demand, auto: the first job runs alone while its model loads, learns the server's number and gives
     * back all but one place; a job of the same model then runs beside it; a job of another model waits, sending nothing that names its
     * model (nothing that could load it), until no job of the first model runs: not when one place is freed, only when every one is.
     */
    @Test void onAServerThatLoadsOnDemandAWaitingJobLoadsNothing() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "kill -KILL");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> auto = Map.of(JobLine.SETTING, "auto");
        try (RecordingModel m = pausing("(job A)", "(job C)").swaps().slots(2)) {
            Path sa = tmp.resolve("status-A.json"), sb = tmp.resolve("status-B.json"), sc = tmp.resolve("status-C.json");
            Process a = start(home, proj("A"), auto, job(m, "A", "alpha", "--status-file", sa.toString()));
            Process b = null, c = null;
            try {
                until(stateIs(sa, "running"), "A running");
                assertTrue(m.paths().contains("GET /upstream/alpha/props"), "A learned the number by loading alpha: " + m.paths());
                c = start(home, proj("C"), auto, job(m, "C", "alpha", "--status-file", sc.toString()));
                until(stateIs(sc, "running"), "C running", () -> said(sc));
                JsonNode cLine = RecordingModel.J.readTree(Files.readString(sc)).path("line");
                assertEquals(2, cLine.path("jobsAtOnce").asInt(), cLine.toString());
                assertEquals(2, cLine.path("place").asInt(), "beside A, by the number A recorded: " + cLine);
                assertTrue(cLine.path("waitedSeconds").asDouble() < 0.5, cLine.toString());
                b = start(home, proj("B"), auto, job(m, "B", "beta", "--status-file", sb.toString()));
                until(stateIs(sb, "waiting"), "B waiting", () -> said(sb) + "\n" + m.paths());
                assertTrue(RecordingModel.J.readTree(Files.readString(sb)).path("line").path("jobsAtOnce").isNull(), "B waits to run alone");
                assertEquals(0, new ProcessBuilder("kill", "-KILL", String.valueOf(a.pid())).start().waitFor());
                Thread.sleep(1500);
                assertEquals("waiting", state(sb), "A's place is free, and C still runs alpha: B still waits");
                assertFalse(m.paths().stream().anyMatch(p -> p.contains("beta")), "nothing that names beta while B waits: " + m.paths());
                assertEquals(0, new ProcessBuilder("kill", "-KILL", String.valueOf(c.pid())).start().waitFor());
                JsonNode d = finish(b);
                assertEquals("untested", d.path("status").asText(), d.toString());
                assertEquals(1, d.path("line").path("place").asInt(), d.path("line").toString());
                assertEquals(2, d.path("line").path("jobsAtOnce").asInt(), "B learned the number once its own model was loaded: " + d.path("line"));
                assertTrue(d.path("line").path("waitedSeconds").asDouble() >= 1.5, d.path("line").toString());
                assertTrue(m.paths().contains("GET /upstream/beta/props"), m.paths().toString());
            } finally { a.destroyForcibly(); if (b != null) b.destroyForcibly(); if (c != null) c.destroyForcibly(); }
        }
    }

    /** Where the file system takes no lock on a place (here: a place that cannot be opened), the job runs without one, and never waits for it. */
    @Test void aPlaceThatCannotBeLockedIsNoWait() throws Exception {
        JobLine.Want one = want("http://127.0.0.1:13", null, 1);
        JobLine.take(List.of(one), 0, null, null).close();   // the line's folder made
        Path folder;
        try (Stream<Path> l = Files.list(tmp.resolve("home/.codezaiku/line"))) { folder = l.findFirst().orElseThrow(); }
        Files.delete(folder.resolve("place-1"));
        Files.createDirectory(folder.resolve("place-1"));   // a place no lock can be taken on
        List<String> err = new ArrayList<>();
        JobLine.Held h = JobLine.take(List.of(one), 0.01, new PrintStream(new OutputStream() {
            final StringBuilder sb = new StringBuilder();
            @Override public void write(int c) { if (c == '\n') { err.add(sb.toString()); sb.setLength(0); } else sb.append((char) c); }
        }, true), null);
        JobLine.Place p = h.places().get(0);
        assertFalse(p.counted(), p.toString());
        assertEquals(0, p.place());
        assertTrue(p.note().startsWith("no count of jobs could be kept, and the job ran without a place in line: the file system of CodeZaiku's home "
                + "did not take the lock that holds a place"), p.note());
        assertEquals(1, err.size(), "said once: " + err);
        assertTrue(err.get(0).startsWith("codezaiku: no count of jobs on http://localhost:13 can be kept: "), err.get(0));
        h.close();
    }

    /**
     * A job of this program that tries a place another job of this program holds, and gives up, does not free it: on Linux closing a
     * file's channel drops every lock the program holds on it, so the place is never opened twice. A program of its own still finds it
     * taken.
     */
    @Test void anAttemptInTheSameProgramDoesNotFreeAPlace() throws Exception {
        try (RecordingModel m = pausing()) {
            String server = m.url();
            List<JobLine.Want> one = List.of(want(server, null, 1));
            try (JobLine.Held held = JobLine.take(one, 0, null, null)) {
                assertThrows(JobLine.NoPlace.class, () -> JobLine.take(one, 0.005, null, null), "taken in this program");
                Process p = start(tmp.resolve("home"), proj("B"), Map.of(JobLine.SETTING, "1"), job(m, "B", "stand-in", "--wait", "0.03"));
                JsonNode d = finish(p);
                assertEquals("failed", d.path("status").asText(), "the place is still held: " + d);
                assertTrue(d.path("error").asText().startsWith("no place on"), d.path("error").asText());
            }
        }
    }

    /** A job frees its place when it ends: two jobs of one program, one after the other, on a server of one place. */
    @Test void aJobFreesItsPlaceWhenItEnds() throws Exception {
        Config.set(JobLine.SETTING, "1");
        try (RecordingModel m = pausing()) {
            for (String job : List.of("A", "B")) {
                RunPins.Ran r = RunPins.run(proj(job), RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--wait", "0.02");
                assertEquals("untested", r.doc().path("status").asText(), job + ": " + r.doc());
                assertEquals(1, r.doc().path("line").path("place").asInt());
            }
        }
    }

    // ── 3c: a server that says its number only once a model is loaded: the server's count, through its door ─────────────────────

    /** The count of an on-demand server, as placesFor makes it, for a job of {@code model}. */
    static JobLine.Want atDoor(String address, String model) { return new JobLine.Want(new JobLine.Limit(address, null, null), model, null); }

    /**
     * A job that must run alone (its model is not the one recorded) behind a steady stream of jobs that go by the recorded number: it holds
     * the door, no job comes in after it, and it starts as soon as the ones running end: within the bound, never starved.
     */
    @Test void aJobThatMustRunAloneIsNotStarved() throws Exception {
        String server = "http://127.0.0.1:14";
        JobLine.Want alpha = atDoor(server, "alpha");
        try (JobLine.Held first = JobLine.take(List.of(alpha), 0, null, null)) {
            assertTrue(first.alone(alpha.limit()), "the first job runs alone");
            first.learned(alpha.limit(), "alpha", 2);   // its model loaded: two at once, recorded for alpha
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<Thread> stream = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            int offset = k;
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(offset * 70L);
                    while (!stop.get()) {
                        try (JobLine.Held h = JobLine.take(List.of(atDoor(server, "alpha")), 0.2, null, null)) {
                            if (!stop.get()) assertEquals(2, h.places().get(0).jobsAtOnce(), "a job of alpha, by alpha's number");
                            Thread.sleep(150);
                        }
                    }
                } catch (Throwable e) { if (!stop.get()) failed.set(e); }
            }, "alpha-stream-" + k);
            t.setDaemon(true);
            t.start();
            stream.add(t);
        }
        try {
            Thread.sleep(600);   // the stream is running: a place of alpha is held at every moment
            long t0 = System.nanoTime();
            JobLine.Held beta = JobLine.take(List.of(atDoor(server, "beta")), 0.25, null, null);
            stop.set(true);   // the stream stops before beta's number is recorded: a job of alpha after it would run alone
            assertTrue(beta.alone(atDoor(server, "beta").limit()), "it runs alone: " + beta.places());
            assertTrue((System.nanoTime() - t0) / 1e9 < 5, "it started as soon as the jobs running ended");
            beta.learned(atDoor(server, "beta").limit(), "beta", 1);
            beta.close();
        } finally {
            stop.set(true);
            for (Thread t : stream) t.join(10_000);
        }
        assertNull(failed.get(), "the stream went on: " + failed.get());
    }

    /**
     * The race a record could lose: a job of the recorded model reads the number while another job of another model holds every place
     * and learns its own. With the door, it cannot read until the learner has recorded and given the door back, and then it is a job of
     * another model, and waits; it never takes a place a learner gave back while the learner's model runs.
     */
    @Test void aRecordNeverChangesUnderAJobChoosingByIt() throws Exception {
        String server = "http://127.0.0.1:15";
        JobLine.Want alpha = atDoor(server, "alpha");
        try (JobLine.Held first = JobLine.take(List.of(alpha), 0, null, null)) { first.learned(alpha.limit(), "alpha", 4); }
        JobLine.Want beta = atDoor(server, "beta");
        JobLine.Held learner = JobLine.take(List.of(beta), 0, null, null);
        assertTrue(learner.alone(beta.limit()));
        CountDownLatch seen = new CountDownLatch(1), go = new CountDownLatch(1);
        Consumer<String> was = JobLine.HOOK_FOR_TESTS;
        AtomicReference<JobLine.Held> took = new AtomicReference<>();
        JobLine.HOOK_FOR_TESTS = what -> {
            if (!Thread.currentThread().getName().equals("alpha-job")) return;
            seen.countDown();
            if (what.equals("read")) try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        Thread x = new Thread(() -> took.set(JobLine.take(List.of(atDoor(server, "alpha")), 0, null, null)), "alpha-job");
        x.setDaemon(true);
        try {
            x.start();
            assertTrue(seen.await(10, TimeUnit.SECONDS), "the alpha job looked");
            learner.learned(beta.limit(), "beta", 2);   // beta loaded: two at once, recorded for beta, places 2-4 and the door given back
            go.countDown();
            Thread.sleep(800);
            assertNull(took.get(), "no place of the alpha job while beta runs: " + (took.get() == null ? "" : took.get().places()));
            learner.close();   // beta ends
            x.join(10_000);
            assertTrue(took.get() != null && took.get().alone(atDoor(server, "alpha").limit()), "then alpha runs alone, to load: "
                    + (took.get() == null ? "nothing" : took.get().places()));
        } finally {
            JobLine.HOOK_FOR_TESTS = was;
            go.countDown();
            learner.close();
            if (took.get() != null) took.get().close();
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

    /** A server restarted with fewer slots: the next job of the recorded model reads the number with its window and corrects the record. */
    @Test void aRecordedNumberIsCorrectedByItsOwnModelsJobs() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Config.set(JobLine.SETTING, "auto");
        try (RecordingModel m = pausing().swaps().slots(3)) {
            RunPins.Ran first = RunPins.run(proj("A"), RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(3, first.doc().path("line").path("jobsAtOnce").asInt(), first.doc().path("line").toString());
            assertEquals("stand-in\n3\n", known(), "recorded with its model");
            m.slots(1);   // the server restarted with one slot
            RunPins.Ran second = RunPins.run(proj("B"), RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(3, second.doc().path("line").path("jobsAtOnce").asInt(), "it went by the number recorded: " + second.doc().path("line"));
            assertEquals("stand-in\n1\n", known(), "and corrected it by what the server says now");
            RunPins.Ran third = RunPins.run(proj("C"), RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(1, third.doc().path("line").path("jobsAtOnce").asInt(), third.doc().path("line").toString());
        }
    }

    String known() throws Exception {
        try (Stream<Path> l = Files.walk(tmp.resolve("home/.codezaiku/line"))) {
            Path k = l.filter(p -> p.getFileName().toString().equals("known.txt")).findFirst().orElseThrow();
            return Files.readString(k);
        }
    }

    /** An overseer under auto on a server that does not say its number without loading: not counted, and its line says so; nothing held. */
    @Test void anOverseerOnAnOnDemandServerIsNotCounted() throws Exception {
        try (RecordingModel worker = pausing(); RecordingModel over = pausing().swaps().slots(2)) {
            SavedModels.put("over", over.url(), "over-1", null, null, null, null);
            SavedModels.putJobs("over", "auto");
            RunPins.Ran r = RunPins.run(proj("A"), RunPins.TASK, "--drive", worker.url(), "--model", "stand-in", "--overseer", "over");
            JsonNode line = r.doc().path("line");
            assertFalse(line.path("counted").asBoolean(true), line.toString());
            assertEquals("the overseer's server does not say how many jobs it takes without loading a model, so the overseer's calls are not counted",
                    line.path("note").asText());
            assertFalse(line.has("place"), line.toString());
            assertFalse(Files.exists(tmp.resolve("home/.codezaiku/line")), "no place held, no file made");
        }
    }

    /**
     * A job that waited, then holds every place while its model loads, and is ended there: its wait is over and not said as one; its
     * document says it held the server alone and was loading, not that it waited.
     */
    @Test void aJobEndedWhileItLoadsSaysSo() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "kill");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Map<String, String> auto = Map.of(JobLine.SETTING, "auto");
        try (RecordingModel m = pausing().swaps().holdsLoads().slots(2)) {
            Path sa = tmp.resolve("status-A.json"), sb = tmp.resolve("status-B.json");
            Process a = start(home, proj("A"), auto, job(m, "A", "alpha", "--status-file", sa.toString()));
            Process b = null;
            try {
                until(() -> m.paths().contains("GET /upstream/alpha/props"), "A loading", () -> said(sa) + m.paths());
                b = start(home, proj("B"), auto, job(m, "B", "beta", "--status-file", sb.toString()));
                until(stateIs(sb, "waiting"), "B waiting", () -> said(sb));
                assertEquals(0, new ProcessBuilder("kill", "-KILL", String.valueOf(a.pid())).start().waitFor());
                until(() -> m.paths().contains("GET /upstream/beta/props"), "B loading", () -> said(sb) + m.paths());
                Process bb = b;
                until(() -> { try { return !RecordingModel.J.readTree(Files.readString(sb)).path("line").path("waiting").asBoolean(false)
                        && RecordingModel.J.readTree(Files.readString(sb)).path("line").path("place").asInt() == 1; } catch (Exception e) { return false; } },
                        "B's status file: its place, no wait", () -> said(sb));
                JsonNode during = RecordingModel.J.readTree(Files.readString(sb)).path("line");
                assertTrue(during.path("jobsAtOnce").isNull(), during.toString());
                assertEquals("it held every place on the server while its model loaded, for the server to say how many jobs it takes at once",
                        during.path("note").asText());
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(bb.pid())).start().waitFor());
                JsonNode d = finish(bb);
                assertTrue(d.path("interrupted").asBoolean(), d.toString());
                assertEquals("the job was ended while it held every place on http://localhost:" + m.url().replaceAll(".*:(\\d+).*", "$1")
                        + " alone and its model was loading there, for the server to say how many jobs it takes at once", d.path("error").asText());
                assertFalse(d.path("line").has("waiting"), d.path("line").toString());
                assertEquals(1, d.path("line").path("place").asInt(), d.path("line").toString());
            } finally { a.destroyForcibly(); if (b != null) b.destroyForcibly(); }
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

    /** A job that could not ask goes by a number the server said without loading, recorded by a job that could: not alone. */
    @Test void aJobThatCouldNotAskGoesByANumberTheServerSaid() throws Exception {
        String server = "http://127.0.0.1:17";
        try (JobLine.Held first = JobLine.take(List.of(new JobLine.Want(new JobLine.Limit(server, null, null), "alpha", 3)), 0, null, null)) {
            assertEquals(3, first.places().get(0).jobsAtOnce());
        }
        try (JobLine.Held second = JobLine.take(List.of(atDoor(server, "beta")), 0.01, null, null)) {
            assertFalse(second.alone(atDoor(server, "beta").limit()), "not alone: " + second.places());
            assertEquals(3, second.places().get(0).jobsAtOnce(), "by the number the server said: " + second.places());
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

