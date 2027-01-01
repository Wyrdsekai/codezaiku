package org.codezaiku.tools;

import org.codezaiku.exec.Descent;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Resolves model-supplied relative paths inside the project root; refuses escapes.
 *
 * <p>LITERAL resolution for in-project paths — NO silent relocation of a path the model means literally.
 * The write/edit/read tools and the shell ALL resolve relative to this one root, so they can never
 * disagree about where a file is (the reference-harness rule: one cwd, one resolver, no magic —
 * opencode/pi/smallcode/goose). An earlier version SILENTLY stripped an invented {@code output/<project>/}
 * wrapper to keep the build target at root; but the shell tool did NOT strip it, so the two disagreed and
 * the 9B spun forever hunting its own files. The cure is consistency, not magic.
 *
 * <p>The ONE relocation we DO perform is rejecting an out-of-tree ABSOLUTE path rather than nesting it: the
 * field rule (opencode/MCP/Positron) is canonicalize-then-reject, never silent re-root. The old
 * strip-leading-slash-and-rejoin turned a hallucinated {@code /home/.../x.py} into a {@code <root>/home/.../x.py}
 * ghost tree (battery44 split-brain). Now an absolute system path outside the project is REJECTED with a
 * corrective error the model acts on; a genuine in-project absolute path is accepted; a bare {@code /app/x.py}
 * is treated as the root-relative intent it is. (Shell is unscoped — the tier-3 gap; a kernel write-jail
 * would be the next layer if the model ever scatters via the shell.)
 */
public final class PathScope {
    private final Path root;
    private final List<Path> extraRoots = new CopyOnWriteArrayList<>();
    private volatile boolean fullAccess;

    // System-directory prefixes that mark an ABSOLUTE path as a real filesystem location the model
    // confused for a project path — NOT a root-relative path. The old code stripped the leading slash
    // and re-rooted EVERY absolute path, so `/home/<user>/battery37/app/x.py` became
    // `<root>/home/<user>/battery37/app/x.py` — a nested GHOST TREE inside the project (battery44).
    // The field's rule (opencode/MCP/Positron): canonicalize, then REJECT an out-of-tree absolute path
    // with a corrective error — never silently re-root it. We reject only the system-prefix shapes (the
    // damaging case); a plain `/app/main.py` stays the model's harmless root-relative intent.
    private static final List<String> SYSTEM_PREFIXES = List.of(
            "/home/", "/Users/", "/root/", "/etc/", "/tmp/", "/var/", "/usr/", "/opt/", "/mnt/", "/media/",
            "/proc/", "/sys/", "/dev/", "/bin/", "/sbin/", "/lib/", "/lib64/", "/run/", "/srv/", "/private/");
    // Unambiguous system-dir names for the RELATIVE foreign-ghost guard (never a legit relative project
    // root). Excludes bin/lib/tmp/sbin/run — those can be real project dirs.
    private static final Set<String> FOREIGN_HEADS = Set.of(
            "home", "Users", "usr", "etc", "var", "opt", "mnt", "media", "proc", "sys", "dev", "root",
            "private", "srv");

    public PathScope(Path root) {
        // The REAL root, not the lexical one: every confinement check compares against this, so if the
        // root itself is reached through a symlink the comparison must already be canonical or every
        // resolved path looks like an escape.
        this.root = realOf(root.toAbsolutePath().normalize());
        Job running = Job.RUNNING.get();
        this.job = running != null ? running : new Job();
    }

    // ---- the job: when it began, and what it wrote -----------------------------------------------
    /**
     * A job, for what its files may give ({@link GivenAddresses}): a file of the project gives the addresses written in it only as it was
     * before the job began. A file the job wrote or changed gives nothing, or a model would write an address into a file and read it back;
     * so does one changed after the job began by any means (a command's {@code sed}, {@code git checkout}), which its modification time
     * shows; so does what CodeZaiku keeps in the project's {@code .codezaiku} folder, which is the model's own output (a delegated job's
     * log, the chat's records).
     *
     * <p>One job may span several registries: the chat's turns are one conversation, and a job a model starts from inside another (a
     * delegated one, a research pass) is part of it. A loop that runs marks its job on the thread ({@link #enter}), and a scope made on
     * that thread or a thread it starts takes the same job.
     */
    public static final class Job {
        static final InheritableThreadLocal<Job> RUNNING = new InheritableThreadLocal<>();
        /** How close to the job's start a file's time may be and still count as changed by it: file systems keep times to a second or two. */
        static final long MARGIN_MS = 2_000;
        final long began;
        private final Set<Path> wrote = Collections.synchronizedSet(new LinkedHashSet<>());

        public Job() { this(System.currentTimeMillis()); }
        Job(long began) { this.began = began; }

        /** A job marked on a thread, until it is closed. */
        public interface Entered extends AutoCloseable { @Override void close(); }

        /** This job, on this thread and the threads it starts, until the returned handle is closed. */
        public static Entered enter(Job j) {
            Job was = RUNNING.get();
            RUNNING.set(j);
            return () -> { if (was == null) RUNNING.remove(); else RUNNING.set(was); };
        }

        void wrote(Path real) { wrote.add(real); }

        /**
         * Whether this file is as it was before the job began: the job did not write it, it was not changed since, and it is no record of
         * CodeZaiku's own. What stands there is looked at by descent from the folder settled for the job that holds it, a link out of it
         * not followed (Descent): a link to an old file of the person's is not "as it was".
         */
        public boolean asItWas(Path file) {
            try {
                if (file == null) return false;
                Path f = file.toAbsolutePath().normalize();
                Path root = Descent.on() ? Descent.rootOf(f) : null;
                BasicFileAttributes a = root != null ? Descent.lookIn(root, f) : Files.readAttributes(f, BasicFileAttributes.class);
                if (a == null || !a.isRegularFile()) return false;
                Path real = f.toRealPath();   // only to compare with the paths this job wrote; the answer above is the descent's
                if (wrote.contains(real) || wrote.contains(f)) return false;
                for (Path p : real) if (p.toString().equals(".codezaiku")) return false;
                return a.lastModifiedTime().toMillis() < began - MARGIN_MS;
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }
    }

    private volatile Job job;

    /** The job this scope's writes belong to. */
    public Job job() { return job; }

    /** Makes this scope part of {@code j}: the chat hands each turn's scope its conversation. */
    public PathScope job(Job j) { if (j != null) this.job = j; return this; }

    /** Whether a file is as it was before this scope's job began ({@link Job#asItWas}). */
    public boolean asItWas(Path file) { return job.asItWas(file); }

    /** {@code toRealPath()} where the path exists, the closest existing ancestor otherwise. */
    private static Path realOf(Path p) {
        Path existing = p;
        int climbed = 0;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
            climbed++;
        }
        if (existing == null) return p;                 // nothing on this path exists; lexical is all we have
        try {
            Path real = existing.toRealPath();
            // Re-attach the segments that do not exist yet (the common case for a file about to be
            // CREATED). They contain no symlinks precisely because they do not exist.
            return climbed == 0 ? real : real.resolve(existing.relativize(p)).normalize();
        } catch (IOException e) {
            return p;
        }
    }

    /**
     * The single confinement gate. Canonicalises through symlinks and returns the REAL path, so callers
     * act on the resolved location rather than on an alias that could be re-pointed underneath them.
     *
     * <p>This exists because {@code normalize()} is a pure STRING operation — it collapses {@code ..}
     * textually and never touches the filesystem. A symlink stored inside the project but pointing out of
     * it therefore satisfied a lexical {@code startsWith(root)}, and the write followed it out of the tree,
     * defeating blast-radius and the host-write guard. Verified live before this was added.
     *
     * <p>A symlink whose target stays INSIDE the root is legitimate and is allowed — the property being
     * enforced is "the operation lands inside the root", not "no symlinks exist".
     *
     * <p>This check is the first one, and the place that says "outside the project" in a sentence; it is not what keeps an act inside.
     * A command (or a process it left running) can swap a name for a link between this check and the act. What holds is the act
     * itself: where commands run in a sandbox, the tools read and write through {@link #readString}, {@link #writeString} and the rest,
     * which go by descent on open folders from the project's real path, no link followed ({@link Descent}).
     */
    private Path confine(Path candidate, String asWritten) {
        Path real = realOf(candidate.toAbsolutePath().normalize());
        if (real.startsWith(root) || startsWithAny(real, extraRoots) || fullAccess) {
            return real;
        }
        throw new IllegalArgumentException("'" + asWritten + "' resolves to " + real + ", which is OUTSIDE "
                + "the project root " + root + " — a symlink or parent reference leaves the project. Write "
                + "to a path relative to the project root instead (e.g. 'app/main.py').");
    }

    private static boolean startsWithAny(Path path, List<Path> roots) {
        for (Path r : roots) {
            if (path.startsWith(r)) return true;
        }
        return false;
    }

    public Path root() {
        return root;
    }

    /** Explicitly allows reading/writing under an additional local directory outside the project root. */
    public PathScope allowDir(Path dir) {
        if (dir == null) return this;
        Path real = realOf(dir.toAbsolutePath().normalize());
        if (Files.isDirectory(real) && !real.equals(root) && !extraRoots.contains(real)) {
            extraRoots.add(real);
        }
        return this;
    }

    public List<Path> allowedDirs() {
        return List.copyOf(extraRoots);
    }

    public boolean removeAllowedDir(Path dir) {
        if (dir == null) return false;
        Path abs = dir.toAbsolutePath().normalize();
        return extraRoots.remove(realOf(abs)) || extraRoots.remove(abs);
    }

    public PathScope fullAccess(boolean on) {
        this.fullAccess = on;
        return this;
    }

    public boolean isFullAccess() {
        return fullAccess;
    }

    /** True iff {@code f}'s canonical path lies inside the project root (not merely an extra dir or full-access host path). */
    public boolean inProjectRoot(Path f) {
        if (f == null) return false;
        return realOf(f.toAbsolutePath().normalize()).startsWith(root);
    }

    public Path resolve(String relative) {
        if (relative == null || relative.isBlank()) {
            throw new IllegalArgumentException("empty path");
        }
        String r = relative.replace('\\', '/').strip();

        if (fullAccess && (r.equals("~") || r.startsWith("~/"))) {
            Path home = Path.of(System.getProperty("user.home"));
            Path expanded = r.equals("~") ? home : home.resolve(r.substring(2));
            return confine(expanded, relative);
        }

        if (r.startsWith("/")) {
            // (a) A genuine absolute path INSIDE the project root — the model echoed back the real path of
            //     a project file (the redirect notes show these). Accept it literally.
            Path abs = Path.of(r).normalize();
            // Lexically in-root is NOT enough — `<root>/link/x` where `link` points out still starts with
            // root as a string. confine() canonicalises before deciding.
            if (abs.startsWith(root) || fullAccess
                    || (!extraRoots.isEmpty() && (startsWithAny(abs, extraRoots) || startsWithAny(realOf(abs), extraRoots)))) {
                return confine(abs, relative);
            }
            // (b) An absolute path under a SYSTEM directory, pointing OUTSIDE the project — the ghost-tree /
            //     escape case. Reject with a correction the model can act on (surfaced as the tool ERROR).
            String normalized = abs.toString();
            for (String sys : SYSTEM_PREFIXES) {
                if (normalized.startsWith(sys) || (normalized + "/").startsWith(sys)) {
                    throw new IllegalArgumentException("'" + relative + "' is an absolute system path OUTSIDE "
                            + "this project. The project root is " + root + " — every file for this project lives "
                            + "under it. Write to a path RELATIVE to the project root instead (e.g. 'app/main.py'), "
                            + "not an absolute /home/... or /tmp/... path.");
                }
            }
            // (c) Any other leading-slash path (e.g. '/main.py', '/app/x.py') — the model's root-relative
            //     intent written with a stray leading slash. Re-root it under the project (lands harmlessly
            //     in a normal subdir, never a system-named ghost tree).
            r = r.replaceFirst("^/+", "");
        } else if ((fullAccess || !extraRoots.isEmpty()) && Path.of(r).isAbsolute()) {
            return confine(Path.of(r).normalize(), relative);
        }

        // RELATIVE-GHOST GUARD (battery50 split-brain): a RELATIVE path that REPEATS the project's own
        // absolute location nests a ghost tree inside the project (the model wrote the run-root's path —
        // `home/<user>/.../<project>/app/config.py` — without a leading slash, so it resolves to
        // `<root>/home/<user>/.../<project>/app/config.py`). Strip it back to the in-project tail; the
        // write LANDS at the real location and the tool's redirect-note corrects the model.
        String rootRel = root.toString().replaceFirst("^/+", "");
        if (r.equals(rootRel)) {
            throw new IllegalArgumentException("'" + relative + "' is the project's own location written as a "
                    + "relative path. Write a path RELATIVE to the project root (e.g. 'app/main.py'), not the "
                    + "root itself.");
        }
        if (r.startsWith(rootRel + "/")) {
            r = r.substring(rootRel.length() + 1);
        } else {
            // FOREIGN-GHOST GUARD: a relative path whose first segment is an unambiguous SYSTEM directory
            // (home/, usr/, etc/ …) — the model mirrored a system path relative, which would nest a junk
            // tree. Reject only when that directory does not already exist in the project root (a real
            // repository can legitimately have its own `private/` folder; observed 2026-12-31).
            int slash = r.indexOf('/');
            String head = slash < 0 ? r : r.substring(0, slash);
            if (FOREIGN_HEADS.contains(head) && !exists(root.resolve(head))) {
                throw new IllegalArgumentException("'" + relative + "' starts with a system directory ('" + head
                        + "/') written as a relative path — that nests a junk tree inside the project. Write a "
                        + "path relative to the project root instead (e.g. 'app/main.py').");
            }
        }

        return confine(root.resolve(r), relative);
    }

    // ---- the acts on what resolve() gave: by descent where commands run in a sandbox ----------------------------

    /**
     * Returns the root to descend from for {@code f}, or {@code null} to act directly via {@code Files}:
     * inside {@link #root} without full-access mode we always descend from {@link #root}; outside it,
     * Descent only applies when an allowed extra directory is already a settled job folder.
     */
    private Path descentRootFor(Path f) {
        if (fullAccess || !Descent.on()) return null;
        Path abs = f.toAbsolutePath().normalize();
        if (abs.startsWith(root)) return root;
        Path settled = Descent.rootOf(abs);
        if (settled != null) {
            for (Path extra : extraRoots) {
                if (settled.startsWith(extra) || extra.startsWith(settled)) return settled;
            }
        }
        return null;
    }

    /** The file's text, as {@code Files.readString} reads it (malformed text refused alike); by descent where commands run in a sandbox. */
    public String readString(Path f) throws IOException {
        Path dRoot = descentRootFor(f);
        if (dRoot == null) return Files.readString(f);
        byte[] b = Descent.read(dRoot, f);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            // text that is not UTF-8: refused in the JDK's own words, as Files.readString gives them, worked out here in memory: no copy
            // of a project's file goes to a shared temporary folder
            int n = malformedLength(b);
            throw new MalformedInputException(n > 0 ? n : 1);
        }
    }

    /**
     * The length {@code Files.readString} names when it refuses {@code b} as UTF-8 ("Input length = N"): the JDK's own String decoder's
     * rule at the first byte it cannot take, worked out the same way (a lead byte with too few bytes after it, a byte that does not
     * continue it, an overlong or surrogate form); -1 when all of it is UTF-8.
     */
    static int malformedLength(byte[] b) {
        int sp = 0, sl = b.length;
        while (sp < sl) {
            int b1 = b[sp++];
            if (b1 >= 0) continue;
            if ((b1 >> 5) == -2 && (b1 & 0x1e) != 0) {   // two bytes
                if (sp < sl) {
                    if (notContinuation(b[sp])) return 1;
                    sp++;
                    continue;
                }
                return 1;
            } else if ((b1 >> 4) == -2) {                  // three bytes
                if (sp + 1 < sl) {
                    int b2 = b[sp], b3 = b[sp + 1];
                    if ((b1 == (byte) 0xe0 && (b2 & 0xe0) == 0x80) || notContinuation(b2) || notContinuation(b3)) return 3;
                    char c = (char) ((b1 << 12) ^ (b2 << 6) ^ (b3 ^ (((byte) 0xE0 << 12) ^ ((byte) 0x80 << 6) ^ ((byte) 0x80))));
                    if (Character.isSurrogate(c)) return 3;
                    sp += 2;
                    continue;
                }
                if (sp < sl && ((b1 == (byte) 0xe0 && (b[sp] & 0xe0) == 0x80) || notContinuation(b[sp]))) return 2;
                return 1;
            } else if ((b1 >> 3) == -2) {                  // four bytes
                if (sp + 2 < sl) {
                    int b2 = b[sp], b3 = b[sp + 1], b4 = b[sp + 2];
                    int uc = ((b1 << 18) ^ (b2 << 12) ^ (b3 << 6) ^ (b4 ^ (((byte) 0xF0 << 18) ^ ((byte) 0x80 << 12) ^ ((byte) 0x80 << 6) ^ ((byte) 0x80))));
                    if (notContinuation(b2) || notContinuation(b3) || notContinuation(b4) || !Character.isSupplementaryCodePoint(uc)) return 4;
                    sp += 3;
                    continue;
                }
                return 1;
            } else {
                return 1;
            }
        }
        return -1;
    }

    private static boolean notContinuation(int b) { return (b & 0xc0) != 0x80; }

    /** The file's lines, as {@code Files.readAllLines} gives them; by descent where commands run in a sandbox. */
    public List<String> readAllLines(Path f) throws IOException {
        Path dRoot = descentRootFor(f);
        if (dRoot == null) return Files.readAllLines(f);
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(Descent.read(dRoot, f)), StandardCharsets.UTF_8.newDecoder()))) {
            for (String l; (l = r.readLine()) != null; ) out.add(l);
        }
        return out;
    }

    /** {@code text} written as the file, its folders made where they are not; by descent where commands run in a sandbox. */
    public void writeString(Path f, String text) throws IOException {
        Path dRoot = descentRootFor(f);
        if (dRoot == null || !dRoot.equals(root)) {
            if (f.getParent() != null) Files.createDirectories(f.getParent());
            Files.writeString(f, text);
            return;
        }
        ByteBuffer b = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        byte[] bytes = new byte[b.remaining()];
        b.get(bytes);
        Descent.write(root, root, f, bytes);
    }

    /** {@code from} copied as {@code to}, its folders made where they are not; by descent where commands run in a sandbox. */
    public void copy(Path from, Path to) throws IOException {
        Path fromRoot = descentRootFor(from);
        Path toRoot = descentRootFor(to);
        if (fromRoot == null || !fromRoot.equals(root) || toRoot == null || !toRoot.equals(root)) {
            if (to.getParent() != null) Files.createDirectories(to.getParent());
            if (Files.exists(to) && Files.isSameFile(from, to)) throw new Descent.SameFile(from, to);   // Files.copy would do nothing, and say nothing
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Descent.copy(root, root, from, to);
    }

    /**
     * What stands at {@code f} (a link of the project's own followed); null when nothing does. A descent refused on the way (a link out
     * of the project put there since resolve()) is no "nothing": its sentence is what the tool answers.
     */
    private BasicFileAttributes attrs(Path f) {
        try {
            Path dRoot = descentRootFor(f);
            if (dRoot != null) return Descent.attributes(dRoot, f);
            return Files.readAttributes(f, BasicFileAttributes.class);
        } catch (Descent.Refused r) {
            throw new UncheckedIOException(r.getMessage(), r);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public boolean exists(Path f) { return attrs(f) != null; }

    public boolean isRegularFile(Path f) { BasicFileAttributes a = attrs(f); return a != null && a.isRegularFile(); }

    public boolean isDirectory(Path f) { BasicFileAttributes a = attrs(f); return a != null && a.isDirectory(); }

    public long size(Path f) throws IOException {
        BasicFileAttributes a = attrs(f);
        if (a == null) throw new NoSuchFileException(f.toString());
        return a.size();
    }

    public String rel(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        return abs.startsWith(root) ? root.relativize(abs).toString() : abs.toString();
    }

    // ---- write ledger ---------------------------------------------------------------------------
    // A host driving CodeZaiku as a subprocess needs to know which files a run touched; nothing
    // tracked that. It is recorded HERE because every write tool already shares exactly one PathScope
    // per run (ToolRegistry:61) — so the ledger is per-run by construction, with no static state to
    // leak between calls in a long-lived JVM (the `mcp` verb serves many runs from one process).
    //
    // What it CANNOT see: a `sed -i`, `mv` or `rm` issued through ShellTool, which is unscoped by
    // design (see the class note above — the tier-3 gap). Under-reporting a modified file is the
    // dangerous direction for a caller that syncs on this list, so a shell command does not silently
    // produce a short list: it marks the ledger INCOMPLETE and the caller reconciles against git and
    // says which mechanism it trusted.
    private final Set<String> written =
            Collections.synchronizedSet(new LinkedHashSet<>());
    private volatile boolean shellRan;

    /** Record a file this run created or modified, as a path relative to the root. */
    public void recordWrite(String relative) {
        if (relative != null && !relative.isBlank()) {
            written.add(relative.replace('\\', '/'));
            job.wrote(realOf(root.resolve(relative.replace('\\', '/')).toAbsolutePath().normalize()));
        }
    }

    /** Record an absolute path; ignored if it somehow lies outside the root rather than being coerced. */
    public void recordWrite(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        if (abs.startsWith(root)) recordWrite(rel(abs));
    }

    /** Note that an unscoped shell command ran, so the ledger may be missing files it wrote. */
    public void noteShellRan() {
        this.shellRan = true;
    }

    /** True when a shell command ran, meaning {@link #written()} is a LOWER BOUND, not the whole set. */
    public boolean mayBeIncomplete() {
        return shellRan;
    }

    /** Files this run created or modified through the tools, in a stable order. */
    public List<String> written() {
        synchronized (written) {
            return new ArrayList<>(new TreeSet<>(written));
        }
    }
}
