package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A kill still reports, with each option: the real program, started as a host starts it (this test's classes, a home of its own, the
 * stand-in model holding its answer), is sent SIGTERM while the model is answering, and writes exactly one document on stdout, with
 * the option's field in it.
 */
class RunKillTest extends RunKillTestBase {

    /**
     * What a person gets when nobody sets them: the kill budget, 8 seconds (run.kill_budget), and the put-back's, 5 (run.putback_budget).
     * The tests of a stalled kill path give their child a shorter one by the setting, and hold that the path keeps to whatever it is.
     */
    @Test void theKillAndPutBackBudgetsAreEightAndFiveSecondsWhenNobodySetsThem() {
        assertEquals(8_000, RunVerb.killBudgetMs());
        assertEquals(5_000, JobRefs.killBudgetMs());
    }

    /**
     * --no-commit, killed after the job committed and while the model is answering again: the put-back runs on the way out, before the
     * document, which names it; git is as it was when the job began and the work is in the working tree.
     */
    @Test
    void aKillAfterTheJobCommittedPutsGitBackBeforeTheDocument() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = RunNoCommitTest.git(ws, "rev-parse", "HEAD");
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell") ? null
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", RunNoCommitTest.ADD + " && git commit -qam add")))) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                    "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain",
                    "run", "--text", "Add add(a, b).", "--output-format", "json", "--no-session", "-q", "--drive", m.url(), "--model", "stand-in", "--no-commit"));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(ws.toFile()).redirectError(tmp.resolve("stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 60_000;
                while (m.requests().size() < 2 && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(100);
                assertEquals(2, m.requests().size(), "the job committed and the model is answering again: " + Files.readString(tmp.resolve("stderr.txt")));
                assertFalse(start.equals(RunNoCommitTest.git(ws, "rev-parse", "refs/heads/work")), "the commit was made");
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                JsonNode d = RecordingModel.J.readTree(out);
                assertTrue(d.path("interrupted").asBoolean(), out);
                JsonNode b = RunNoCommitTest.entry(d.path("noCommit").path("putBack"), "refs/heads/work");
                assertTrue(b != null && start.equals(b.path("to").asText()), "the document names the put-back: " + d.path("noCommit"));
                assertEquals(start, RunNoCommitTest.git(ws, "rev-parse", "refs/heads/work"), "the branch is back where it was");
                assertEquals("M calc.py", RunNoCommitTest.git(ws, "status", "--porcelain"), "the work is in the working tree");
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }
    }

    /**
     * N5: a git of ours that stalls forever on the kill path. The put-back has a budget (5 s); what is not put back is listed with the
     * command that does it by hand, the document says it did not finish, and no git process of ours outlives the document.
     */
    @Test
    void aStalledPutBackEndsWithinItsBudgetAndSaysWhatIsLeftByHand() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = RunNoCommitTest.git(ws, "rev-parse", "HEAD");
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve("stalling-git")), mark = tmp.resolve("stalled");
        Path pids = tmp.resolve("stalled-pids"), calls = tmp.resolve("git-calls");
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\necho \"$*\" >> '" + calls + "'\ncase \" $* \" in *\" update-ref \"*) echo $$ >> '" + pids + "'; sleep 600 & echo $! >> '" + pids
                + "'; touch '" + mark + "'; wait; exit 1;; esac\nexec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell") ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", RunNoCommitTest.ADD + " && git commit -qam add")))) {
            Process p = child(home, ws, bin, "--text", "Add add(a, b).", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(mark) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(50);
                assertTrue(Files.exists(mark), "the put-back began");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                long took = System.currentTimeMillis() - t0;
                System.out.println("the kill path with a stalled git: " + took + " ms from SIGTERM to the program's end");
                assertTrue(took < RunVerb.killBudgetMs() + MARGIN_MS, "within the kill budget and the margin: " + took + " ms");
                List<JsonNode> docs = documents(p);
                assertEquals(1, docs.size());
                JsonNode nc = docs.get(0).path("noCommit");
                assertFalse(nc.path("finished").asBoolean(true), nc.toString());
                assertEquals("git update-ref refs/heads/work " + start, nc.path("notPutBack").path("refs/heads/work").asText(), nc.toString());
                Thread.sleep(500);
                for (String pid : Files.readAllLines(pids)) assertFalse(ProcessHandle.of(Long.parseLong(pid.strip())).map(ProcessHandle::isAlive).orElse(false),
                        "no git process of ours, nor what it started, outlives the document: " + pid);
                // once the kill path gave up on the put-back no git of ours started, on any thread: the stalled update-ref was the last one
                List<String> started = Files.readAllLines(calls);
                assertTrue(started.get(started.size() - 1).contains("update-ref"), "no git started after the kill path gave up: " + started);
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                if (Files.exists(pids)) for (String pid : Files.readAllLines(pids)) ProcessHandle.of(Long.parseLong(pid.strip())).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    /** N6: a kill during the final check of a continued, kept job with --no-commit: one document, interrupted, and the job as it was before the round. */
    @Test
    void aKillDuringTheFinalCheckLeavesTheJobAsItWas() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        Path mark = tmp.resolve("final-check-running");
        String check = "if [ -f .slow-armed ]; then if [ -f .second ]; then touch '" + mark + "'; sleep 60; else touch .second; fi; fi; true";
        try (RecordingModel m = RunPins.model()) {
            Process one = child(home, ws, null, "--text", RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--no-commit", "--keep", "--task-id", "job-k", "--check", check);
            assertTrue(one.waitFor(90, TimeUnit.SECONDS));
            assertEquals(1, documents(one).size());
            Path kept = home.resolve(".codezaiku/jobs/job-k.json");
            String before = Files.readString(kept);
            Files.writeString(ws.resolve(".slow-armed"), "x\n");
            Process two = child(home, ws, null, "--continue", "job-k", "--text", "Look again.", "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(mark) && System.currentTimeMillis() < until && two.isAlive()) Thread.sleep(50);
                assertTrue(Files.exists(mark), "the final check is running");
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(two.pid())).start().waitFor());
                assertTrue(two.waitFor(60, TimeUnit.SECONDS));
                List<JsonNode> docs = documents(two);
                assertEquals(1, docs.size(), "one document, the kill path's");
                assertTrue(docs.get(0).path("interrupted").asBoolean(), docs.get(0).toString());
                assertEquals(before, Files.readString(kept), "the job is as it was before the round");
            } finally {
                two.descendants().forEach(ProcessHandle::destroyForcibly);
                two.destroyForcibly();
            }
        }
    }

    /**
     * 1d, 3, the status that builds files[], and N6's remainder: the main path has taken the document and its git status stalls for good.
     * The kill path waits for it while the budget lets it, then writes its own: one document, never none, within the kill budget; it
     * says git could not be read for files[], and no git of ours is left.
     */
    @Test
    void aStalledStatusForTheFilesStillGivesOneDocumentInTime() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        Path armed = tmp.resolve("armed"), mark = tmp.resolve("document-under-way"), pids = tmp.resolve("pids");
        // the document's first git call (the repository's top folder) marks its start, lets the polite end the kill path sends its job's
        // processes pass and finishes before the forced one; the git status after it starts after that and stalls for good
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve("stalling-status"));
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\n"
                + "case \" $* \" in *\" rev-parse --show-toplevel \"*) [ -f '" + armed + "' ] && [ ! -f '" + mark + "' ] && { trap '' TERM; touch '" + mark + "'; sleep 0.15; };; esac\n"
                + "case \" $* \" in *\" status --porcelain \"*) if [ -f '" + mark + "' ]; then echo $$ >> '" + pids + "'; sleep 600 & echo $! >> '" + pids + "'; wait; exit 1; fi;; esac\n"
                + "exec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        int[] done = {0};
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            if (!RunPins.called(req, "shell")) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "printf x > notes.txt"));   // a file the ledger does not see
            if (++done[0] >= 2) { try { Files.writeString(armed, ""); } catch (Exception e) { throw new IllegalStateException(e); } }
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            // a kill budget of 3 seconds in place of the 8 a person gets: the stalled status is cut off at the same point of it, sooner
            long budget = 3_000;
            Process p = child(Map.of("CODEZAIKU_RUN_KILL_BUDGET", String.valueOf(budget / 1000)), home, ws, bin,
                    "--text", RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(mark) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(5);
                assertTrue(Files.exists(mark), "the main path was writing its document");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                long took = System.currentTimeMillis() - t0;
                System.out.println("the kill path with a stalled status for files[]: " + took + " ms from SIGTERM to the program's end");
                List<JsonNode> docs = documents(p);
                assertEquals(1, docs.size(), "one document, never none");
                assertTrue(took < budget + MARGIN_MS, "within the kill budget and the margin: " + took + " ms");
                JsonNode d = docs.get(0);
                assertTrue(d.path("interrupted").asBoolean(false), "the kill path's own, the main path's never came: " + d);
                assertFalse(d.path("filesComplete").asBoolean(true), "a shell ran, and git could not be read: " + d);
                assertEquals("ledger (shell ran)", d.path("filesSource").asText(), d.toString());
                assertTrue(d.path("filesNote").asText().contains("git could not be read"), d.toString());
                assertEquals("calc.py", d.path("files").path(0).asText(), "the ledger's: " + d);
                noneAlive(pids);
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                killStalled(pids);
            }
        }
    }
}
