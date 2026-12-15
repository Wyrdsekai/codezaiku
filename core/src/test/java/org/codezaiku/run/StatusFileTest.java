package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.testsupport.RecordingModel;
import org.codezaiku.tools.ProjectEnv;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 10: what a job is doing while it runs, in the file the caller named ({@code --status-file}).
 *
 * <p>oss-scan: synthetic-credentials: the password in it is made up for this test and opens nothing.
 */
@Timeout(240)   // a write that holds the job is a failure here, not a hang
class StatusFileTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** The order a job's states come in; a reader sees some of them, in this order. */
    static final List<String> ORDER = List.of("starting", "waiting", "running", "checking", "ending", "ended");

    /**
     * A job whose model pauses between turns, read by a reader thread as it runs, at least 200 times and as fast as it can: every read is
     * one whole JSON object, the states come in their order, and at the end the file holds the whole document with "ended".
     */
    @Test void theFileThroughAJobsLife() throws Exception {
        Config.set(StatusFile.EVERY, "1");
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        try (RecordingModel m = new RecordingModel(req -> {
            try { Thread.sleep(700); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}");
        })) {
            List<String> states = new ArrayList<>();
            List<String> broken = new ArrayList<>();
            AtomicInteger reads = new AtomicInteger();
            List<JsonNode> running = new ArrayList<>();
            List<String> steps = new ArrayList<>();
            Thread reader = new Thread(() -> {
                while (reads.get() < 200 || !states.contains("ended")) {
                    try {
                        String text = Files.readString(status);
                        JsonNode o = RecordingModel.J.readTree(text);
                        if (!o.isObject() || !o.has("state")) { broken.add(text); continue; }
                        reads.incrementAndGet();
                        String st = o.path("state").asText();
                        if (states.isEmpty() || !states.get(states.size() - 1).equals(st)) states.add(st);
                        if (st.equals("running") && running.isEmpty()) running.add(o);
                        String step = o.path("lastStep").asText("");
                        if (!step.isEmpty() && !steps.contains(step)) steps.add(step);
                    } catch (NoSuchFileException e) {
                        // not written yet
                    } catch (Exception e) {
                        broken.add(e.toString());
                    }
                    // no pause: a write that is not whole lasts microseconds, and only a reader that never rests lands in one
                    if (Thread.currentThread().isInterrupted()) return;
                }
            }, "status-reader");
            reader.start();
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--check", "python3 -c 'import time; time.sleep(1)'",
                    "--status-file", status.toString(), "--task-id", "st-1");
            reader.join(30_000);
            assertEquals(List.of(), broken, "every read is one whole JSON object");
            assertTrue(reads.get() >= 200, "read " + reads.get() + " times");
            int at = -1;
            for (String st : states) {
                int i = ORDER.indexOf(st);
                assertTrue(i > at, "the states in their order: " + states);
                at = i;
            }
            // "ending" lasts milliseconds (the put-back, the document): a reader may not see it, and sees it in its place when it does
            assertTrue(states.containsAll(List.of("running", "checking", "ended")), states.toString());
            JsonNode run = running.get(0);
            assertEquals(ProcessHandle.current().pid(), run.path("pid").asLong());
            assertEquals(1, run.path("everySeconds").asInt());
            assertEquals("st-1", run.path("taskId").asText());
            assertFalse(run.has("status"), "no status while it runs: " + run);
            assertTrue(run.path("turn").asInt() >= 1 && run.path("maxTurns").asInt() == 40, run.toString());
            JsonNode end = RecordingModel.J.readTree(Files.readString(status));
            assertEquals("ended", end.path("state").asText());
            for (String k : (Iterable<String>) r.doc()::fieldNames) assertEquals(r.doc().path(k), end.path(k), "the final document, whole: " + k);
            assertTrue(steps.contains("write_file calc.py"), "the last step, in a few plain words: " + steps);
        }
    }

    /**
     * Round 13: the document so far, which every write of the status file is made from, ends nothing of the job. Its builder is the one
     * that writes the job's document at its end, and it ended the job's processes, the group or the tag a command leaves them in, at
     * the status file's first write: from then on the job's commands had none, and nothing they left was ended or counted (found
     * 2026-12-15). A command leaves a process; writes so far are made; it still runs, no end is on record, and the job's end counts it.
     */
    @Test void aWriteOfTheStatusFileEndsNothingOfTheJob() throws Exception {
        Path proj = RunPins.project(tmp).toRealPath();
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        RulePaths.forgetForTests();
        try {
            RunVerb.Args a = RunVerb.Args.parse(new String[]{"--text", RunPins.TASK, "--output-format", "json", "-q", "-C", proj.toString(),
                    "--status-file", status.toString()});
            RunVerb.State s = new RunVerb.State(a, proj, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            // a command of the job that leaves a process running, as one leaves a server for the tests
            Process p = Sandbox.in(proj).shell("(sleep 310 </dev/null >/dev/null 2>&1 &); echo left").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            assertEquals(0, p.waitFor());
            assertEquals(1, RunJobGroupTest.inFolder(proj).size(), "the command left one process in the project");
            for (int i = 0; i < 3; i++) s.documentSoFar();   // three writes of the status file, while the job runs
            assertEquals(1, RunJobGroupTest.inFolder(proj).size(), "the process the command left still runs after the writes so far");
            assertEquals(null, JobGroup.lastEnded(proj), "no end of the job is on record while it runs");
            JsonNode end = s.document("untested", null, false);
            assertEquals(1, end.path("leftRunning").path("count").asInt(-1), "the job's end counts what its command left: " + end.path("leftRunning"));
            assertTrue(end.path("leftRunning").path("names").toString().contains("sleep"), end.path("leftRunning").toString());
            assertTrue(RunJobGroupTest.until(() -> RunJobGroupTest.inFolder(proj).isEmpty()), "and ends it");
        } finally {
            RulePaths.forgetForTests();
            for (Long pid : RunJobGroupTest.inFolder(proj)) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /**
     * Round 13: nor does the document so far settle the job's folders, which makes them and takes away what stands where one of them
     * belongs: the job does that at its first command. Under this machine's sandbox, a file left where the job's home folder belongs is
     * still there after writes so far; the end's reading of the project's git folders (GitFolders.said), which settles, takes it away:
     * the control.
     */
    @Test void aWriteOfTheStatusFileSettlesNothingOfTheJob() throws Exception {
        Sandbox.Found machine = Sandbox.probe();
        Assumptions.assumeTrue(machine.on(), "skipped: no sandbox on this machine (" + machine.why() + ")");
        Path proj = RunPins.project(tmp).toRealPath();
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        Sandbox.forTests(machine);
        try {
            RunVerb.Args a = RunVerb.Args.parse(new String[]{"--text", RunPins.TASK, "--output-format", "json", "-q", "-C", proj.toString(),
                    "--status-file", status.toString()});
            RunVerb.State s = new RunVerb.State(a, proj, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            // the check of the status file's path settles for the project (it asks the sandbox's rules which folders a job writes): that
            // settling is dropped, as a process that has run no job of the project has none, and the file is left where a folder belongs
            RulePaths.forgetForTests();
            Path left = Files.writeString(Files.createDirectories(ProjectEnv.dirFor(proj)).resolve("home"), "a file where the job's home folder belongs\n");
            for (int i = 0; i < 3; i++) s.documentSoFar();
            assertTrue(Files.isRegularFile(left), "the writes so far took nothing away: " + left);
            GitFolders.said(proj);
            assertFalse(Files.isRegularFile(left), "the control: settling takes it away");
        } finally {
            RulePaths.forgetForTests();
            Sandbox.forTests(null);
        }
    }

    /** A step is said as the tool and its first argument, cut short and redacted, and never by what a file holds. */
    @Test void aStepIsSaidInAFewPlainWords() {
        JsonNode write = RecordingModel.J.createObjectNode().put("path", "calc.py").put("content", "def add(a, b):\n    return a + b\n");
        assertEquals("write_file calc.py", StatusFile.said("write_file", write));
        JsonNode edit = RecordingModel.J.createObjectNode().put("old_string", "x = 1").put("new_string", "x = 2").put("path", "a.py");
        assertEquals("edit_file a.py", StatusFile.said("edit_file", edit));
        JsonNode shell = RecordingModel.J.createObjectNode().put("command", "curl -H 'Authorization: Bearer abcdefghij0123456789' " + "x".repeat(200));
        String said = StatusFile.said("shell", shell);
        assertFalse(said.contains("abcdefghij0123456789"), "redacted: " + said);
        assertTrue(said.length() <= 90 && said.endsWith("…"), said);
    }

    /** Redacted whole, then cut: a cut that falls inside a secret, or between a password and its @, leaves none of it. */
    @Test void aTextIsRedactedWholeThenCut() {
        String password = "Zq8vLmN3pRt6sWx9yB2cD4fG7hJkL5mN8pQ2rS4tV6wX9yZ3aB5cD7eF9gH2jK4mN6pQ8r";   // the 80th character falls inside it
        String said = StatusFile.said("shell", RecordingModel.J.createObjectNode().put("command",
                "git push https://deploy:" + password + "@git.example.test/team/repo.git main"));
        assertFalse(said.contains(password.substring(0, 12)), "the password of a cut address: " + said);
        String key = "sk-" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0";
        String cutInKey = StatusFile.said("shell", RecordingModel.J.createObjectNode().put("command", "x".repeat(60) + " " + key + " --verbose"));
        assertFalse(cutInKey.contains(key.substring(0, 12)), "a key the cut falls inside: " + cutInKey);
        String report = "y".repeat(280) + " " + key;   // the cut at 300 falls inside the key, 15 characters after its sk-
        String checked = StatusFile.checked(report);
        assertTrue(checked.length() <= 300, checked);
        assertFalse(checked.contains(key.substring(0, 6)), "a check's report: " + checked);
    }

    @Test void aPathInsideTheWorkspaceIsRefused() throws Exception {
        Path proj = RunPins.project(tmp);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(
                new String[]{"--text", "t", "-C", proj.toString(), "--status-file", proj.resolve("status.json").toString()}));
        assertTrue(e.getMessage().contains("it lies inside the workspace, where it would be one of the job's files"), e.getMessage());
        Files.createDirectories(proj.resolve("ignored"));
        Files.writeString(proj.resolve(".gitignore"), "ignored/\n");
        assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(
                new String[]{"--text", "t", "-C", proj.toString(), "--status-file", proj.resolve("ignored/status.json").toString()}), "ignored or not");
    }

    /** A path in any folder the job's commands can write is refused: the sandbox's own list, not the workspace alone. */
    @Test void aPathWhereTheJobsCommandsWriteIsRefused() throws Exception {
        Path proj = RunPins.project(tmp);
        List<Path> where = new ArrayList<>();
        where.add(Files.createDirectories(ProjectEnv.dirFor(proj)));   // the environment folder
        for (Path w : Sandbox.writableBy(proj)) if (w.getFileName() != null && w.getFileName().toString().startsWith("cz-")) where.add(Files.createDirectories(w));   // its temporary folder
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac") && Files.isDirectory(Path.of("/dev/shm"))) where.add(Path.of("/dev/shm"));
        assertTrue(where.size() >= 2, where.toString());
        for (Path w : where) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(
                    new String[]{"--text", "t", "-C", proj.toString(), "--status-file", w.resolve("status.json").toString()}), w.toString());
            assertTrue(e.getMessage().contains("a folder the job's commands can write"), e.getMessage());
        }
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        RunVerb.Args.parse(new String[]{"--text", "t", "-C", proj.toString(), "--status-file", outside.resolve("status.json").toString()});
    }

    /** A file already at the path is written over only when it is a status file of CodeZaiku's; a link or another file is refused. */
    @Test void aFileAlreadyThereIsTakenOnlyWhenItIsOurs() throws Exception {
        Path proj = RunPins.project(tmp);
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Path theirs = Files.writeString(outside.resolve("notes.json"), "{\"state\":\"mine\"}\n");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(
                new String[]{"--text", "t", "-C", proj.toString(), "--status-file", theirs.toString()}));
        assertTrue(e.getMessage().contains("a file is there that is no status file of CodeZaiku's"), e.getMessage());
        Path ours = Files.writeString(outside.resolve("status.json"), "{\n  \"kind\" : \"codezaiku status file\",\n  \"state\" : \"ended\"\n}\n");
        RunVerb.Args.parse(new String[]{"--text", "t", "-C", proj.toString(), "--status-file", ours.toString()});
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "links");
        Path link = Files.createSymbolicLink(outside.resolve("link.json"), ours);
        e = assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(new String[]{"--text", "t", "-C", proj.toString(), "--status-file", link.toString()}));
        assertTrue(e.getMessage().contains("a link is there"), e.getMessage());
        assertEquals("{\"state\":\"mine\"}\n", Files.readString(theirs));
    }

    /** An empty plain file at the path, made in advance the way {@code mktemp} makes one to reserve a name, is taken: it is written over. */
    @Test void aNameReservedWithMktempIsTaken() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "mktemp");
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Process mk = new ProcessBuilder("mktemp", "-p", outside.toString(), "status.XXXXXX").start();
        String made = new String(mk.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, mk.waitFor());
        Path status = Path.of(made);
        assertEquals(0, Files.size(status), "mktemp makes it empty");
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--status-file", status.toString());
            assertEquals("untested", r.status(), r.doc().toString());
        }
        assertEquals("ended", RecordingModel.J.readTree(Files.readString(status)).path("state").asText());
        Files.writeString(outside.resolve("notes.txt"), "x");
        assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parse(new String[]{"--text", "t", "-C", proj.toString(), "--status-file",
                outside.resolve("notes.txt").toString()}), "a file that is not empty and not ours is still refused");
    }

    /**
     * After the end is written, a turn or a check that still comes (the loop or a check's own thread, finishing) asks for no other
     * write: the end is not held waiting for a write nobody will make. Shown on the file itself, where the order can be made sure of.
     */
    @Test void afterTheEndNothingAsksForAnotherWrite() throws Exception {
        Path proj = RunPins.project(tmp);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        RunVerb.Args a = RunVerb.Args.parse(new String[]{"--text", "t", "-C", proj.toString(), "--status-file", status.toString()});
        RunVerb.State st = new RunVerb.State(a, proj, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        StatusFile f = new StatusFile(status, st);
        f.begin();
        f.turn(1, 40);
        f.ended(st.document("failed", null, true));
        assertTrue(f.awaitEnded(System.currentTimeMillis() + 5_000), "the end written");
        f.turn(2, 40);   // the loop's next turn, begun before it saw the end
        f.check("a check that finished late");
        long t0 = System.currentTimeMillis();
        assertTrue(f.awaitEnded(t0 + 3_000), "nothing more to wait for");
        assertTrue(System.currentTimeMillis() - t0 < 1_000, "at once, not at the deadline: " + (System.currentTimeMillis() - t0) + " ms");
        assertEquals("ended", RecordingModel.J.readTree(Files.readString(status)).path("state").asText());
    }

    /**
     * A job ended mid-turn leaves as soon as its last write is made: after the end is asked for, nothing asks for another write, so the
     * end does not wait out the kill budget (8 s). The program is gone within 4 s of the signal, its status file "ended".
     */
    @Test void aKilledJobLeavesWhenItsLastWriteIsDone() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        AtomicInteger calls = new AtomicInteger();
        try (RecordingModel m = new RecordingModel(req -> {
            calls.incrementAndGet();
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}");   // turn after turn, never done
        })) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in",
                    "--status-file", status.toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("killed-stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (calls.get() < 4 && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(calls.get() >= 4, "the job is turning");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                long took = System.currentTimeMillis() - t0;
                assertTrue(took < 4_000, "gone " + took + " ms after the signal");
                assertTrue(RecordingModel.J.readTree(out).path("interrupted").asBoolean(), out);
                assertEquals("ended", RecordingModel.J.readTree(Files.readString(status)).path("state").asText());
            } finally { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }

    /**
     * The file is readable by its owner alone, and so is its temporary file, which is made new under a name nobody can guess: a link put
     * where the name used to be (the process id) is never followed, and nothing is left beside the file.
     */
    @Test void theFileIsItsOwnersAndItsTemporaryFileIsNew() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "file modes and links");
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Path status = outside.resolve("status.json");
        Path victim = Files.writeString(tmp.resolve("victim.txt"), "kept\n");
        Files.createSymbolicLink(outside.resolve(".status.json." + ProcessHandle.current().pid() + ".tmp"), victim);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--status-file", status.toString());
            assertEquals("untested", r.status(), r.doc().toString());
        }
        assertEquals("ended", RecordingModel.J.readTree(Files.readString(status)).path("state").asText());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(status)));
        assertEquals("kept\n", Files.readString(victim), "the planted link was not followed");
        try (Stream<Path> left = Files.list(outside)) {
            assertEquals(List.of(".status.json." + ProcessHandle.current().pid() + ".tmp", "status.json"),
                    left.map(p -> p.getFileName().toString()).sorted().toList(), "nothing of its own left beside it");
        }
    }

    /** A status file whose folder stalls holds neither the job's turns nor its document: the document comes, and the end waits only so long. */
    @Test void aFolderThatStallsHoldsNothing() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        CountDownLatch stalled = new CountDownLatch(1);
        StatusFile.Write was = StatusFile.WRITE;
        StatusFile.WRITE = (p, b) -> { try { stalled.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        RunVerb.State s = null;
        Thread job = null;
        try (RecordingModel m = RunPins.model()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RunVerb.Args a = RunVerb.Args.parse(new String[]{"--text", RunPins.TASK, "--output-format", "json", "--no-session", "-q", "-C", proj.toString(),
                    "--drive", m.url(), "--model", "stand-in", "--status-file", status.toString()});
            RunVerb.State st = new RunVerb.State(a, proj, new PrintStream(out, true, StandardCharsets.UTF_8));
            s = st;
            long t0 = System.currentTimeMillis();
            job = new Thread(() -> { st.baseline(); RunVerb.execute(st); }, "stalled-status-job");
            job.start();
            job.join(60_000);
            assertFalse(job.isAlive(), "the job was held by its status file");
            JsonNode doc = RecordingModel.J.readTree(out.toString(StandardCharsets.UTF_8));
            assertEquals("untested", doc.path("status").asText(), "the document came: " + doc);
            assertTrue(m.requests().size() >= 2, "the turns went on: " + m.requests().size());
            assertTrue(System.currentTimeMillis() - t0 < 30_000);
            long t1 = System.currentTimeMillis();
            assertFalse(s.statusEnds(t1 + 400) , "the last write is not made in a folder that stalls");
            assertTrue(System.currentTimeMillis() - t1 < 2_000, "and the end waits only until its deadline");
            assertFalse(Files.exists(status));
        } finally {
            StatusFile.WRITE = was;
            stalled.countDown();
            if (job != null) job.join(30_000);
            if (s != null) s.statusEnds(System.currentTimeMillis() + 5_000);   // the writer done before the folder goes
        }
    }

    /**
     * The last write is waited for at the program's end, within the kill budget: with every write slowed to a second, a job that ends
     * still leaves its status file "ended", with its document whole.
     */
    @Test void theLastWriteIsWaitedForAtTheEnd() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        try (RecordingModel m = RunPins.model()) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-Dcodezaiku.statusFile.stallForTests=1000",
                    "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in",
                    "--status-file", status.toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("slow-stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            try {
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                JsonNode doc = RecordingModel.J.readTree(out);
                JsonNode end = RecordingModel.J.readTree(Files.readString(status));
                assertEquals("ended", end.path("state").asText(), end.toString());
                assertEquals(doc.path("status"), end.path("status"), end.toString());
            } finally { p.destroyForcibly(); }
        }
    }

    /**
     * The same as a program of its own, ended by a signal with every write of its status file stalled: its turns went on, and the document
     * is on stdout within the kill budget.
     */
    @Test void aStalledFolderDoesNotHoldTheKillPath() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        Path holding = tmp.resolve("holding");
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            try { Files.writeString(holding, ""); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;   // held: the job waits for its model
        })) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-Dcodezaiku.statusFile.stallForTests=true",
                    "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in",
                    "--status-file", status.toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("stall-stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            pb.environment().put("CODEZAIKU_RUN_KILL_BUDGET", "3");   // 3 seconds in place of the 8 a person gets: the same end, sooner
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(holding) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(Files.exists(holding), "the second turn's call came: the stalled writes held no turn");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                assertTrue(System.currentTimeMillis() - t0 < 5_000, "the document within the kill budget (3 s) and 2 s: " + (System.currentTimeMillis() - t0) + " ms");
                JsonNode doc = RecordingModel.J.readTree(out);
                assertEquals("failed", doc.path("status").asText(), out);
                assertTrue(doc.path("interrupted").asBoolean(), out);
                assertFalse(Files.exists(status), "no write was made");
            } finally { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }

    /** A path whose folder does not exist is refused before any model call: exit 2, a sentence, nothing sent. */
    @Test void aPathWhoseFolderIsNotThereIsRefusedBeforeAnything() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in",
                    "--status-file", tmp.resolve("no-such-folder/status.json").toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            String out, err;
            try (InputStream o = p.getInputStream(); InputStream e = p.getErrorStream()) {
                out = new String(o.readAllBytes(), StandardCharsets.UTF_8);
                err = new String(e.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertTrue(p.waitFor(60, TimeUnit.SECONDS));
            assertEquals(2, p.exitValue(), err);
            assertEquals("", out.strip(), "no document: the command line was refused");
            assertTrue(err.contains("--status-file") && err.contains("does not exist"), err);
            assertEquals(0, m.requests().size(), "nothing sent");
        }
    }

    /** A job ended by a signal: the kill path's document is the status file's last write, "ended", interrupted. */
    @Test void theKillPathWritesTheLastOne() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        Path holding = tmp.resolve("holding");
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            try { Files.writeString(holding, ""); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;   // held: the job waits for its model
        })) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in",
                    "--status-file", status.toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("kill-stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(holding) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(Files.exists(holding));
                long by = System.currentTimeMillis() + 10_000;   // the writer writes the second turn's state on its own thread, a moment later
                JsonNode during = RecordingModel.J.readTree(Files.readString(status));
                while (!during.path("files").toString().equals("[\"calc.py\"]") && System.currentTimeMillis() < by) {
                    Thread.sleep(20);
                    during = RecordingModel.J.readTree(Files.readString(status));
                }
                assertEquals("running", during.path("state").asText(), during.toString());
                assertEquals("[\"calc.py\"]", during.path("files").toString(), "the ledger's files so far: " + during);
                assertEquals("codezaiku status file", during.path("kind").asText(), "it says what it is, first");
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                JsonNode doc = RecordingModel.J.readTree(out);
                JsonNode end = RecordingModel.J.readTree(Files.readString(status));
                assertEquals("ended", end.path("state").asText(), end.toString());
                assertTrue(end.path("interrupted").asBoolean(), end.toString());
                assertEquals(doc.path("status"), end.path("status"));
                assertEquals(p.pid(), end.path("pid").asLong());
            } finally { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }
}
