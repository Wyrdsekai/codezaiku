package org.codezaiku.chat;

import org.codezaiku.Config;
import org.codezaiku.exec.Descent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
/**
 * CodeZaiku's own undo: pre-images journaled per STEP, no git anywhere.
 *
 * <h2>The unit is the agent's step, not the person's message</h2>
 *
 * the operator's correction of the first design, which journaled one record per user turn: <i>"each turn
 * the agent does is a step, and we can undo — this allows for correction."</i> The point of pairing
 * a turn cap with undo is to let a run go free ({@code all} + cap) and then walk BACK through what
 * it did, action by action, to the exact point where it went wrong. One record per user message
 * makes that a single all-or-nothing rewind; one record per mutating action makes it surgery.
 * Read-only actions create no record — there is nothing to take back.
 *
 * <h2>Why not git (which the first implementation used)</h2>
 *
 * The first {@code /undo} was git plumbing, and the operator's first real project was not a git
 * repository — so the safety net silently did not exist exactly where a person was letting an agent
 * edit real files for the first time. A checkpoint mechanism that depends on the project's own
 * hygiene protects the projects that need it least. This one depends on nothing: the tool layer is
 * already the choke point every mutation passes through, so the journal captures pre-images there,
 * before the tool runs.
 *
 * <h2>What is undoable, exactly — tiered and said out loud</h2>
 *
 * <ul>
 *   <li><b>{@code write_file} / {@code edit_file}: always.</b> The listener sees the path before
 *       the tool executes; the prior content (or the fact the file did not exist) is saved then.</li>
 *   <li><b>Mutating shell commands: when the tree is small enough to copy first.</b> A shell
 *       command can touch anything, so the only honest pre-image is the whole tree. Up to
 *       {@link #MAX_TREE_FILES} files it is copied before the command runs; beyond that the turn is
 *       marked <b>partially undoable</b> and {@code /undo} says so — a rewind that quietly skips
 *       what a shell script did would look complete and be a lie.</li>
 * </ul>
 *
 * <h2>Depth is capped</h2>
 *
 * {@code CODEZAIKU_UNDO_DEPTH} turns are kept (default {@value #DEFAULT_DEPTH}); the oldest record
 * is dropped when a new one arrives. Pre-images live under the session store, never inside the
 * project, and the whole directory for a turn is deleted when its record retires.
 */
final class ChatJournal {

    static final int DEFAULT_DEPTH = 10;
    /** Trees up to this many files get a full pre-copy before a mutating shell command. */
    static final int MAX_TREE_FILES = 2000;
    /** Hard cap on walked entries so preShell() never hangs walking a huge directory like $HOME. */
    static final int MAX_TREE_ENTRIES = 8000;
    static final int MAX_TREE_DEPTH = 32;

    /** One mutating step's pre-images. */
    private static final class TurnRecord {
        final String label;
        final int turn;
        final Path dir;                                        // this turn's storage
        final Map<String, Path> preImages = new LinkedHashMap<>();   // rel or abs path -> saved copy
        final Map<String, Boolean> existed = new LinkedHashMap<>();  // rel or abs path -> was on disk
        final Set<String> outsidePaths = new HashSet<>();      // keys explicitly captured outside projectRoot under fullAccess
        Path treeCopy;                                         // whole-tree snapshot, or null
        boolean shellNotCovered;                               // a mutating shell ran uncovered
        boolean shellFullAccess;                               // uncovered specifically because full-access shell can touch outside paths
        final List<String> notCopied = new ArrayList<>();      // files that could not be copied when journaled: said by the undo

        TurnRecord(int turn, String label, Path dir) { this.turn = turn; this.label = label; this.dir = dir; }
    }

    private final Path projectRoot;
    private final Path store;
    private final int depth;
    private final Deque<TurnRecord> records = new ArrayDeque<>();
    private TurnRecord current;
    private volatile boolean fullAccess;

    ChatJournal(Path projectRoot, Path store) {
        this(projectRoot, store, DEFAULT_DEPTH);
    }

    /**
     * {@code suggestedDepth} is the caller's idea of how far back matters — the chat passes its
     * turn cap when one is set, so <b>whatever budget a person grants, the rewind covers it</b>:
     * cap 100 plus "all=stop asking" means it can run free for 100 turns and every one of them is
     * journaled back. An explicit {@code CODEZAIKU_UNDO_DEPTH} still wins, because the person
     * saying a number beats the harness inferring one.
     */
    ChatJournal(Path projectRoot, Path store, int suggestedDepth) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.store = store;
        int d = Math.max(1, suggestedDepth);
        try {
            String v = Config.get("CODEZAIKU_UNDO_DEPTH", "");
            if (!v.isBlank()) d = Math.max(1, Integer.parseInt(v.strip()));
        } catch (NumberFormatException ignored) {
            // A bad value keeps the suggestion rather than disabling undo.
        }
        this.depth = d;
    }

    int depth() { return depth; }
    int recorded() { return records.size(); }

    /** Allows pre-image capture for edits outside {@code projectRoot} during session full-access mode. */
    public void fullAccess(boolean on) { this.fullAccess = on; }
    public boolean isFullAccess()      { return fullAccess; }

    private int stepSeq = 0;

    /** Start journaling one mutating step — one agent action that changes something. */
    void beginStep(String label) {
        current = new TurnRecord(++stepSeq, label,
                store.resolve("undo").resolve("step-" + stepSeq + "-" + System.nanoTime()));
        records.push(current);
        while (records.size() > depth) drop(records.removeLast());
    }

    /** Resolves symlinks via the closest existing ancestor so an in-project link to an outside file is recognized as outside. */
    private static Path realOf(Path p) {
        Path existing = p;
        int climbed = 0;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
            climbed++;
        }
        if (existing == null) return p;
        try {
            Path real = existing.toRealPath();
            return climbed == 0 ? real : real.resolve(existing.relativize(p)).normalize();
        } catch (IOException e) {
            try {
                Path target = Files.readSymbolicLink(existing);
                Path parent = existing.getParent();
                Path resolved = target.isAbsolute() || parent == null
                        ? target.normalize()
                        : parent.resolve(target).normalize();
                return climbed == 0 ? resolved : resolved.resolve(existing.relativize(p)).normalize();
            } catch (IOException ignored) {
                return p;
            }
        }
    }

    private static void setPosixPerms(Path p, String perms) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows and non-POSIX filesystems do not support POSIX mode bits.
        }
    }

    private Path resolveTarget(String rawPath) {
        String trimmed = rawPath.replace('\\', '/').strip();
        Path lexical;
        if (fullAccess && (trimmed.equals("~") || trimmed.startsWith("~/"))) {
            Path home = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
            lexical = trimmed.equals("~") ? home : home.resolve(trimmed.substring(2)).normalize();
        } else {
            lexical = projectRoot.resolve(rawPath).normalize();
        }
        if (!fullAccess) return lexical;
        Path real = realOf(lexical);
        Path rootReal = realOf(projectRoot);
        if (real.startsWith(rootReal)) {
            return projectRoot.resolve(rootReal.relativize(real)).normalize();
        }
        return real;
    }

    /** Called from the tool listener, BEFORE write_file/edit_file executes. */
    void preWrite(String relPath) {
        if (current == null || relPath == null || relPath.isBlank()) return;
        Path f = resolveTarget(relPath);
        if (!f.startsWith(projectRoot)) {
            if (!fullAccess) return;   // default mode stays strictly confined to projectRoot via Descent
            String key = f.toString();
            if (current.preImages.containsKey(key) || current.existed.containsKey(key)) return;
            if (!Files.exists(f)) {
                current.existed.put(key, false);   // undo of a creation is a deletion
                current.outsidePaths.add(key);
                return;
            }
            if (!Files.isRegularFile(f)) return;   // skip directories, pipes, sockets, and devices
            try {
                Files.createDirectories(current.dir);
                setPosixPerms(current.dir, "rwx------");
                Path copy = current.dir.resolve(Integer.toHexString(key.hashCode()) + "-" + current.existed.size() + ".pre");
                Files.copy(f, copy, StandardCopyOption.REPLACE_EXISTING);
                setPosixPerms(copy, "rw-------");
                current.preImages.put(key, copy);
                current.existed.put(key, true);
                current.outsidePaths.add(key);
            } catch (IOException e) {
                current.notCopied.add(key + " (" + e.getMessage() + ")");
            }
            return;
        }
        if (current.preImages.containsKey(relPath) || current.existed.containsKey(relPath)) return;
        if (!Descent.isFileIn(projectRoot, f)) {
            current.existed.put(relPath, false);   // undo of a creation is a deletion
            return;
        }
        try {
            Files.createDirectories(current.dir);
            Path copy = current.dir.resolve(Integer.toHexString(relPath.hashCode()) + ".pre");
            Descent.copyOut(projectRoot, f, copy, false);   // a stream, by descent, to the journal's own folder
            current.preImages.put(relPath, copy);
            current.existed.put(relPath, true);
        } catch (IOException e) {
            // A failed capture makes this turn partially undoable: said by the undo, never an empty copy in silence
            current.notCopied.add(relPath + " (" + e.getMessage() + ")");
        }
    }

    /** A step whose mutations CANNOT be covered (a background process writing after the turn
     *  ends). The undo report says PARTIAL for any range containing it — honest over comforting. */
    void notCovered() {
        if (current != null) current.shellNotCovered = true;
    }

    /** Called BEFORE a mutating shell command. Copies the tree when it is small enough. */
    void preShell() {
        if (current == null || current.treeCopy != null) return;
        if (fullAccess) {
            // An unsandboxed shell command can touch files anywhere on the host, so a project-only tree snapshot would be misleading.
            current.shellNotCovered = true;
            current.shellFullAccess = true;
            return;
        }
        if (isBroadHostRoot(projectRoot)) {
            // Never attempt a whole-tree copy of a user's home directory or filesystem root.
            current.shellNotCovered = true;
            return;
        }
        try {
            var files = listTree();
            if (files == null || files.size() > MAX_TREE_FILES) {
                current.shellNotCovered = true;         // honest: too big to promise a rewind
                return;
            }
            Path dst = current.dir.resolve("tree");
            for (Path rel : files) {
                Path to = dst.resolve(rel.toString());
                Files.createDirectories(to.getParent() == null ? dst : to.getParent());
                try { Descent.copyOut(projectRoot, projectRoot.resolve(rel), to, false); }   // a stream, by descent, to the journal's own folder
                catch (IOException e) { current.notCopied.add(rel + " (" + e.getMessage() + ")"); }
            }
            Files.createDirectories(dst);               // an empty tree is still a snapshot
            current.treeCopy = dst;
        } catch (IOException e) {
            current.shellNotCovered = true;
        }
    }

    /**
     * Rewind {@code n} turns of file changes, newest first. Returns a human line; never throws.
     * The session is told separately — files roll back, the conversation does not pretend.
     */
    String undo(int n) {
        if (records.isEmpty()) return "nothing to undo — no mutating step has been journaled";
        if (n < 1) n = 1;
        int restored = 0, created = 0, removed = 0;
        boolean partial = false;
        boolean fullAccessShell = false;
        var labels = new ArrayList<String>();
        var notCopied = new ArrayList<String>();
        for (int i = 0; i < n && !records.isEmpty(); i++) {
            TurnRecord r = records.pop();
            labels.add(r.label);
            partial |= r.shellNotCovered;
            fullAccessShell |= r.shellFullAccess;
            notCopied.addAll(r.notCopied);
            try {
                if (r.treeCopy != null) {
                    // The tree snapshot first — then the per-file pre-images OVER it. The snapshot
                    // is taken when the first mutating SHELL command appears, which can be
                    // mid-turn: an edit that ran before it is already baked into the copied tree,
                    // and the only record of the pre-edit content is the preWrite image. Measured
                    // by the battery: edit-then-shell in one turn "rewound" to the edited text.
                    // Capture order is restore priority, oldest last.
                    var now = listTree();
                    var then = new HashSet<String>();
                    try (var st = Files.walk(r.treeCopy)) {
                        for (Path p : (Iterable<Path>) st.filter(Files::isRegularFile)::iterator) {
                            String rel = r.treeCopy.relativize(p).toString();
                            then.add(rel);
                            Descent.copyBack(p, projectRoot, projectRoot.resolve(rel), false);
                            restored++;
                        }
                    }
                    if (now != null) {
                        for (Path rel : now) {
                            if (!then.contains(rel.toString())) {
                                deleteProject(projectRoot.resolve(rel));
                                removed++;
                            }
                        }
                    } else {
                        partial = true;
                    }
                }
                {
                    for (var e : r.existed.entrySet()) {
                        Path f = projectRoot.resolve(e.getKey()).normalize();
                        if (f.startsWith(projectRoot)) {
                            if (e.getValue()) {
                                Descent.copyBack(r.preImages.get(e.getKey()), projectRoot, f, false);
                                restored++;
                            } else if (deleteProject(f)) {
                                removed++;
                                created++;
                            }
                        } else if (r.outsidePaths.contains(e.getKey())) {
                            if (e.getValue()) {
                                if (f.getParent() != null) Files.createDirectories(f.getParent());
                                Files.copy(r.preImages.get(e.getKey()), f, StandardCopyOption.REPLACE_EXISTING);
                                restored++;
                            } else if (Files.deleteIfExists(f)) {
                                removed++;
                                created++;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                drop(r);
                return "undo stopped at step " + r.turn + " (" + r.label + "): " + e.getMessage();
            }
            drop(r);
        }
        String what = "rewound " + labels.size() + " step(s)"
                + " (" + restored + " file(s) restored" + (removed > 0 ? ", " + removed + " removed" : "") + ")"
                + " — " + String.join("; ", labels);
        if (partial) {
            what += fullAccessShell
                    ? " — PARTIAL: a shell command in the range ran in full-access mode without a tree snapshot"
                      + " (unsandboxed commands can touch paths outside the project); its changes remain"
                    : " — PARTIAL: a shell command in the range ran without a tree snapshot"
                      + " (tree larger than " + MAX_TREE_FILES + " files); its changes remain";
        }
        if (!notCopied.isEmpty()) {
            what += " — PARTIAL: " + notCopied.size() + " file(s) could not be copied when the step was journaled, so they were not rewound: "
                    + String.join("; ", notCopied.size() > 5 ? notCopied.subList(0, 5) : notCopied) + (notCopied.size() > 5 ? "; …" : "");
        }
        return what;
    }

    /** A file of the project removed as itself, by descent (Descent). */
    private boolean deleteProject(Path f) {
        return Descent.deleteIn(projectRoot, f);
    }

    private static boolean isBroadHostRoot(Path root) {
        if (root == null || root.getParent() == null) return true;
        String homeProp = System.getProperty("user.home", "");
        if (!homeProp.isBlank()) {
            Path home = Path.of(homeProp).toAbsolutePath().normalize();
            if (root.equals(home)) return true;
        }
        return false;
    }

    /**
     * Non-ignored project files, relative: walked by descent, no link followed (Descent).
     * Returns {@code null} when the walk hits {@link #MAX_TREE_ENTRIES} so huge trees like {@code $HOME}
     * stop immediately instead of materializing every path before checking {@link #MAX_TREE_FILES}.
     */
    private List<Path> listTree() {
        var out = new ArrayList<Path>();
        Path own = projectRoot.resolve(".codezaiku");
        List<Descent.Entry> walked = Descent.walkIn(projectRoot, projectRoot,
                d -> d.getFileName().toString().equals(".git") || d.getFileName().toString().equals("build")
                        || d.equals(own),
                MAX_TREE_DEPTH, MAX_TREE_ENTRIES);
        if (walked.size() >= MAX_TREE_ENTRIES) return null;
        for (Descent.Entry e : walked) {
            if (!e.file()) continue;
            Path rel = projectRoot.relativize(e.path());
            String s = rel.toString();
            if (s.startsWith(".git/") || s.startsWith(".codezaiku/")
                    || s.contains("/.git/") || s.startsWith("build/") || s.contains("/build/")) continue;
            out.add(rel);
            if (out.size() > MAX_TREE_FILES + 1) return out;   // enough to know it is too big
        }
        return out;
    }

    private void drop(TurnRecord r) {
        try {
            if (Files.isDirectory(r.dir)) {
                try (var st = Files.walk(r.dir)) {
                    st.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
            }
        } catch (IOException ignored) {
            // Leftover pre-images are disk noise, not a correctness problem.
        }
    }
}
