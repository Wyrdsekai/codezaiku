package org.codezaiku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The one line for the person, as the program's own processes say it or keep silent: over MCP on the first tool's answer of a day, for
 * every process of the home (two servers, one after the other, say it once); and nowhere in what a program reads: `run
 * --output-format json` writes the same bytes, and ACP the same messages, with a line to say as without; ACP only names it in the
 * result's _meta, under both keys, on its first prompt of the day. The line is a newer version this install does not take by itself
 * (check) and what an automatic update did; the model is a stand-in on the loopback that finishes every turn, and nothing else is asked.
 */
class NoticeProcessTest {
    static final ObjectMapper J = new ObjectMapper();
    @TempDir Path home;
    @TempDir Path project;
    HttpServer drive;
    /** What the stand-in model was sent. */
    final List<String> asked = new CopyOnWriteArrayList<>();

    @BeforeEach void standInModel() throws IOException {
        String done = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"task_done\",\"arguments\":\"{\\\"summary\\\":\\\"the stand-in says done\\\"}\"}}]}}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,\"total_tokens\":110}}";
        drive = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        drive.createContext("/", x -> {
            asked.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = done.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        drive.start();
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku/config"), "update = check\n");
    }

    @AfterEach void down() { drive.stop(0); }

    /** Lines to say: a newer release known from the day's ask (made just now, so nothing is asked), and what an automatic update did. */
    void linesToSay() throws IOException {
        Path latest = home.resolve(".codezaiku/codezaiku-latest.txt");
        Files.writeString(latest, "9.9.9");
        Files.setLastModifiedTime(latest, FileTime.from(Instant.now()));
        Files.writeString(home.resolve(".codezaiku/update-news"), "CodeZaiku updated itself to 0.3.27 (from 0.3.26).\n");
    }

    void nothingToSay() throws IOException {
        Files.deleteIfExists(home.resolve(".codezaiku/codezaiku-latest.txt"));
        Files.deleteIfExists(home.resolve(".codezaiku/update-news"));
    }

    /** The program as a host or a person starts it: a process of its own, this home, the stand-in model, nothing asked of anyone. */
    final class Program implements AutoCloseable {
        final Process p;
        final BlockingQueue<String> out = new LinkedBlockingQueue<>();
        final Path err;
        Program(String... args) throws IOException {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-Dcodezaiku.notice.url=http://127.0.0.1:9",
                    "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain"));
            cmd.addAll(List.of(args));
            err = Files.createTempFile(home, "err", ".txt");
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(project.toFile()).redirectError(err.toFile());
            pb.environment().put("CODEZAIKU_DRIVE", "http://127.0.0.1:" + drive.getAddress().getPort());
            pb.environment().remove("CODEZAIKU_UPDATE");
            p = pb.start();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) out.add(l);
                } catch (IOException ignored) { }
            }, "notice-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        /** A request on a line, and every line written until the one that answers it, that one last. */
        List<String> ask(String json, int id) throws Exception {
            p.getOutputStream().write((json + "\n").getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().flush();
            List<String> got = new ArrayList<>();
            long end = System.currentTimeMillis() + 120_000;
            while (System.currentTimeMillis() < end) {
                String l = out.poll(500, TimeUnit.MILLISECONDS);
                if (l == null) continue;
                got.add(l);
                try { if (J.readTree(l).path("id").asInt(-1) == id && !J.readTree(l).has("method")) return got; } catch (IOException notJson) { }
            }
            throw new AssertionError("no answer to " + json + "; so far " + got);
        }

        @Override public void close() throws Exception {
            try { p.getOutputStream().close(); } catch (IOException ignored) { }
            if (!p.waitFor(60, TimeUnit.SECONDS)) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        }
    }

    static final String GREET = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"0\"}}}";

    String toolCall() { return "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"show_conventions\",\"arguments\":{\"project\":" + J.valueToTree(project.toString()) + "}}}"; }

    JsonNode mcpAnswer() throws Exception {
        try (Program mcp = new Program("mcp")) {
            mcp.ask(GREET, 1);
            List<String> got = mcp.ask(toolCall(), 2);
            return J.readTree(got.get(got.size() - 1));
        }
    }

    @Test
    void overMcpTheFirstToolAnswerOfTheDaySaysItForEveryServerOfTheHome() throws Exception {
        linesToSay();
        JsonNode first = mcpAnswer();
        JsonNode content = first.path("result").path("content");
        assertEquals(2, content.size(), first.toString());
        String note = content.get(1).path("text").asText();
        assertTrue(note.startsWith("A note from CodeZaiku for the person you are working with") && note.contains("CodeZaiku 9.9.9 is available"), note);
        JsonNode second = mcpAnswer();   // another server, another process, the same day
        assertEquals(1, second.path("result").path("content").size(), "said once a day for the whole home: " + second);
        assertEquals(J.writeValueAsString(content.get(0)), J.writeValueAsString(second.path("result").path("content").get(0)));
    }

    /** What `run --output-format json` writes: stdout whole, and stderr without the clock's time at the head of its log lines and the requests' sizes. */
    String[] run() throws Exception {
        try (Program run = new Program("run", "--output-format", "json", "-C", project.toString(), "say hi")) {
            run.p.getOutputStream().close();
            assertTrue(run.p.waitFor(120, TimeUnit.SECONDS));
            Thread.sleep(200);
            List<String> lines = new ArrayList<>(); run.out.drainTo(lines);
            // the sizes of the requests aside: a run's own checkpoint folder is named in them, with seven or eight signs of a random number
            String err = Files.readString(run.err).replaceAll("(?m)^\\d\\d:\\d\\d:\\d\\d ", "").replaceAll("\\d+ req-chars", "N req-chars").replaceAll("\\d+% of (\\d+) \\(\\d+ tokens;", "N% of $1 (N tokens;");
            return new String[]{String.join("\n", lines), err};
        }
    }

    @Test
    void runWritesTheSameBytesWithALineToSayAsWithout() throws Exception {
        nothingToSay();
        String[] without = run();
        assertTrue(without[0].contains("\"summary\" : \"the stand-in says done\""), without[0] + without[1]);
        linesToSay();
        String[] with = run();
        assertEquals(without[0], with[0], "the document");
        assertEquals(without[1], with[1], "its stderr");
        assertFalse(with[0].contains("9.9.9") || with[1].contains("9.9.9") || with[1].contains("updated itself"));
        assertTrue(Files.exists(home.resolve(".codezaiku/update-news")), "nothing was told, so nothing was taken");
        assertTrue(asked.size() >= 4, "the instrument: both jobs asked the model");
        assertTrue(asked.stream().noneMatch(b -> b.contains("9.9.9") || b.contains("updated itself")), "the model is given nothing of the line");
    }

    /** One ACP session, two prompts: every line written, prompt by prompt. */
    List<List<String>> acp() throws Exception {
        try (Program acp = new Program("acp")) {
            acp.ask("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"clientCapabilities\":{}}}", 1);
            acp.ask("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/new\",\"params\":{\"cwd\":" + J.valueToTree(project.toString()) + ",\"mcpServers\":[]}}", 2);
            List<List<String>> out = new ArrayList<>();
            for (int id = 3; id <= 4; id++) {
                String prompt = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"session/prompt\",\"params\":{\"sessionId\":\"cp-1\",\"prompt\":[{\"type\":\"text\",\"text\":\"say hi\"}]}}";
                List<String> got = acp.ask(prompt, id);
                // the server answers a prompt a moment before it frees the session's one slot: a second prompt sent at once is refused, and sent again
                for (int i = 0; i < 20 && J.readTree(got.get(got.size() - 1)).path("error").path("code").asInt() == -32600; i++) { Thread.sleep(100); got = acp.ask(prompt, id); }
                out.add(got);
            }
            return out;
        }
    }

    @Test
    void acpSaysTheSameMessagesAndNamesTheLineOnlyInTheResultsMeta() throws Exception {
        nothingToSay();
        List<List<String>> without = acp();
        linesToSay();
        List<List<String>> with = acp();
        for (int i = 0; i < 2; i++) {
            List<String> w = with.get(i), wo = without.get(i);
            assertEquals(wo.subList(0, wo.size() - 1), w.subList(0, w.size() - 1), "the session's messages, byte for byte, prompt " + (i + 1));
        }
        ObjectNode first = (ObjectNode) J.readTree(with.get(0).get(with.get(0).size() - 1));
        String notice = first.path("result").path("_meta").path("codezaiku").path("notice").asText(null);
        assertNotNull(notice, first.toString());
        assertTrue(notice.startsWith("CodeZaiku 9.9.9 is available"), notice);
        assertEquals(notice, first.path("result").path("_meta").path("codeplane").path("notice").asText(), "and its old-name twin");
        for (String key : List.of("codezaiku", "codeplane")) ((ObjectNode) first.path("result").path("_meta").path(key)).remove("notice");
        assertEquals(J.readTree(without.get(0).get(without.get(0).size() - 1)), first, "the result, the field aside");
        JsonNode second = J.readTree(with.get(1).get(with.get(1).size() - 1));
        assertFalse(second.path("result").path("_meta").path("codezaiku").has("notice"), "the first prompt of the day only");
        for (List<String> prompt : with) for (String l : prompt.subList(0, prompt.size() - 1)) assertFalse(l.contains("9.9.9"), l);
    }
}
