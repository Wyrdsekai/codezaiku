package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;
import org.codezaiku.tools.GivenAddresses;
import org.codezaiku.tools.WebFetchTool;
import org.codezaiku.tools.WebLedger;
import org.codezaiku.tools.WebSearchTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8b: what a job asks of the web by the harness's own doing, and a job without it ({@code --no-web}). */
class RunWebTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { RunPins.homeBack(realHome); }

    static boolean asksResearchQuestions(JsonNode req) { return RecordingModel.systemText(req).contains("Before the work, a short piece of research is done for you"); }

    /** The pinned job's model, answering the research's question call with none. */
    static RecordingModel model() throws Exception {
        return new RecordingModel(req -> {
            if (asksResearchQuestions(req)) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "QUESTIONS: none");
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Add add\n2. Done");
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        });
    }

    /** A task long enough that the loop plans it (the research before the work runs only then), as RunRulesTest makes one. */
    static final String LONG_TASK = RunPins.TASK + " " + "Keep the change small and readable. ".repeat(25);

    /** {@code codezaiku run} as a host starts it, with the research before the work set to always (the test task turns it off). */
    static JsonNode run(Path home, Path proj, String... more) throws Exception { return run(home, proj, Map.of(), more); }

    /** As {@link #run(Path, Path, String...)}, with these settings in the program's environment. */
    static JsonNode run(Path home, Path proj, Map<String, String> settings, String... more) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "run", "--text", LONG_TASK, "--output-format", "json", "--no-session", "-q"));
        cmd.addAll(List.of(more));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(home.resolveSibling("run-stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        pb.environment().put("CODEZAIKU_RESEARCH_FIRST", "always");
        pb.environment().putAll(settings);
        Process p = pb.start();
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return RecordingModel.J.readTree(out);
    }

    @Test void aJobWithoutTheWebAsksNothingOfItAndSaysSo() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        Path proj = RunPins.project(tmp.resolve("with"));
        try (RecordingModel m = model()) {
            JsonNode d = run(home, proj, "--drive", m.url(), "--model", "stand-in");
            assertTrue(m.requests().stream().anyMatch(RunWebTest::asksResearchQuestions), "the research before the work asks its questions (the setting says always)");
            JsonNode w = d.path("web");
            assertTrue(w.path("allowed").asBoolean(), d.toString());
            assertEquals(List.of("web"), RunPins.keys(d).subList(RunPins.keys(d).size() - 1, RunPins.keys(d).size()), "after every other field");
        }
        Path proj2 = RunPins.project(tmp.resolve("without"));
        try (RecordingModel m = model()) {
            JsonNode d = run(home, proj2, "--drive", m.url(), "--model", "stand-in", "--no-web");
            assertFalse(m.requests().stream().anyMatch(RunWebTest::asksResearchQuestions), "with --no-web nothing of the task goes into a search question");
            JsonNode w = d.path("web");
            assertEquals("{\"allowed\":false,\"searches\":0,\"queries\":[],\"pages\":0,\"addresses\":[],\"requests\":0,\"sent\":[],\"library\":[],"
                    + "\"seconds\":0.0,\"notCounted\":\"" + RunVerb.State.WEB_NOT_COUNTED + "\"}", w.toString());
            assertEquals("[\"calc.py\"]", d.path("files").toString(), "the work is done all the same: " + d);
        }
    }

    /** The web tools say what they sent and read, as it went: each search's query, each page's address. */
    @Test void theWebToolsRecordWhatLeavesTheMachine() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            byte[] b = (path.startsWith("/search") ? "{\"results\":[{\"url\":\"http://127.0.0.1/p\",\"title\":\"A page\",\"content\":\"text\"}]}"
                    : "<html><body><p>The page's own words.</p></body></html>").getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", path.startsWith("/search") ? "application/json" : "text/html");
            x.sendResponseHeaders(200, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            Config.set("CODEZAIKU_SEARXNG", base);
            WebLedger.reset();
            new WebSearchTool().execute(RecordingModel.J.createObjectNode().put("query", "how to add two numbers"));
            GivenAddresses.personSaid(base + "/page");
            new WebFetchTool().execute(RecordingModel.J.createObjectNode().put("url", base + "/page"));
            WebLedger.Asked a = WebLedger.asked();
            assertEquals(List.of("how to add two numbers"), a.queries());
            assertEquals(List.of(base + "/page"), a.addresses());
        } finally { s.stop(0); WebLedger.reset(); }
    }

    /** What the document prints of the web passes through the redaction: queries, addresses, what each request carried. */
    @Test void theAccountIsRedactedBeforeItIsPrinted() throws Exception {
        WebLedger.reset();
        try {
            WebLedger.searched("why does the deploy fail token=abcd1234wxyz5678");
            WebLedger.read("https://docs.example/page?api_key=sk-live-abcdefghijklmnop");
            WebLedger.sent(URI.create("https://search.example/q"), "why does the deploy fail token=abcd1234wxyz5678");
            WebLedger.askedLibrary("the password: hunter2horse for the staging box");
            // 2c, 6: an address is printed as its scheme, host and path; a query, where a signature rides, is left out and said so
            WebLedger.read("https://bucket.example/report.zip?X-Amz-Signature=8f4c2a9e1b7d&X-Amz-Expires=300");
            WebLedger.sent(URI.create("https://bucket.example/report.zip"), "https://bucket.example/report.zip?X-Amz-Signature=8f4c2a9e1b7d&X-Amz-Expires=300", true);
            WebLedger.sent(URI.create("https://blob.example/c/f"), "https://me:hunter2horse@blob.example/c/f?sv=2024&sig=Zm9vYmFyYmF6#part", true);
            WebLedger.searched("what does ?sig= mean in a share address");
            String printed = RunVerb.State.webField(WebLedger.asked(), true).toString();
            for (String signed : List.of("8f4c2a9e1b7d", "X-Amz-Expires", "Zm9vYmFyYmF6", "#part", "me:")) assertFalse(printed.contains(signed), signed + " in " + printed);
            assertTrue(printed.contains("\"https://bucket.example/report.zip?…\""), printed);
            assertTrue(printed.contains("\"what\":\"https://blob.example/c/f?…\""), printed);
            assertTrue(printed.contains("what does ?sig= mean in a share address"), "a search's words stay as they were asked: " + printed);
            for (String secret : List.of("abcd1234wxyz5678", "sk-live-abcdefghijklmnop", "hunter2horse")) assertFalse(printed.contains(secret), secret + " in " + printed);
            assertTrue(printed.contains("\"to\":\"search.example\""), printed);
            assertTrue(printed.contains("why does the deploy fail"), "the rest of the words stand: " + printed);
        } finally { WebLedger.reset(); }
    }

    /** A stand-in search service: one result for anything. */
    static HttpServer searchService() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            byte[] b = "{\"results\":[{\"url\":\"https://answers.example/scale\",\"title\":\"Scale mismatch\",\"content\":\"every value off\"}]}".getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        return s;
    }

    /**
     * The model of a job whose check keeps failing: each turn it rewrites the checked program (still failing), so the harness runs the
     * check again; after three failures the harness researches the symptom, a research pass whose one search carries a secret; once
     * the notes are in, it finishes.
     */
    static RecordingModel stuck() throws Exception {
        return new RecordingModel(req -> {
            if (asksResearchQuestions(req)) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "QUESTIONS: none");
            List<String> tools = RecordingModel.toolNames(req);
            if (tools.contains("web_search") && !tools.contains("write_file")) {   // a research pass: the one on the failing check searches
                boolean onTheCheck = (RecordingModel.systemText(req) + RecordingModel.userText(req)).contains("its check keeps failing");
                if (onTheCheck && !RunPins.called(req, "web_search")) return RecordingModel.calls("web_search", RecordingModel.J.createObjectNode().put("query", "check fails every time token=abcd1234wxyz5678"));
                return RecordingModel.calls("task_done", "{\"summary\":\"A scale mismatch is the usual cause: every value off in the same direction.\"}");
            }
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Fix check.py\n2. Done");
            int writes = 0;
            for (JsonNode m : req.path("messages")) for (JsonNode c : m.path("tool_calls")) if ("write_file".equals(c.path("function").path("name").asText())) writes++;
            if (RecordingModel.userText(req).contains("researched the symptom") || writes >= 30) return RecordingModel.calls("task_done", "{\"summary\":\"Stopped.\"}");
            return RecordingModel.calls("write_file", RecordingModel.J.createObjectNode().put("path", "check.py").put("content", "import sys\nsys.exit(1)\n# try " + writes + "\n"));
        });
    }

    /** The research when the check keeps failing: in the account when the job has the web, not run at all with --no-web. */
    @Test void theResearchWhenStuckIsInTheAccountAndNotRunWithoutTheWeb() throws Exception {
        HttpServer search = searchService();
        try {
            Map<String, String> settings = Map.of("CODEZAIKU_SEARXNG", "http://127.0.0.1:" + search.getAddress().getPort());
            Path home = Files.createDirectories(tmp.resolve("job-home"));
            Path proj = RunPins.project(tmp.resolve("with"));
            Files.writeString(proj.resolve("check.py"), "import sys\nsys.exit(1)\n");
            RunPins.gitInit(proj);
            try (RecordingModel m = stuck()) {
                JsonNode d = run(home, proj, settings, "--drive", m.url(), "--model", "stand-in", "--check", "python3 check.py", "--max-turns", "40");
                assertTrue(m.requests().stream().anyMatch(q -> RecordingModel.userText(q).contains("its check keeps failing")),
                        "the harness researched the symptom: " + d);
                JsonNode w = d.path("web");
                assertEquals(1, w.path("searches").asInt(), w.toString());
                assertFalse(w.toString().contains("abcd1234wxyz5678"), "redacted: " + w);
                assertTrue(w.path("queries").get(0).asText().startsWith("check fails every time"), w.toString());
                assertTrue(w.path("requests").asInt() >= 1, w.toString());
                assertEquals("127.0.0.1", w.path("sent").get(0).path("to").asText(), w.toString());
                assertTrue(w.path("seconds").asDouble() > 0, w.toString());
            }
            Path proj2 = RunPins.project(tmp.resolve("without"));
            Files.writeString(proj2.resolve("check.py"), "import sys\nsys.exit(1)\n");
            RunPins.gitInit(proj2);
            try (RecordingModel m = stuck()) {
                JsonNode d = run(home, proj2, settings, "--drive", m.url(), "--model", "stand-in", "--check", "python3 check.py", "--max-turns", "40", "--no-web");
                assertFalse(m.requests().stream().anyMatch(q -> (RecordingModel.systemText(q) + RecordingModel.userText(q)).contains("its check keeps failing")),
                        "no research on the failing check without the web");
                assertFalse(m.requests().stream().anyMatch(q -> RecordingModel.toolNames(q).contains("web_search")), "no research pass at all");
                assertTrue(m.requests().size() > 16, "the job ran past three failed checks: " + m.requests().size() + " requests");
                assertEquals(0, d.path("web").path("searches").asInt(), d.path("web").toString());
                assertEquals(0, d.path("web").path("requests").asInt(), d.path("web").toString());
                assertFalse(d.path("web").path("allowed").asBoolean());
            }
        } finally { search.stop(0); }
    }

    /** --no-web on a review: the document says the job was without the web, and nothing was asked of it. */
    @Test void aReviewWithoutTheWeb() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in", "--no-web").stdout());
            assertEquals("reviewed", d.path("status").asText(), d.toString());
            assertFalse(d.path("web").path("allowed").asBoolean(), d.path("web").toString());
            assertEquals(0, d.path("web").path("requests").asInt());
            for (JsonNode q : m.requests()) assertFalse(RecordingModel.toolNames(q).contains("web_search"));
        }
    }

    /** The model of a plan job: the research's question call answered with none, a read, the end, the plan. */
    static RecordingModel planner() throws Exception {
        return new RecordingModel(req -> {
            if (asksResearchQuestions(req)) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "QUESTIONS: what does add return");
            if (req.path("tools").isEmpty()) return RecordingModel.J.createObjectNode().put("role", "assistant").put("content", "PLAN:\n1. Add add\n2. Done");
            if (RecordingModel.toolNames(req).contains("hand_over_plan")) {
                var args = RecordingModel.J.createObjectNode();
                args.putArray("steps").addObject().put("step", "Add add(a, b) to calc.py").putArray("files").add("calc.py");
                args.put("check", "python3 -c \"import calc\"");
                args.putArray("unknowns");
                return RecordingModel.calls("hand_over_plan", args);
            }
            if (RecordingModel.toolNames(req).contains("web_search") && !RecordingModel.toolNames(req).contains("read_file")) return RecordingModel.calls("task_done", "{\"summary\":\"nothing\"}");
            return RecordingModel.calls("task_done", "{\"summary\":\"Read it.\"}");
        });
    }

    /** --no-web on a plan: the research before the work, which the setting turns on, is not asked; with the web it is. */
    @Test void aPlanWithoutTheWeb() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("job-home"));
        try (RecordingModel m = planner()) {
            JsonNode d = run(home, RunPins.project(tmp.resolve("with")), "--drive", m.url(), "--model", "stand-in", "--plan");
            assertEquals("planned", d.path("status").asText(), d.toString());
            assertTrue(m.requests().stream().anyMatch(RunWebTest::asksResearchQuestions), "with the web the research before the work is asked");
        }
        try (RecordingModel m = planner()) {
            JsonNode d = run(home, RunPins.project(tmp.resolve("without")), "--drive", m.url(), "--model", "stand-in", "--plan", "--no-web");
            assertEquals("planned", d.path("status").asText(), d.toString());
            assertFalse(m.requests().stream().anyMatch(RunWebTest::asksResearchQuestions), "with --no-web it is not");
            assertFalse(d.path("web").path("allowed").asBoolean());
            assertEquals(0, d.path("web").path("requests").asInt());
        }
    }
}
