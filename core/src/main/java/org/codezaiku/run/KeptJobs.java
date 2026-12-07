package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.codezaiku.Config;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.redact.Redactor;
import org.codezaiku.shape.TreeWalk;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The jobs a later run may go on with ({@code codezaiku run --keep}, then {@code --continue <id>}): one file per job in CodeZaiku's home
 * ({@code ~/.codezaiku/jobs/<id>.json}, the folder and the file readable by the owner only), never in the workspace. A job holds what
 * the next round needs to go on as the same worker: the loop's conversation as the loop holds it after its compactions (its checkpoint
 * opens it) with the checkpoint text a next compaction carries forward, its plan, the check it declared, the files it wrote and read,
 * the options it ran with, and what each file of the workspace held when the round ended, so the next round can say which ones changed
 * in between. Every text in it goes through the redaction everything else CodeZaiku writes down goes through. A job is removed
 * {@code run.keep_days} days (14) after its last round.
 *
 * <p>This is the loop's own checkpoint, carried across a process: the chat's store (what {@code chat --from} rests on) holds a capped
 * restatement of decisions and open questions, not a conversation, and it writes the project's id into the project
 * ({@code .codezaiku/project-id}), which would show in {@code git status}.
 */
public final class KeptJobs {

    private KeptJobs() { }

    private static final ObjectMapper J = new ObjectMapper();

    /** Days a job is kept after its last round: the setting {@code run.keep_days}, 14 when unset. */
    public static int days() { return Math.max(1, Config.getInt("CODEZAIKU_RUN_KEEP_DAYS", 14)); }

    /** Whether runs keep their job without being asked to ({@code run.keep}, off as shipped). */
    public static boolean keepByDefault() { return Config.isOn("CODEZAIKU_RUN_KEEP", false); }

    static Path dir() { return Config.home().resolve("jobs"); }

    /** A job's id as a file name: the caller's own when it is one already, else its letters with a short hash of the whole. */
    static String fileName(String id) {
        if (id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}") && !id.contains("..")) return id;
        String plain = id.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("\\.\\.+", "_");
        if (plain.length() > 60) plain = plain.substring(0, 60);
        return "j_" + plain + "-" + Integer.toHexString(id.hashCode());
    }

    private static Path file(String id) { return dir().resolve(fileName(id) + ".json"); }
    private static Path lock(String id) { return dir().resolve(fileName(id) + ".lock"); }

    /** An id made here, for a run given no --task-id. */
    public static String madeId() {
        byte[] b = new byte[3];
        new SecureRandom().nextBytes(b);
        return "job-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + HexFormat.of().formatHex(b);
    }

    /** A kept job: its id, workspace, task, when it was last kept, its round, what its rounds cost, its options and its state. */
    public record Kept(String id, String workspace, String task, Instant keptAt, int round, Double totalCost, ObjectNode options,
                       FamiliarLoop.Carried carried, Map<String, String> files, String mode) {
        /** The day after which it is removed. */
        public String keptUntil() { return keptAt.plus(days(), ChronoUnit.DAYS).toString().substring(0, 10); }
    }

    /** The kept job, or null when none is kept by that id. */
    public static Kept load(String id) {
        Path f = file(id);
        if (!Files.isRegularFile(f)) return null;
        try {
            JsonNode n = J.readTree(Files.readString(f, StandardCharsets.UTF_8));
            JsonNode c = n.path("carried");
            Set<Integer> steps = new LinkedHashSet<>();
            for (JsonNode s : c.path("completedSteps")) steps.add(s.asInt());
            FamiliarLoop.Carried carried = new FamiliarLoop.Carried((ArrayNode) c.path("history"), c.path("checkpoint").asText(""),
                    strings(c.path("planSteps")), strings(c.path("planFiles")), strings(c.path("reviewFocus")), steps,
                    c.path("doneCheck").isTextual() ? c.path("doneCheck").asText() : null, strings(c.path("filesModified")), strings(c.path("filesRead")));
            Map<String, String> files = new TreeMap<>();
            n.path("files").fields().forEachRemaining(e -> files.put(e.getKey(), e.getValue().asText()));
            return new Kept(n.path("id").asText(id), n.path("workspace").asText(), n.path("task").asText(), Instant.parse(n.path("keptAt").asText()),
                    n.path("round").asInt(1), n.path("totalCost").isNumber() ? n.path("totalCost").asDouble() : null,
                    n.path("options").isObject() ? (ObjectNode) n.path("options") : J.createObjectNode(), carried, files,
                    n.path("mode").isTextual() ? n.path("mode").asText() : null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Whether a kept job is past its days. */
    public static boolean expired(Kept k) { return k.keptAt().plus(days(), ChronoUnit.DAYS).isBefore(Instant.now()); }

    /** Writes the job down, owner-only, every text through the redaction; the earlier version is replaced whole. */
    public static void save(Kept k) throws IOException {
        Path d = dir();
        Files.createDirectories(d);
        ownerOnly(d, "rwx------");
        ObjectNode n = J.createObjectNode();
        n.put("id", k.id()).put("workspace", k.workspace()).put("task", k.task()).put("keptAt", k.keptAt().toString()).put("round", k.round());
        if (k.totalCost() != null) n.put("totalCost", Math.round(k.totalCost() * 10000) / 10000.0);
        if (k.mode() != null) n.put("mode", k.mode());
        n.set("options", k.options());
        ObjectNode c = n.putObject("carried");
        FamiliarLoop.Carried cr = k.carried();
        c.set("history", cr.history());
        c.put("checkpoint", cr.checkpoint() == null ? "" : cr.checkpoint());
        c.set("planSteps", J.valueToTree(cr.planSteps()));
        c.set("planFiles", J.valueToTree(cr.planFiles()));
        c.set("reviewFocus", J.valueToTree(cr.reviewFocus()));
        c.set("completedSteps", J.valueToTree(new TreeSet<>(cr.completedSteps())));
        if (cr.doneCheck() != null) c.put("doneCheck", cr.doneCheck());
        c.set("filesModified", J.valueToTree(cr.filesModified()));
        c.set("filesRead", J.valueToTree(cr.filesRead()));
        n.set("files", J.valueToTree(k.files()));
        JsonNode scrubbed = scrub(n);
        Path tmp = d.resolve(fileName(k.id()) + ".json.tmp");
        Files.writeString(tmp, J.writerWithDefaultPrettyPrinter().writeValueAsString(scrubbed), StandardCharsets.UTF_8);
        ownerOnly(tmp, "rw-------");
        Files.move(tmp, file(k.id()), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Every text of a tree through the redaction ({@link Redactor}); keys and numbers as they are. */
    static JsonNode scrub(JsonNode n) {
        if (n.isTextual()) return TextNode.valueOf(Redactor.scrub(n.asText()));
        if (n.isArray()) { ArrayNode a = J.createArrayNode(); for (JsonNode e : n) a.add(scrub(e)); return a; }
        if (n.isObject()) { ObjectNode o = J.createObjectNode(); n.fields().forEachRemaining(e -> o.set(e.getKey(), scrub(e.getValue()))); return o; }
        return n;
    }

    /** Removes the jobs whose last round is older than their days. Best effort: a job that cannot be read or removed is left. */
    public static void prune() {
        Path d = dir();
        if (!Files.isDirectory(d)) return;
        FileTime before = FileTime.from(Instant.now().minus(days(), ChronoUnit.DAYS));
        try (Stream<Path> s = Files.list(d)) {
            for (Path f : s.toList()) {
                String n = f.getFileName().toString();
                if (!n.endsWith(".json")) continue;   // a lock file is never removed (see take)
                try { if (Files.getLastModifiedTime(f).compareTo(before) < 0) Files.deleteIfExists(f); } catch (IOException e) { /* left */ }
            }
        } catch (IOException e) {
            // nothing to prune
        }
    }

    /** The jobs this process holds, by id: the open lock file, whose lock the operating system releases when the process ends. */
    private static final Map<String, FileChannel> HELD = new ConcurrentHashMap<>();

    /**
     * Takes the job to run: an exclusive lock on the job's lock file ({@code <id>.lock}, {@link FileChannel#tryLock}), held for the
     * run's whole life. Of two runs that ask at once only one gets it; a run that was killed, even with SIGKILL, holds nothing, because
     * the operating system releases its locks with the process: there is no mark to tell apart. The lock file itself is never removed
     * (removing it while another run opens it would let two runs lock two files of one name). False when another run holds the job,
     * this process included. The JDK's documentation leaves locking to the operating system ("system-dependent"; on some systems a lock
     * is advisory) and says nothing for a network file system: there it is left as it is.
     */
    public static Took take(String id) {
        synchronized (HELD) {
            if (HELD.containsKey(id)) return Took.RUNNING;
            FileChannel ch = null;
            try {
                Files.createDirectories(dir());
                ownerOnly(dir(), "rwx------");
                ch = FileChannel.open(lock(id), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock got;
                try { got = ch.tryLock(); } catch (OverlappingFileLockException held) { got = null; }
                if (got == null) { ch.close(); return Took.RUNNING; }
                HELD.put(id, ch);
                return Took.TAKEN;
            } catch (IOException e) {
                // the file system did not lock (the JDK threw): that is said, not taken for a run that holds the job
                if (ch != null) try { ch.close(); } catch (IOException ignored) { /* closed with the process at the latest */ }
                return new Took(false, lock(id) + " could not be locked (" + e + ")");
            }
        }
    }

    /**
     * How a take went. {@code taken}: this run holds the job. Not taken with {@code noLock} null: another run holds it now. Not taken
     * with {@code noLock}: the home's file system did not lock, in the JDK's words, so whether a run holds it cannot be known.
     */
    public record Took(boolean taken, String noLock) {
        static final Took TAKEN = new Took(true, null), RUNNING = new Took(false, null);
    }

    /** Gives the job back: its lock released (the file stays). */
    public static void unmark(String id) {
        FileChannel ch;
        synchronized (HELD) { ch = HELD.remove(id); }
        if (ch != null) try { ch.close(); } catch (IOException e) { /* closed with the process at the latest */ }
    }

    /** What each file of the workspace holds now, by path: git's files (tracked and not ignored) where it is a repository, else a bounded walk. */
    public static Map<String, String> fingerprints(Path workspace) {
        Map<String, String> out = new TreeMap<>();
        Path ws = workspace.toAbsolutePath().normalize();
        List<String> rels = gitFiles(ws);
        if (rels == null) {
            // no repository: the files of a bounded walk that skips hidden folders (see TreeWalk) and the folders installers fill
            rels = new ArrayList<>();
            for (Path p : TreeWalk.files(ws, Set.of("node_modules", ".venv", "venv", "__pycache__", "target", "build", "dist", ".gradle"), 20_000)) {
                rels.add(ws.relativize(p).toString().replace('\\', '/'));
            }
        }
        for (String r : rels) out.put(r, WorkspaceFiles.fingerprint(ws, ws.resolve(r)));   // by descent from the workspace (WorkspaceFiles)
        return out;
    }

    private static List<String> gitFiles(Path ws) {
        String out = WorkspaceFiles.git(ws, "ls-files", "-z", "--cached", "--others", "--exclude-standard");
        if (out == null) return null;
        List<String> rels = new ArrayList<>();
        for (String r : out.split("\0")) if (!r.isBlank() && rels.size() < 20_000) rels.add(r);
        return rels;
    }

    /** The files that changed between two readings: written, added or removed, by name, sorted. */
    public static List<String> changed(Map<String, String> before, Map<String, String> now) {
        Set<String> out = new TreeSet<>();
        for (var e : now.entrySet()) if (!e.getValue().equals(before.get(e.getKey()))) out.add(e.getKey());
        for (String k : before.keySet()) if (!now.containsKey(k)) out.add(k);
        return new ArrayList<>(out);
    }

    private static List<String> strings(JsonNode a) {
        List<String> out = new ArrayList<>();
        for (JsonNode e : a) out.add(e.asText());
        return out;
    }

    private static void ownerOnly(Path p, String perms) {
        try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms)); }
        catch (UnsupportedOperationException | IOException e) { /* a file system without them (Windows): the home's own access holds */ }
    }

    /** For a document: the job's line, {id, round, canContinue, keptUntil, totalCost}. */
    static ObjectNode document(String id, int round, boolean kept, String keptUntil, Double totalCost) {
        ObjectNode o = J.createObjectNode();
        o.put("id", id).put("round", round).put("canContinue", kept);
        if (kept && keptUntil != null) o.put("keptUntil", keptUntil);
        if (totalCost != null) o.put("totalCost", Math.round(totalCost * 10000) / 10000.0);
        return o;
    }

    /** The options a later round takes as they were when not given again: a copy. */
    static ObjectNode options(Map<String, Object> given) {
        ObjectNode o = J.createObjectNode();
        given.forEach((k, v) -> { if (v != null) o.set(k, J.valueToTree(v)); });
        return o;
    }

    static Map<String, Object> map() { return new LinkedHashMap<>(); }
}
