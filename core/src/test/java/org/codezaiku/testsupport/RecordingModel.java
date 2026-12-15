package org.codezaiku.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A model server on a loopback port of its own for the tests of a whole job: every chat request is kept as it came, and the answer is
 * what the test's function makes of it. An answer carries token counts ({@link #usage}), so a job on a priced model has a cost.
 */
public final class RecordingModel implements AutoCloseable {

    public static final ObjectMapper J = new ObjectMapper();

    private final HttpServer server;
    private final List<JsonNode> requests = new ArrayList<>();
    private final Function<JsonNode, ObjectNode> reply;
    private volatile long promptTokens = 1000, completionTokens = 50;
    private volatile Double reportedCost;
    private volatile int window = 8192;
    private volatile Integer slots;
    private volatile boolean swaps;
    private final List<String> paths = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    public RecordingModel(Function<JsonNode, ObjectNode> reply) throws IOException {
        this.reply = reply;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "recording-model"); t.setDaemon(true); return t; }));
        server.createContext("/", this::answer);
        server.start();
    }

    public String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    /** The token counts every answer carries from now on. */
    public RecordingModel usage(long prompt, long completion) { this.promptTokens = prompt; this.completionTokens = completion; return this; }

    /** The context window /props reports. */
    public RecordingModel window(int tokens) { this.window = tokens; return this; }

    /** How many requests at once /props says the server serves (llama.cpp's total_slots); unset, it says nothing of it. */
    public RecordingModel slots(int n) { this.slots = n; return this; }

    /**
     * A server that loads models on demand, as llama-swap does: its own /props is refused ("no model id could be identified") and loads
     * nothing; a model's properties are at /upstream/&lt;model&gt;/props, which loads it.
     */
    public RecordingModel swaps() { this.swaps = true; return this; }

    /** On a server that loads on demand: a load (a request for /upstream/&lt;model&gt;/props) is held, as a model that takes minutes to load. */
    public RecordingModel holdsLoads() { this.holdsLoads = true; return this; }

    private volatile boolean holdsLoads;

    /**
     * On a server that loads models on demand: a model's /upstream/&lt;model&gt;/props says nothing of it (no window, no slots) until a chat
     * request naming it has been answered, as llama-swap's does before the model is loaded; the one-token request a job sends to load it.
     */
    public RecordingModel loadsOnFirstChat() { this.loadsOnFirstChat = true; return this; }

    private volatile boolean loadsOnFirstChat;
    private final Set<String> loaded = ConcurrentHashMap.newKeySet();

    /**
     * On a server that loads models on demand ({@link #swaps}): each time a request for one model came while a request for another was
     * being answered ("beta while alpha"), which on a real such server swaps a model out under a running job. A request for a model is
     * a chat request naming it, or its /upstream/&lt;model&gt;/props.
     */
    public List<String> overlaps() { synchronized (inFlight) { return List.copyOf(overlaps); } }

    private final Map<String, Integer> inFlight = new HashMap<>();
    private final List<String> overlaps = new ArrayList<>();

    private String begin(String model) {
        if (!swaps || model == null || model.isEmpty()) return null;
        synchronized (inFlight) {
            for (var e : inFlight.entrySet()) if (e.getValue() > 0 && !e.getKey().equals(model)) overlaps.add(model + " while " + e.getKey());
            inFlight.merge(model, 1, Integer::sum);
        }
        return model;
    }

    private void end(String model) {
        if (model == null) return;
        synchronized (inFlight) { inFlight.merge(model, -1, Integer::sum); }
    }

    /** Every request so far, as its method and path (and for a chat request, the model it named), oldest first. */
    public List<String> paths() { synchronized (paths) { return List.copyOf(paths); } }

    /** A host that says what each call cost, in dollars, beside the token counts (OpenRouter's usage.cost). */
    public RecordingModel reportsCost(Double dollars) { this.reportedCost = dollars; return this; }

    /** Every chat request so far, oldest first. */
    public List<JsonNode> requests() { synchronized (requests) { return List.copyOf(requests); } }

    /** The Authorization header of every request so far, oldest first: "" where a request carried none. */
    public List<String> keysSent() { synchronized (keys) { return List.copyOf(keys); } }

    private final List<String> keys = new ArrayList<>();

    private void answer(HttpExchange ex) throws IOException {
        String said = ex.getRequestHeaders().getFirst("Authorization");
        synchronized (keys) { keys.add(said == null ? "" : said); }
        String path = ex.getRequestURI().getPath();
        String upstream = path.startsWith("/upstream/") && path.endsWith("/props") ? path.substring("/upstream/".length(), path.length() - "/props".length()) : null;
        String model = upstream;
        if (path.endsWith("/chat/completions")) {
            byte[] in = ex.getRequestBody().readAllBytes();
            model = J.readTree(in).path("model").asText();
            String m = begin(model);
            try { answer(ex, path, in); } finally { end(m); }
            return;
        }
        String m = begin(model);
        try {
            if (upstream != null && holdsLoads) {   // the load is held: it is recorded, and nothing comes back while the test runs
                synchronized (paths) { paths.add(ex.getRequestMethod() + " " + path); }
                try { Thread.sleep(600_000); } catch (InterruptedException e) { /* the stand-in stops */ }
                return;
            }
            answer(ex, path, ex.getRequestBody().readAllBytes());
        } finally { end(m); }
    }

    private void answer(HttpExchange ex, String path, byte[] in) throws IOException {
        String body;
        int code = 200;
        if (!path.endsWith("/chat/completions")) {
            synchronized (paths) { paths.add(ex.getRequestMethod() + " " + path); }
            String props = "{\"default_generation_settings\":{\"n_ctx\":" + window + "}" + (slots == null ? "" : ",\"total_slots\":" + slots) + "}";
            if (swaps && path.equals("/props")) { code = 400; body = "{\"error\":\"no model id could be identified\"}"; }
            else if (loadsOnFirstChat && path.startsWith("/upstream/") && !loaded.contains(path.substring(10, path.length() - 6))) body = "{}";
            else body = path.contains("props") ? props : "{\"data\":[{\"id\":\"stand-in\"}]}";
        } else {
            JsonNode req = J.readTree(in);
            synchronized (paths) { paths.add(ex.getRequestMethod() + " " + path + " " + req.path("model").asText()); }
            loaded.add(req.path("model").asText());
            ObjectNode message;
            synchronized (requests) { requests.add(req); }
            calls.incrementAndGet();
            message = reply.apply(req);
            if (message == null) {   // the test holds this call: nothing comes back while it runs
                try { Thread.sleep(600_000); } catch (InterruptedException e) { return; }
                return;
            }
            ObjectNode out = J.createObjectNode();
            ObjectNode choice = out.putArray("choices").addObject();
            choice.set("message", message);
            choice.put("finish_reason", message.has("tool_calls") ? "tool_calls" : "stop");
            ObjectNode u = out.putObject("usage");
            u.put("prompt_tokens", promptTokens).put("completion_tokens", completionTokens).put("total_tokens", promptTokens + completionTokens);
            if (reportedCost != null) u.put("cost", reportedCost);
            body = out.toString();
        }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    /** An assistant message that calls one tool. */
    public static ObjectNode calls(String tool, String args) {
        ObjectNode m = J.createObjectNode().put("role", "assistant");
        ObjectNode c = m.putArray("tool_calls").addObject();
        c.put("id", "c" + System.nanoTime());
        c.put("type", "function");
        c.putObject("function").put("name", tool).put("arguments", args);
        return m;
    }

    /** An assistant message that calls one tool, its arguments made from an object. */
    public static ObjectNode calls(String tool, ObjectNode args) { return calls(tool, args.toString()); }

    /** The names of the tools a request offered, in order. */
    public static List<String> toolNames(JsonNode request) {
        List<String> out = new ArrayList<>();
        for (JsonNode t : request.path("tools")) out.add(t.path("function").path("name").asText());
        return out;
    }

    /** Every user message of a request, joined. */
    public static String userText(JsonNode request) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : request.path("messages")) if ("user".equals(m.path("role").asText())) sb.append(m.path("content").asText("")).append('\n');
        return sb.toString();
    }

    /** Every system message of a request, joined. */
    public static String systemText(JsonNode request) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode m : request.path("messages")) if ("system".equals(m.path("role").asText())) sb.append(m.path("content").asText("")).append('\n');
        return sb.toString();
    }

    @Override public void close() { server.stop(0); }
}
