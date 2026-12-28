package org.codezaiku.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.tools.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * End-to-end integration tests for Phase 2B ({@code /full-access}), Phase 3B (brokered cross-OS
 * {@code /remote} tools and {@code /undo remote}), and Phase 4B (Web UI metadata badges,
 * {@code GET /models}, live streaming, network-bound safety guards, and CSP compliance).
 */
class FullAccessAndRemoteChatTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REAL_HOME = System.getProperty("user.home");
    private static final Pattern NONCE_RE = Pattern.compile("__CZ_EXIT_[0-9a-f]+__");

    @AfterEach
    void restoreEnvironment() {
        RemoteOutside.resetForTests();
        System.setProperty("user.home", REAL_HOME);
        Config.invalidate();
        ChatSession.forgetIdsForTests();
    }

    private Path setupProject(Path tmp) throws IOException {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        ChatSession.forgetIdsForTests();
        return proj;
    }

    /** Scripted in-memory ChatIo recording both prompts and output. */
    private static final class ScriptIo implements ChatIo {
        private final Queue<Supplier<String>> inputs = new ArrayDeque<>();
        final List<String> prompts = new ArrayList<>();
        final StringBuilder output = new StringBuilder();

        ScriptIo send(String... lines) {
            for (String l : lines) inputs.add(() -> l);
            return this;
        }

        ScriptIo sendLazy(Supplier<String> supplier) {
            inputs.add(supplier);
            return this;
        }

        @Override public String readLine(String prompt) {
            prompts.add(prompt);
            output.append(prompt);
            Supplier<String> next = inputs.poll();
            if (next == null) return null;
            String val = next.get();
            if (val != null) output.append(val).append('\n');
            return val;
        }

        @Override public String readMessage(String prompt) { return readLine(prompt); }
        @Override public void println(String s) { output.append(s).append('\n'); }
        @Override public void print(String s) { output.append(s); }
        @Override public void close() { }

        String out() { return output.toString(); }
    }

    /** Loopback OpenAI-compatible stub drive. */
    private static final class MiniDrive implements AutoCloseable {
        final List<JsonNode> chatRequests = new ArrayList<>();
        private final HttpServer server;

        MiniDrive(String modelId, Function<JsonNode, ObjectNode> handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                byte[] out;
                if ("GET".equals(ex.getRequestMethod()) && path.contains("props")) {
                    out = "{\"default_generation_settings\":{\"n_ctx\":16384}}".getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(ex.getRequestMethod()) && path.contains("models")) {
                    out = ("{\"data\":[{\"id\":\"" + modelId + "\"}]}").getBytes(StandardCharsets.UTF_8);
                } else {
                    JsonNode body = JSON.readTree(ex.getRequestBody().readAllBytes());
                    ObjectNode msg;
                    synchronized (chatRequests) {
                        chatRequests.add(body);
                        msg = handler.apply(body);
                    }
                    ObjectNode resp = JSON.createObjectNode();
                    ObjectNode choice = resp.putArray("choices").addObject();
                    choice.put("finish_reason", msg.has("tool_calls") ? "tool_calls" : "stop");
                    choice.set("message", msg);
                    ObjectNode usage = resp.putObject("usage");
                    usage.put("prompt_tokens", 120);
                    usage.put("completion_tokens", 20);
                    usage.put("total_tokens", 140);
                    out = JSON.writeValueAsBytes(resp);
                }
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            });
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        @Override public void close() { server.stop(0); }
    }

    private static ObjectNode says(String text) {
        return JSON.createObjectNode().put("role", "assistant").put("content", text);
    }

    private static ObjectNode calls(String name, String argsJson) {
        ObjectNode m = JSON.createObjectNode().put("role", "assistant").put("content", "");
        ObjectNode c = m.putArray("tool_calls").addObject();
        c.put("id", "c_" + System.nanoTime());
        c.put("type", "function");
        c.putObject("function").put("name", name).put("arguments", argsJson);
        return m;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Fake POSIX SSH host backing a virtual filesystem in memory for RemoteOutside tests. */
    private static RemoteOutside.Runner fakeLinuxHost(Map<String, String> files) {
        return (argv, stdin, timeoutSec, onStdout) -> {
            String remoteCmd = argv.isEmpty() ? "" : argv.get(argv.size() - 1);
            String stdinText = stdin == null ? "" : new String(stdin, StandardCharsets.UTF_8);

            // ControlMaster exit
            if (argv.contains("-O") && argv.contains("exit")) {
                return new RemoteOutside.RunResult(0, "", "", false);
            }
            // Initial OS + rsync probe
            if (remoteCmd.contains("uname -s")) {
                return new RemoteOutside.RunResult(0, "Linux\nCZ_HAS_RSYNC\n", "", false);
            }
            // Atomic remote write: sh -c "p='/path'; ..."
            if (remoteCmd.startsWith("sh -c ") && remoteCmd.contains("mktemp")) {
                Matcher pm = Pattern.compile("p='([^']+)'").matcher(remoteCmd);
                if (pm.find()) {
                    files.put(pm.group(1), stdinText);
                    return new RemoteOutside.RunResult(0, "", "", false);
                }
                return new RemoteOutside.RunResult(1, "", "missing path", false);
            }
            // Remove created file (undo)
            if (remoteCmd.startsWith("rm -f -- ")) {
                Matcher pm = Pattern.compile("'([^']+)'").matcher(remoteCmd);
                if (pm.find()) files.remove(pm.group(1));
                return new RemoteOutside.RunResult(0, "", "", false);
            }
            // Extract nonce from stdin script
            Matcher nm = NONCE_RE.matcher(stdinText);
            String nonce = nm.find() ? nm.group() : "__CZ_EXIT_0__";

            // Fetch remote file (remote_read / remote_edit / remote_write pre-image)
            if (stdinText.contains("CZ_NO_SUCH_FILE") && stdinText.contains("cat -- \"$p\"")) {
                Matcher pm = Pattern.compile("p='([^']+)'").matcher(stdinText);
                String path = pm.find() ? pm.group(1) : "";
                if (!files.containsKey(path)) {
                    return new RemoteOutside.RunResult(2, "\n" + nonce + ":2\n", "CZ_NO_SUCH_FILE\n", false);
                }
                return new RemoteOutside.RunResult(0, files.get(path) + "\n" + nonce + ":0\n", "", false);
            }
            // Generic remote_exec
            String out = "REMOTE_OK: " + (stdinText.contains("uname -a") ? "Linux box1 6.8" : "ran-command") + "\n";
            if (onStdout != null) onStdout.accept(out);
            return new RemoteOutside.RunResult(0, out + "\n" + nonce + ":0\n", "", false);
        };
    }

    @Test
    void fullAccessToggleConfirmDeclineOutsideReadAndExitCleanup(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Path outsideDir = Files.createDirectories(tmp.resolve("outside-dir"));
        Path outsideFile = outsideDir.resolve("note.txt");
        Files.writeString(outsideFile, "outside-secret-payload\n");

        AtomicInteger step = new AtomicInteger();
        AtomicBoolean sawFullAccessOn = new AtomicBoolean();
        AtomicBoolean sawFullAccessOffAfterToggle = new AtomicBoolean();

        try (MiniDrive drive = new MiniDrive("stub", req -> {
            if (step.incrementAndGet() == 1) {
                return calls("read_file", "{\"path\":\"" + outsideFile.toString().replace("\\", "\\\\") + "\"}");
            }
            return says("Read the external file.");
        })) {
            ScriptIo io = new ScriptIo()
                    .send("/full-access")
                    .send("/full-access on", "n")               // declined -> stays off
                    .send("/full-access on", "y")               // confirmed -> turns on
                    .sendLazy(() -> {
                        sawFullAccessOn.set(Sandbox.isFullAccess(proj));
                        return "Read the outside file.";
                    })
                    .send("y")                                  // approve outside-project read_file
                    .send("/full-access off")
                    .sendLazy(() -> {
                        sawFullAccessOffAfterToggle.set(!Sandbox.isFullAccess(proj));
                        return "/full-access on";
                    })
                    .send("y")                                  // leave full-access ON at /quit to verify finally cleanup
                    .send("/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertTrue(sawFullAccessOn.get(), "Sandbox.isFullAccess was true while /full-access was on");
            assertTrue(sawFullAccessOffAfterToggle.get(), "/full-access off restored sandbox immediately");
            assertFalse(Sandbox.isFullAccess(proj), "ChatRepl.run() finally ALWAYS clears Sandbox fullAccess");

            String out = io.out();
            assertTrue(out.contains("full-access: off"), out);
            assertTrue(out.contains("full-access stays off"), out);
            assertTrue(out.contains("full-access: ON for this session"), out);
            assertTrue(out.contains("full-access: off (OS sandbox and project-root confinement restored)"), out);

            // Confirm prompt showed FULL ACCESS without '[' or ' / ' (required by WebChat.Loop.state()).
            assertTrue(io.prompts.stream().anyMatch(p -> p.contains("FULL ACCESS") && !p.contains("[") && !p.contains(" / ")),
                    "full-access main prompt must stay idle-safe for WebChat: " + io.prompts);

            // Tool actually read outside project root and standing context mentioned full-access mode.
            assertEquals(2, drive.chatRequests.size());
            assertTrue(drive.chatRequests.get(0).path("messages").toString().contains("full-access mode active"),
                    drive.chatRequests.get(0).toString());
            assertTrue(drive.chatRequests.get(1).path("messages").toString().contains("outside-secret-payload"),
                    drive.chatRequests.get(1).toString());
        }
    }

    @Test
    void localToHostedModelSwitchPromptsToDropOrKeepFullAccess(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        SavedModels.put("cloud", "https://api.openai.com/v1", "gpt-5.4", null, null, null, "hosted test");

        // Case A: declining at the local -> hosted prompt turns full-access OFF.
        try (MiniDrive local = new MiniDrive("local-m", req -> says("ok"))) {
            AtomicBoolean fullAccessAfterDecline = new AtomicBoolean(true);
            ScriptIo io = new ScriptIo()
                    .send("/full-access on", "y")
                    .send("/model cloud", "n")
                    .sendLazy(() -> {
                        fullAccessAfterDecline.set(Sandbox.isFullAccess(proj));
                        return "/quit";
                    });
            ChatRepl chat = new ChatRepl(proj, local.url(), "local-m", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertFalse(fullAccessAfterDecline.get(), "declining keep prompt turns Sandbox full-access off");
            assertFalse(chat.isFullAccess());
            assertTrue(io.out().contains("full-access is on and this model is hosted — keep full-access? [y/N] > "), io.out());
            assertTrue(io.out().contains("full-access turned off for hosted model"), io.out());
        }

        // Case B: confirming 'y' keeps full-access ON and emits the hosted warning.
        try (MiniDrive local = new MiniDrive("local-m", req -> says("ok"))) {
            AtomicBoolean fullAccessAfterKeep = new AtomicBoolean(false);
            ScriptIo io = new ScriptIo()
                    .send("/full-access on", "y")
                    .send("/model cloud", "y")
                    .sendLazy(() -> {
                        fullAccessAfterKeep.set(Sandbox.isFullAccess(proj));
                        return "/quit";
                    });
            ChatRepl chat = new ChatRepl(proj, local.url(), "local-m", ChatConsent.Mode.ASK, 10).io(io);
            assertEquals(0, chat.run());

            assertTrue(fullAccessAfterKeep.get(), "confirming keep prompt preserves full-access");
            assertTrue(io.out().contains("hosted model active"), io.out());
            assertFalse(Sandbox.isFullAccess(proj), "exit cleanup still clears full-access");
        }
    }

    @Test
    void remoteCommandsLazyToolRegistrationExecEditUndoAndTabCompletion(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Path sshDir = Files.createDirectories(tmp.resolve("home").resolve(".ssh"));
        Files.writeString(sshDir.resolve("config"), "Host prod-web\n  HostName 10.0.0.10\nHost staging-db\n  HostName 10.0.0.11\nHost *\n  User ops\n");

        // Lazy tool registration unit check: zero remote tools when nothing attached.
        assertFalse(ToolRegistry.standard(proj).withRemote(proj).has("remote_exec"));
        RemoteOutside.attach(proj, "box1");
        ToolRegistry withRem = ToolRegistry.standard(proj).withRemote(proj);
        assertTrue(withRem.has("remote_exec"));
        assertTrue(withRem.has("remote_read"));
        assertTrue(withRem.has("remote_edit"));
        assertTrue(withRem.has("remote_write"));
        assertTrue(withRem.has("remote_transfer"));
        RemoteOutside.clear(proj);

        // End-to-end ChatRepl test: Turn 1 pure local (no remote_* schema), then /remote add, exec, edit, /undo remote, /remote off + re-add.
        Map<String, String> remoteFiles = new ConcurrentHashMap<>();
        remoteFiles.put("/etc/app/config.ini", "port=8080\nmode=dev\n");
        RemoteOutside.runnerForTests(fakeLinuxHost(remoteFiles));

        AtomicInteger reqCount = new AtomicInteger();
        try (MiniDrive drive = new MiniDrive("stub", req -> {
            int n = reqCount.incrementAndGet();
            return switch (n) {
                case 1 -> says("Pure local reply.");
                case 2 -> calls("remote_exec", "{\"command\":\"uname -a\"}");
                case 3 -> calls("remote_edit", "{\"path\":\"/etc/app/config.ini\",\"old_string\":\"mode=dev\",\"new_string\":\"mode=prod\"}");
                case 4 -> says("Updated remote config to prod.");
                case 5 -> says("Acknowledged remote undo.");
                default -> says("Done.");
            };
        })) {
            ScriptIo io = new ScriptIo()
                    .send("Local hello.")                           // Turn 1: no remotes attached
                    .send("/remote add -oProxyCommand=evil")        // rejected by validation
                    .send("/remote add box1")
                    .send("/remote add box2")
                    .send("/remote use box2")
                    .send("/remote use box1")
                    .send("/remote list")
                    .send("Check box1 and switch mode to prod.")    // Turn 2: remote_exec + remote_edit
                    .send("y")                                      // approve remote_exec (read-only)
                    .send("y")                                      // approve remote_edit (mutating)
                    .send("/undo remote")                           // triggers remote undo confirmation
                    .send("y")                                      // approve undo restore
                    .send("What is mode now?")                      // Turn 3: sees undo note in user turn
                    .send("/remote off box2")
                    .send("/remote off")                            // detaches all and keeps callbacks wired
                    .send("/remote add box3")                       // re-attaching mid-session works
                    .send("/quit");

            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 10).io(io);

            // Verify tab completion before run (slash commands + ~/.ssh/config aliases).
            assertTrue(chat.complete("/fu", "/fu").contains("/full-access"));
            assertTrue(chat.complete("/re", "/re").contains("/remote"));
            assertTrue(chat.complete("/full-access ", "").containsAll(List.of("on", "off")));
            assertTrue(chat.complete("/remote ", "").containsAll(List.of("add", "use", "list", "off")));
            assertTrue(chat.complete("/remote add pr", "pr").contains("prod-web"));
            RemoteOutside.attach(proj, "box-complete");
            assertTrue(chat.complete("/remote use b", "b").contains("box-complete"));
            assertTrue(chat.complete("/remote off b", "b").contains("box-complete"));
            RemoteOutside.clear(proj);

            assertEquals(0, chat.run());

            assertFalse(RemoteOutside.hasAny(proj), "ChatRepl.run() finally clears all attached remotes");
            assertEquals("port=8080\nmode=dev\n", remoteFiles.get("/etc/app/config.ini"),
                    "/undo remote restored the original remote file bytes");

            // Turn 1 had ZERO remote_* tools in its schema.
            String turn1Tools = drive.chatRequests.get(0).path("tools").toString();
            assertFalse(turn1Tools.contains("remote_exec"), "pure local chat omits remote tools: " + turn1Tools);

            // Turn 2 advertised remote_* tools and standing context listed attached hosts.
            String turn2Tools = drive.chatRequests.get(1).path("tools").toString();
            assertTrue(turn2Tools.contains("\"remote_exec\"") && turn2Tools.contains("\"remote_edit\"")
                    && turn2Tools.contains("\"remote_transfer\""), turn2Tools);
            String turn2Sys = drive.chatRequests.get(1).path("messages").toString();
            assertTrue(turn2Sys.contains("attached remote hosts: box1, box2; active default: box1"), turn2Sys);

            // Turn 3 received the remote undo notification in conversation history.
            String turn3Msgs = drive.chatRequests.get(4).path("messages").toString();
            assertTrue(turn3Msgs.contains("The user undid the last remote file edit"), turn3Msgs);
            assertTrue(turn3Msgs.contains("restored box1:/etc/app/config.ini"), turn3Msgs);

            String out = io.out();
            assertTrue(out.contains("cannot attach remote host:"), out);
            assertTrue(out.contains("remote_exec  [box1] uname -a"), out);
            assertTrue(out.contains("remote_edit  [box1] /etc/app/config.ini"), out);
            assertTrue(out.contains("restored box1:/etc/app/config.ini"), out);
            assertTrue(out.contains("detached remote host: box2"), out);
            assertTrue(out.contains("detached all remote hosts (1)"), out);
            assertTrue(out.contains("attached remote host: box3"), out);

            // Prompt showed @box1 without '[' or ' / '.
            assertTrue(io.prompts.stream().anyMatch(p -> p.contains("@box1") && !p.contains("[") && !p.contains(" / ")),
                    "remote main prompt must stay idle-safe for WebChat: " + io.prompts);
        }
    }

    @Test
    void webChatNetworkGuardsModelsEndpointBadgesAndStrictCsp(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        SavedModels.put("fast-local", "http://127.0.0.1:8299", "qwen-test", "0.1/0.2", null, null, "test");
        // Put a synthetic API key into config and verify GET /models never leaks it (oss-scan: synthetic-credentials).
        Config.set("CODEZAIKU_API_KEY", "sk-test-never-expose-value-0001");

        // 1. Network-bound WebChat with allowFullAccess=false and allowRemote=false
        WebChat netWeb = new WebChat(List.of(proj), "http://127.0.0.1:9", "local-model", null, ChatConsent.Mode.ASK, 5, null)
                .token("open-sesame")
                .accounts(tmp.resolve("web-net"))
                .budget(2.50)
                .allowFullAccess(false)
                .allowRemote(false);
        netWeb.accounts().put("viewer1", "correct horse", WebAccounts.VIEWER);
        String viewerCookie = netWeb.accounts().session(new WebAccounts.Person("viewer1", WebAccounts.VIEWER), 1);
        netWeb.start("127.0.0.1", 0);
        int port = netWeb.port();
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            String base = "http://127.0.0.1:" + port;

            // Unauthenticated /models -> 401 JSON
            HttpResponse<String> unauthModels = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/models")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauthModels.statusCode());

            // Authenticated /models -> 200 JSON with saved model, zero leaked secrets, strict headers
            HttpResponse<String> modelsResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/models")).header("Cookie", "cz=open-sesame").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, modelsResp.statusCode());
            assertEquals("nosniff", modelsResp.headers().firstValue("X-Content-Type-Options").orElse(""));
            assertEquals(WebChat.POLICY, modelsResp.headers().firstValue("Content-Security-Policy").orElse(""));
            assertTrue(modelsResp.body().contains("\"fast-local\""), modelsResp.body());
            assertFalse(modelsResp.body().contains("sk-test-never-expose"), "GET /models must never expose keys");

            // Owner chat page: strict CSP, badges, quick controls, saved-model picker, zero inline scripts/handlers
            HttpResponse<String> ownerPage = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/chat?project=proj")).header("Cookie", "cz=open-sesame").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ownerPage.statusCode());
            assertEquals(List.of(), PagePolicyTest.breaks(ownerPage.body()), "strict CSP compliance on owner /chat");
            String html = ownerPage.body();
            assertTrue(html.contains("id=\"badge-model\"") && html.contains("id=\"badge-mode\"")
                    && html.contains("id=\"badge-ctx\"") && html.contains("id=\"badge-budget\"")
                    && html.contains("id=\"badge-full-access\"") && html.contains("id=\"badge-remotes\"")
                    && html.contains("id=\"model-pick\"")
                    && html.contains("data-say=\"/compact\"") && html.contains("data-say=\"/budget\"")
                    && html.contains("data-say=\"/thinking on\"") && html.contains("data-say=\"/remote\"")
                    && html.contains("data-say=\"/full-access off\"") && html.contains("data-say=\"/remote off\""), html);

            // Viewer chat page: strict CSP, read-only badges, NO owner controls, NO POST writes
            HttpResponse<String> viewerPage = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/chat?project=proj")).header("Cookie", "cz=" + viewerCookie).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, viewerPage.statusCode());
            assertEquals(List.of(), PagePolicyTest.breaks(viewerPage.body()), "strict CSP compliance on viewer /chat");
            assertFalse(viewerPage.body().contains("data-say=\"/full-access off\""));
            assertFalse(viewerPage.body().contains("data-say=\"/remote off\""));
            assertFalse(viewerPage.body().contains("id=\"model-pick\""));
            HttpResponse<String> viewerWrite = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/chat/say"))
                            .header("Cookie", "cz=" + viewerCookie)
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString("project=proj&say=" + enc("/compact")))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, viewerWrite.statusCode());

            // Wait for REPL to reach ready prompt, then verify /full-access on & /remote add are refused
            waitForLogText(http, base, "open-sesame", "proj", "> ");
            postSay(http, base, "open-sesame", "proj", "/full-access on");
            waitForLogText(http, base, "open-sesame", "proj", "full-access is disabled on a network-bound web chat");
            postSay(http, base, "open-sesame", "proj", "/remote add box1");
            JsonNode logJson = waitForLogText(http, base, "open-sesame", "proj", "remote hosts are disabled on a network-bound web chat");

            // Verify enriched /chat/log JSON fields
            assertEquals("local-model", logJson.path("model").asText());
            assertEquals("local-model", logJson.path("modelName").asText());
            assertFalse(logJson.path("host").asText().isEmpty());
            assertFalse(logJson.path("hosted").asBoolean());
            assertEquals("ask", logJson.path("mode").asText());
            assertFalse(logJson.path("fullAccess").asBoolean());
            assertTrue(logJson.path("remotes").isArray() && logJson.path("remotes").isEmpty());
            assertTrue(logJson.path("activeRemote").isNull());
            assertTrue(logJson.path("tokens").has("prompt") && logJson.path("tokens").has("completion"));
            assertTrue(logJson.path("context").has("used") && logJson.path("context").has("window"));
            assertEquals(2.50, logJson.path("budget").path("limit").asDouble(), 0.001);
            assertTrue(logJson.path("streaming").asBoolean());
        } finally {
            WebChats.end(netWeb);
        }

        // 2. Loopback WebChat with default allowFullAccess=true, allowRemote=true, initial remote attached
        WebChat localWeb = new WebChat(List.of(proj), "http://127.0.0.1:9", "local-model", null, ChatConsent.Mode.ASK, 5, null)
                .addRemote("box1");
        localWeb.start("127.0.0.1", 0);
        try {
            String base = "http://127.0.0.1:" + localWeb.port();
            http.send(HttpRequest.newBuilder(URI.create(base + "/chat?project=proj")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode j1 = waitForLogText(http, base, null, "proj", "@box1 > ");
            assertEquals("ready", j1.path("state").asText(), "@box1 main prompt must be classified as ready");
            assertEquals("box1", j1.path("activeRemote").asText());
            assertEquals(1, j1.path("remotes").size());
            assertFalse(j1.path("fullAccess").asBoolean());

            // Enable full-access interactively via WebChat and verify live badge + ready state
            postSay(http, base, null, "proj", "/full-access on");
            JsonNode asking = waitForLogText(http, base, null, "proj", "enable full-access for this session? [y/N] > ");
            assertEquals("asking you", asking.path("state").asText());
            postSay(http, base, null, "proj", "y");
            JsonNode j2 = waitForLogText(http, base, null, "proj", "FULL ACCESS · @box1 > ");
            assertEquals("ready", j2.path("state").asText(), "FULL ACCESS · @box1 prompt must stay ready");
            assertTrue(j2.path("fullAccess").asBoolean());
        } finally {
            WebChats.end(localWeb);
        }

        // 3. Static verification of cz-chat.js streaming bubble and [y/N] button handling
        String chatJs = WebChat.SCRIPTS.get("chat");
        assertTrue(chatJs.contains("streamEl=el('chat'"), "live partial prose renders in .say.chat bubble");
        assertTrue(chatJs.contains("md(j.partial)"), "live partial prose renders through md()");
        assertTrue(chatJs.contains("thinkEl=el('think'"), "live thinking stays in .say.think");
        assertTrue(chatJs.contains("\\[[yY]\\/[nN]\\]"), "buttons(p) renders [y/N] prompts as buttons");

        // 4. Network-bound CLI flag guard fails closed unless --allow-full-access / --allow-remote are passed
        assertNull(FamiliarMain.webNetworkFlagError(false, true, true, List.of("box1"), true));
        assertNotNull(FamiliarMain.webNetworkFlagError(true, true, false, List.of(), false));
        assertNotNull(FamiliarMain.webNetworkFlagError(true, false, false, List.of("box1"), false));
        assertNull(FamiliarMain.webNetworkFlagError(true, true, true, List.of("box1"), true));
    }

    @Test
    void addDirGuardsPlanModeRemoteToolsAndWebChatBudgetRaisePrompt(@TempDir Path tmp) throws Exception {
        Path proj = setupProject(tmp);
        Path home = tmp.resolve("home");
        Path cfgDir = Files.createDirectories(Config.home());
        Path sshDir = Files.createDirectories(home.resolve(".ssh"));
        Path safeExtra = Files.createDirectories(tmp.resolve("extra-ok"));

        // 1. CLI addDir refuses broad/sensitive directories unless fullAccess is already active.
        ChatRepl guarded = new ChatRepl(proj, "http://127.0.0.1:9", "stub", ChatConsent.Mode.ASK, 5);
        for (Path forbidden : List.of(Path.of("/"), home, cfgDir, sshDir)) {
            boolean threw = false;
            try { guarded.addDir(forbidden); } catch (IllegalArgumentException expected) { threw = true; }
            assertTrue(threw, "addDir must refuse: " + forbidden);
        }
        if (Files.isDirectory(Path.of("/etc"))) {
            boolean threwEtc = false;
            try { guarded.addDir(Path.of("/etc")); } catch (IllegalArgumentException expected) { threwEtc = true; }
            assertTrue(threwEtc, "addDir must refuse /etc");
        }

        // 2. Network-bound ChatRepl (allowFullAccess=false) refuses /add-dir cleanly.
        try (MiniDrive drive = new MiniDrive("stub", req -> says("ok"))) {
            ScriptIo netIo = new ScriptIo().send("/add-dir " + safeExtra, "/quit");
            ChatRepl netChat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 5)
                    .allowFullAccess(false)
                    .io(netIo);
            assertEquals(0, netChat.run());
            assertTrue(netIo.out().contains("adding directories outside the project is disabled on a network-bound web chat"),
                    netIo.out());
            assertTrue(netChat.extraDirs().isEmpty());
        }

        // 3. Interactive /add-dir refuses /, ~, /etc, and requires [y/N] confirmation for ordinary directories.
        try (MiniDrive drive = new MiniDrive("stub", req -> says("ok"))) {
            ScriptIo io = new ScriptIo()
                    .send("/add-dir /")
                    .send("/add-dir ~")
                    .send("/add-dir " + sshDir)
                    .send("/add-dir " + safeExtra, "n")
                    .send("/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 5).io(io);
            assertEquals(0, chat.run());
            assertTrue(chat.extraDirs().isEmpty());
            assertTrue(io.out().contains("cannot add a filesystem root"), io.out());
            assertTrue(io.out().contains("broad home or system root"), io.out());
            assertTrue(io.out().contains("allow read/write access to " + safeExtra.toAbsolutePath().normalize() + " for this session? [y/N] > "), io.out());
            assertTrue(io.out().contains("not added:"), io.out());
        }

        // 4. PLAN mode never registers remote_edit / remote_write / remote_transfer.
        RemoteOutside.runnerForTests(fakeLinuxHost(new ConcurrentHashMap<>()));
        RemoteOutside.attach(proj, "box1");
        ToolRegistry planReg = ToolRegistry.readOnly(proj, null).withRemote(proj, true);
        assertTrue(planReg.has("remote_exec"));
        assertTrue(planReg.has("remote_read"));
        assertFalse(planReg.has("remote_edit"));
        assertFalse(planReg.has("remote_write"));
        assertFalse(planReg.has("remote_transfer"));
        RemoteOutside.clear(proj);

        try (MiniDrive drive = new MiniDrive("stub", req -> says("Plan reply."))) {
            ScriptIo io = new ScriptIo()
                    .send("/remote add box1")
                    .send("Inspect box1.")
                    .send("/quit");
            ChatRepl planChat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.PLAN, 5).io(io);
            assertEquals(0, planChat.run());
            String planTools = drive.chatRequests.get(0).path("tools").toString();
            assertTrue(planTools.contains("\"remote_exec\"") && planTools.contains("\"remote_read\""), planTools);
            assertFalse(planTools.contains("\"remote_edit\""), planTools);
            assertFalse(planTools.contains("\"remote_write\""), planTools);
            assertFalse(planTools.contains("\"remote_transfer\""), planTools);
        }

        // 5. Budget raise prompt keeps '[' and ' / ' so WebChat.Loop.state() stays "asking you", and handles 's'.
        double[] highPrices = new double[]{10_000.0, 10_000.0};
        try (MiniDrive drive = new MiniDrive("stub", req -> says("ok"))) {
            SavedModels.Entry pricey = new SavedModels.Entry("pricey", drive.url(), "stub", highPrices, null, 0.0, null);
            ScriptIo io = new ScriptIo().send("Hi", "r", "s", "/quit");
            ChatRepl chat = new ChatRepl(proj, drive.url(), "stub", ChatConsent.Mode.ASK, 5)
                    .entry(pricey)
                    .budget(0.01)
                    .io(io);
            assertEquals(0, chat.run());
            String raisePrompt = io.prompts.stream().filter(p -> p.contains("New budget in USD")).findFirst().orElse("");
            assertTrue(raisePrompt.contains("[") && raisePrompt.contains(" / "),
                    "budget raise prompt must stay classified as 'asking you' in WebChat: " + raisePrompt);
            assertTrue(io.out().contains("(stopped at budget)"), io.out());
        }
    }

    private static void postSay(HttpClient http, String base, String cookie, String project, String say) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/chat/say"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("project=" + enc(project) + "&say=" + enc(say)));
        if (cookie != null) b.header("Cookie", "cz=" + cookie);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
    }

    private static JsonNode waitForLogText(HttpClient http, String base, String cookie, String project, String want) throws Exception {
        for (int i = 0; i < 200; i++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/chat/log?project=" + enc(project) + "&since=0")).GET();
            if (cookie != null) b.header("Cookie", "cz=" + cookie);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) {
                JsonNode j = JSON.readTree(r.body());
                for (JsonNode e : j.path("entries")) {
                    if (e.path("text").asText("").contains(want)) return j;
                }
                if (j.path("pending").asText("").contains(want)) return j;
            }
            Thread.sleep(50);
        }
        fail("log for " + project + " never contained: " + want);
        return null;
    }
}
