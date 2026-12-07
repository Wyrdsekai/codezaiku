package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code run --no-commit}: at the job's end git is as it was when the job began (the workspace's HEAD, the branch checked out there,
 * its index), the work is in the working tree as unstaged and untracked changes, and the document lists what was put back, from what
 * to what, with the commits the job made, which stay in the object store. Every other ref that moved is listed and left alone. The
 * commands here run without the sandbox (the suite's setting), so this is the reading and the put-back, on every platform.
 */
class RunNoCommitTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
        return out;
    }

    /** A repository with one commit on {@code branch}, its identity set in its own settings. */
    static Path repo(Path dir, String branch) throws Exception {
        Files.createDirectories(dir);
        git(dir, "init", "-q", "-b", branch);
        git(dir, "config", "user.name", "t");
        git(dir, "config", "user.email", "t@example.test");
        Files.writeString(dir.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        Files.writeString(dir.resolve(".gitignore"), "__pycache__/\n");
        git(dir, "add", "-A");
        git(dir, "commit", "-q", "-m", "start");
        return dir;
    }

    /** The workspace: a plain repository on branch work, or a linked worktree on branch work of a repository whose main checkout is on main. */
    Path workspace(String layout) throws Exception {
        if (layout.equals("plain")) return repo(tmp.resolve("ws"), "work");
        Path main = repo(tmp.resolve("main"), "main");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        return tmp.resolve("wt");
    }

    static final String ADD = "printf '\\ndef add(a, b):\\n    return a + b\\n' >> calc.py";

    /** The model: runs {@code command} on its first turn (after {@code meanwhile}), then finishes. */
    static RecordingModel model(String command, Consumer<JsonNode> meanwhile) throws Exception {
        return new RecordingModel(req -> {
            if (!RunPins.called(req, "shell")) {
                if (meanwhile != null) meanwhile.accept(req);
                return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", command));
            }
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        });
    }

    static JsonNode entry(JsonNode list, String what) {
        for (JsonNode e : list) if (what.equals(e.path("what").asText()) || what.equals(e.path("ref").asText())) return e;
        return null;
    }

    @ParameterizedTest(name = "{0} in a {1} repository")
    @CsvSource({"commits,plain", "commits,worktree", "branches,plain", "branches,worktree", "detached,plain", "detached,worktree",
            "stages,plain", "stages,worktree"})
    void gitIsAsItWasWhenTheJobBeganAndTheWorkIsInTheWorkingTree(String task, String layout) throws Exception {
        Path ws = workspace(layout);
        String start = git(ws, "rev-parse", "HEAD");
        String command = switch (task) {
            case "commits" -> ADD + " && git add -A && git commit -q -m add";
            case "branches" -> "git checkout -q -b feature && " + ADD + " && git add -A && git commit -q -m add";
            case "detached" -> "git checkout -q --detach && " + ADD + " && git commit -qam add";
            default -> ADD + " && git add calc.py";
        };
        try (RecordingModel m = model(command, null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            assertTrue(RecordingModel.userText(m.requests().get(0)).contains(
                    "This job leaves its work in the working tree, uncommitted: whoever gave the task commits it."));
            String said = m.requests().get(1).toString();
            assertFalse(said.contains("fatal"), "the job's own git did its work (no sandbox here): " + said);

            assertEquals("refs/heads/work", git(ws, "symbolic-ref", "HEAD"), "HEAD names the branch it named");
            assertEquals(start, git(ws, "rev-parse", "refs/heads/work"), "the branch is where it was");
            assertEquals("", git(ws, "diff", "--cached", "--name-only"), "nothing staged: the index is as it was");
            assertEquals("M calc.py", git(ws, "status", "--porcelain"), "the work is in the working tree, unstaged");
            assertTrue(Files.readString(ws.resolve("calc.py")).contains("def add(a, b)"));

            JsonNode nc = r.doc().path("noCommit");
            assertTrue(nc.path("repository").asBoolean(), nc.toString());
            JsonNode putBack = nc.path("putBack");
            assertNotNull(entry(putBack, "index"), "the index was put back: " + nc);
            List<String> made = new ArrayList<>();
            switch (task) {
                case "commits" -> {
                    JsonNode b = entry(putBack, "refs/heads/work");
                    assertNotNull(b, nc.toString());
                    assertEquals(start, b.path("to").asText());
                    assertEquals(1, b.path("commits").size());
                    made.add(b.path("commits").get(0).asText());
                    assertEquals(b.path("from").asText(), made.get(0));
                }
                case "branches" -> {
                    JsonNode h = entry(putBack, "HEAD");
                    assertEquals("refs/heads/feature", h.path("from").asText(), nc.toString());
                    assertEquals("refs/heads/work", h.path("to").asText());
                    made.add(h.path("commits").get(0).asText());
                    JsonNode f = entry(nc.path("moved"), "refs/heads/feature");
                    assertNotNull(f, "the branch the job made is listed and left alone: " + nc);
                    assertTrue(f.path("from").isNull());
                    assertEquals(made.get(0), git(ws, "rev-parse", "refs/heads/feature"));
                }
                case "detached" -> {
                    JsonNode h = entry(putBack, "HEAD");
                    assertEquals("refs/heads/work", h.path("to").asText(), nc.toString());
                    made.add(h.path("commits").get(0).asText());
                    assertEquals(made.get(0), h.path("from").asText());
                }
                default -> {
                    assertEquals(1, putBack.size(), "only the index: " + nc);
                    assertEquals(0, nc.path("moved").size());
                }
            }
            for (String c : made) assertEquals("commit", git(ws, "cat-file", "-t", c), "the job's commit stays in the object store");
            assertTrue(r.doc().path("files").toString().contains("calc.py"), r.doc().toString());
            // noCommit came after every field older than it; round 7's leftRunning, newer, comes after it (RunPins.keysBeforeWebAndLeftRunning)
            List<String> older = RunPins.keysBeforeWebAndLeftRunning(r.doc());
            assertEquals("noCommit", older.get(older.size() - 1));
        }
    }

    @Test void aBranchSomeoneElseMovesDuringTheJobIsListedAndLeftAlone() throws Exception {
        Path ws = workspace("worktree"), main = tmp.resolve("main");
        String[] moved = new String[1];
        try (RecordingModel m = model(ADD + " && git commit -qam add", req -> {
            try {   // the person commits in the main checkout while the job runs
                Files.writeString(main.resolve("notes.txt"), "the person's own work\n");
                git(main, "add", "notes.txt");
                git(main, "commit", "-q", "-m", "the person's commit");
                moved[0] = git(main, "rev-parse", "HEAD");
            } catch (Exception e) { throw new IllegalStateException(e); }
        })) {
            String mainStart = git(main, "rev-parse", "HEAD");
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            assertEquals(moved[0], git(main, "rev-parse", "refs/heads/main"), "the person's commit is where they put it");
            JsonNode nc = r.doc().path("noCommit");
            JsonNode listed = entry(nc.path("moved"), "refs/heads/main");
            assertNotNull(listed, nc.toString());
            assertEquals(mainStart, listed.path("from").asText());
            assertEquals(moved[0], listed.path("to").asText());
            assertNull(entry(nc.path("putBack"), "refs/heads/main"));
            assertNotNull(entry(nc.path("putBack"), "refs/heads/work"), "the job's own branch was put back: " + nc);
        }
    }

    @Test void aStashMadeDuringTheJobIsSaidInWords() throws Exception {
        Path ws = workspace("plain");
        try (RecordingModel m = model(ADD + " && git stash -q", null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            JsonNode nc = r.doc().path("noCommit");
            String stash = git(ws, "rev-parse", "refs/stash");
            assertTrue(nc.path("stash").asText().startsWith("Work may be in a stash: refs/stash is at " + stash + ", made during the job"), nc.toString());
            assertNotNull(entry(nc.path("moved"), "refs/stash"));
            assertEquals("", git(ws, "status", "--porcelain"), "the work is in the stash, not the working tree, and the document says so");
        }
    }

    @Test void aFolderThatIsNoRepositorySaysSo() throws Exception {
        Path ws = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(ws, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--no-commit");
            assertFalse(r.doc().path("noCommit").path("repository").asBoolean(true), r.doc().toString());
        }
    }

    @Test void withoutTheOptionNothingIsPutBackAndNoFieldIsAdded() throws Exception {
        Path ws = workspace("plain");
        String start = git(ws, "rev-parse", "HEAD");
        try (RecordingModel m = model(ADD + " && git commit -qam add", null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in");
            assertFalse(r.doc().has("noCommit"));
            assertFalse(start.equals(git(ws, "rev-parse", "HEAD")), "the job's commit stands, as before");
            assertFalse(RecordingModel.userText(m.requests().get(0)).contains("uncommitted"));
        }
    }

    /** A repository on work with two commits (calc.py, then notes.txt), and a branch other from the first: one commit that adds other.txt, one that changes calc.py. */
    Path withHistory() throws Exception {
        Path ws = repo(tmp.resolve("ws"), "work");
        git(ws, "checkout", "-q", "-b", "other");
        Files.writeString(ws.resolve("other.txt"), "other\n");
        git(ws, "add", "other.txt");
        git(ws, "commit", "-q", "-m", "other file");
        Files.writeString(ws.resolve("calc.py"), "def sub(a, b):\n    return b - a\n");
        git(ws, "commit", "-qam", "other calc");
        git(ws, "checkout", "-q", "work");
        Files.writeString(ws.resolve("notes.txt"), "notes\n");
        git(ws, "add", "notes.txt");
        git(ws, "commit", "-q", "-m", "two");
        return ws;
    }

    /** Operations the job leaves in progress are forgotten: git status names none, and the caller's own commit is an ordinary one. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"merge", "rebase", "cherry-pick"})
    void anOperationTheJobLeftInProgressIsForgotten(String op) throws Exception {
        Path ws = withHistory();
        String start = git(ws, "rev-parse", "HEAD");
        String command = switch (op) {
            case "merge" -> ADD + " && git merge --no-commit --no-ff other~1";   // the commit that adds other.txt only
            case "rebase" -> "GIT_SEQUENCE_EDITOR=\"sed -i -e 's/^pick/edit/'\" git rebase -q -i HEAD~1; " + ADD;
            default -> ADD + " && git commit -qam add && git cherry-pick other";   // conflicts on calc.py
        };
        try (RecordingModel m = model(command, null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            JsonNode nc = r.doc().path("noCommit");
            assertTrue(nc.path("forgotten").toString().contains("\"operation\":\"" + op + "\""), nc.toString());
            for (String f : List.of("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply", "sequencer"))
                assertFalse(Files.exists(ws.resolve(".git").resolve(f)), f + " is left: " + nc);
            String status = git(ws, "status");
            for (String w : List.of("rebase", "merging", "cherry-pick", "unmerged")) assertFalse(status.toLowerCase().contains(w), status);
            assertEquals("refs/heads/work", git(ws, "symbolic-ref", "HEAD"));
            assertEquals(start, git(ws, "rev-parse", "HEAD"));
            assertTrue(Files.readString(ws.resolve("calc.py")).contains("def add(a, b)"), "the working tree holds the job's files");
            git(ws, "commit", "-qam", "the caller's own");
            assertEquals(2, git(ws, "rev-list", "--parents", "-n", "1", "HEAD").split(" ").length, "an ordinary commit with one parent");
        }
    }

    /** A workspace that is a folder inside a repository: with no sandbox, the put-back works from the repository's root as git finds it. */
    @Test void aWorkspaceInsideARepositoryIsPutBackFromTheRepositorysRoot() throws Exception {
        Path top = repo(tmp.resolve("top"), "work");
        Path ws = Files.createDirectories(top.resolve("sub"));
        Files.writeString(ws.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        git(top, "add", "-A");
        git(top, "commit", "-q", "-m", "sub");
        String start = git(top, "rev-parse", "HEAD");
        try (RecordingModel m = model(ADD + " && git commit -qam add", null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            JsonNode nc = r.doc().path("noCommit");
            assertTrue(nc.path("repository").asBoolean(), nc.toString());
            assertNotNull(entry(nc.path("putBack"), "refs/heads/work"), nc.toString());
            assertEquals(start, git(top, "rev-parse", "refs/heads/work"));
            assertFalse(nc.path("confined").asBoolean(true), "no sandbox here, and the document says so");
            assertTrue(nc.path("note").asText().startsWith("the job's commands were not confined by a sandbox"), nc.toString());
        }
        Path state = tmp.resolve("home/.codezaiku/no-commit");
        try (var left = Files.list(state)) { assertEquals(0, left.count(), "the copy of the index goes with the job"); }
    }

    /** 5: the last check runs code of the job too, so it runs before the end reading: a stash it makes is seen and said. */
    @Test void whatTheLastCheckDoesToGitIsSeenByTheEndReading() throws Exception {
        Path ws = workspace("plain");
        try (RecordingModel m = model(ADD, null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit",
                    "--check", "git stash -q -u; true");
            JsonNode nc = r.doc().path("noCommit");
            assertTrue(nc.path("stash").asText().startsWith("Work may be in a stash: refs/stash is at " + git(ws, "rev-parse", "refs/stash")), nc.toString());
            assertNotNull(entry(nc.path("moved"), "refs/stash"), nc.toString());
        }
    }

    /** N1: forgetting a rebase that autostashed saves the stash; the end reading comes after the forgetting, and the document says so. */
    @Test void aRebaseWithAnAutostashLeftInProgressIsForgottenAndItsStashIsSaid() throws Exception {
        Path ws = withHistory();
        try (RecordingModel m = model(ADD + "; GIT_SEQUENCE_EDITOR=\"sed -i -e 's/^pick/edit/'\" git rebase -q -i --autostash HEAD~1", null)) {
            RunPins.Ran r = RunPins.run(ws, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
            JsonNode nc = r.doc().path("noCommit");
            String stash = git(ws, "rev-parse", "refs/stash");
            assertTrue(nc.path("stash").asText().startsWith("Work is in a stash: refs/stash is at " + stash + ", saved when the rebase the job left in progress was forgotten"), nc.toString());
            assertFalse(Files.exists(ws.resolve(".git/rebase-merge")));
            git(ws, "stash", "pop");
            assertTrue(Files.readString(ws.resolve("calc.py")).contains("def add(a, b)"), "the work comes back from the stash");
        }
    }

    static void assertNull(Object o) { assertTrue(o == null, String.valueOf(o)); }
}
