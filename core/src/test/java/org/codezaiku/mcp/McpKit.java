package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * What the MCP tests share: requests of either era, a project and a stand-in model's answers, a home of the test's own, and the
 * processes a test started, found by that home's path in their command line (every job and server a test starts names it there) and
 * ended by their process id.
 */
final class McpKit {
    private McpKit() { }

    static final ObjectMapper J = new ObjectMapper();
    static final String TASK = "Add a function add(a, b) that returns a + b to calc.py.";

    /** A request of revision 2026-07-28, declaring the tasks extension when {@code tasks}. */
    static ObjectNode modern(int id, String method, ObjectNode params, boolean tasks) {
        ObjectNode r = J.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
        ObjectNode p = params == null ? J.createObjectNode() : params.deepCopy();
        ObjectNode meta = p.putObject("_meta");
        meta.put(Modern.PROTOCOL, Modern.VERSION);
        ObjectNode caps = meta.putObject(Modern.CLIENT_CAPABILITIES);
        if (tasks) caps.putObject("extensions").putObject(Modern.TASKS);
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "test-client").put("version", "1");
        r.set("params", p);
        return r;
    }

    /** A request as a client of an earlier revision sends it after its greeting. */
    static ObjectNode legacy(int id, String method, ObjectNode params) {
        ObjectNode r = J.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
        r.set("params", params == null ? J.createObjectNode() : params);
        return r;
    }

    /** tools/call's params: the tool and its arguments. */
    static ObjectNode call(String tool, ObjectNode args) {
        ObjectNode p = J.createObjectNode().put("name", tool);
        p.set("arguments", args);
        return p;
    }

    static ObjectNode taskParams(String id) { return J.createObjectNode().put("taskId", id); }

    /** A project of one file, in {@code dir}. */
    static Path project(Path dir) throws IOException {
        Path p = Files.createDirectories(dir.resolve("proj"));
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        return p;
    }

    /** The model's first answer: calc.py written with add(a, b). */
    static ObjectNode writesCalc() {
        return RecordingModel.calls("write_file", J.createObjectNode()
                .put("path", "calc.py").put("content", "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a + b\n"));
    }

    static ObjectNode done() { return RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}"); }

    /** Whether the conversation of a request holds a call of the model's to {@code tool}. */
    static boolean called(JsonNode req, String tool) {
        for (JsonNode m : req.path("messages")) {
            if (!"assistant".equals(m.path("role").asText())) continue;
            for (JsonNode c : m.path("tool_calls")) if (tool.equals(c.path("function").path("name").asText())) return true;
        }
        return false;
    }

    /** The stand-in's answers of a job that writes calc.py and finishes. */
    static ObjectNode writesThenDone(JsonNode req) { return called(req, "write_file") ? done() : writesCalc(); }

    /** A home of the test's own for this process (the jobs it starts are given it); the real one back by {@link #homeBack}. */
    static String homeAt(Path home) throws IOException {
        String real = System.getProperty("user.home");
        Files.createDirectories(home);
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        return real;
    }

    static void homeBack(String real) {
        System.setProperty("user.home", real);
        Config.invalidate();
    }

    /** The processes alive now whose command line names {@code home}: a test's own jobs and servers. */
    static List<ProcessHandle> under(Path home) {
        String h = home.toString();
        List<ProcessHandle> out = new ArrayList<>();
        ProcessHandle.allProcesses().forEach(p -> {
            if (p.pid() != ProcessHandle.current().pid() && p.isAlive() && commandLine(p).contains(h)) out.add(p);
        });
        return out;
    }

    /** A process's command line, whole: from /proc where there is one (Java's own reading stops at a page), else as Java reads it. */
    static String commandLine(ProcessHandle p) {
        Path proc = Path.of("/proc", String.valueOf(p.pid()), "cmdline");
        try { if (Files.isReadable(proc)) return new String(Files.readAllBytes(proc), StandardCharsets.UTF_8).replace('\u0000', ' '); }
        catch (IOException e) { return ""; }
        return p.info().commandLine().orElse("");
    }

    /** Every process that names {@code home} ended by its process id, forcibly; their ids. */
    static List<Long> reap(Path home) throws InterruptedException {
        List<Long> ended = new ArrayList<>();
        for (ProcessHandle p : under(home)) {
            ended.add(p.pid());
            String line = commandLine(p);
            System.out.println("  ending " + p.pid() + ": " + line.substring(0, Math.min(line.length(), 160)) + " … " + line.substring(Math.max(0, line.length() - 160)));
            p.destroyForcibly();
        }
        long until = System.currentTimeMillis() + 10_000;
        while (!under(home).isEmpty() && System.currentTimeMillis() < until) Thread.sleep(100);
        return ended;
    }

    /** The job's process id, as its status file says it; -1 before it says. */
    /**
     * A job's process id: the one the server wrote when it started the job ({@code pid}, there before the call that started it is answered
     * and before the job's first model request), else its status file's. Read from the status file alone it was -1 on a Mac when the
     * job's first model request came before its status file held its number, and a test then took "no process" for "the job ended".
     */
    static long pidOf(McpJobs.Job j) {
        try { return Long.parseLong(Files.readString(j.dir().resolve("pid")).strip()); }
        catch (IOException | RuntimeException e) { /* not written yet: the status file's */ }
        try { return J.readTree(Files.readString(j.dir().resolve("status.json"))).path("pid").asLong(-1); }
        catch (IOException | RuntimeException e) { return -1; }
    }

    /** Waits until {@code check} holds, at most {@code ms}. */
    static boolean until(long ms, BooleanSupplier check) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (check.getAsBoolean()) return true; Thread.sleep(100); }
        return check.getAsBoolean();
    }

    /** The program's MCP server, as a host starts it: a process of its own on stdio, with this home. */
    static final class Server implements AutoCloseable {
        final Process p;
        private final OutputStream in;
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();

        Server(Path home, Path stderr, String... jvm) throws IOException {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
            cmd.addAll(List.of(jvm));
            cmd.addAll(List.of("-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                    "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "mcp"));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(stderr.toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            p = pb.start();
            in = p.getOutputStream();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = r.readLine()) != null) lines.add(l);
                } catch (IOException ignored) { }
            }, "mcp-test-server-reader");
            reader.setDaemon(true);
            reader.start();
        }

        /** One message on a line, answered or not. */
        void send(JsonNode msg) throws IOException {
            in.write((J.writeValueAsString(msg) + "\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
        }

        /** Every line the server wrote so far, taken. */
        List<String> written() { List<String> out = new ArrayList<>(); lines.drainTo(out); return out; }

        /** Its input closed, as a host closes it. */
        void closeInput() { try { in.close(); } catch (IOException ignored) { } }

        /** One request on a line, and its answer (the line whose id is the request's), within {@code ms}. */
        JsonNode ask(JsonNode req, long ms) throws Exception {
            send(req);
            long end = System.currentTimeMillis() + ms;
            while (true) {
                String l = lines.poll(Math.max(1, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                if (l == null) throw new AssertionError("no answer to " + req.path("method").asText() + " within " + ms + " ms");
                JsonNode a;
                try { a = J.readTree(l); } catch (IOException notJson) { continue; }   // a JVM agent's own line (a debugger says where it listens)
                if (a.path("id").equals(req.path("id"))) return a;
            }
        }

        /** Ended with stdin closed, as a host ends it; else by its process id. */
        @Override public void close() throws Exception {
            try { in.close(); } catch (IOException ignored) { }
            if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); p.waitFor(10, TimeUnit.SECONDS); }
        }
    }
}
