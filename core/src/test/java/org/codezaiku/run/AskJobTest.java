package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.ask.AnswerTool;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.redact.Redactor;
import org.codezaiku.review.WorkingTreeChange;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 9: {@code codezaiku ask}: a question about the code, answered by reading, each citation quoted by the model and placed by the harness.
 *
 * <p>oss-scan: synthetic-credentials: the key block in it is made up for this test and opens nothing.
 */
class AskJobTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { Sandbox.forTests(null); RunPins.homeBack(realHome); }

    static final String AUTH = String.join("\n",
            "FAILED = {}",                                   // 1
            "",                                              // 2
            "def refuse(user):",                             // 3
            "    FAILED[user] = FAILED.get(user, 0) + 1",    // 4
            "    return FAILED[user]",                       // 5
            "",                                              // 6
            "def reset(user):",                              // 7
            "    note = 'a sign-in that worked'",            // 8
            "    FAILED[user] = FAILED.get(user, 0) + 1",    // 9 (the same line as 4, on purpose)
            "    FAILED[user] = 0",                          // 10
            "",                                              // 11
            "total = add_the_counts(first_count, second_count, third_count)",   // 12
            "");

    /** A project of its own: auth.py and calc.py committed, notes.txt not. */
    Path project() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(p.resolve("auth.py"), AUTH);
        Files.writeString(p.resolve("calc.py"), "def add(a, b):\n    return a + b\n");
        RunPins.gitInit(p);
        Files.writeString(p.resolve("notes.txt"), "the reset is done by reset(user)\n");
        Files.writeString(tmp.resolve("outside.py"), "SECRET = 'from outside the project'\n");
        return p;
    }

    static ObjectNode cite(String file, String code) { return RecordingModel.J.createObjectNode().put("file", file).put("code", code); }

    /** The model of an ask: one read, then the answer given, then done. */
    static RecordingModel answering(ObjectNode answer) throws Exception {
        return new RecordingModel(req -> {
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Read auth.py");
            if (!RunPins.called(req, "read_file")) return RecordingModel.calls("read_file", "{\"path\":\"auth.py\"}");
            if (!RunPins.called(req, "answer")) return RecordingModel.calls("answer", answer);
            return RecordingModel.calls("task_done", "{\"summary\":\"Answered.\"}");
        });
    }

    /** {@code codezaiku ask} as a host starts it: its stdout, stderr and exit code. */
    record Asked(int exit, String stdout, String stderr) { JsonNode doc() throws Exception { return ReviewJobTest.only(stdout); } }

    Process start(Path home, Path proj, boolean sandboxed, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "ask"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        if (sandboxed) pb.environment().remove("CODEZAIKU_SANDBOX");
        return pb.start();
    }

    Asked ask(Path proj, boolean sandboxed, String... args) throws Exception {
        Process p = start(Files.createDirectories(tmp.resolve("ask-home")), proj, sandboxed, args);
        CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> all(p.getInputStream())), err = CompletableFuture.supplyAsync(() -> all(p.getErrorStream()));
        boolean ended = p.waitFor(120, TimeUnit.SECONDS);
        if (!ended) p.descendants().forEach(ProcessHandle::destroyForcibly);
        if (!ended) p.destroyForcibly();   // an ask held (a file that blocks) fails here, and leaves nothing running
        assertTrue(ended, "the ask ended within two minutes");
        return new Asked(p.exitValue(), out.get(10, TimeUnit.SECONDS), err.get(10, TimeUnit.SECONDS));
    }

    private static String all(InputStream in) {
        try (in) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); } catch (Exception e) { return ""; }
    }

    /**
     * Each kind of citation at once: found once; found twice (both places listed, the one nearest the other citation of the same file
     * chosen); with other indentation; across a line the model wrapped; found nowhere; in a file that is not there; outside the project.
     */
    @Test void eachCitationIsPlacedOrSetApart() throws Exception {
        Path proj = project();
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "A refused sign-in is counted in refuse [1, 2]. "
                + "reset sets the count back to nought [3], after its note [4]. The total adds the counts [5]. "
                + "It is logged too [6]. The settings say so [7]. A secret helps [8].");
        answer.putArray("citations")
                .add(cite("auth.py", "def refuse(user):"))                                               // 1: once
                .add(cite("auth.py", "    FAILED[user] = FAILED.get(user, 0) + 1"))                       // 2: twice (4 and 9); near 1 → 4
                .add(cite("./auth.py", "FAILED[user] = 0"))                                                // 3: other indentation
                .add(cite("auth.py", "  note = 'a sign-in that worked'"))                                 // 4
                .add(cite("auth.py", "total = add_the_counts(first_count,\n        second_count, third_count)"))   // 5: wrapped
                .add(cite("auth.py", "log.info('refused %s', user)"))                                      // 6: nowhere
                .add(cite("settings.py", "LIMIT = 3"))                                                     // 7: no such file
                .add(cite("../outside.py", "SECRET = 'from outside the project'"));                       // 8: outside the project
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "where is a refused sign-in counted, and what resets the count?",
                    "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in", "--task-id", "ask-1");
            JsonNode d = r.doc();
            assertEquals("answered", d.path("status").asText(), d.toString());
            assertEquals(0, r.exit());
            assertEquals("ask-1", d.path("taskId").asText());
            JsonNode c = d.path("citations");
            assertEquals(5, c.size(), c.toString());
            assertEquals("{\"n\":1,\"file\":\"auth.py\",\"startLine\":3,\"endLine\":3,\"snippet\":\"def refuse(user):\",\"tracked\":true,\"alsoAt\":[]}", c.get(0).toString());
            assertEquals(4, c.get(1).path("startLine").asInt(), "of 4 and 9, the one nearest citation 1 at 3: " + c.get(1));
            assertEquals("[9]", c.get(1).path("alsoAt").toString(), "both places listed");
            assertEquals(10, c.get(2).path("startLine").asInt(), "other indentation: " + c.get(2));
            assertEquals("auth.py", c.get(2).path("file").asText(), "./auth.py is auth.py");
            assertEquals("    FAILED[user] = 0", c.get(2).path("snippet").asText(), "the code as the file has it");
            assertEquals(12, c.get(4).path("startLine").asInt(), "wrapped otherwise than the file: " + c.get(4));
            JsonNode u = d.path("unplaced");
            assertEquals(3, u.size(), u.toString());
            assertEquals("the quote is not in auth.py", u.get(0).path("why").asText());
            assertEquals("no such file in the project", u.get(1).path("why").asText());
            assertEquals("the file is not in the project", u.get(2).path("why").asText());
            String text = d.path("answer").asText();
            assertTrue(text.contains("in refuse [1, 2].") && text.contains("[6 (not found)]") && text.contains("[7 (not found)]")
                    && text.contains("[8 (not found)]"), "the sentences that leaned on what was not found are marked: " + text);
            assertEquals("[]", d.path("files").toString(), "nothing written: " + d);
            assertFalse(d.path("web").path("allowed").asBoolean(), d.path("web").toString());
            assertTrue(d.path("web").path("note").asText().contains("an ask uses no web"));
            assertFalse(d.path("citations").toString().contains("outside"), "nothing of the file outside the project is placed: " + d.path("citations"));
            assertEquals("../outside.py", u.get(2).path("file").asText(), "named as the model gave it");
            StringBuilder asked = new StringBuilder();
            for (JsonNode q : m.requests()) for (JsonNode t : q.path("tools")) asked.append(t.path("function").path("name").asText()).append(' ');
            assertFalse(asked.toString().contains("web_search") || asked.toString().contains("write_file"), "a reading job's tools: " + asked);
        }
    }

    /**
     * A file with a key block, which the model read masked: a citation below it has the file's own lines, the masked line is placed on the
     * file as it is and printed redacted; a citation of a file git does not track says so.
     */
    @Test void aCitationsLinesAreTheFilesOwn() throws Exception {
        Path proj = project();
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
                "    return user in ALLOWED",                  // 10
                ""));
        RunNoCommitTest.git(proj, "add", "keys.py");
        RunNoCommitTest.git(proj, "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "-m", "keys");   // notes.txt stays untracked
        String masked = "-----BEGIN RSA PRIVATE KEY-----\n" + Redactor.MASK + "\n\n\n-----END RSA PRIVATE KEY-----";   // as the model is shown it
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "check lets a listed user in [1]. The key is in the source [2]. "
                + "The notes say how the count is reset [3].");
        answer.putArray("citations").add(cite("keys.py", "def check(user):\n    return user in ALLOWED")).add(cite("keys.py", masked))
                .add(cite("notes.txt", "the reset is done by reset(user)"));
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "who may pass the check?", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            JsonNode c = r.doc().path("citations");
            assertEquals(3, c.size(), r.doc().toString());
            assertEquals(9, c.get(0).path("startLine").asInt(), "below the key block, the file's own line: " + c.get(0));
            assertEquals(10, c.get(0).path("endLine").asInt());
            assertEquals(2, c.get(1).path("startLine").asInt(), c.get(1).toString());
            assertEquals(6, c.get(1).path("endLine").asInt(), c.get(1).toString());
            assertTrue(c.get(1).path("snippet").asText().contains(Redactor.MASK), "printed redacted: " + c.get(1));
            assertFalse(r.stdout().contains("MIIEowIBAAKCAQEA"), "nothing of the key printed");
            assertTrue(c.get(0).path("tracked").asBoolean(), c.get(0).toString());
            assertEquals("notes.txt", c.get(2).path("file").asText());
            assertFalse(c.get(2).path("tracked").asBoolean(true), "a file git does not track: " + c.get(2));
        }
    }

    /**
     * The reviewer's sequence: a value on the line after {@code password:}, which the model read masked, quoted from the line of the
     * value with a citation below it. Placed and printed from the one redacted text: the value is nowhere in the document or the status
     * file.
     */
    @Test void aValueOnTheLineAfterItsKeyIsNeverPrinted() throws Exception {
        Path proj = project();
        Files.writeString(proj.resolve("db.yaml"), String.join("\n",
                "database:",                                  // 1
                "  password:",                                // 2
                "    hunter2-correct-horse-battery",          // 3
                "  host: db.internal",                        // 4
                "  port: 5432",                               // 5
                "  pool: 10",                                 // 6
                ""));
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "The database is reached at db.internal [1], on port 5432 [2].");
        answer.putArray("citations").add(cite("db.yaml", Redactor.MASK + "\n  host: db.internal")).add(cite("db.yaml", "port: 5432\npool: 10"));
        Path status = Files.createDirectories(tmp.resolve("outside")).resolve("status.json");
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "where is the database?", "--output-format", "json", "-q", "--drive", m.url(),
                    "--model", "stand-in", "--status-file", status.toString());
            JsonNode c = r.doc().path("citations");
            assertEquals(2, c.size(), r.doc().toString());
            assertEquals(3, c.get(0).path("startLine").asInt(), c.get(0).toString());
            assertEquals("    " + Redactor.MASK + "\n  host: db.internal", c.get(0).path("snippet").asText());
            assertEquals("[]", c.get(0).path("alsoAt").toString(), "one place");
            assertFalse(r.stdout().contains("hunter2"), "the value is nowhere in the document");
            assertFalse(Files.readString(status).contains("hunter2"), "nor in the status file");
        }
    }

    /** A quote's placing has a limit of its own: past it, the quote is said as not placed in time. */
    @Test void aQuoteNotPlacedInTimeIsSaidAsThat() {
        long was = AnswerTool.PLACE_MILLIS;
        AnswerTool.PLACE_MILLIS = 0;
        try {
            AnswerTool tool = new AnswerTool(f -> f, f -> new WorkingTreeChange.Text(AUTH, null), files -> Set.of());
            ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "a [1].");
            answer.putArray("citations").add(cite("auth.py", "def refuse(user):"));
            tool.execute(answer);
            assertEquals("the quote could not be placed in time", tool.answer().unplaced().get(0).why());
        } finally { AnswerTool.PLACE_MILLIS = was; }
    }

    /** On a file system that folds case: a file cited as {@code AUTH.py} is named, grouped and looked up as the file is, {@code auth.py}. */
    @Test void aFileIsNamedByItsOwnSpelling() throws Exception {
        Path probe = Files.writeString(tmp.resolve("probe-case"), "x");
        Assumptions.assumeTrue(Files.exists(tmp.resolve("PROBE-CASE")), "the file system here does not fold case");
        Files.delete(probe);
        Path proj = project();
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "refuse counts [1], reset zeroes [2].");
        answer.putArray("citations").add(cite("AUTH.py", "def refuse(user):")).add(cite("auth.py", "FAILED[user] = 0"));
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "how is the count kept?", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            JsonNode c = r.doc().path("citations");
            assertEquals(2, c.size(), r.doc().toString());
            assertEquals("auth.py", c.get(0).path("file").asText(), "the file's own spelling");
            assertTrue(c.get(0).path("tracked").asBoolean(), "and git knows it by it");
        }
    }

    /** A cited file that is not read as a review reads a new file is said as that, never as "no such file". */
    @Test void aFileThatIsNotReadIsSaidAsThat() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "links and a FIFO");
        Path proj = project();
        Files.createSymbolicLink(proj.resolve("link.py"), proj.resolve("auth.py"));
        Files.write(proj.resolve("data.bin"), new byte[]{'a', 'b', 0, 'c', 'd', 'e', 'f', 'g', 'h'});
        Files.writeString(proj.resolve("big.txt"), "big file line of text\n".repeat(200_000));   // over 4 MB
        Files.write(proj.resolve("latin.py"), "name = 'caf\u00e9'  # written in Latin-1\n".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(0, new ProcessBuilder("mkfifo", proj.resolve("pipe.txt").toString()).start().waitFor());
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "a [1] b [2] c [3] d [4] e [5].");
        answer.putArray("citations").add(cite("link.py", "def refuse(user):")).add(cite("data.bin", "abcdefgh"))
                .add(cite("big.txt", "big file line of text")).add(cite("pipe.txt", "whatever it holds")).add(cite("latin.py", "# written in Latin-1"));
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "what do these files hold?", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            JsonNode u = r.doc().path("unplaced");
            assertEquals(4, u.size(), r.doc().toString());
            assertEquals("the file is not a plain file (a link, a pipe or a device is not read)", u.get(0).path("why").asText());
            assertEquals("the file is not text", u.get(1).path("why").asText());
            assertEquals("the file is larger than 4 MB, too large to place a quote in", u.get(2).path("why").asText());
            assertEquals("the file is not a plain file (a link, a pipe or a device is not read)", u.get(3).path("why").asText(), "a pipe is not opened");
            JsonNode c = r.doc().path("citations");
            assertEquals(1, c.size(), "a file not written in UTF-8 is still read: " + c);
            assertEquals("latin.py", c.get(0).path("file").asText());
        }
    }

    /** Each file is read once for all the citations of an answer; a read that runs out of time is said as that. */
    @Test void eachFileIsReadOnceAndATimedOutReadIsSaid() {
        List<String> reads = new ArrayList<>();
        AnswerTool tool = new AnswerTool(f -> f, f -> {
            reads.add(f);
            return f.equals("slow.py") ? new WorkingTreeChange.Text(null, WorkingTreeChange.NOT_IN_TIME) : new WorkingTreeChange.Text(AUTH, null);
        }, files -> Set.of());
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "a [1] b [2] c [3].");
        answer.putArray("citations").add(cite("auth.py", "def refuse(user):")).add(cite("auth.py", "def reset(user):")).add(cite("slow.py", "x = 1"));
        tool.execute(answer);
        assertEquals(List.of("auth.py", "slow.py"), reads, "each file once");
        assertEquals("the file could not be read in time", tool.answer().unplaced().get(0).why());
        assertEquals(2, tool.answer().citations().size());
    }

    /** Without --output-format json: the answer and its citations as file:line, for a person. */
    @Test void forAPersonTheCitationsAreFileAndLine() throws Exception {
        Path proj = project();
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "reset sets the count to nought [1].");
        answer.putArray("citations").add(cite("auth.py", "FAILED[user] = 0"));
        try (RecordingModel m = answering(answer)) {
            Asked r = ask(proj, false, proj.toString(), "--text", "what resets the count?", "--drive", m.url(), "--model", "stand-in");
            assertEquals(0, r.exit(), r.stderr());
            assertTrue(r.stdout().contains("=== ANSWER ===\nreset sets the count to nought [1].") && r.stdout().contains("  [1] auth.py:10\n"), r.stdout());
        }
    }

    @Test void anAskRefusesWhatItDoesNotTake() {
        assertEquals("--plan is an option of run, not of ask",
                assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parseAsk(new String[]{"proj", "--text", "q", "--plan"})).getMessage());
        assertEquals("--uncommitted is an option of review, not of ask",
                assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parseAsk(new String[]{"proj", "--text", "q", "--uncommitted"})).getMessage());
        assertEquals("--text <QUESTION|@FILE> is required",
                assertThrows(IllegalArgumentException.class, () -> RunVerb.Args.parseAsk(new String[]{"proj"})).getMessage());
    }

    /** An ask that is killed after it answered: its document says what was placed so far. */
    @Test void aKilledAskSaysWhatWasPlaced() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the signal is sent with kill");
        Path proj = project();
        Path holding = tmp.resolve("holding");
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "refuse counts it [1].");
        answer.putArray("citations").add(cite("auth.py", "def refuse(user):"));
        try (RecordingModel m = new RecordingModel(req -> {
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Read");
            if (!RunPins.called(req, "answer")) return RecordingModel.calls("answer", answer);
            try { Files.writeString(holding, ""); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;   // held
        })) {
            Process p = start(Files.createDirectories(tmp.resolve("ask-home")), proj, false, proj.toString(), "--text", "who counts it?",
                    "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            try {
                long until = System.currentTimeMillis() + 90_000;
                while (!Files.exists(holding) && System.currentTimeMillis() < until && p.isAlive()) Thread.sleep(20);
                assertTrue(Files.exists(holding));
                assertEquals(0, new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor());
                assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                String out;
                out = ChildOutput.all(p, 30_000);
                JsonNode d = ReviewJobTest.only(out);
                assertTrue(d.path("interrupted").asBoolean(), d.toString());
                assertEquals(1, d.path("citations").size(), "what was placed before the kill: " + d);
                assertEquals(3, d.path("citations").get(0).path("startLine").asInt());
            } finally { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }

    /** An ask writes nothing: under the machine's sandbox a write its read-only shell lets through fails, and the document says the rule. */
    @Test void anAsksCommandsCannotWriteTheProject() throws Exception {
        // any sandbox: Landlock's, or macOS's (round 8: Linux alone before; a reading job's rules are the same on a Mac)
        Assumptions.assumeTrue(Sandbox.probe().on(), "a sandbox on this machine");
        Path proj = project();
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "refuse counts it [1].");
        answer.putArray("citations").add(cite("auth.py", "def refuse(user):"));
        try (RecordingModel m = new RecordingModel(req -> {
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Read");
            if (!RunPins.called(req, "shell")) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "python3 -c \"open('w.txt', 'w').write('x')\"; echo rc=$?"));
            if (!RunPins.called(req, "answer")) return RecordingModel.calls("answer", answer);
            return RecordingModel.calls("task_done", "{\"summary\":\"Answered.\"}");
        })) {
            Asked r = ask(proj, true, proj.toString(), "--text", "who counts it?", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            JsonNode d = r.doc();
            assertFalse(Files.exists(proj.resolve("w.txt")), "the write failed");
            assertEquals("answered", d.path("status").asText(), d.toString());
            assertEquals(ReadingJobTest.ALL_READ_ONLY, d.path("readOnly").asText());
            assertEquals("[]", d.path("files").toString());
        }
    }

    /** A model that finishes without answering is asked once to answer through the tool, in the words an ask is told. */
    @Test void anAskThatEndsWithoutAnsweringIsAskedOnce() throws Exception {
        Path proj = project();
        ObjectNode answer = RecordingModel.J.createObjectNode().put("answer", "reset sets the count to nought [1].");
        answer.putArray("citations").add(cite("auth.py", "FAILED[user] = 0"));
        try (RecordingModel m = new RecordingModel(req -> {
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Read");
            if (!RecordingModel.userText(req).contains("You finished without answering")) return RecordingModel.calls("task_done", "{\"summary\":\"It is reset.\"}");
            if (!RunPins.called(req, "answer")) return RecordingModel.calls("answer", answer);
            return RecordingModel.calls("task_done", "{\"summary\":\"Answered.\"}");
        })) {
            Asked r = ask(proj, false, proj.toString(), "--text", "what resets the count?", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in");
            assertEquals("answered", r.doc().path("status").asText(), r.doc().toString());
            assertTrue(m.requests().stream().anyMatch(q -> RecordingModel.userText(q).contains("You finished without answering through `answer`")));
        }
    }
}
