package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code run --keep}, then {@code run --continue <id> --text <follow-up>}: the second round goes on as the same worker, from the first
 * round's conversation, with the follow-up as the next message and the files that changed in between named. What is kept lives in
 * CodeZaiku's home, owner-only and redacted, never in the workspace. An unknown, expired or running job, or another workspace, is
 * refused in a sentence before any model call.
 *
 * <p>oss-scan: synthetic-credentials: the key id in it is made up for this test and opens nothing.
 */
class RunContinueTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    static int writes(JsonNode req) {
        int n = 0;
        for (JsonNode m : req.path("messages")) for (JsonNode c : m.path("tool_calls")) if ("write_file".equals(c.path("function").path("name").asText())) n++;
        return n;
    }

    /** Round one writes add; on a follow-up, round two writes mul; each finishes after its write. */
    static RecordingModel twoRounds() throws Exception {
        return new RecordingModel(req -> {
            boolean followUp = RecordingModel.userText(req).contains("FOLLOW-UP from whoever gave the task");
            int w = writes(req);
            if (w == 0) return RecordingModel.calls("write_file", RecordingModel.J.createObjectNode().put("path", "calc.py")
                    .put("content", "KEY = \"AKIAABCDEFGHIJKLMNOP\"\n\n\ndef sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a + b\n"));
            if (followUp && w == 1) return RecordingModel.calls("write_file", RecordingModel.J.createObjectNode().put("path", "mul.py")
                    .put("content", "def mul(a, b):\n    return a * b\n"));
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        });
    }

    static String gitStatus(Path proj) throws Exception {
        Process st = new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=all").directory(proj.toFile()).start();
        return new String(st.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    }

    Path kept(String id) { return tmp.resolve("home/.codezaiku/jobs/" + id + ".json"); }

    @Test void aDoneRunIsKeptAndItsFollowUpGoesOnFromItsConversation() throws Exception {
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = twoRounds()) {
            RunPins.Ran one = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-a");
            JsonNode job = one.doc().path("job");
            assertEquals("job-a", job.path("id").asText());
            assertEquals(1, job.path("round").asInt());
            assertTrue(job.path("canContinue").asBoolean(), one.doc().toString());
            assertTrue(job.has("keptUntil"));
            assertEquals("[\"calc.py\"]", one.doc().path("files").toString());
            // nothing of the kept job is in the workspace: the run's change, and the __pycache__ the write tool's syntax check leaves (as before)
            assertEquals("M calc.py", gitStatus(proj).lines().filter(l -> !l.contains("__pycache__/")).reduce("", (a, b) -> a + b).strip(), gitStatus(proj));
            assertTrue(Files.isRegularFile(kept("job-a")));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(kept("job-a"))));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(kept("job-a").getParent())));
            String keptText = Files.readString(kept("job-a"));
            assertFalse(keptText.contains("AKIAABCDEFGHIJKLMNOP"), "what is kept goes through the redaction");
            assertTrue(keptText.contains("‹redacted›"));

            int before = m.requests().size();
            Files.writeString(proj.resolve("calc.py"), Files.readString(proj.resolve("calc.py")) + "\n# reviewed\n");   // the caller edits between rounds
            RunPins.Ran two = RunPins.run(proj, "Also add mul(a, b) in mul.py.", "--drive", m.url(), "--model", "stand-in", "--continue", "job-a");
            JsonNode first = m.requests().get(before);
            String said = RecordingModel.userText(first);
            assertTrue(said.contains("Begin. Work toward the goal"), "the first round's conversation, from its start");
            assertTrue(first.toString().contains("write_file"), "with the first round's own calls");
            JsonNode lastMsg = first.path("messages").get(first.path("messages").size() - 1);
            assertEquals("FOLLOW-UP from whoever gave the task:\nAlso add mul(a, b) in mul.py.\n\nThese files of the workspace changed since the earlier "
                    + "round ended: calc.py. Read each one before you change it: it holds what is on disk now, which may differ from what you wrote.",
                    lastMsg.path("content").asText());
            assertTrue(RecordingModel.systemText(first).contains("TASK:\n" + RunPins.TASK), "the job's task is the goal still");
            assertEquals("[\"mul.py\"]", two.doc().path("files").toString(), "this round's files");
            assertEquals(2, two.doc().path("job").path("round").asInt());
            assertTrue(two.doc().path("job").path("canContinue").asBoolean());
            assertEquals(0, two.exit(), two.doc().toString());
        }
    }

    @Test void aRunThatRanOutOfTurnsCanBeContinued() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.userText(req).contains("FOLLOW-UP")
                ? RecordingModel.calls("task_done", "{\"summary\":\"done now\"}") : RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}"))) {
            RunPins.Ran one = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--max-turns", "2");
            assertEquals("incomplete", one.status());
            String id = one.doc().path("job").path("id").asText();
            assertTrue(id.startsWith("job-"), "an id made here: " + id);
            assertTrue(one.doc().path("job").path("canContinue").asBoolean());
            RunPins.Ran two = RunPins.run(proj, "Finish it.", "--drive", m.url(), "--model", "stand-in", "--continue", id);
            assertEquals(0, two.exit(), two.doc().toString());
            assertTrue(RecordingModel.userText(m.requests().get(2)).contains("No file of the workspace changed since the earlier round ended."));
        }
    }

    @Test void anotherWorkspaceAnUnknownIdARunningJobAndAnExpiredOneAreRefusedBeforeAnyModelCall() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-b");
            int made = m.requests().size();

            Path other = Files.createDirectories(tmp.resolve("other"));
            RunPins.Ran elsewhere = RunPins.run(other, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "job-b");
            assertEquals(1, elsewhere.exit());
            assertEquals("failed", elsewhere.status());
            assertEquals("Job job-b was done in " + proj.toAbsolutePath().normalize() + ", and this run is in " + other.toAbsolutePath().normalize()
                    + ". Run the follow-up in " + proj.toAbsolutePath().normalize() + ".", elsewhere.doc().path("error").asText());

            RunPins.Ran unknown = RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "no-such-job");
            assertEquals(1, unknown.exit());
            assertTrue(unknown.doc().path("error").asText().startsWith("No job no-such-job is kept here."), unknown.doc().toString());

            Process holder = holder("job-b", 60_000, tmp.resolve("holder-b.txt"));
            try {
                RunPins.Ran running = RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "job-b");
                assertEquals(1, running.exit());
                assertEquals("Job job-b is running now; continue it when that run has ended.", running.doc().path("error").asText());
            } finally {
                holder.destroyForcibly();
                holder.waitFor(10, TimeUnit.SECONDS);
            }

            ObjectNode k = (ObjectNode) RecordingModel.J.readTree(Files.readString(kept("job-b")));
            k.put("keptAt", Instant.now().minus(30, ChronoUnit.DAYS).toString());
            Files.writeString(kept("job-b"), k.toString());
            RunPins.Ran expired = RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "job-b");
            assertEquals(1, expired.exit());
            assertTrue(expired.doc().path("error").asText().startsWith("Job job-b is past the 14 days a job is kept"), expired.doc().toString());

            assertEquals(made, m.requests().size(), "no model call for any of them");
        }
    }

    @Test void theKeptOptionsHoldUnlessGivenAgain() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-c",
                    "--rules", "Rule one.", "--check", "grep -q add calc.py", "--max-usd", "0.75", "--report");
            int r2 = m.requests().size();
            RunPins.Ran two = RunPins.run(proj, "Look again.", "--drive", m.url(), "--model", "stand-in", "--continue", "job-c");
            String sys2 = RecordingModel.systemText(m.requests().get(r2));
            assertTrue(sys2.contains("Rule one."), "the kept rules hold");
            assertTrue(sys2.contains("run: `grep -q add calc.py`"), "the kept check holds");
            assertEquals("grep -q add calc.py", two.doc().path("check").path("command").asText());
            assertEquals(0.75, two.doc().path("ceiling").path("amount").asDouble(), "the kept ceiling holds, as this round's: " + two.doc());
            assertTrue(two.doc().has("report"), "the kept --report holds");
            int r3 = m.requests().size();
            RunPins.Ran three = RunPins.run(proj, "Once more.", "--drive", m.url(), "--model", "stand-in", "--continue", "job-c", "--rules", "Rule two.");
            String sys3 = RecordingModel.systemText(m.requests().get(r3));
            assertTrue(sys3.contains("Rule two.") && !sys3.contains("Rule one."), "given again, it replaces the kept one");
            assertEquals(3, three.doc().path("job").path("round").asInt());
        }
    }

    @Test void theSettingKeepsEveryRunAndTheDaysAreASetting() throws Exception {
        Path proj = RunPins.project(tmp);
        Config.set("CODEZAIKU_RUN_KEEP", "on");
        Config.set("CODEZAIKU_RUN_KEEP_DAYS", "3");
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran one = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--task-id", "job-d");
            assertTrue(one.doc().path("job").path("canContinue").asBoolean(), one.doc().toString());
            assertEquals(Instant.now().plus(3, ChronoUnit.DAYS).toString().substring(0, 10), one.doc().path("job").path("keptUntil").asText());
        }
    }

    /** Taking a job is one atomic step: a run that holds it (here, this process) keeps a second one out, a follow-up and a fresh --keep alike. */
    @Test void aJobHeldByALiveRunIsRefusedAndAKilledRunsMarkIsTakenOver() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-e");
            int made = m.requests().size();
            assertTrue(KeptJobs.take("job-e").taken(), "taken");
            try {
                assertFalse(KeptJobs.take("job-e").taken(), "a second take fails while the first holds it");
                RunPins.Ran follow = RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "job-e");
                assertEquals("Job job-e is running now; continue it when that run has ended.", follow.doc().path("error").asText());
                RunPins.Ran fresh = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-e");
                assertTrue(fresh.doc().path("error").asText().startsWith("Job job-e is running now;"), fresh.doc().toString());
                assertEquals(made, m.requests().size(), "no model call for either");
            } finally { KeptJobs.unmark("job-e"); }

            Process killed = holder("job-e", 60_000, tmp.resolve("holder-e.txt"));
            assertEquals(0, new ProcessBuilder("kill", "-KILL", String.valueOf(killed.pid())).start().waitFor());
            killed.waitFor(10, TimeUnit.SECONDS);
            RunPins.Ran after = RunPins.run(proj, "more", "--drive", m.url(), "--model", "stand-in", "--continue", "job-e");
            assertEquals(0, after.exit(), "a run killed with SIGKILL holds nothing: " + after.doc());
            assertTrue(KeptJobs.take("job-e").taken(), "and the job is given back at the end");
            KeptJobs.unmark("job-e");
        }
    }

    /**
     * 1d, 4: where the home's file system does not lock (the JDK throws; here the lock's path is a folder, which no file channel opens),
     * the refusal says that, never that the job is running now. Nothing is sent to the model.
     */
    @Test void aLockTheFileSystemRefusesIsSaidAsThat() throws Exception {
        Path proj = RunPins.project(tmp);
        Files.createDirectories(tmp.resolve("home/.codezaiku/jobs/job-n.lock"));
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-n");
            String said = r.doc().path("error").asText();
            assertTrue(said.startsWith("Job job-n cannot be kept or continued here: the file system of CodeZaiku's home did not take the lock"), said);
            assertFalse(said.contains("is running now"), said);
            assertEquals(1, r.exit());
            assertEquals(0, m.requests().size(), "no model call");
        }
    }

    @Test void aFreshKeepOfAKeptIdReplacesItInTheSameWorkspaceAndIsRefusedInAnother() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-f");
            RunPins.Ran again = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-f");
            assertEquals(0, again.exit(), "a host's retry with the same id: " + again.doc());
            assertEquals(1, again.doc().path("job").path("round").asInt(), "replaced, a job of its own");
            int made = m.requests().size();
            Path other = Files.createDirectories(tmp.resolve("other"));
            RunPins.Ran elsewhere = RunPins.run(other, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--keep", "--task-id", "job-f");
            assertEquals(1, elsewhere.exit());
            assertEquals("Job job-f is kept for " + proj.toAbsolutePath().normalize() + ", and this run is in " + other.toAbsolutePath().normalize()
                    + ". Give this run another --task-id, or run it in " + proj.toAbsolutePath().normalize() + ".", elsewhere.doc().path("error").asText());
            assertEquals(made, m.requests().size(), "refused before any model call");
        }
    }

    /** A process of its own that takes the job's lock in this test's home and holds it; its answer is written to {@code answer}. */
    Process holder(String id, long holdMs, Path answer) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                JobLockHolder.class.getName(), tmp.resolve("home").toString(), id, String.valueOf(holdMs), answer.toString()).start();
        long until = System.currentTimeMillis() + 30_000;
        while (!Files.exists(answer) && System.currentTimeMillis() < until) Thread.sleep(50);
        assertTrue(Files.exists(answer), "the holder answered");
        return p;
    }

    /** Two runs that ask for the same job at once, from two processes: exactly one gets it. */
    @Test void twoProcessesAskingAtOnceExactlyOneGetsTheJob() throws Exception {
        Files.createDirectories(tmp.resolve("home"));
        Path a = tmp.resolve("a.txt"), b = tmp.resolve("b.txt");
        List<Process> both = new ArrayList<>();
        for (Path answer : new Path[]{a, b})
            both.add(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                    JobLockHolder.class.getName(), tmp.resolve("home").toString(), "job-g", "4000", answer.toString()).start());
        try {
            long until = System.currentTimeMillis() + 30_000;
            while ((!Files.exists(a) || !Files.exists(b)) && System.currentTimeMillis() < until) Thread.sleep(50);
            String answers = Files.readString(a) + "," + Files.readString(b);
            assertTrue(answers.equals("took,refused") || answers.equals("refused,took"), answers);
        } finally {
            for (Process p : both) { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }
        }
    }
}
