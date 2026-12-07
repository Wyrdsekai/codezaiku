package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.testsupport.RecordingModel;
import org.codezaiku.tools.ProjectEnv;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run given none of the options a directing agent may add behaves and reports exactly as dev did. The pins were captured from dev
 * 72d2bd03 itself: a tree of it made with {@code git archive 72d2bd03} outside the repository, built there, and run as a host runs it
 * (its own launcher, the test task's settings, a stand-in model that answers as {@link RunPins#model} does), the whole of every
 * request kept and the run's document as it came (pin/capture.sh in the builder's scratch). Compared here whole: messages, tools
 * with their schemas, tool-call arguments, max_tokens, temperature, model; only paths, the run's id and the tool calls' ids are put
 * in words, the same way on both sides.
 *
 * <p>What a stand-in on this machine can show is pinned: the window set and reported, each status of the document, a run with the
 * sandbox and the project environment on (the machine's own sandbox, as the settings leave it), and a run behind a stand-in
 * llama-swap that has no window to report until its first request loads the model. Not pinned, because no stand-in here shows them
 * as they are: the request shapes of the hosted APIs (the Claude API, OpenAI's Responses, Bedrock's Converse, a hosted API's
 * OpenAI-style shape), the overseer, and the research before the work (the test task switches it off, as the captures did).
 */
class RunNoOptionPinTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false;
        Sandbox.forTests(null);
        ProjectEnv.forceOnForTests(false);
        RunPins.homeBack(realHome);
    }

    /** The test task's setting: a window set (CODEZAIKU_CTX=8192). */
    @Test void aRunWithoutTheOptionsSendsWhatDevSentWhole() throws Exception {
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model()) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(RunPins.resource("dev-requests-ctx.json"), RunPins.whole(m.requests(), proj));
            assertEquals(RunPins.resource("dev-documents.json").path("ctx"), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()), "the document, whole");
            assertEquals(RunPins.keys(RunPins.resource("dev-documents.json").path("ctx")), RunPins.keys(RunPins.devShape(r.doc())), "its keys in dev's order");
            assertEquals(0, r.exit());
        }
    }

    /** No window set, and a server that reports its own at once (32,768): what dev sent then. Nothing is asked twice. */
    @Test void aRunOnAServerThatReportsItsWindowSendsWhatDevSentWhole() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Path proj = RunPins.project(tmp);
        try (RecordingModel m = RunPins.model().window(32768)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(RunPins.resource("dev-requests-reported.json"), RunPins.whole(m.requests(), proj));
            assertEquals(RunPins.resource("dev-documents.json").path("reported"), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()));
        }
    }

    /** The documents of real runs for each status, keys and order and values, as dev wrote them. */
    @Test void theDocumentForEachStatusIsDevs() throws Exception {
        JsonNode dev = RunPins.resource("dev-documents.json");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("read_file", "{\"path\":\"calc.py\"}"))) {
            Path proj = RunPins.project(tmp.resolve("incomplete"));
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in", "--max-turns", "2");
            assertEquals(dev.path("incomplete"), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()));
            assertEquals(RunPins.keys(dev.path("incomplete")), RunPins.keys(RunPins.devShape(r.doc())), "keys in dev's order");
            assertEquals(2, r.exit());
        }
        for (String status : new String[]{"success", "failed"}) {
            Path proj = RunPins.project(tmp.resolve(status));
            Files.writeString(proj.resolve("build.gradle"), "// the build of this project\n");
            String gw = status.equals("success") ? "0" : "1";
            // a wrapper that starts answers its version (ProjectFacts); then its tests pass, or its build fails
            Path g = Files.writeString(proj.resolve("gradlew"), "#!/bin/sh\n[ \"$1\" = --version ] && exit 0\nmkdir -p build/test-results/test\n[ " + gw + " = 0 ] && printf \"<testsuite name=\\\"t\\\" "
                    + "tests=\\\"1\\\" failures=\\\"0\\\" errors=\\\"0\\\">\\n</testsuite>\\n\" > build/test-results/test/TEST-t.xml\nexit " + gw + "\n");
            assertTrue(g.toFile().setExecutable(true));
            try (RecordingModel m = RunPins.model()) {
                RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
                assertEquals(dev.path(status), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()), status);
                assertEquals(RunPins.keys(dev.path(status)), RunPins.keys(RunPins.devShape(r.doc())), status + ": keys in dev's order");
                assertEquals(status.equals("success") ? 0 : 1, r.exit());
            }
        }
    }

    /**
     * The command the confined job's model runs, as the capture's stand-in sent it: it says whether its python is the project
     * environment's and whether a write beside the project was refused, so that a run where either was not in force cannot match.
     * Dev's run said "project-env" and "confined".
     */
    static final String SHELL = "python3 -c \"import calc; print(calc.add(2, 3))\"; case \"$(command -v python3)\" in */envs/*) echo project-env;; "
            + "*) echo no-project-env;; esac; touch ../outside 2>/dev/null && echo unconfined || echo confined";

    /**
     * The sandbox and the project environment on, as the settings leave them (the test task switches both off for every other test):
     * the job writes the file, runs one command in the shell, finishes, and the project's tests run. What dev sent and reported then.
     */
    @Test void aRunWithTheSandboxAndTheProjectEnvironmentOnIsDevs() throws Exception {
        Sandbox.Found machine = Sandbox.probe();
        assertTrue(machine.on(), "this machine's sandbox, as the capture had it: " + machine);
        Sandbox.forTests(machine);
        ProjectEnv.forceOnForTests(true);
        Path proj = RunPins.project(tmp);
        Files.writeString(proj.resolve("build.gradle"), "// the build of this project\n");
        // as dev pinned it, to the byte (the model's request names its size); it answers --version by passing, as a wrapper that starts does
        Path g = Files.writeString(proj.resolve("gradlew"), "#!/bin/sh\nmkdir -p build/test-results/test\n[ 0 = 0 ] && printf \"<testsuite name=\\\"t\\\" "
                + "tests=\\\"1\\\" failures=\\\"0\\\" errors=\\\"0\\\">\\n</testsuite>\\n\" > build/test-results/test/TEST-t.xml\nexit 0\n");
        assertTrue(g.toFile().setExecutable(true));
        try (RecordingModel m = new RecordingModel(req -> {
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            if (!RunPins.called(req, "shell")) return RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", SHELL));
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}");
        })) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            assertEquals(RunPins.resource("dev-requests-confined.json"), RunPins.whole(m.requests(), proj));
            assertEquals(RunPins.resource("dev-documents.json").path("confined"), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()));
            assertEquals(RunPins.keys(RunPins.resource("dev-documents.json").path("confined")), RunPins.keys(RunPins.devShape(r.doc())), "keys in dev's order");
            assertEquals(0, r.exit());
        }
    }

    /**
     * N3: no window set, and a stand-in llama-swap whose upstream reports no window until a first request loads the model. Dev asked
     * /props, the upstream page, /running, loaded the model with one token, read the window then, and ran the job: the same requests in
     * the same order, each whole, and the same document but for its usage, which counts that one-token request since round 4.
     */
    @Test void aRunBehindALlamaSwapThatLoadsOnItsFirstRequestIsDevs() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Path proj = RunPins.project(tmp);
        try (SwapStandIn swap = new SwapStandIn(false)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", swap.url(), "--model", "stand-in");
            assertEquals(RunPins.resource("dev-requests-swap.json"), RunPins.whole(swap.seen(), proj));
            // dev's document but for its usage, which now counts the one-token request that loaded the model (round 4, D6): the same
            // requests as dev's, and one more request's tokens (the stand-in's 1000 in, 50 out) in the job's usage
            ObjectNode dev = RunPins.resource("dev-documents.json").path("swap").deepCopy();
            ObjectNode usage = (ObjectNode) dev.get("usage");
            usage.put("prompt", usage.path("prompt").asInt() + 1000).put("completion", usage.path("completion").asInt() + 50);
            assertEquals(dev, RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()));
            assertEquals(0, r.exit());
        }
    }

    /**
     * N3's remainder: a server whose /props answers 200 with a web page, not its properties, and whose models list gives the window. Dev
     * ended its look at /props there and found the window in the models list: the same requests in the same order, and the same document.
     */
    @Test void aRunOnAServerWhosePropsPageIsAWebPageIsDevs() throws Exception {
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = true;
        Path proj = RunPins.project(tmp);
        try (SwapStandIn server = new SwapStandIn(true)) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", server.url(), "--model", "stand-in");
            assertEquals(RunPins.resource("dev-requests-htmlprops.json"), RunPins.whole(server.seen(), proj));
            assertEquals(RunPins.resource("dev-documents.json").path("htmlprops"), RunPins.whole(RunPins.devShape(r.doc()), proj, new LinkedHashMap<>()));
            assertEquals(0, r.exit());
        }
    }

    /**
     * A llama-swap as pin/swap.py in the capture is (or, {@code htmlProps}, the server of pin/htmlprops.py): every request kept in order,
     * a GET as {"GET": path}, a POST as {"POST": path, "body": body}.
     */
    static final class SwapStandIn implements AutoCloseable {
        private final HttpServer server;
        private final List<JsonNode> seen = new ArrayList<>();
        private final boolean htmlProps;
        private volatile boolean loaded;

        SwapStandIn(boolean htmlProps) throws IOException {
            this.htmlProps = htmlProps;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "swap-stand-in"); t.setDaemon(true); return t; }));
            server.createContext("/", this::answer);
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        List<JsonNode> seen() { synchronized (seen) { return List.copyOf(seen); } }

        private void answer(HttpExchange x) throws IOException {
            String path = x.getRequestURI().toString();
            byte[] in = x.getRequestBody().readAllBytes();
            ObjectNode entry = RecordingModel.J.createObjectNode();
            if (x.getRequestMethod().equals("GET")) {
                entry.put("GET", path);
                synchronized (seen) { seen.add(entry); }
                if (htmlProps) {
                    if (path.equals("/props")) {
                        byte[] page = "<!doctype html><html><head><title>a server</title></head><body>Welcome</body></html>".getBytes(StandardCharsets.UTF_8);
                        x.getResponseHeaders().set("Content-Type", "text/html");
                        x.sendResponseHeaders(200, page.length);
                        try (OutputStream o = x.getResponseBody()) { o.write(page); }
                    } else if (path.equals("/v1/models")) reply(x, 200, "{\"data\":[{\"id\":\"stand-in\",\"context_length\":16384}]}");
                    else reply(x, 404, "{}");
                    return;
                }
                switch (path) {
                    case "/props" -> reply(x, 404, "{\"src\":\"llama-swap\",\"error\":{\"message\":\"no model id could be identified\"}}");
                    case "/upstream/stand-in/props" -> { if (loaded) reply(x, 200, "{\"default_generation_settings\":{\"n_ctx\":32768}}"); else reply(x, 502, "{\"error\":\"upstream not running\"}"); }
                    case "/running" -> reply(x, 200, loaded ? "{\"running\":[{\"model\":\"stand-in\",\"state\":\"ready\"}]}" : "{\"running\":[]}");
                    case "/v1/models" -> reply(x, 200, "{\"data\":[{\"id\":\"stand-in\"}]}");
                    default -> reply(x, 404, "{}");
                }
                return;
            }
            JsonNode body = RecordingModel.J.readTree(in);
            entry.put("POST", path);
            entry.set("body", body);
            synchronized (seen) { seen.add(entry); }
            if (!path.endsWith("/chat/completions")) { reply(x, 404, "{}"); return; }
            loaded = true;
            ObjectNode out = RecordingModel.J.createObjectNode();
            ObjectNode choice = out.putArray("choices").addObject();
            choice.set("message", RunPins.called(body, "write_file")
                    ? RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}") : RunPins.writesCalc());
            choice.put("finish_reason", "tool_calls");
            out.putObject("usage").put("prompt_tokens", 1000).put("completion_tokens", 50).put("total_tokens", 1050);
            reply(x, 200, out.toString());
        }

        private static void reply(HttpExchange x, int status, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        }

        @Override public void close() { server.stop(0); }
    }
}
