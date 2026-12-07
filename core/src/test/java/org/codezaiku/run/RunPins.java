package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the pins of "a run without the new options is today's run" share: the job they run (a project of one file, a model that writes
 * the file and then finishes), the home each test runs in, and the requests of the run as the stand-in model received them, written
 * so that two runs in different folders on different days compare equal.
 */
final class RunPins {

    private RunPins() { }

    static final String TASK = "Add a function add(a, b) that returns a + b to calc.py.";

    /** A project of one file, in {@code dir}. */
    static Path project(Path dir) throws Exception {
        Path p = dir.resolve("proj");
        Files.createDirectories(p);
        Files.writeString(p.resolve("calc.py"), "def sub(a, b):\n    return a - b\n");
        return p;
    }

    /** The model of the pinned job: it writes calc.py on its first turn and finishes on every turn after. */
    static RecordingModel model() throws Exception {
        return new RecordingModel(req -> {
            if (!called(req, "write_file")) return writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add(a, b) to calc.py.\"}");
        });
    }

    /** The pinned job's first call: calc.py written with add(a, b) below sub. */
    static ObjectNode writesCalc() {
        return RecordingModel.calls("write_file", RecordingModel.J.createObjectNode()
                .put("path", "calc.py").put("content", "def sub(a, b):\n    return a - b\n\n\ndef add(a, b):\n    return a + b\n"));
    }

    /** Whether the conversation of a request holds a call of the model's to {@code tool}. */
    static boolean called(JsonNode req, String tool) {
        for (JsonNode m : req.path("messages")) {
            if (!"assistant".equals(m.path("role").asText())) continue;
            for (JsonNode c : m.path("tool_calls")) if (tool.equals(c.path("function").path("name").asText())) return true;
        }
        return false;
    }

    /**
     * A request or a document as it was sent, every field kept, with only what must differ between two runs replaced, as the capture from
     * dev was: the project's path and the folder around it, the run's id, and the tool calls' ids (numbered in the order they appear).
     */
    static JsonNode whole(JsonNode n, Path project, Map<String, String> ids) {
        Path given = project.toAbsolutePath().normalize();
        // the project by its real path too: the shell tool names the project's root by it, as 0.3.21 did (captured on a Mac, round 8),
        // and on macOS the temporary folder is reached through /var, a link to /private/var, so the two spellings differ there
        Path real = given;
        try { real = given.toRealPath(); } catch (IOException e) { /* not there: as given */ }
        return whole(n, null, List.of(real.toString(), given.toString()), List.of(real.getParent().toString(), given.getParent().toString()), ids);
    }

    private static JsonNode whole(JsonNode n, String key, List<String> proj, List<String> parent, Map<String, String> ids) {
        if (n.isObject()) {
            ObjectNode o = RecordingModel.J.createObjectNode();
            n.fields().forEachRemaining(e -> o.set(e.getKey(), whole(e.getValue(), e.getKey(), proj, parent, ids)));
            return o;
        }
        if (n.isArray()) {
            ArrayNode a = RecordingModel.J.createArrayNode();
            for (JsonNode e : n) a.add(whole(e, null, proj, parent, ids));
            return a;
        }
        if (n.isTextual()) {
            if ("id".equals(key) || "tool_call_id".equals(key)) return TextNode.valueOf(ids.computeIfAbsent(n.asText(), k -> "id-" + (ids.size() + 1)));
            String t = n.asText();
            for (String p : proj) t = t.replace(p, "<PROJECT>");   // the longer, real spelling first: it holds the other as its tail
            for (String p : parent) t = t.replace(p, "<DIR>");
            return TextNode.valueOf(t.replaceAll("run-\\d{8}-\\d{6}-[0-9a-f]+", "run-<ID>"));
        }
        return n;
    }

    /** The requests of a run, whole, as {@link #whole} gives them. */
    static ArrayNode whole(List<JsonNode> requests, Path project) {
        Map<String, String> ids = new LinkedHashMap<>();
        ArrayNode out = RecordingModel.J.createArrayNode();
        for (JsonNode r : requests) out.add(whole(r, project, ids));
        return out;
    }

    /**
     * A document as dev wrote it: the field every job ends with now ({@code web}, what it asked of the web, added in round 2 after every
     * other field) checked to be the last one and to say that nothing was asked, then set aside, so the rest compares with dev's whole.
     */
    static JsonNode devShape(JsonNode doc) {
        List<String> k = keys(doc);
        if (k.isEmpty() || !k.get(k.size() - 1).equals("web")) throw new AssertionError("the web field is the document's last: " + k);
        JsonNode w = doc.path("web");
        String zero = "{\"allowed\":true,\"searches\":0,\"queries\":[],\"pages\":0,\"addresses\":[],\"requests\":0,\"sent\":[],\"library\":[],"
                + "\"seconds\":0.0,\"notCounted\":\"" + RunVerb.State.WEB_NOT_COUNTED + "\"}";
        if (!w.toString().equals(zero)) throw new AssertionError("nothing was asked of the web: " + w);
        ObjectNode copy = doc.deepCopy();
        copy.remove("web");
        // round 7's field, the one difference from dev's document: present when the job's commands ran, and here nothing was left running
        JsonNode left = doc.path("leftRunning");
        if (!left.isMissingNode()) {
            if (left.path("count").asInt(-1) != 0 || !left.path("names").isArray() || !left.path("names").isEmpty() || !left.path("grouped").isBoolean()
                    || left.path("grouped").asBoolean() == left.has("note"))
                throw new AssertionError("nothing was left running, and a note only where the job had no group: " + left);
            copy.remove("leftRunning");
        }
        return copy;
    }

    /** A document's keys in order, the web field that ends every document set aside. */
    static List<String> keysBeforeWeb(JsonNode doc) {
        List<String> k = new ArrayList<>(keys(doc));
        k.remove("web");
        return k;
    }

    /**
     * A document's keys before web, with round 7's {@code leftRunning} set aside after checking that it comes after every other (a new
     * field comes after every field that was there before it; web, every job's, stays last of all). For a test that pins where an older
     * field stands: it came after every field older than it, and leftRunning, newer, comes after it.
     */
    static List<String> keysBeforeWebAndLeftRunning(JsonNode doc) {
        List<String> k = keysBeforeWeb(doc);
        if (k.contains("leftRunning") && !k.get(k.size() - 1).equals("leftRunning"))
            throw new AssertionError("leftRunning, the newest field, after every other but web: " + k);
        k.remove("leftRunning");
        return k;
    }

    /** A document's keys, in order. */
    static List<String> keys(JsonNode d) {
        List<String> k = new ArrayList<>();
        d.fieldNames().forEachRemaining(k::add);
        return k;
    }

    /** A resource beside this class, read as JSON. */
    static JsonNode resource(String name) throws Exception {
        try (InputStream in = RunPins.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("no resource " + name);
            return RecordingModel.J.readTree(in);
        }
    }

    /** What a run in this process came to: its exit code and its document. */
    record Ran(int exit, JsonNode doc) {
        String status() { return doc.path("status").asText(); }
    }

    /** {@code codezaiku run} as a host starts it, in this process, in {@code proj}: --text, then {@code more}. */
    static Ran run(Path proj, String task, String... more) throws Exception {
        List<String> argv = new ArrayList<>(List.of("--text", task, "--output-format", "json", "--no-session", "-q", "-C", proj.toString()));
        argv.addAll(List.of(more));
        RunVerb.Args a = RunVerb.Args.parse(argv.toArray(new String[0]));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RunVerb.State s = new RunVerb.State(a, proj.toAbsolutePath().normalize(), new PrintStream(out, true, StandardCharsets.UTF_8));
        s.baseline();
        int exit = RunVerb.execute(s);
        s.statusEnds(System.currentTimeMillis() + 10_000);   // as the program's end does: the status file's last write made
        String text = out.toString(StandardCharsets.UTF_8);
        return new Ran(exit, RecordingModel.J.readTree(text));
    }

    /** A git repository of the test's own in {@code dir}, its files committed. */
    static void gitInit(Path dir) throws Exception {
        for (String[] c : new String[][]{{"git", "init", "-q", "-b", "main"}, {"git", "add", "-A"},
                {"git", "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "-m", "start"}}) {
            Process p = new ProcessBuilder(c).directory(dir.toFile()).redirectErrorStream(true).start();
            ChildOutput.all(p, 60_000);
            if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", c) + " failed");
        }
    }

    /** Everything in {@code dir} committed, with the test's own name. */
    static void gitCommitAll(Path dir, String message) throws Exception {
        for (String[] c : new String[][]{{"git", "add", "-A"}, {"git", "-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-q", "-m", message}}) {
            Process p = new ProcessBuilder(c).directory(dir.toFile()).redirectErrorStream(true).start();
            ChildOutput.all(p, 60_000);
            if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", c) + " failed");
        }
    }

    /** A home of the test's own, with the settings a job reads; the real home is given back by {@link #homeBack}. */
    static String homeAt(Path home) throws Exception {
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
}
