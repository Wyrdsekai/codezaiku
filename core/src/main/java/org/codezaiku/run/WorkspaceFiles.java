package org.codezaiku.run;

import org.codezaiku.exec.Descent;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HexFormat;
/**
 * Works out which files a run changed, for hosts that drive CodeZaiku as a subprocess and sync on
 * the answer.
 *
 * <p>The write ledger on {@link org.codezaiku.tools.PathScope} is the primary source and is exact for
 * tool-mediated writes. It cannot see a {@code sed -i} or {@code mv} issued through the shell, which
 * is unscoped by design. This class closes that gap where it can, by asking git.
 *
 * <p>Two things make the naive version wrong, and both are handled here:
 *
 * <ul>
 *   <li><b>A single end-of-run {@code git status} over-reports.</b> It lists every dirty file in the
 *       workspace, including changes that were already there when the run started — attributing a
 *       developer's uncommitted work to the agent. So the status is snapshotted BEFORE the run and
 *       the reported set is the DELTA: paths that became dirty, or whose status changed.
 *   <li><b>Porcelain paths are repo-root-relative, not CWD-relative.</b> When the workspace is a
 *       subdirectory of a larger repo, using them directly yields paths that do not resolve against
 *       the workspace. They are rebased onto the workspace here, and anything outside it is dropped.
 * </ul>
 *
 * <p>When the workspace is not a git repository, {@link #snapshot} reports unavailable and the file
 * list falls back to the ledger alone — which the caller reports as possibly incomplete rather than
 * presenting a lower bound as the whole truth.
 */
public final class WorkspaceFiles {

    /**
     * A git status reading, or an explicit "git could not tell us": {@code unread}, when git did not answer within its limit (not a
     * repository is no such case), the sentence that says so; null otherwise.
     */
    public record Snapshot(Map<String, String> statusByPath, boolean available, Map<String, String> fingerprintByPath, String head, String unread) {
        public Snapshot(Map<String, String> statusByPath, boolean available) { this(statusByPath, available, Map.of(), null, null); }
        public Snapshot(Map<String, String> statusByPath, boolean available, Map<String, String> fingerprintByPath, String head) {
            this(statusByPath, available, fingerprintByPath, head, null);
        }
        static Snapshot unavailable() {
            return new Snapshot(Map.of(), false);
        }
        static Snapshot unread(String why) { return new Snapshot(Map.of(), false, Map.of(), null, why); }
    }

    /**
     * Why the last git call of this thread's ran out of its limit, in a sentence; null when none did since it was last asked
     * ({@link #notRead}). Set by {@link #run}; a thread's own, as jobs side by side each read their own workspace.
     */
    private static final ThreadLocal<String> lastNotRead = new ThreadLocal<>();

    /** The sentence of this thread's last git call that did not answer within its limit, and forgotten: null when there was none. */
    public static String notRead() { String s = lastNotRead.get(); lastNotRead.remove(); return s; }

    /** {@code git status --porcelain} for {@code workspace}, or unavailable if it is not a repo. */
    public static Snapshot snapshot(Path workspace) {
        lastNotRead.remove();
        Path top = repoTop(workspace);
        if (top == null) { String why = lastNotRead.get(); return why == null ? Snapshot.unavailable() : Snapshot.unread(why); }
        // --untracked-files=all is REQUIRED, not a refinement: by default git collapses a wholly
        // untracked directory into one entry ending in `/` (`?? services/`). A run that creates
        // src/newpkg/thing.py would then report the DIRECTORY and lose the file, and a workspace that
        // is a subdirectory would drop the entry entirely as being outside itself.
        String out = git(workspace, "status", "--porcelain", "--untracked-files=all");
        if (out == null) { String why = lastNotRead.get(); return why == null ? Snapshot.unavailable() : Snapshot.unread(why); }

        Map<String, String> byPath = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            if (line.length() < 4) continue;
            String code = line.substring(0, 2);
            String raw = line.substring(3).trim();
            // A rename is reported as `old -> new`; the new path is the one that exists now.
            int arrow = raw.indexOf(" -> ");
            if (arrow >= 0) raw = raw.substring(arrow + 4);
            raw = unquote(raw);
            String rel = rebase(top, workspace, raw);
            if (rel != null) byPath.put(rel, code);
        }
        // A status code alone misses two things. A file that was already modified and is edited again is ` M` on
        // both sides, so each dirty file's content is fingerprinted. A file edited and then COMMITTED during the run
        // is clean on both sides, so HEAD is recorded and the commits made in between are read in changedSince.
        Map<String, String> prints = new LinkedHashMap<>();
        Path ws = real(workspace);
        for (String rel : byPath.keySet()) prints.put(rel, fingerprint(ws, ws.resolve(rel)));
        String head = git(workspace, "rev-parse", "--verify", "-q", "HEAD");
        return new Snapshot(byPath, true, prints, head == null ? null : head.trim());
    }

    /**
     * Content hash of a file up to 16 MB, size and mtime beyond that, "-" for a path that is not a readable file. By descent from the
     * workspace's real path, no link followed out of it, never more than the size seen nor than 16 MB (Descent): a named pipe put at a
     * dirty file's name, with a writer behind it, is read no further than that.
     */
    private static final long BIG = 16L * 1024 * 1024;

    /**
     * As {@link #fingerprint(Path, Path)}, for a file whose folder is not the workspace (the git folder's index): from the folder settled
     * for a job that holds it ({@link Descent#rootOf}), else from its own folder.
     */
    static String fingerprint(Path file) {
        Path f = file.toAbsolutePath().normalize();
        Path root = Descent.rootOf(f);
        return fingerprint(root != null ? root : f.getParent(), f);
    }

    static String fingerprint(Path ws, Path file) {
        try {
            BasicFileAttributes a = Descent.lookIn(ws, file);
            if (a == null || !a.isRegularFile()) return "-";
            long size = a.size();
            if (size > BIG) return size + "@" + a.lastModifiedTime().toMillis();
            byte[] b = Descent.readIn(ws, file, BIG);
            if (b == null) return "-";
            var md = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(md.digest(b));
        } catch (Exception e) {
            return "-";
        }
    }

    /**
     * The files that changed between {@code before} and now: newly dirty paths, and paths whose status
     * changed. Empty when git is unavailable on either side.
     */
    public static List<String> changedSince(Path workspace, Snapshot before) {
        List<String> c = changedSinceOrNull(workspace, before);
        return c == null ? List.of() : c;
    }

    /** As {@link #changedSince}, null when git could not be read now (the end of a program that ran out of time for it, among others). */
    public static List<String> changedSinceOrNull(Path workspace, Snapshot before) {
        Snapshot after = snapshot(workspace);
        excluded = 0;
        if (!before.available()) return List.of();
        if (!after.available()) return null;
        List<String> changed = new ArrayList<>();
        for (var e : after.statusByPath().entrySet()) {
            String was = before.statusByPath().get(e.getKey());
            if (was == null || !was.equals(e.getValue())) {
                if (installedDependency(e.getKey(), e.getValue())) { excluded++; continue; }
                changed.add(e.getKey());
            } else {
                // same status on both sides: dirty before, dirty now. Its content tells whether the run touched it.
                String print = before.fingerprintByPath().get(e.getKey());
                if (print != null && !print.equals(after.fingerprintByPath().get(e.getKey()))) changed.add(e.getKey());
            }
        }
        // Commits made during the run: their files are clean on both sides and only the history shows them.
        if (before.head() != null && after.head() != null && !before.head().equals(after.head())) {
            String names = git(workspace, "diff", "--name-only", "--no-renames", before.head(), after.head());
            Path top = repoTop(workspace);
            if (names != null && top != null) {
                for (String raw : names.split("\n")) {
                    if (raw.isBlank()) continue;
                    String rel = rebase(top, workspace, unquote(raw.trim()));
                    if (rel != null) changed.add(rel);
                }
            }
        }
        // A path that was dirty before and is clean now was also touched (e.g. reverted, or committed).
        for (String p : before.statusByPath().keySet()) {
            if (!after.statusByPath().containsKey(p)) changed.add(p);
        }
        return new ArrayList<>(new TreeSet<>(changed));
    }

    /**
     * Directory names a package manager or build fills in. Matched as a whole path SEGMENT, so a real
     * file called {@code build.py} or {@code src/target_selection.py} is untouched.
     */
    private static final Set<String> DEPENDENCY_DIRS = Set.of(
            "node_modules", ".venv", "venv", "__pycache__", ".pytest_cache", ".mypy_cache",
            ".tox", ".gradle", ".next", ".nuxt", "vendor", "target", "build", "dist", ".cargo");

    /** How many paths the last {@link #changedSince} call held back. Reported, never silent. */
    private static volatile int excluded = 0;

    /** Paths held back by the most recent delta, so a caller is never told a pruned list is whole. */
    public static int lastExcludedCount() {
        return excluded;
    }

    /**
     * True for a path a package manager installed rather than the run authoring it.
     *
     * <p>The reason there is no general filter list here is sound and unchanged: git's ignore rules are
     * the project's own statement about what is noise, and a list of ours would eventually drop a file
     * someone wanted. This is narrower than that, and it answers the same objection three ways.
     *
     * <p>It only ever holds back a path that is <b>untracked</b> ({@code ??}). A file the project TRACKS
     * is never touched, however it is named — tracking it is the project's statement that it matters,
     * including a vendored dependency directory someone deliberately committed. A file the project
     * IGNORES never reaches here at all, because git does not report it. So this fires in exactly one
     * situation: the project has said nothing, and a tool put the file there.
     *
     * <p>Measured cost of not having it: a request for ONE JavaScript file returned 4,324 paths,
     * 4,320 of them {@code node_modules}, because the model ran {@code npm install} in a workspace with
     * no {@code .gitignore}. A host that syncs on this list would copy a dependency tree.
     */
    static boolean installedDependency(String path, String status) {
        if (status == null || !status.trim().startsWith("??")) return false;  // tracked: not ours to judge
        for (String seg : path.split("/")) {
            if (DEPENDENCY_DIRS.contains(seg)) return true;
        }
        return false;
    }

    /** The ledger and the git delta, merged and sorted — the ledger is exact, git catches the shell. */
    public static List<String> merge(List<String> ledger, List<String> fromGit) {
        var all = new TreeSet<String>();
        all.addAll(ledger);
        all.addAll(fromGit);
        return new ArrayList<>(all);
    }

    /** Repo top-level for {@code dir}, or null when it is not inside a work tree. */
    private static Path repoTop(Path dir) {
        String out = git(dir, "rev-parse", "--show-toplevel");
        if (out == null || out.isBlank()) return null;
        return Path.of(out.trim());
    }

    /** Whether two paths are the same folder, links followed. */
    static boolean sameFolder(Path a, Path b) {
        return real(a.toAbsolutePath().normalize()).equals(real(b.toAbsolutePath().normalize()));
    }

    /** The real path, symlinks resolved — or the plain absolute one if it cannot be resolved.
     *
     *  Both sides of the containment test below must be canonical or the test silently fails open.
     *  `git rev-parse --show-toplevel` always answers with symlinks RESOLVED, while the workspace is
     *  whatever the caller passed in. On macOS that is routinely different for the same directory:
     *  /tmp and /var are symlinks into /private, so a workspace under either compared
     *  /private/var/... against /var/... , every path fell "outside" the workspace, and the run
     *  reported ZERO changed files — a host syncing on that list would copy nothing and see success. */
    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /** Re-express a repo-root-relative path against the workspace; null if it falls outside. */
    private static String rebase(Path repoTop, Path workspace, String repoRelative) {
        try {
            Path abs = real(repoTop).resolve(repoRelative).normalize();
            Path ws = real(workspace);
            if (!abs.startsWith(ws)) return null;
            return ws.relativize(abs).toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Git quotes paths containing unusual bytes; take the literal inside rather than the quotes. */
    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return s;
    }

    /**
     * Run git in {@code dir}; null on any failure, so "no git" and "not a repo" collapse to unavailable.
     *
     * <p>The output is drained on a side thread and stderr is discarded, so the 20-second limit is a real one: read
     * up front with {@code readAllBytes}, a git that hung (a credential prompt, a wedged filesystem) never reached
     * the {@code waitFor}. The environment is pinned: a {@code GIT_DIR} or {@code GIT_WORK_TREE} inherited from
     * whoever launched us (a git hook, a host's own wrapper) points git at THEIR repository, and the file list would
     * come from the wrong tree. {@code GIT_OPTIONAL_LOCKS=0} keeps {@code status} from taking the index lock under
     * a user's own git, {@code LC_ALL=C} keeps the output parseable, and nothing may prompt.
     */
    static String git(Path dir, String... args) { return git(dir, GIT_TIMEOUT_SECONDS * 1000L, args); }

    /** As above, killed at {@code limitMs}: the put-back's calls fit the budget of a program that is ending. */
    static String git(Path dir, long limitMs, String... args) {
        Ran r = run(dir, limitMs, args);
        return r.finished() && r.exit() == 0 ? r.out() : null;
    }

    /**
     * One git call as it went: its output and exit code when it {@code finished}; not finished when it was not started (no git of ours
     * starts once the program's end has stopped them, {@link #stopAll}), ran out of its limit, or could not be run.
     */
    record Ran(boolean finished, int exit, String out) {
        static final Ran NOT = new Ran(false, -1, null);
    }

    /**
     * As {@link #git(Path, long, String...)}, the whole of how it went. While the program is ending, a call is also held to what is left
     * of the way to the document ({@link #ENDS_BY}), its output's collection included.
     */
    static Ran run(Path dir, long limitMs, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(GitFolders.SAFE);   // no hook and no file monitor of the project's runs for this program's own git
        cmd.addAll(List.of(args));
        Process p = null;
        try {
            // sandboxed: a project's .git/config can name programs that git runs on a status or a diff
            ProcessBuilder pb = Sandbox.in(dir).command(cmd);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.redirectInput(ProcessBuilder.Redirect.from(new File(System.getProperty("os.name", "").toLowerCase().contains("win") ? "NUL" : "/dev/null")));
            var env = pb.environment();
            for (String k : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_PREFIX")) env.remove(k);
            env.putAll(GitFolders.env(dir));   // the git folders read at the start, named to git: never found again through the tree
            env.put("GIT_OPTIONAL_LOCKS", "0");
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("LC_ALL", "C");
            long limit = Math.min(limitMs, ENDS_BY - System.currentTimeMillis());
            if (limit <= 0) return Ran.NOT;
            // the one place a git of ours starts: looked at, and the process registered, under the lock stopAll takes
            synchronized (RUNNING) {
                if (NO_MORE_GIT) return Ran.NOT;
                p = pb.start();
                RUNNING.add(p);
            }
            if (SPARE.get()) SPARED.add(p.pid());
            // the limit from its start, its output read on a thread, it and what holds its output ended at the limit; its output not all
            // collected in the time there was (something it started holds it) is no reading either (ProgramOutput). A git that waits on a
            // named pipe a job left where git reads (.git/HEAD, .gitignore) is said, never taken for a folder that is not a repository.
            ProgramOutput.Read r = ProgramOutput.within(p, limit);
            if (r.cutOff()) {
                lastNotRead.set("git did not answer within " + Math.max(1, limit / 1000) + " seconds in " + dir);
                return Ran.NOT;
            }
            return new Ran(true, r.exit(), r.text());
        } catch (Exception e) {
            if (p != null) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
            return Ran.NOT;
        } finally {
            if (p != null) { SPARED.remove(p.pid()); synchronized (RUNNING) { RUNNING.remove(p); } }
        }
    }

    /** While the program is ending: when the way to the document ends; every git call is held to it. Not ending: never. */
    static volatile long ENDS_BY = Long.MAX_VALUE;
    /** Set once by {@link #stopAll}: no git of ours starts any more, on any thread. */
    private static volatile boolean NO_MORE_GIT;
    /** Every git of ours running now. */
    private static final Set<Process> RUNNING = new HashSet<>();

    /**
     * The program's end gave up on git: from here no git of ours starts on any thread (the flag is looked at before every start, under
     * the same lock), and every one running is ended with what it started.
     */
    static void stopAll() {
        List<Process> now;
        synchronized (RUNNING) { NO_MORE_GIT = true; now = new ArrayList<>(RUNNING); }
        for (Process p : now) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
    }

    /** Whether git of ours was stopped ({@link #stopAll}). */
    static boolean stopped() { return NO_MORE_GIT; }

    /** Tests in this process: git of ours starts again, with no end in force. */
    static void startAgainForTests() { synchronized (RUNNING) { NO_MORE_GIT = false; } ENDS_BY = Long.MAX_VALUE; }

    /** How long one git call of this program's own in a workspace may take from its start; tests shorten it. */
    public static volatile int GIT_TIMEOUT_SECONDS = 20;

    /** On a thread where this is set, the git processes started are spared when the program is ended ({@link #SPARED}): the put-back's. */
    static final ThreadLocal<Boolean> SPARE = ThreadLocal.withInitial(() -> false);
    /** The process ids of the git commands running now that the program's end leaves to finish. */
    static final Set<Long> SPARED = ConcurrentHashMap.newKeySet();

    private WorkspaceFiles() { }
}
