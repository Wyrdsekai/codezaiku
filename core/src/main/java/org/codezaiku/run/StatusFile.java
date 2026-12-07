package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.redact.Redactor;
import org.codezaiku.review.WorkingTreeChange;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * What a job is doing while it runs ({@code --status-file <path>}): one JSON object, written when the job starts, at every turn, when a
 * check ends, when it waits or checks or ends, and at least every {@code run.status_every} seconds (15); each time whole, through a
 * temporary file of its own beside it (a new file under a name nobody can guess, never through a link) and a move, so a reader never sees
 * half of one. Both are readable by their owner alone. It holds its own fields ({@code kind}, which says it is a status file of
 * CodeZaiku's; {@code state}, the process, when it started and when this was written, the turn, the last step and check) and then the
 * document so far, by the builder that writes the document ({@link RunVerb.State#documentSoFar}); when the job has ended, its
 * {@code state} is "ended" and the rest is the whole final document. The file is not removed.
 *
 * <p>Only its own thread touches the disk. The loop and the program's end only say what is to be written; a folder that stalls holds
 * that thread and nothing else: no turn waits for it, and the document on stdout never does. The last write is waited for at the
 * program's end within the kill budget, as every step of the end is ({@link #awaitEnded}).
 */
final class StatusFile implements FamiliarLoop.Progress {

    private static final ObjectMapper J = new ObjectMapper();

    /** How often it is written at least, in seconds: run.status_every. */
    static final String EVERY = "CODEZAIKU_RUN_STATUS_EVERY";

    /** The field, first in every status file, that says it is one of CodeZaiku's: a file already at the path is taken only when it says so. */
    static final String KIND = "kind";
    static final String KIND_VALUE = "codezaiku status file";

    /** The arguments a step is never said by: what a file holds, or what is written into one. */
    private static final Set<String> CONTENT = Set.of("content", "new_string", "old_string", "existing_code", "code", "text", "patch", "body",
            "new_text", "old_text", "replacement", "diff", "answer", "citations");

    /**
     * Tests: the write itself (the file and its bytes), to stand for a folder that stalls or is slow; in a program of its own, by the
     * property codezaiku.statusFile.stallForTests: "true", every write stalls; a number, every write waits that many milliseconds first.
     */
    interface Write { void write(Path path, byte[] bytes) throws IOException; }
    static volatile Write WRITE = slowedBy(System.getProperty("codezaiku.statusFile.stallForTests"));

    private static Write slowedBy(String setting) {
        if (setting == null || setting.isBlank()) return StatusFile::writeWhole;
        long ms = setting.strip().matches("\\d{1,9}") ? Long.parseLong(setting.strip()) : Long.MAX_VALUE;
        return (path, bytes) -> {
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            writeWhole(path, bytes);
        };
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path path;
    private final RunVerb.State job;
    private final long everyMs;
    private final Instant started = Instant.now();
    private final long pid = ProcessHandle.current().pid();

    // what is to be written next, under this object's lock; the writer thread alone writes it
    private String state = "starting";
    private String waitingFor;
    private Instant waitingSince;
    private int turn;
    private int maxTurns;
    private String lastStep;
    private String lastCheck;
    private ObjectNode finalDocument;
    private long asked;     // writes asked for
    private long done;      // the last of them written (or given up)
    private volatile Supplier<List<String>> ledger = List::of;

    StatusFile(Path path, RunVerb.State job) {
        this.path = path.toAbsolutePath().normalize();
        this.job = job;
        this.maxTurns = job.a.maxTurns;
        this.everyMs = Math.max(1, Config.getInt(EVERY, 15)) * 1000L;
    }

    /**
     * Why {@code path} cannot be a job's status file, in a sentence; null when it can. Its folder must exist. It may not lie in a folder
     * the job's commands can write (the sandbox's own list: the workspace, its repository's folders, the environment folder, the caches,
     * the job's temporary folder, the shared memory folder), not even where git ignores it: the job's commands could write it there. A
     * file already at the path is taken only when it is a status file of CodeZaiku's, or an empty plain file (a name a host reserved
     * the way {@code mktemp} does); anything else there is not written over.
     */
    static String refusal(Path path, Path workspace) {
        Path p = path.toAbsolutePath().normalize();
        Path folder = p.getParent();
        if (folder == null || !Files.isDirectory(folder)) return "--status-file " + path + ": its folder " + folder + " does not exist";
        Path w = real(workspace.toAbsolutePath().normalize()), f = real(folder).resolve(p.getFileName());
        if (f.startsWith(w)) return "--status-file " + path + ": it lies inside the workspace, where it would be one of the job's files and "
                + "the job's commands could write it; give a path outside the workspace";
        for (Path open : Sandbox.writableBy(workspace.toAbsolutePath().normalize())) {
            if (f.startsWith(real(open))) return "--status-file " + path + ": it lies in " + open + ", a folder the job's commands can write, "
                    + "where they could write it; give a path outside the folders the job's commands write";
        }
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(p)) return "--status-file " + path + ": a link is there; give the path of a status file of CodeZaiku's, "
                    + "or of no file";
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return "--status-file " + path + ": that is a folder; give the path of a file";
            if (!ours(p)) return "--status-file " + path + ": a file is there that is no status file of CodeZaiku's, and it is not written "
                    + "over; give the path of a status file of CodeZaiku's, or of no file";
        }
        return null;
    }

    private static final Pattern OURS = Pattern.compile("\\A\\s*\\{\\s*\"" + KIND + "\"\\s*:\\s*\"" + KIND_VALUE + "\"");

    /**
     * Whether the file at {@code p} may be written over: an empty plain file (a name reserved in advance), or a plain file whose first
     * field says it is a status file of ours, read within a time limit.
     */
    private static boolean ours(Path p) {
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile()) return false;
            if (a.size() == 0) return true;
            byte[] head = WorkingTreeChange.readPlain(p, a, 4096, WorkingTreeChange.READ_MILLIS);
            return head != null && OURS.matcher(new String(head, StandardCharsets.UTF_8)).find();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static Path real(Path p) {
        try { return p.toRealPath(); } catch (IOException e) { return p; }
    }

    /** The writer: the first write asked for, and the thread that makes every write, and one at least every run.status_every seconds. */
    void begin() {
        Thread t = new Thread(this::writer, "codezaiku-status-file");
        t.setDaemon(true);
        t.start();
        synchronized (this) { ask(); }
    }

    /** One more write asked for. Under the lock. */
    private void ask() { asked++; notifyAll(); }

    private void writer() {
        while (true) {
            long now;
            ObjectNode own;
            ObjectNode fin;
            synchronized (this) {
                long due = System.currentTimeMillis() + everyMs;
                while (asked == done) {
                    long left = due - System.currentTimeMillis();
                    if (left <= 0) { asked++; break; }   // nothing asked for a while: written again, so that it says the job lives
                    try { wait(left); } catch (InterruptedException e) { return; }
                }
                now = asked;
                own = own();
                fin = finalDocument;
            }
            try {
                ObjectNode doc = fin != null ? fin : job.documentSoFar();
                for (Iterator<Map.Entry<String, JsonNode>> it = doc.fields(); it.hasNext(); ) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (fin == null && e.getKey().equals("status")) continue;   // the document's own status, once it has ended
                    if (!own.has(e.getKey())) own.set(e.getKey(), e.getValue());
                }
                WRITE.write(path, (J.writerWithDefaultPrettyPrinter().writeValueAsString(own) + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException e) {
                // a status file that cannot be written does not stop the job: its document still comes
            }
            synchronized (this) {
                done = now;
                notifyAll();
                if (fin != null && done == asked) return;
            }
        }
    }

    /** The status file's own fields as they stand. Under the lock. */
    private ObjectNode own() {
        ObjectNode o = J.createObjectNode();
        o.put(KIND, KIND_VALUE);
        o.put("state", state);
        if (waitingFor != null) o.putObject("waiting").put("for", waitingFor).put("since", waitingSince.toString());
        o.put("pid", pid);
        o.put("started", started.toString());
        o.put("written", Instant.now().toString());
        o.put("everySeconds", everyMs / 1000);
        o.put("turn", turn);
        o.put("maxTurns", maxTurns);
        if (lastStep != null) o.put("lastStep", lastStep);
        if (lastCheck != null) o.put("lastCheck", lastCheck);
        return o;
    }

    @Override public synchronized void turn(int turn, int maxTurns) {
        if (finalDocument != null) return;   // the end is written: nothing asks for another write
        this.turn = turn;
        this.maxTurns = maxTurns;
        if (finalDocument == null && !"ending".equals(state)) state = "running";
        waitingFor = null;
        ask();
    }

    @Override public synchronized void step(String tool, JsonNode args) { lastStep = said(tool, args); }

    @Override public synchronized void check(String report) {
        if (finalDocument != null) return;
        lastCheck = checked(report);
        ask();
    }

    /** A check's report as the file says it: redacted whole, then cut to 300 characters, so a cut never leaves part of a secret. */
    static String checked(String report) { return cut(Redactor.scrub(report == null ? "" : report), 300); }

    @Override public synchronized void state(String state, String detail) {
        if (finalDocument != null) return;
        this.state = state;
        boolean waiting = "waiting".equals(state);
        if (waiting && (waitingFor == null || !waitingFor.equals(detail))) waitingSince = Instant.now();
        waitingFor = waiting ? detail : null;
        ask();
    }

    @Override public void ledger(Supplier<List<String>> written) { if (written != null) ledger = written; }

    /** The files the job's tools wrote so far, by the ledger. */
    List<String> files() {
        try { return ledger.get(); } catch (RuntimeException e) { return List.of(); }
    }

    /** The job's last write: "ended", with the whole final document. Once; asked for here, made by the writer. */
    synchronized void ended(ObjectNode document) {
        if (finalDocument != null) return;
        finalDocument = document;
        state = "ended";
        waitingFor = null;
        ask();
    }

    /** Waits until the last write is made, or {@code deadline} (epoch millis) passes; whether it was made. */
    synchronized boolean awaitEnded(long deadline) {
        while (finalDocument == null || done != asked) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return false;
            try { wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return true;
    }

    /** The step in a few plain words: the tool and its first argument, redacted whole and then cut short; never what a file holds. */
    static String said(String tool, JsonNode args) {
        String first = null;
        if (args != null && args.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = args.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (CONTENT.contains(e.getKey())) continue;
                JsonNode v = e.getValue();
                first = v.isTextual() ? v.asText() : v.isValueNode() ? v.asText() : null;
                if (first != null) break;
            }
        }
        String whole = first == null || first.isBlank() ? tool : tool + " " + first;
        return cut(Redactor.scrub(whole).replaceAll("\\s+", " ").strip(), tool.length() + 81);
    }

    private static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    /**
     * The bytes written whole: into a new file beside the status file, under a name nobody can guess, made new (never through a link, never
     * over a file already there) and readable by its owner alone; then moved onto the status file in one step.
     */
    static void writeWhole(Path path, byte[] bytes) throws IOException {
        byte[] r = new byte[12];
        RANDOM.nextBytes(r);
        Path tmp = path.resolveSibling("." + path.getFileName() + "." + HexFormat.of().formatHex(r) + ".tmp");
        Set<OpenOption> how = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean posix = path.getFileSystem().supportedFileAttributeViews().contains("posix");
        SeekableByteChannel ch = posix ? Files.newByteChannel(tmp, how, OWNER_ONLY) : Files.newByteChannel(tmp, how);
        try {   // from here the temporary file is ours, and taken away if it is not moved
            try (ch) {
                ByteBuffer b = ByteBuffer.wrap(bytes);
                while (b.hasRemaining()) ch.write(b);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static final FileAttribute<Set<PosixFilePermission>> OWNER_ONLY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    Path path() { return path; }
}
