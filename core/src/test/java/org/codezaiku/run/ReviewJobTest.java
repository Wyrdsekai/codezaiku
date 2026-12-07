package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import org.codezaiku.ChildOutput;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.redact.Redactor;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
 * 7: {@code review} as a job with a document. Each test runs the review as a host does (a program of its own) against a stand-in model on
 * the loopback, and reads its one document.
 *
 * <p>oss-scan: synthetic-credentials: the key blocks in it are made up for this test and opens nothing.
 */
class ReviewJobTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    /** The one document on stdout; fails on anything else there. */
    static JsonNode only(String stdout) throws Exception {
        List<JsonNode> docs = new ArrayList<>();
        try (MappingIterator<JsonNode> it = RecordingModel.J.readerFor(JsonNode.class).readValues(stdout)) { while (it.hasNext()) docs.add(it.next()); }
        assertEquals(1, docs.size(), "stdout carries exactly one document: " + stdout);
        return docs.get(0);
    }

    /** A model that reports each finding given in turn ({severity, file, code, problem}), then finishes. */
    static RecordingModel reporting(String[]... findings) throws Exception {
        return new RecordingModel(req -> {
            int n = 0;
            for (JsonNode m : req.path("messages")) if ("assistant".equals(m.path("role").asText()))
                for (JsonNode c : m.path("tool_calls")) if ("report_finding".equals(c.path("function").path("name").asText())) n++;
            if (n < findings.length) return RecordingModel.calls("report_finding", RecordingModel.J.createObjectNode().put("severity", findings[n][0])
                    .put("file", findings[n][1]).put("existing_code", findings[n][2]).put("problem", findings[n][3]));
            return RecordingModel.calls("task_done", "{\"summary\":\"done\"}");
        });
    }

    @Test void anUncommittedChangeWithABriefIsReviewedIntoOneDocument() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Files.writeString(proj.resolve(".gitignore"), "secret.txt\n");
        RunNoCommitTest.git(proj, "add", ".gitignore");
        RunNoCommitTest.git(proj, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "-m", "ignore");   // calc.py's change stays uncommitted
        Files.writeString(proj.resolve("door.py"), "def open_door(key):\n    return True\n");   // new, untracked
        Files.writeString(proj.resolve("secret.txt"), "ignored by the project\n");
        String indexBefore = RunNoCommitTest.git(proj, "ls-files", "-s");
        try (RecordingModel m = reporting(new String[]{"high", "door.py", "    return True", "any key opens the door"},
                new String[]{"high", "calc.py", "    return a * b", "add multiplies"},
                new String[]{"low", "calc.py", "nothing = like_this()", "a quote that is nowhere"})) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted",
                    "--brief", "the front door: is there a new way in without a key", "--output-format", "json", "-q", "--drive", m.url(),
                    "--model", "stand-in", "--task-id", "rev-1");
            JsonNode d = only(r.stdout());
            assertEquals(0, r.exit(), d.toString());
            assertEquals("reviewed", d.path("status").asText());
            assertEquals("rev-1", d.path("taskId").asText());
            assertEquals(2, d.path("findings").size(), d.toString());
            JsonNode door = d.path("findings").get(0).path("file").asText().equals("door.py") ? d.path("findings").get(0) : d.path("findings").get(1);
            assertEquals(2, door.path("startLine").asInt(), door.toString());
            assertEquals("new", door.path("side").asText());
            assertEquals("    return True", door.path("snippet").asText());
            assertEquals(1, d.path("unplaced").size(), "a finding that could not be placed is apart, never among the placed");
            JsonNode rev = d.path("reviewed");
            assertEquals("the working tree against HEAD, new files included", rev.path("scope").asText());
            assertEquals("[\"calc.py\",\"door.py\"]", rev.path("changedFiles").toString(), "the new file taken in, the ignored one left out: " + rev);
            assertEquals("whole", rev.path("shown").asText());
            assertTrue(rev.path("brief").asBoolean());
            assertEquals("[]", d.path("files").toString(), "the review changed nothing: " + d);
            assertEquals(indexBefore, RunNoCommitTest.git(proj, "ls-files", "-s"), "the index as it was");
            StringBuilder all = new StringBuilder();
            for (JsonNode q : m.requests()) all.append(RecordingModel.userText(q)).append(RecordingModel.systemText(q));
            String asked = all.toString();
            assertTrue(asked.contains("the front door: is there a new way in without a key"), "the brief is put before the model");
            assertTrue(asked.contains("+def open_door(key):"), "the new file is in the change shown");
            assertFalse(asked.contains("ignored by the project"));
        }
    }

    @Test void aRangeIsTheChangeGitMeansByIt() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        RunPins.gitCommitAll(proj, "add");
        Files.writeString(proj.resolve("later.py"), "x = 1\n");   // after the range: not in it
        try (RecordingModel m = reporting()) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "HEAD~1..HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = only(r.stdout());
            assertEquals("git diff HEAD~1..HEAD", d.path("reviewed").path("scope").asText());
            assertEquals("[\"calc.py\"]", d.path("reviewed").path("changedFiles").toString());
            assertEquals(4, d.path("reviewed").path("linesAdded").asInt(), d.toString());
        }
    }

    /** A range git cannot make a diff of fails the review in git's words, before any model call: it is never reviewed as no change. */
    @Test void aRangeGitCannotDiffFailsTheReview() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        RunPins.gitCommitAll(proj, "add");
        try (RecordingModel m = reporting()) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "no-such-ref..HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = only(r.stdout());
            assertEquals("failed", d.path("status").asText(), d.toString());
            assertTrue(d.path("error").asText().startsWith("git could not make the diff of no-such-ref..HEAD (exit 128"), d.path("error").asText());
            assertEquals(List.of(), m.requests(), "no model call");
        }
    }

    /** The options a run takes, by the same code: rules in the prompt, the programs it is without, a ceiling, the turn limit. */
    @Test void theOptionsOfARunHoldForAReview() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = reporting(new String[]{"high", "calc.py", "    return a * b", "add multiplies"})) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in", "--rules", "Name the function in every finding.", "--without", "netfunnel",
                    "--max-usd", "1", "--max-turns", "1");
            JsonNode d = only(r.stdout());
            assertTrue(m.requests().stream().anyMatch(q -> RecordingModel.systemText(q).contains("Name the function in every finding.")), "the rules are in the prompt");
            assertEquals("[\"netfunnel\"]", d.path("rules").path("without").path("programs").toString(), d.toString());
            assertEquals(1.0, d.path("ceiling").path("amount").asDouble(), d.toString());
            assertEquals("incomplete", d.path("status").asText(), "one turn, and the review had not finished: " + d);
            assertEquals(2, r.exit());
            assertEquals(1, d.path("findings").size(), "what it found so far is in the document");
            assertTrue(d.path("noCommit").path("repository").asBoolean(), "no ref moves: --no-commit's hold, always: " + d.path("noCommit"));
        }
    }

    @Test void anOptionOfRunAloneIsRefusedInASentence() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--keep");
        assertEquals(2, r.exit());
    }

    /**
     * A review writes nothing, and the machine shows it: where commands are sandboxed its commands may only read the project, so a
     * write the read-only shell's words do not catch fails, and git's reading of the workspace says nothing changed.
     */
    @Test void aReviewsCommandsCannotWriteTheProject() throws Exception {
        // any sandbox: Landlock's, or macOS's (round 8: Linux alone before; a reading job's rules are the same on a Mac)
        Assumptions.assumeTrue(Sandbox.probe().on(), "a sandbox on this machine");
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "python3 -c \"open('w.txt', 'w').write('x')\"; echo rc=$?")))) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.reviewSandboxed(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = only(r.stdout());
            assertFalse(Files.exists(proj.resolve("w.txt")), "the write failed: " + m.requests().get(m.requests().size() - 1));
            assertEquals("[]", d.path("files").toString(), d.toString());
            assertTrue(d.path("readOnly").asText().contains("read-only to the job's commands"), d.toString());
        }
    }

    /** A review that is killed still says what it found so far, in its one document. */
    @Test void aKilledReviewSaysWhatItFoundSoFar() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Path holding = tmp.resolve("holding");
        try (RecordingModel m = new RecordingModel(req -> {
            int n = 0;
            for (JsonNode msg : req.path("messages")) for (JsonNode c : msg.path("tool_calls")) if ("report_finding".equals(c.path("function").path("name").asText())) n++;
            if (n == 0) return RecordingModel.calls("report_finding", RecordingModel.J.createObjectNode().put("severity", "high").put("file", "calc.py")
                    .put("existing_code", "    return a * b").put("problem", "add multiplies"));
            try { Files.writeString(holding, ""); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;
        })) {
            Process p = ReviewNoOptionPinTest.start(home, proj, false, proj.toString(), "HEAD", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(holding) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(Files.exists(holding));
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                String out;
                out = ChildOutput.all(p, 30_000);
                JsonNode d = only(out);
                assertTrue(d.path("interrupted").asBoolean(), d.toString());
                assertEquals(1, d.path("findings").size(), "the finding reported before the kill: " + d);
                assertFalse(d.path("noCommit").has("notPutBack"), "a job that cannot write has nothing to put back, killed or not: " + d.path("noCommit"));
                assertEquals(JobRefs.READS_ONLY, d.path("noCommit").path("note").asText());
            } finally { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }

    /**
     * 2b, 1: a job that cannot write puts nothing back. While a review runs, somebody else commits and then stages a file: afterwards
     * their commit and their staging are as they made them, with the sandbox and without, and the document lists the branch as moved,
     * with nothing to put back by hand.
     */
    @Test void aReviewPutsNothingBackOfWhatSomebodyElseDid() throws Exception {
        for (boolean sandboxed : new boolean[]{false, true}) {
            if (sandboxed && !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) continue;
            Path home = Files.createDirectories(tmp.resolve("review-home-" + sandboxed));
            Path proj = ReviewNoOptionPinTest.changedProject(tmp.resolve("p-" + sandboxed));
            String start = RunNoCommitTest.git(proj, "rev-parse", "HEAD");
            boolean[] done = {false};
            try (RecordingModel m = new RecordingModel(req -> {
                if (!done[0]) {   // somebody else, in the same checkout, while the review runs
                    done[0] = true;
                    try {
                        Files.writeString(proj.resolve("theirs.txt"), "theirs\n");
                        RunNoCommitTest.git(proj, "add", "theirs.txt");
                        RunNoCommitTest.git(proj, "-c", "user.name=s", "-c", "user.email=s@example.test", "commit", "-q", "-m", "theirs");
                        Files.writeString(proj.resolve("staged.txt"), "staged\n");
                        RunNoCommitTest.git(proj, "add", "staged.txt");
                    } catch (Exception e) { throw new IllegalStateException(e); }
                }
                return RecordingModel.calls("task_done", "{\"summary\":\"Nothing to report.\"}");
            })) {
                String[] args = {proj.toString(), "--uncommitted", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in"};
                ReviewNoOptionPinTest.Reviewed r = sandboxed ? ReviewNoOptionPinTest.reviewSandboxed(home, proj, args) : ReviewNoOptionPinTest.review(home, proj, args);
                JsonNode d = only(r.stdout());
                String theirs = RunNoCommitTest.git(proj, "rev-parse", "HEAD");
                assertFalse(theirs.equals(start), "their commit is where they made it (sandboxed " + sandboxed + "): " + d.path("noCommit"));
                assertEquals("theirs", RunNoCommitTest.git(proj, "log", "-1", "--format=%s"));
                assertEquals("staged.txt", RunNoCommitTest.git(proj, "diff", "--cached", "--name-only"), "their staging as they made it");
                JsonNode nc = d.path("noCommit");
                assertEquals(JobRefs.READS_ONLY, nc.path("note").asText(), nc.toString());
                assertEquals(0, nc.path("putBack").size(), nc.toString());
                assertFalse(nc.has("notPutBack"), "nothing to put back by hand: " + nc);
                boolean listed = false;
                for (JsonNode mv : nc.path("moved")) if (mv.path("ref").asText().equals("refs/heads/main") && start.equals(mv.path("from").asText()) && theirs.equals(mv.path("to").asText())) listed = true;
                assertTrue(listed, "the branch listed as moved by somebody else: " + nc);
            }
        }
    }

    /**
     * 2c, 2: a review of a folder inside a repository, under the sandbox, says what --no-commit says for that case (the repository's own
     * folder lies outside the workspace), not that there is no repository.
     */
    @Test void aReviewOfAFolderInsideARepositorySaysWhereTheRepositoryIs() throws Exception {
        // any sandbox: Landlock's, or macOS's (round 8: Linux alone before; a reading job's rules are the same on a Mac)
        Assumptions.assumeTrue(Sandbox.probe().on(), "a sandbox on this machine");
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Path sub = Files.createDirectories(proj.resolve("lib"));
        Files.writeString(sub.resolve("util.py"), "def util():\n    return 1\n");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = only(ReviewNoOptionPinTest.reviewSandboxed(home, sub, sub.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in").stdout());
            JsonNode nc = d.path("noCommit");
            assertTrue(nc.path("repository").asBoolean(), nc.toString());
            assertTrue(nc.path("refsClosed").asText().contains("lies outside the workspace, so the job's commands could not write it"), nc.toString());
            assertEquals(JobRefs.READS_ONLY, nc.path("note").asText());
        }
    }

    /**
     * A finding placed in its file, outside the change (the fallback that reads the file): at the file's own lines, below a key block the
     * model was shown masked (the redaction keeps the file's lines), and its masked lines placed too, as the model was shown them.
     */
    @Test void aFindingPlacedInItsFileHasTheFilesOwnLines() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        String keys = String.join("\n",
                "KEY = \"\"\"",                                // 1
                "-----BEGIN RSA PRIVATE KEY-----",             // 2
                "MIIEowIBAAKCAQEAx7Zt9k2mQabcdefgh",           // 3
                "ijklmnopqrstuvwxyz0123456789ABCD",            // 4
                "EFGHIJKLMNOPQRSTUVWXYZabcdefghij",            // 5
                "-----END RSA PRIVATE KEY-----",               // 6
                "\"\"\"",                                       // 7
                "",                                            // 8
                "def check(user):",                            // 9
                "    return True",                             // 10
                "");
        Files.writeString(proj.resolve("keys.py"), keys);
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("calc.py"), "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a * b\n");   // the change: calc.py alone
        String masked = "-----BEGIN RSA PRIVATE KEY-----\n" + Redactor.MASK;   // as the model was shown it: the body's first line masked
        try (RecordingModel m = reporting(new String[]{"high", "keys.py", "def check(user):", "any user passes the check"},
                new String[]{"high", "keys.py", masked, "a private key in the source"})) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), "--uncommitted", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = only(r.stdout());
            assertEquals(2, d.path("findings").size(), d.toString());
            JsonNode check = d.path("findings").get(0).path("snippet").asText().startsWith("def") ? d.path("findings").get(0) : d.path("findings").get(1);
            JsonNode key = check == d.path("findings").get(0) ? d.path("findings").get(1) : d.path("findings").get(0);
            assertEquals(9, check.path("startLine").asInt(), "the file's own line, below the key block: " + check);
            assertEquals(2, key.path("startLine").asInt(), "the masked line, placed: " + key);
            assertFalse(r.stdout().contains("MIIEowIBAAKCAQEA"), "nothing of the key printed");
        }
    }

    /**
     * A key block a change adds, in the diff the model is shown: masked, and still a diff whose hunk counts the lines it has, so a finding
     * below the block is placed at the file's own line.
     */
    @Test void aFindingBelowAKeyBlockTheChangeAddsHasItsOwnLine() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Files.writeString(proj.resolve("keys.py"), String.join("\n",
                "KEY = \"\"\"",                                // 1
                "-----BEGIN RSA PRIVATE KEY-----",             // 2
                "MIIEowIBAAKCAQEAx7Zt9k2mQabcdefgh",           // 3
                "ijklmnopqrstuvwxyz0123456789ABCD",            // 4
                "EFGHIJKLMNOPQRSTUVWXYZabcdefghij",            // 5
                "-----END RSA PRIVATE KEY-----",               // 6
                "\"\"\"",                                       // 7
                "",                                            // 8
                "def check(user):",                            // 9
                "    return True",                             // 10
                ""));   // new, untracked: in the change as a new file
        RunNoCommitTest.git(proj, "add", "keys.py");
        RunNoCommitTest.git(proj, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "-m", "keys");   // in HEAD~0..HEAD as well
        try (RecordingModel m = reporting(new String[]{"high", "keys.py", "    return True", "any user passes the check"})) {
            for (String[] scope : new String[][]{{"HEAD~1"}, {"--uncommitted"}}) {
                if (scope[0].equals("--uncommitted")) { RunNoCommitTest.git(proj, "reset", "-q", "--soft", "HEAD~1"); RunNoCommitTest.git(proj, "rm", "-q", "--cached", "keys.py"); }
                ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.review(home, proj, proj.toString(), scope[0], "--output-format", "json", "-q",
                        "--drive", m.url(), "--model", "stand-in");
                JsonNode d = only(r.stdout());
                JsonNode keys = null;
                for (JsonNode f : d.path("findings")) if (f.path("file").asText().equals("keys.py")) keys = f;
                assertTrue(keys != null, scope[0] + ": " + d);
                assertEquals(10, keys.path("startLine").asInt(), scope[0] + ", in the diff, the file's own line: " + keys);
                assertEquals("new", keys.path("side").asText());
                assertFalse(r.stdout().contains("MIIEowIBAAKCAQEA"), "nothing of the key printed");
                StringBuilder shown = new StringBuilder();
                for (JsonNode q : m.requests()) shown.append(RecordingModel.userText(q)).append(RecordingModel.systemText(q));
                assertFalse(shown.toString().contains("MIIEowIBAAKCAQEA"), "nothing of the key shown to the model");
                assertTrue(shown.toString().contains("+-----BEGIN RSA PRIVATE KEY-----\n+" + Redactor.MASK + "\n+\n+\n+-----END RSA PRIVATE KEY-----"),
                        "the key block in the diff, masked, its lines kept with their marks");
            }
        }
    }
}

