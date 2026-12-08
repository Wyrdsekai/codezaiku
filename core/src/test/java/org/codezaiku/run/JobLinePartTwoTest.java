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
 * The other half of {@link JobLineTest}'s tests, as they were there, a class of their own so that a run with forks can put the
 * two halves side by side (their fields, set-up and helpers are {@link JobLineTestBase}'s).
 */
@Timeout(150)   // a wait that never ends is a failure here, not a hang
class JobLinePartTwoTest extends JobLineTestBase {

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
}
