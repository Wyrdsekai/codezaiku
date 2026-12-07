package org.codezaiku.exec;

import org.codezaiku.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The paths the sandbox's rules are made of, and the one way every one of them is taken.
 *
 * <p>A rule is a path, and the rule opens what the path leads to. Wherever a rule's path, or a folder on the way to it, lies inside a
 * folder a job's commands can write, a command could put a link there, and the next command's rule would open the link's target: the
 * project's environment folder's {@code cache} replaced by a link to any folder of the person's made that folder writable to every later
 * job in the project (0.3.20 and 0.3.21), and a link at another repository's worktree path made that repository's {@code .git} look like
 * this project's. So:
 * <ol>
 *   <li>The folders a job's commands can write are settled once for a job, before its first command ({@link #of}): the project, the
 *       project's environment folder, the temporary folder, the cache, the shared-memory folder, the folders the person's
 *       {@code sandbox.write} lists, and the project's own git folders as {@link GitFolders} reads them; each as a real path. CodeZaiku's
 *       own folders in the environment folder ({@code home}, {@code cache}, a temporary folder kept there) that are found to be links
 *       are not followed: the link is removed (a job made it) and the job is told ({@link #said}).</li>
 *   <li>A path inside one of those folders needs no rule of its own and gets none: the folder's rule covers it.</li>
 *   <li>Every other path a rule could be made of goes through {@link #walk}: followed one name at a time, a link met inside a folder
 *       the job can write refuses the path. A link elsewhere ({@code /bin}, a toolchain's {@code jdk -> jdk-21}) is followed as
 *       before. A refused path gets no rule and is said once.</li>
 * </ol>
 * The landlock helper opens each rule path without following a link at its last name, as a second layer.
 *
 * <p>The settling is kept for the job: in a process that runs one job after another (a chat, an ACP session, an MCP server) it is
 * taken again at the start of a job when no job of that project runs in the process ({@link #jobBegins}); within a job, never.
 */
public final class RulePaths {
    private RulePaths() { }

    /**
     * A path as {@link #walk} took it: its real form ({@code real}), or, when refused, null and the link that refused it ({@code link}).
     */
    public record Walked(Path real, Path link) {
        public boolean refused() { return real == null; }
    }

    private static final boolean CASELESS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).matches(".*(mac|win).*");

    /**
     * {@code p} followed one name at a time from the root: a link is followed where the folder it lies in is outside every folder of
     * {@code writable} (real paths), and refuses the path where it lies inside one, since a command of the job could have put it there.
     * A name that is not there is taken as written, and so is the rest. The real form for a path with nothing refused.
     */
    public static Walked walk(Path p, Collection<Path> writable) {
        return walk(p, folder -> inside(folder, writable));
    }

    /** As above, {@code writable} saying of a folder (a real path) whether a job's commands can write in it. */
    public static Walked walk(Path p, Predicate<Path> writable) {
        Path abs = p.toAbsolutePath();
        Path root = abs.getRoot();
        if (root == null) return new Walked(abs.normalize(), null);
        Deque<String> rest = new ArrayDeque<>();
        for (Path c : root.relativize(abs)) rest.add(c.toString());
        Path cur = root;
        int links = 0;
        boolean there = true;   // every name so far is on the disk: a link can only be met while that holds
        while (!rest.isEmpty()) {
            String c = rest.pollFirst();
            if (c.isEmpty() || c.equals(".")) continue;
            if (c.equals("..")) { if (cur.getParent() != null) cur = cur.getParent(); continue; }
            Path next = cur.resolve(c);
            if (there && Files.isSymbolicLink(next)) {
                if (writable.test(cur)) return new Walked(null, next);
                if (++links > 40) return new Walked(null, next);
                Path target;
                try { target = Files.readSymbolicLink(next); } catch (IOException | RuntimeException e) { return new Walked(null, next); }
                List<String> parts = new ArrayList<>();
                if (target.isAbsolute()) {
                    cur = target.getRoot();
                    for (Path t : target.getRoot().relativize(target)) parts.add(t.toString());
                } else for (Path t : target) parts.add(t.toString());
                for (int i = parts.size() - 1; i >= 0; i--) rest.addFirst(parts.get(i));
                continue;
            }
            if (there && CASELESS && Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                try { next = next.toRealPath(LinkOption.NOFOLLOW_LINKS); } catch (IOException | RuntimeException e) { /* as written */ }
            }
            if (there && !Files.exists(next, LinkOption.NOFOLLOW_LINKS)) there = false;
            cur = next;
        }
        return new Walked(cur, null);
    }

    /** Whether {@code p} (a real path) is one of {@code folders} or lies inside one. */
    public static boolean inside(Path p, Collection<Path> folders) {
        for (Path f : folders) if (p.startsWith(f)) return true;
        return false;
    }

    // ── what is settled for a job ──────────────────────────────────────────────────────────────────────────────────

    /**
     * What is settled for a project: its real path; CodeZaiku's own folders for it ({@link Sandbox.Folders}, real paths); the folders a
     * job's commands can write but the git folders ({@code base}); the git folders as read; all of them ({@code writable}); the programs
     * this program may start outside the sandbox for the job, found where no job writes ({@link Programs}).
     */
    public record Settled(Path project, Sandbox.Folders folders, List<Path> base, GitFolders.Reading git, List<Path> writable, Set<String> said,
                          Map<String, String> links, Set<String> told, Map<String, Programs.Found> programs) { }

    private static final Map<String, Settled> KEPT = new ConcurrentHashMap<>();
    private static final Map<String, Integer> RUNNING = new ConcurrentHashMap<>();

    private static String key(Path project) { return SandboxRules.real(project).toString(); }

    /** The settling for {@code project}, made at the first ask of a job (before its first command) and kept for the job. */
    public static Settled of(Path project) {
        Path root = project == null ? Path.of(".").toAbsolutePath().normalize() : project;
        return KEPT.computeIfAbsent(key(root), k -> settle(root));
    }

    /** The settling for {@code project}, when one was made; null otherwise (nothing is made here). */
    static Settled kept(Path project) { return project == null ? null : KEPT.get(key(project)); }

    private static Settled settle(Path project) {
        Set<String> said = Collections.synchronizedSet(new LinkedHashSet<>());
        Path real = SandboxRules.real(project);
        Sandbox.Folders f = Sandbox.settleFolders(project, said);
        List<Path> base = new ArrayList<>();
        base.add(real);
        for (Path p : List.of(f.dir(), f.tmp(), f.cache())) if (!base.contains(p)) base.add(p);
        if (!Sandbox.isMac()) { Path shm = Path.of("/dev/shm"); if (Files.isDirectory(shm)) base.add(shm); }
        for (Path w : Sandbox.listedWrite()) {
            if (!Files.exists(w)) continue;
            Walked t = walk(w, base);
            if (t.refused()) { String r = refusedSentence(w, t.link(), true); if (r != null) said.add(r); continue; }
            if (!base.contains(t.real())) base.add(t.real());
        }
        String around = writableAround(real);
        if (around != null) said.add(around);
        GitFolders.Reading git = GitFolders.read(project, base);
        List<Path> writable = new ArrayList<>(base);
        for (Path g : git.outside()) if (!writable.contains(g)) writable.add(g);
        // the project written down, where no job writes, as one a job has run in: a later program leaves it out of the PATH it finds
        // programs on (Programs); a job that writes nothing (a review, a plan) writes no program there and is not written down
        if (!Sandbox.readOnlyProject(project)) Programs.record(real);
        // the programs this program may start outside the sandbox for the job, found now, before its first command, where no job writes
        Map<String, Programs.Found> programs = Programs.forAJob(writable);
        return new Settled(real, f, List.copyOf(base), git, List.copyOf(writable), said, new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet(), programs);
    }

    /**
     * The sentence for a project whose own path lies inside a folder that jobs' commands can write (the shared memory folder; a folder
     * another job in this process may write; one the person's {@code sandbox.write} opens to every job): the descent holds the project
     * from its own path, so a command there could put a link on the way to the project between the check of the path and an act. Said,
     * not refused. Null for a project in a folder of its own.
     */
    static String writableAround(Path real) {
        String why = null;
        Path in = null;
        if (!Sandbox.isMac()) {
            Path shm = SandboxRules.real(Path.of("/dev/shm"));
            if (real.startsWith(shm) && !real.equals(shm)) { in = shm; why = "the shared memory folder, which every job's commands may write"; }
        }
        if (in == null) for (Path w : Sandbox.listedWrite()) {
            Path r = SandboxRules.real(w);
            if (real.startsWith(r) && !real.equals(r)) { in = r; why = "your sandbox.write setting opens it to every job's commands"; break; }
        }
        if (in == null) for (Settled o : KEPT.values()) {
            if (o.project().equals(real)) continue;
            for (Path w : o.writable()) if (real.startsWith(w) && !real.equals(w)) { in = w; why = "a folder the commands of the job in " + o.project() + " may write"; break; }
            if (in != null) break;
        }
        if (in == null) return null;
        return "the project lies inside " + in + " (" + why + "): CodeZaiku's file tools are held there only by a check of the path, which a "
                + "command could undo by putting a link on the way between the check and the act. Work in a folder of your own that no job's "
                + "commands can write";
    }

    /**
     * The sentence a path refused by {@link #walk} is said with: the path, the link on the way and where it leads, and, for a link that
     * is the person's own (a {@code .venv} that is a link to a virtual environment kept elsewhere, a toolchain reached by a link inside the
     * project: CodeZaiku cannot tell it from one a job left), the exact command that opens what it points at. Null where the setting
     * opens that already: then nothing is missing.
     */
    static String refusedSentence(Path p, Path link, boolean write) {
        Path target = SandboxRules.real(link);
        List<Path> listed = write ? Sandbox.listedWrite() : Sandbox.listedRead();
        for (Path l : listed) if (target.startsWith(SandboxRules.real(l))) return null;
        String now = Config.get(write ? Sandbox.WRITE : Sandbox.READ);
        String value = now == null || now.isBlank() ? target.toString() : now.strip() + "," + target;
        return "no rule was made for " + p + ": the way to it passes a link inside a folder this job's commands can write (" + link + ", to " + target
                + "). If that link is yours, this opens what it points at" + (write ? "" : " for reading") + ": codezaiku config set "
                + (write ? "sandbox.write " : "sandbox.read ") + shellWord(value);
    }

    /**
     * {@code s} as one word of a command a person pastes into a POSIX shell: as it is when it holds only characters no shell treats
     * specially, else in single quotes, a quote in it written {@code '\''}.
     */
    public static String shellWord(String s) {
        if (s != null && !s.isEmpty() && s.matches("[A-Za-z0-9@%+=:,./_-]+")) return s;
        return "'" + (s == null ? "" : s).replace("'", "'\\''") + "'";
    }

    /**
     * Once per link, the sentence of a path refused under it, for the answer of a command whose output says a path under that link was
     * refused ("Permission denied", "Operation not permitted"); empty otherwise.
     */
    public static String noteFor(Path project, String output) {
        Settled s = project == null ? null : kept(project);
        if (s == null || output == null || !(output.contains("Permission denied") || output.contains("Operation not permitted"))) return "";
        for (Map.Entry<String, String> e : s.links().entrySet()) {
            Path link = Path.of(e.getKey());
            // the command names it as it likes: by its whole path, or from the project, where a command starts (".venv/bin/python")
            boolean named = output.contains(e.getKey()) || (link.startsWith(s.project()) && !link.equals(s.project())
                    && output.contains(s.project().relativize(link) + "/"));
            if (named && s.told().add(e.getKey())) return "\n  [note: " + e.getValue() + "]";
        }
        return "";
    }

    /** What the job is told about its rule paths: CodeZaiku's own folders found as links, and paths refused; each once. */
    public static List<String> said(Path project) {
        Settled s = kept(project);
        if (s == null) return List.of();
        synchronized (s.said()) { return List.copyOf(s.said()); }
    }

    /** A path refused while a launch's rules were made: said once (nothing where the person's setting opens its target already). */
    static void refused(Path project, Path p, Path link, boolean write) {
        Settled s = kept(project);
        if (s == null) return;
        String r = refusedSentence(p, link, write);
        if (r == null) return;
        s.said().add(r);
        s.links().putIfAbsent(link.toString(), r);
    }

    // ── CodeZaiku's own writes there ───────────────────────────────────────────────────────────────────────────────

    /**
     * A file of CodeZaiku's own in a folder a job's commands can write, written outside the sandbox: made whole under a name of its own
     * and given its name by a rename, which replaces a link of that name and never writes through it. {@code replace}: false leaves a
     * file (or a link) that is there as it is.
     */
    public static void writeOwnFile(Path f, String text, boolean replace) throws IOException {
        if (!replace && Files.exists(f, LinkOption.NOFOLLOW_LINKS)) return;
        Path tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + "." + System.nanoTime() + ".part");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Whether CodeZaiku may touch {@code p} outside the sandbox, in a folder a job's commands can write: no link inside such a folder is
     * on the way to it (a command could have put one there to turn the write, or a read handed to the model, onto a folder of the
     * person's). Where one is, nothing is done there, and the job is told once.
     */
    public static boolean noLinkOnTheWay(Path project, Path p) {
        Walked w = walk(p, of(project).writable());
        if (!w.refused()) return true;
        of(project).said().add("CodeZaiku did not use " + p + " outside the sandbox: the way to it passes a link inside a folder this job's "
                + "commands can write (" + w.link() + ")");
        return false;
    }

    /**
     * Whether {@code p}'s real path lies in a folder a job's commands can write (the project, the run's own folders): what CodeZaiku
     * reads there outside the sandbox and hands to the model is what the job's commands could read anyway.
     */
    public static boolean staysInside(Path project, Path p) {
        return inside(SandboxRules.real(p), of(project).writable());
    }

    // ── jobs, for a process that runs one after another ────────────────────────────────────────────────────────────

    /**
     * A job begins in {@code project} in this process. When no other job of that project runs here, what was settled for an earlier one
     * is dropped, and the next ask settles again: a worktree moved or repaired between two jobs of a chat or a server is seen.
     */
    public static synchronized void jobBegins(Path project) {
        if (project == null) return;
        String k = key(project);
        int n = RUNNING.getOrDefault(k, 0);
        if (n == 0) { KEPT.remove(k); JobGroup.jobBegins(project); }   // the first job of the project here: a group of its own (JobGroup)
        RUNNING.put(k, n + 1);
    }

    /** That job ended. When no other job of the project runs here, its opens still waiting on named pipes leave its count ({@link Descent}). */
    public static void jobEnds(Path project) {
        if (project == null) return;
        boolean last;
        synchronized (RulePaths.class) {
            String k = key(project);
            int n = RUNNING.getOrDefault(k, 0);
            last = n <= 1;
            if (last) { RUNNING.remove(k); Descent.jobEnded(k, project); } else RUNNING.put(k, n - 1);
        }
        if (last) JobGroup.end(project);   // the last job of the project here: what its commands left running ends with it (JobGroup)
    }

    /** Whether another job of {@code project} than the one asking runs in this program ({@link #jobBegins} counted it). */
    public static synchronized boolean othersRunning(Path project) {
        return project != null && RUNNING.getOrDefault(key(project), 0) > 1;
    }

    /**
     * The job whose folders hold {@code file}: the key of the project settled in this process with the deepest of its writable folders
     * above the file; "" when none does (the file lies in no job's folders).
     */
    static String jobOf(Path file) { return jobOf(file, null); }

    /**
     * As above, from the job's first act, before its folders are settled too: where no settled folder holds the file, the project of a
     * job that has begun in this process and holds it ({@link #jobBegins}); else, where the act was reached from a folder ({@code root},
     * the descent's: a project's own real path), that folder's key, which is the key its job's settling takes (a process that runs one
     * job, which no one tells it began). "" for none.
     */
    static String jobOf(Path file, Path root) {
        Path f = file.toAbsolutePath().normalize();
        String best = "";
        int depth = -1;
        for (Map.Entry<String, Settled> e : KEPT.entrySet())
            for (Path w : e.getValue().writable()) if (f.startsWith(w) && w.getNameCount() > depth) { best = e.getKey(); depth = w.getNameCount(); }
        if (!best.isEmpty()) return best;
        for (String k : RUNNING.keySet()) {
            Path p = Path.of(k);
            if (f.startsWith(p) && p.getNameCount() > depth) { best = k; depth = p.getNameCount(); }
        }
        if (!best.isEmpty() || root == null) return best;
        return key(root);
    }

    /** Every folder a job's commands can write, of every project settled in this process (for {@link Descent#rootOf}). */
    public static List<Path> settledFolders() {
        List<Path> out = new ArrayList<>();
        for (Settled s : KEPT.values()) for (Path w : s.writable()) if (!out.contains(w)) out.add(w);
        return out;
    }

    /** For tests: everything settled forgotten. */
    public static void forgetForTests() { JobGroup.forgetForTests(); KEPT.clear(); RUNNING.clear(); }
}
