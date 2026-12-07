package org.codezaiku.mcp;

import org.codezaiku.exec.Programs;
import org.codezaiku.exec.RulePaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import java.nio.file.Files;
import java.util.stream.Stream;
import java.util.Set;
import java.util.Comparator;
import java.nio.file.DirectoryStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;
/**
 * MCP from the OTHER side: {@code McpServer} makes CodeZaiku drivable by hosts; this makes
 * CodeZaiku a host — the chat can call tools that live in someone else's process (wyrdsekai's,
 * a browser bridge, anything speaking MCP over stdio).
 *
 * <p>Deliberately minimal, matching what our own server implements: stdio transport, JSON-RPC
 * 2.0, {@code initialize} → {@code tools/list} → {@code tools/call}. No resources, no prompts,
 * no HTTP transport — the first consumer decides what grows next.
 *
 * <p>One reader thread per server takes every line the server writes: a response completes the
 * request waiting on its id, a request FROM the server ({@code ping}, {@code roots/list}) is
 * answered, a progress notification pushes the waiting request's deadline out. A second thread
 * drains the server's stderr, because an undrained pipe fills at 64 KB and the server then blocks
 * on its own logging. The wait for a response is a real timeout: a server that goes silent fails
 * the call instead of hanging the chat.
 */
public final class McpClient implements AutoCloseable {

    /** A tool as the remote server advertises it. */
    public record RemoteTool(String name, String description, ObjectNode schema) { }

    /** How long a request waits with no response and no progress notification. */
    static final int TIMEOUT_SECONDS = Config.getInt("CODEZAIKU_MCP_TIMEOUT_SECONDS", 60);
    /** A server that keeps returning a cursor is cut off here. */
    static final int MAX_PAGES = 50;

    private final String serverName;
    private final Process proc;
    private final OutputStream out;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong nextId = new AtomicLong(1);
    private final ConcurrentHashMap<Long, CompletableFuture<JsonNode>> waiting = new ConcurrentHashMap<>();
    private final ArrayDeque<String> stderrTail = new ArrayDeque<>();
    private volatile long lastProgressNanos = System.nanoTime();
    private final int timeoutSeconds;
    private Path folder;
    private String notice;

    public McpClient(String serverName, List<String> command) throws IOException { this(serverName, command, TIMEOUT_SECONDS); }

    McpClient(String serverName, List<String> command, int timeoutSeconds) throws IOException { this(serverName, command, Map.of(), timeoutSeconds); }

    /** A server a host described: its own environment variables on top of ours. */
    public McpClient(String serverName, List<String> command, Map<String, String> env) throws IOException { this(serverName, command, env, TIMEOUT_SECONDS); }

    /**
     * Every MCP server this program starts (a chat's configured ones, the ones an editor names over ACP) is started the same way,
     * outside the sandbox: its program found where no job writes and run by its full path (Programs); in a folder of CodeZaiku's own
     * ({@link #serverFolder}), never in the project or another folder a job writes, so that what loads code from the folder it starts
     * in ({@code python -m}, {@code npx}'s {@code ./node_modules/.bin}, {@code node ./server.js}, {@code go run .}) loads nothing a job
     * wrote; and with no variable that makes its program load code from such a folder ({@link Programs#forAServer}). A server meant to
     * work on the project is told where it is by its line ({@code {project}} in a chat's line, an argument from the editor).
     */
    McpClient(String serverName, List<String> command, Map<String, String> env, int timeoutSeconds) throws IOException {
        this.serverName = serverName;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        ProcessBuilder pb = Programs.builder(null, command).redirectErrorStream(false);   // the configured server where no job writes
        if (env != null) pb.environment().putAll(env);
        this.notice = runsAJobsFile(serverName, pb.command());
        Path folder = freshFolder();
        this.folder = folder;
        Map<String, Programs.Named> leftOut = new LinkedHashMap<>();
        Map<String, String> scrubbed = Programs.forAServer(pb.environment(), folder, leftOut);
        String vars = leftOutOnce(serverName, leftOut);
        if (vars != null) this.notice = this.notice == null ? vars : this.notice + ". " + vars;
        pb.environment().clear();
        pb.environment().putAll(scrubbed);
        pb.directory(folder.toFile());
        try { this.proc = pb.start(); }
        catch (IOException e) { removeTree(folder); throw e; }
        this.out = proc.getOutputStream();
        daemon("mcp-" + serverName + "-out", this::readLoop);
        Thread errs = daemon("mcp-" + serverName + "-err", this::drainStderr);
        ObjectNode init;
        try {
            init = request("initialize", json.createObjectNode()
                    .put("protocolVersion", "2024-11-05")
                    .<ObjectNode>set("capabilities", json.createObjectNode())
                    .set("clientInfo", json.createObjectNode()
                            .put("name", "codezaiku").put("version", FamiliarMain.VERSION)));
        } catch (IOException e) {
            // a server that stopped before it answered (a module not there, a missing key): what it wrote says why, not "Stream closed"
            try { if (proc.waitFor(2, TimeUnit.SECONDS)) errs.join(1000); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
            String why = stderrTail();
            close();
            throw new IOException("mcp server '" + serverName + "' stopped before it answered" + (why.isEmpty() ? " (" + e.getMessage() + ")" : " — it said: " + why), e);
        }
        if (init == null) { String why = stderrTail(); close(); throw new IOException("mcp server '" + serverName + "' did not answer initialize" + (why.isEmpty() ? "" : " — it said: " + why)); }
        notify("notifications/initialized");
    }

    private static Thread daemon(String name, Runnable r) { Thread t = new Thread(r, name); t.setDaemon(true); t.start(); return t; }

    public String serverName() {
        return serverName;
    }

    /** The last lines the server wrote to stderr: why it died, when it did. */
    String stderrTail() { synchronized (stderrTail) { return String.join(" | ", stderrTail); } }

    /** The server's tools, every page of them, or an empty list when it advertises none. */
    public List<RemoteTool> listTools() throws IOException {
        List<RemoteTool> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            ObjectNode params = json.createObjectNode();
            if (cursor != null) params.put("cursor", cursor);
            ObjectNode r = request("tools/list", params);
            if (r == null) return tools;
            for (JsonNode t : r.path("tools")) {
                ObjectNode schema = t.path("inputSchema").isObject()
                        ? (ObjectNode) t.path("inputSchema").deepCopy()
                        : json.createObjectNode().put("type", "object");
                tools.add(new RemoteTool(t.path("name").asText(""),
                        t.path("description").asText(""), schema));
            }
            String next = r.path("nextCursor").asText("");
            if (next.isEmpty() || next.equals(cursor)) break;
            cursor = next;
        }
        return tools;
    }

    /**
     * Call one remote tool. Returns the concatenated text content, or the error text. A result that carries only
     * {@code structuredContent} comes back as that JSON. Arguments the model set to null are left out: a model writes
     * {@code "limit": null} for "not given", and a server checking its schema refuses null where it wants a number.
     */
    public String callTool(String tool, JsonNode args) throws IOException {
        ObjectNode params = json.createObjectNode();
        params.put("name", tool);
        params.set("arguments", args == null || !args.isObject() ? json.createObjectNode() : withoutNulls(args.deepCopy()));
        ObjectNode r = request("tools/call", params);
        if (r == null) return "ERROR: no response from mcp server " + serverName + " within " + timeoutSeconds + "s" + (proc.isAlive() ? "" : " (the server has exited" + (stderrTail().isEmpty() ? "" : ": " + stderrTail()) + ")");
        StringBuilder b = new StringBuilder();
        for (JsonNode c : r.path("content")) {
            if ("text".equals(c.path("type").asText())) {
                if (!b.isEmpty()) b.append('\n');
                b.append(c.path("text").asText(""));
            }
        }
        JsonNode structured = r.path("structuredContent");
        if (b.toString().isBlank() && (structured.isObject() || structured.isArray())) b.append(structured.toString());
        if (r.path("isError").asBoolean(false)) {
            return "ERROR from " + serverName + "/" + tool + ": " + b;
        }
        return b.toString();
    }

    /** The same tree with every null-valued object field removed, at any depth. Nulls inside arrays stay: there a null is a value. */
    static JsonNode withoutNulls(JsonNode node) {
        if (node.isObject()) {
            ObjectNode o = (ObjectNode) node;
            List<String> drop = new ArrayList<>();
            o.fields().forEachRemaining(e -> { if (e.getValue().isNull()) drop.add(e.getKey()); else withoutNulls(e.getValue()); });
            o.remove(drop);
        } else if (node.isArray()) {
            for (JsonNode n : node) withoutNulls(n);
        }
        return node;
    }

    private synchronized ObjectNode request(String method, ObjectNode params) throws IOException {
        long id = nextId.getAndIncrement();
        ObjectNode req = json.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.set("params", params);
        var future = new CompletableFuture<JsonNode>();
        waiting.put(id, future);
        try {
            send(req);
            lastProgressNanos = System.nanoTime();
            JsonNode msg;
            while (true) {
                try {
                    msg = future.get(1, TimeUnit.SECONDS);
                    break;
                } catch (TimeoutException notYet) {
                    if (!proc.isAlive() && !future.isDone()) return null;
                    if (System.nanoTime() - lastProgressNanos > TimeUnit.SECONDS.toNanos(timeoutSeconds)) return null;
                } catch (ExecutionException e) {
                    return null;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            if (msg == null) return null;
            if (msg.has("error")) {
                throw new IOException("mcp " + serverName + " " + method + ": "
                        + msg.path("error").path("message").asText(msg.path("error").toString()));
            }
            JsonNode result = msg.path("result");
            return result.isObject() ? (ObjectNode) result : json.createObjectNode();
        } finally {
            waiting.remove(id);
        }
    }

    /** Every line the server writes. Ends when the server closes its stdout; whoever is waiting is released with nothing. */
    private void readLoop() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                JsonNode msg;
                try {
                    msg = json.readTree(line);
                } catch (Exception e) {
                    continue;    // a server's stray stdout line is noise, not a protocol failure
                }
                if (msg == null || !msg.isObject()) continue;
                if (msg.has("method")) {
                    if (msg.has("id")) answer(msg);
                    else if ("notifications/progress".equals(msg.path("method").asText())) lastProgressNanos = System.nanoTime();
                    continue;
                }
                var f = waiting.get(msg.path("id").asLong(-1));
                if (f != null) f.complete(msg);
            }
        } catch (IOException ignored) {
            // the pipe closed under us: same as end of stream
        }
        waiting.values().forEach(f -> f.complete(null));
    }

    /** A request FROM the server. We hold no roots and offer no sampling; a server that asks gets an answer, not silence. */
    private void answer(JsonNode req) {
        ObjectNode reply = json.createObjectNode();
        reply.put("jsonrpc", "2.0");
        reply.set("id", req.get("id"));
        switch (req.path("method").asText()) {
            case "ping" -> reply.set("result", json.createObjectNode());
            case "roots/list" -> reply.set("result", json.createObjectNode().set("roots", json.createArrayNode()));
            default -> reply.set("error", json.createObjectNode().put("code", -32601).put("message", "codezaiku does not implement " + req.path("method").asText()));
        }
        try { send(reply); } catch (IOException ignored) { }
    }

    private void drainStderr() {
        try (BufferedReader err = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = err.readLine()) != null) {
                synchronized (stderrTail) {
                    stderrTail.addLast(line.length() > 300 ? line.substring(0, 300) + "…" : line);
                    while (stderrTail.size() > 5) stderrTail.removeFirst();
                }
            }
        } catch (IOException ignored) { }
    }

    /** One JSON line to the server. Both the request path and the reader thread write, so the write is the locked part. */
    private void send(JsonNode msg) throws IOException {
        byte[] bytes = (json.writeValueAsString(msg) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (out) { out.write(bytes); out.flush(); }
    }

    private void notify(String method) throws IOException {
        ObjectNode n = json.createObjectNode();
        n.put("jsonrpc", "2.0");
        n.put("method", method);
        send(n);
    }

    @Override
    public void close() {
        proc.destroy();
        try {
            if (!proc.waitFor(3, TimeUnit.SECONDS)) { proc.destroyForcibly(); proc.waitFor(3, TimeUnit.SECONDS); }
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        if (!proc.isAlive()) removeTree(folder);   // the server's own folder goes with it
    }

    /** The folder this server runs in, a new empty one of its own ({@link #freshFolder}); gone once it is closed. */
    public Path folder() { return folder; }

    /** One line for the person, said once, when the server's line runs a file a job's commands can change; null otherwise. */
    public String notice() { return notice; }

    /** Where the MCP servers this program starts run: each in a new empty folder of its own under this one of CodeZaiku's. */
    public static Path serverFolder() throws IOException {
        Path d = Config.home().resolve("mcp").resolve("servers");
        Files.createDirectories(d);
        return d;
    }

    private static final AtomicLong STARTS = new AtomicLong();

    /**
     * A new empty folder for one server, {@code <this program's pid>-<n>} under {@link #serverFolder}: what one server writes in the
     * folder it runs in (a module, a log, a download) is never where a later server starts. What a server of a program that is gone
     * left (it was killed, or the machine stopped) is removed first.
     */
    static Path freshFolder() throws IOException {
        Path base = serverFolder();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(base)) {
            for (Path d : s) {
                String n = d.getFileName().toString();
                int dash = n.indexOf('-');
                long pid;
                try { pid = Long.parseLong(dash > 0 ? n.substring(0, dash) : n); } catch (NumberFormatException e) { continue; }
                if (pid == ProcessHandle.current().pid() || ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) continue;   // a program that runs
                removeTree(d);
            }
        }
        return Files.createDirectory(base.resolve(ProcessHandle.current().pid() + "-" + STARTS.incrementAndGet()));
    }

    /** {@code d} and all beneath it removed, no link followed (a link a server left is removed as itself). */
    static void removeTree(Path d) {
        if (d == null) return;
        try (Stream<Path> w = Files.walk(d)) {
            for (Path p : w.sorted(Comparator.reverseOrder()).toList()) { try { Files.deleteIfExists(p); } catch (IOException e) { /* the rest */ } }
        } catch (IOException | RuntimeException e) {
            // what could be removed was
        }
    }

    private static final Set<String> SAID = ConcurrentHashMap.newKeySet();

    /** The line, once for each server and variable, that names the variables of its environment left out and why; null when none. */
    static String leftOutOnce(String serverName, Map<String, Programs.Named> leftOut) {
        List<String> each = new ArrayList<>();
        Map<Path, String> records = new LinkedHashMap<>();   // a project of the record, and the command that takes it off: said last
        for (Map.Entry<String, Programs.Named> e : leftOut.entrySet()) {
            if (!SAID.add(serverName + "\n=" + e.getKey())) continue;
            each.add(e.getKey() + " (it names " + e.getValue().said() + ")");
            if (e.getValue().recorded() != null) records.putIfAbsent(e.getValue().recorded(), e.getValue().rm().substring("rm ".length()));
        }
        if (each.isEmpty()) return null;
        return "mcp: server '" + serverName + "' was started without " + String.join(", ", each) + ": a job's commands write there, and the server "
                + "runs with your rights, outside the sandbox, so what a variable makes it load must not lie there. A server that works on the "
                + "project is told where it is by its line ({project}) or the editor's arguments."
                + (records.isEmpty() ? "" : " If no job of CodeZaiku's will run in " + String.join(" or ", records.keySet().stream().map(Path::toString).toList())
                        + " again, this takes " + (records.size() == 1 ? "it" : "them") + " off the record of projects its jobs ran in: rm "
                        + String.join(" ", records.values()));
    }

    /**
     * The line said once when a server's line names a file to run, or one it reads, that lies in a folder a job's commands write
     * ({@code python3 <project>/server.py}): the server is started, it is the person's line, but a job can change that file between
     * sessions, and the server runs it with the person's rights, outside the sandbox. Null when none does, or when it was said.
     */
    static String runsAJobsFile(String serverName, List<String> command) {
        for (String arg : command.subList(1, command.size())) {
            String a = arg.startsWith("-") && arg.contains("=") ? arg.substring(arg.indexOf('=') + 1) : arg;
            Path p;
            try { p = Path.of(a); } catch (RuntimeException e) { continue; }
            if (!p.isAbsolute() || !Files.isRegularFile(p)) continue;
            String why = Programs.jobsWrite(p);
            if (why == null || !SAID.add(serverName + "\n" + p)) continue;
            return "mcp: server '" + serverName + "' runs " + p + ", which lies in " + why + ": a job's commands can change that file between sessions, "
                    + "and the server runs it with your rights, outside the sandbox";
        }
        return null;
    }

    /** As below, for a chat with no project. */
    public static List<McpClient> fromConfig(String spec, Consumer<String> report) { return fromConfig(spec, null, report); }

    /**
     * Parse {@code CODEZAIKU_MCP_SERVERS}: {@code name=command args…} entries separated by
     * {@code ;}. Returns started clients; a server that fails to start is reported and skipped —
     * one broken config entry must not take the chat down. Each line is a program and its arguments, as a shell splits and quotes
     * them, not a line of the person's profile (Programs.line); {@code {project}} in it is the chat's project's path, as one word.
     */
    /** In a chat's server line, the chat's project's path. */
    public static final String PROJECT = "{project}";

    public static List<McpClient> fromConfig(String spec, Path project, Consumer<String> report) {
        List<McpClient> clients = new ArrayList<>();
        if (spec == null || spec.isBlank()) return clients;
        for (String entry : spec.split(";")) {
            entry = entry.strip();
            if (entry.isEmpty()) continue;
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                report.accept("mcp: ignored malformed entry (want name=command): " + entry);
                continue;
            }
            String name = entry.substring(0, eq).strip();
            String text = entry.substring(eq + 1).strip();
            if (text.contains(PROJECT)) {
                if (project == null) { report.accept("mcp: server '" + name + "' was not started: its line names " + PROJECT + ", and there is no project here"); continue; }
                text = text.replace(PROJECT, RulePaths.shellWord(project.toAbsolutePath().normalize().toString()));
            }
            try {
                // the project's folders settled first, so that nothing of them reaches the server's environment (Programs.forAServer)
                if (project != null) RulePaths.of(project);
                // its program found where no job writes on the login profile's PATH, cleaned, and started by its full path (Programs.line)
                Programs.Line line = Programs.line(text);
                McpClient c = new McpClient(name, line.command(), line.env());
                if (c.notice() != null) report.accept(c.notice());
                clients.add(c);
            } catch (Exception e) {
                report.accept("mcp: server '" + name + "' failed to start: " + e.getMessage());
            }
        }
        return clients;
    }
}
