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
class RunKillTest {

    @TempDir Path tmp;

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
     * The kill arrives while the put-back is under way (git's update-ref is made slow here by a stand-in git on PATH that waits, then runs
     * the real one): the put-back's own git is spared and finishes; the branch is where it began, no lock file is left, one document,
     * the kill path's, with the put-back in it; and the round, kept on request, is not kept.
     */
    @Test
    void aKillDuringThePutBackLetsItFinish() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = RunNoCommitTest.git(ws, "rev-parse", "HEAD");
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve("slow-git")), mark = tmp.resolve("put-back-under-way"), killed = tmp.resolve("killed");
        // update-ref waits, so the kill finds the put-back under way; once the kill is sent, the document's own git status waits too, so
        // the kill path's document takes longer than anything the main path would still do (keeping the round, its own document)
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\ncase \" $* \" in *\" update-ref \"*) touch '" + mark + "'; sleep 2;; esac\n"
                + "case \" $* \" in *\" status --porcelain \"*) [ -f '" + killed + "' ] && sleep 3;; esac\nexec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell") ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", RunNoCommitTest.ADD + " && git commit -qam add")))) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                    "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain",
                    "run", "--text", "Add add(a, b).", "--output-format", "json", "--no-session", "-q", "--drive", m.url(), "--model", "stand-in", "--no-commit", "--keep", "--task-id", "job-p"));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(ws.toFile()).redirectError(tmp.resolve("stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(mark) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(50);
                assertTrue(Files.exists(mark), "the put-back began: " + Files.readString(tmp.resolve("stderr.txt")));
                Files.createFile(killed);
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                List<JsonNode> docs = new ArrayList<>();
                try (MappingIterator<JsonNode> it = RecordingModel.J.readerFor(JsonNode.class).readValues(out)) { while (it.hasNext()) docs.add(it.next()); }
                assertEquals(1, docs.size(), "one document: " + out);
                assertEquals(start, RunNoCommitTest.git(ws, "rev-parse", "refs/heads/work"), "the branch is where it began: " + docs.get(0).path("noCommit"));
                try (var locks = Files.walk(ws.resolve(".git"))) { assertTrue(locks.noneMatch(f -> f.toString().endsWith(".lock")), "no lock file is left"); }
                // the program was ending when the put-back returned: the document is the kill path's, and it holds what the put-back did
                JsonNode doc = docs.get(0), nc = doc.path("noCommit");
                assertTrue(doc.path("interrupted").asBoolean(false), "the kill path's document: " + doc);
                assertTrue(nc.path("finished").asBoolean(false), nc.toString());
                boolean branch = false;
                for (JsonNode e : nc.path("putBack")) if ("refs/heads/work".equals(e.path("what").asText()) && start.equals(e.path("to").asText())) branch = true;
                assertTrue(branch, "the branch's put-back, done by the pass the kill found under way: " + nc);
                assertFalse(Files.exists(home.resolve(".codezaiku/jobs/job-p.json")), "a round the kill ended is not kept as a finished round");
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }
    }

    /** What a kill may take past the kill budget (run.kill_budget, 8 s): the JVM's own end after the shutdown hook. */
    static final long MARGIN_MS = 1_000;

    /** The program as a host starts it, in {@code dir}, with this home, PATH first {@code pathFirst} (or none), and {@code args}. */
    Process child(Path home, Path dir, Path pathFirst, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "run", "--output-format", "json", "--no-session", "-q"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectError(tmp.resolve("stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        if (pathFirst != null) pb.environment().put("PATH", pathFirst + ":" + System.getenv("PATH"));
        return pb.start();
    }

    static List<JsonNode> documents(Process p) throws Exception {
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        List<JsonNode> docs = new ArrayList<>();
        try (MappingIterator<JsonNode> it = RecordingModel.J.readerFor(JsonNode.class).readValues(out)) { while (it.hasNext()) docs.add(it.next()); }
        return docs;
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

    @ParameterizedTest
    @ValueSource(strings = {"", "--check|true", "--report", "--rules|Rule one.", "--without|netfunnel", "--max-usd|1", "--keep|--task-id|kill-1", "--no-commit"})
    void aKillDuringTheRunStillWritesOneDocument(String option) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        boolean noCommit = option.equals("--no-commit");
        Path proj = noCommit ? RunNoCommitTest.repo(tmp.resolve("ws"), "work") : RunPins.project(tmp);
        String start = noCommit ? RunNoCommitTest.git(proj, "rev-parse", "HEAD") : null;
        // the model's first answer does something (with --no-commit, a commit); its second never comes while the test runs
        String first = noCommit ? RunNoCommitTest.ADD + " && git commit -qam add" : "echo working";
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell") ? null
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", first)))) {
            if (option.startsWith("--max-usd")) {   // a priced model: the ceiling is in force, the first answer counted against it
                String was = RunPins.homeAt(home);
                try {
                    Config.set("CODEZAIKU_DRIVE", m.url());
                    Config.set("CODEZAIKU_MODEL", "stand-in");
                    Config.set("CODEZAIKU_MODEL_DEFAULT_PRICES", "1/2");
                } finally { RunPins.homeBack(was); }
            }
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                    "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain",
                    "run", "--text", RunPins.TASK, "--output-format", "json", "--no-session", "-q", "--drive", m.url(), "--model", "stand-in"));
            if (!option.isEmpty()) cmd.addAll(List.of(option.split("\\|")));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            Process p = pb.start();
            try {
                long until = System.currentTimeMillis() + 60_000;
                while (m.requests().size() < 2 && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(100);
                assertEquals(2, m.requests().size(), "the model answered once and is answering again: " + Files.readString(tmp.resolve("stderr.txt")));
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the program ended");
                String out;
                try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                List<JsonNode> docs = new ArrayList<>();
                try (MappingIterator<JsonNode> it = RecordingModel.J.readerFor(JsonNode.class).readValues(out)) { while (it.hasNext()) docs.add(it.next()); }
                assertEquals(1, docs.size(), "exactly one document: " + out);
                JsonNode d = docs.get(0);
                assertEquals("failed", d.path("status").asText());
                assertTrue(d.path("interrupted").asBoolean(), d.toString());
                switch (option.isEmpty() ? "" : option.split("\\|")[0]) {
                    case "" -> assertFalse(d.has("check") || d.has("report") || d.has("rules") || d.has("ceiling") || d.has("job") || d.has("noCommit"), d.toString());
                    case "--check" -> { assertEquals("true", d.path("check").path("command").asText()); assertFalse(d.path("check").path("ran").asBoolean(true)); }
                    case "--report" -> assertEquals("the job was ended before the hand-back", d.path("report").path("unavailable").asText(), d.toString());
                    case "--rules" -> assertTrue(d.path("rules").path("standing").path("given").asBoolean(), d.toString());
                    case "--without" -> assertEquals("[\"netfunnel\"]", d.path("rules").path("without").path("programs").toString(), d.toString());
                    case "--max-usd" -> {
                        assertEquals(1.0, d.path("ceiling").path("amount").asDouble());
                        assertTrue(d.path("ceiling").path("spent").asDouble() > 0, "priced, in force: " + d.path("ceiling"));
                        assertFalse(d.path("ceiling").path("stopped").asBoolean(true));
                    }
                    case "--no-commit" -> {
                        JsonNode b = RunNoCommitTest.entry(d.path("noCommit").path("putBack"), "refs/heads/work");
                        assertTrue(b != null && start.equals(b.path("to").asText()), "the put-back is in the document: " + d.path("noCommit"));
                        assertEquals(start, RunNoCommitTest.git(proj, "rev-parse", "refs/heads/work"), "the branch is back");
                    }
                    case "--keep" -> {
                        assertEquals("kill-1", d.path("job").path("id").asText(), d.toString());
                        assertFalse(d.path("job").path("canContinue").asBoolean(true), "a killed round is not kept");
                        String was = RunPins.homeAt(home);
                        try { assertTrue(KeptJobs.take("kill-1").taken(), "its lock went with the process"); KeptJobs.unmark("kill-1"); } finally { RunPins.homeBack(was); }
                    }
                    default -> throw new IllegalStateException(option);
                }
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }
    }

    /**
     * A kill that arrives while the main path is writing its document (it took the document, and the document's own git is slow): the
     * kill path waits for that document to be printed before the program ends. It ended first before, and the program printed nothing.
     * The stand-in git is armed when the model finishes. The document's first git call (the repository's top folder) marks its start,
     * lets the polite end the kill path sends its job's processes pass, and finishes before the forced one; the git status after it
     * starts after the kill path listed the job's processes, and waits 3 s, which nothing ends.
     */
    @Test
    void aKillWhileTheDocumentIsWrittenStillGetsItOut() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve("slow-document-git"));
        Path armed = tmp.resolve("armed"), building = tmp.resolve("document-under-way");
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\n"
                + "case \" $* \" in *\" rev-parse --show-toplevel \"*) [ -f '" + armed + "' ] && [ ! -f '" + building + "' ] && { trap '' TERM; touch '" + building + "'; sleep 0.15; };; esac\n"
                + "case \" $* \" in *\" status --porcelain \"*) [ -f '" + building + "' ] && sleep 3;; esac\n"
                + "exec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        int[] done = {0};
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            if (++done[0] >= 2) { try { Files.writeString(armed, ""); } catch (Exception e) { throw new IllegalStateException(e); } }
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            Process p = child(home, ws, bin, "--text", RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(building) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(5);
                assertTrue(Files.exists(building), "the document was being written");
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                List<JsonNode> docs = documents(p);
                assertEquals(1, docs.size(), "one document, the one the main path was writing");
                assertFalse(docs.get(0).path("interrupted").asBoolean(false), "the main path's document, not the kill path's: " + docs.get(0));
                assertEquals("calc.py", docs.get(0).path("files").path(0).asText(), docs.get(0).toString());
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        }
    }

    /**
     * A stand-in git that, once {@code armed} exists, stalls on calls whose arguments hold {@code stallOn}: it records its own pid and its
     * sleep's, so a test can tell no git of ours outlives the document; every other call is the real git.
     */
    Path stallingGit(String name, String stallOn, Path armed, Path mark, Path pids) throws Exception {
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve(name));
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\ncase \" $* \" in *\"" + stallOn + "\"*) if [ -f '" + armed + "' ]; then echo $$ >> '" + pids
                + "'; sleep 600 & echo $! >> '" + pids + "'; touch '" + mark + "'; wait; exit 1; fi;; esac\nexec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        return bin;
    }

    /** No pid the stand-in recorded is alive: no git of ours outlived the document. */
    static void noneAlive(Path pids) throws Exception {
        Thread.sleep(300);
        if (!Files.exists(pids)) return;
        for (String pid : Files.readAllLines(pids)) assertFalse(ProcessHandle.of(Long.parseLong(pid.strip())).map(ProcessHandle::isAlive).orElse(false),
                "no git process of ours, nor what it started, outlives the document: " + pid);
    }

    static void killStalled(Path pids) throws Exception {
        if (Files.exists(pids)) for (String pid : Files.readAllLines(pids)) ProcessHandle.of(Long.parseLong(pid.strip())).ifPresent(ProcessHandle::destroyForcibly);
    }

    /**
     * 1d, 2 and 3, the listing of refs: the kill arrives while the model is working, and the kill path's own put-back finds the listing of
     * refs stalled. Its reading is no reading: nothing is put back or listed from it, the document says so, it comes within the kill
     * budget, and no git of ours is left.
     */
    @Test
    void aStalledListingOfRefsOnTheKillPathIsNoReading() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        Path armed = tmp.resolve("armed"), mark = tmp.resolve("held"), pids = tmp.resolve("pids");
        Path bin = stallingGit("stalling-listing", " for-each-ref ", armed, mark, pids);
        Path holding = tmp.resolve("model-holding");
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "shell")) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", RunNoCommitTest.ADD + " && git commit -qam add"));
            try { Files.writeString(armed, ""); Files.writeString(holding, ""); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;   // the model holds its answer: the kill finds the job at work
        })) {
            Process p = child(home, ws, bin, "--text", "Add add(a, b).", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(holding) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(Files.exists(holding), "the job was at work");
                String made = RunNoCommitTest.git(ws, "rev-parse", "refs/heads/work");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                long took = System.currentTimeMillis() - t0;
                System.out.println("the kill path with a stalled listing of refs: " + took + " ms from SIGTERM to the program's end");
                assertTrue(Files.exists(mark), "the listing stalled");
                List<JsonNode> docs = documents(p);
                assertEquals(1, docs.size());
                assertTrue(took < RunVerb.killBudgetMs() + MARGIN_MS, "within the kill budget and the margin: " + took + " ms");
                JsonNode nc = docs.get(0).path("noCommit");
                assertFalse(nc.path("finished").asBoolean(true), nc.toString());
                assertTrue(nc.path("endReading").asText().contains("could not be made in the time there was"), nc.toString());
                assertEquals(0, nc.path("moved").size(), nc.toString());
                assertEquals(0, nc.path("putBack").size(), nc.toString());
                assertEquals(made, RunNoCommitTest.git(ws, "rev-parse", "refs/heads/work"), "nothing was put back from no reading");
                noneAlive(pids);
            } finally {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                killStalled(pids);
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
            Process p = child(home, ws, bin, "--text", RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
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
                assertTrue(took < RunVerb.killBudgetMs() + MARGIN_MS, "within the kill budget and the margin: " + took + " ms");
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
