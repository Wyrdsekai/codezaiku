package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.exec.Sandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The reading and the put-back of {@code --no-commit}, on their own: no hook runs, the repository above a workspace, a thousand refs, the sandbox's part. */
class JobRefsTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { Sandbox.forTests(null); Sandbox.loginForTests(null); RunPins.homeBack(realHome); }

    static String git(Path dir, String... args) throws Exception { return RunNoCommitTest.git(dir, args); }

    @Test void thePutBackRunsNoHookOfTheRepositorys() throws Exception {
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = git(ws, "rev-parse", "HEAD");
        JobRefs refs = JobRefs.begin(ws);
        Files.writeString(ws.resolve("calc.py"), "changed\n");
        git(ws, "commit", "-qam", "the job's");
        Path hooks = Files.createDirectories(tmp.resolve("hooks")), marker = tmp.resolve("hook-ran");
        Path hook = Files.writeString(hooks.resolve("reference-transaction"), "#!/bin/sh\ntouch '" + marker + "'\n");
        assertTrue(hook.toFile().setExecutable(true));
        git(ws, "config", "core.hooksPath", hooks.toString());   // a hook the job planted, by the repository's settings
        refs.end(60_000);
        JsonNode doc = refs.document();
        assertEquals(start, git(ws, "rev-parse", "refs/heads/work"), doc.toString());
        assertFalse(Files.exists(marker), "no hook ran on the put-back");
    }

    /**
     * A plain repository whose .git the job moved aside and replaced by a link: the index is not put back through it (outside the
     * sandbox it could delete or write a file named index in any folder), and the document says why.
     */
    @Test void theIndexIsNotPutBackThroughADotGitTheJobMadeALink() throws Exception {
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        JobRefs refs = JobRefs.begin(ws);
        Files.writeString(ws.resolve("new.py"), "x = 1\n");
        git(ws, "add", "new.py");                                            // the job staged something: the index differs
        Path moved = ws.resolve("sub/real.git");
        Files.createDirectories(moved.getParent());
        Files.move(ws.resolve(".git"), moved);
        Files.createSymbolicLink(ws.resolve(".git"), Path.of("sub/real.git"));
        byte[] staged = Files.readAllBytes(moved.resolve("index"));
        refs.end(60_000);
        JsonNode doc = refs.document();
        JsonNode index = null;
        for (JsonNode e : doc.path("putBack")) if ("index".equals(e.path("what").asText())) index = e;
        assertTrue(index != null && index.path("failed").asBoolean(false), doc.toString());
        assertEquals("the index was not put back: the way to the repository's folder " + ws.toRealPath().resolve(".git") + " passes a link a command made ("
                + ws.toRealPath().resolve(".git") + "), so CodeZaiku did not write there", index.path("why").asText(), doc.toString());
        assertArrayEquals(staged, Files.readAllBytes(moved.resolve("index")), "nothing written through the link");
    }

    @Test void aWorkspaceInsideARepositoryUnderASandboxSaysWhatIsTrue() throws Exception {
        Path top = RunNoCommitTest.repo(tmp.resolve("top"), "work");
        Path ws = Files.createDirectories(top.resolve("sub"));
        Sandbox.forTests(new Sandbox.Found(Sandbox.Kind.LANDLOCK, null, 8, true, "/usr/bin/python3"));
        JobRefs r0 = JobRefs.begin(ws);
        r0.end(60_000);
        JsonNode doc = r0.document();
        assertTrue(doc.path("repository").asBoolean(), "never \"no git repository\" for a workspace that is in one");
        assertEquals("the repository's own folder (" + top.resolve(".git") + ") lies outside the workspace, so the job's commands could not write it (the sandbox)",
                doc.path("refsClosed").asText());
    }

    /** The end reading and the put-back with a thousand refs: one listing of refs, a handful of processes; the figure is printed. */
    @Test void aThousandRefsAreReadOnceAndPutBackQuickly() throws Exception {
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String head = git(ws, "rev-parse", "HEAD");
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < 1000; i++) in.append("create refs/heads/b").append(i).append(' ').append(head).append('\n');
        Process p = new ProcessBuilder("git", "update-ref", "--stdin").directory(ws.toFile()).start();
        p.getOutputStream().write(in.toString().getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0);
        JobRefs refs = JobRefs.begin(ws);
        Files.writeString(ws.resolve("calc.py"), "changed\n");
        git(ws, "commit", "-qam", "the job's");
        long t0 = System.nanoTime();
        refs.end(60_000);
        JsonNode doc = refs.document();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("no-commit end reading and put-back, 1,002 refs: " + ms + " ms");
        assertEquals(head, git(ws, "rev-parse", "refs/heads/work"), doc.toString());
        assertTrue(ms < 5_000, "the end of a job in a repository with a thousand refs: " + ms + " ms");
    }

    /** Where this machine has a sandbox: the put-back's own records are out of a job's commands' reach, and a branch someone else moves under closed refs is left. */
    @Test void underThisMachinesSandbox() throws Exception {
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        Path main = RunNoCommitTest.repo(tmp.resolve("main"), "main");
        git(main, "worktree", "add", "-q", "-b", "work", tmp.resolve("wt").toString());
        Path wt = tmp.resolve("wt");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        JobRefs refs = JobRefs.begin(wt);
        assertNotNull(refs.refsClosed, "the refs are closed to the job's commands");
        Path state = tmp.resolve("home/.codezaiku/no-commit");
        Process p = Sandbox.in(wt).shell("touch '" + state.resolve("planted") + "'; echo rc=$?; ls '" + state + "'; echo rc=$?").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertFalse(out.contains("rc=0"), "a command of the job can neither write nor read there: " + out);
        assertFalse(Files.exists(state.resolve("planted")));

        String start = git(wt, "rev-parse", "HEAD");
        Files.writeString(main.resolve("x.txt"), "someone else's\n");
        git(main, "add", "x.txt");
        git(main, "commit", "-q", "-m", "someone else's");
        String theirs = git(main, "rev-parse", "HEAD");
        git(main, "update-ref", "refs/heads/work", theirs, start);   // someone else moves the worktree's branch while the job runs
        refs.end(60_000);
        JsonNode doc = refs.document();
        assertEquals(theirs, git(wt, "rev-parse", "refs/heads/work"), "left where they put it: " + doc);
        boolean listed = false;
        for (JsonNode m : doc.path("moved")) listed |= m.path("ref").asText().equals("refs/heads/work");
        assertTrue(listed, doc.toString());
        for (JsonNode e : doc.path("putBack")) assertFalse(e.path("what").asText().equals("refs/heads/work"), doc.toString());
        assertTrue(doc.path("confined").asBoolean());
    }

    /** N2: the document is the whole account: a second pass after one that did not finish keeps what the first put back. */
    @Test void theDocumentKeepsWhatEveryPassDid() throws Exception {
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = git(ws, "rev-parse", "HEAD");
        JobRefs refs = JobRefs.begin(ws);
        Files.writeString(ws.resolve("calc.py"), "changed\n");
        git(ws, "commit", "-qam", "the job's");
        String made = git(ws, "rev-parse", "HEAD");
        git(ws, "add", "-A");
        Files.writeString(ws.resolve("staged.txt"), "x\n");
        git(ws, "add", "staged.txt");
        Path copy;
        try (var w = Files.walk(tmp.resolve("home/.codezaiku/no-commit"))) { copy = w.filter(p -> p.getFileName().toString().equals("index")).findFirst().orElseThrow(); }
        Path aside = Files.move(copy, tmp.resolve("index-aside"));   // the first pass cannot put the index back
        refs.end(60_000);
        JsonNode first = refs.document();
        assertFalse(first.path("finished").asBoolean(true), first.toString());
        assertTrue(first.path("notPutBack").has("index"), first.toString());
        Files.move(aside, copy);
        refs.end(60_000);
        JsonNode doc = refs.document();
        assertTrue(doc.path("finished").asBoolean(), doc.toString());
        JsonNode branch = null;
        for (JsonNode e : doc.path("putBack")) if (e.path("what").asText().equals("refs/heads/work")) branch = e;
        assertNotNull(branch, "the first pass's put-back of the branch is still in the document: " + doc);
        assertEquals(made, branch.path("commits").get(0).asText());
        assertEquals(start, git(ws, "rev-parse", "refs/heads/work"));
        assertEquals("", git(ws, "diff", "--cached", "--name-only"), "the index put back by the second pass");
        // 1d, 4: one entry per thing, its final outcome: the index failed in the first pass and went back in the second
        int indexEntries = 0;
        JsonNode index = null;
        for (JsonNode e : doc.path("putBack")) if (e.path("what").asText().equals("index")) { indexEntries++; index = e; }
        assertEquals(1, indexEntries, "the index once: " + doc.path("putBack"));
        assertFalse(index.path("failed").asBoolean(false), index.toString());
        assertEquals(2, index.path("pass").asInt(), index.toString());
        assertTrue(index.path("note").asText().contains("second pass"), index.toString());
    }

    /**
     * 1d, 2: an end reading that could not be made (here every git call of it fails: the job left the repository's packed-refs file
     * unreadable) is no reading. Nothing is listed as moved or vanished from it, nothing is put back from it, the put-back did not
     * finish, and the document says so with the start's own figures and the commands that show and restore them.
     */
    @Test void anEndReadingThatCouldNotBeMadeTouchesNothingAndSaysSo() throws Exception {
        Path ws = RunNoCommitTest.repo(tmp.resolve("ws"), "work");
        String start = git(ws, "rev-parse", "HEAD");
        git(ws, "branch", "other");
        JobRefs refs = JobRefs.begin(ws);
        Files.writeString(ws.resolve("calc.py"), "changed\n");
        git(ws, "commit", "-qam", "the job's");
        String made = git(ws, "rev-parse", "HEAD");
        git(ws, "pack-refs", "--all");
        Path packed = ws.resolve(".git/packed-refs");
        String kept = Files.readString(packed);
        Files.writeString(packed, kept + "garbage line\n");
        refs.end(60_000);
        JsonNode doc = refs.document();
        assertFalse(doc.path("finished").asBoolean(true), doc.toString());
        assertEquals(0, doc.path("moved").size(), "nothing moved or vanished from no reading: " + doc);
        assertEquals(0, doc.path("putBack").size(), "nothing put back from it: " + doc);
        String said = doc.path("endReading").asText();
        assertTrue(said.contains("could not be made in the time there was") && said.contains("refs/heads/work at " + start), said);
        assertTrue(doc.path("notPutBack").path("refs/heads/work").asText().equals("git update-ref refs/heads/work " + start), doc.toString());
        Files.writeString(packed, kept);
        assertEquals(made, git(ws, "rev-parse", "refs/heads/work"), "the branch was left where the job put it");
    }
}
