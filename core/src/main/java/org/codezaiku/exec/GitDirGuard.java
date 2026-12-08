package org.codezaiku.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * What a job's commands write into the places of a project's git folders that git reads as instructions does not outlive the
 * command: the settings ({@code config}, {@code config.worktree}), {@code hooks/}, {@code info/}, {@code objects/info/alternates},
 * {@code remotes/}, {@code branches/}, {@code commondir}, a linked worktree's pointers, and the {@code .git} entry itself, for the
 * project's own git folder, each submodule's under {@code .git/modules/} and a repository a job makes in a folder of the project.
 * The sandbox has to let a command write {@code .git} (commits, branches and tags live there), and the person's own git, run by hand
 * after the job, obeys those places outside the sandbox (a trial: a {@code core.fsmonitor} a job wrote ran on the person's next
 * {@code git status}). The owner's decision of 2026-11-24: put them back.
 *
 * <p>The rule is "back to what it was when the job began", not a list of bad keys: a list is always one key short (git's own pages
 * now document {@code hook.<name>.command}, hooks set in the settings). The exceptions are what git itself writes in ordinary work,
 * found by trial: {@code branch.<b>.remote}, {@code .merge}, {@code .rebase} (an upstream), {@code info/refs} ({@code git gc}), a
 * new linked worktree's own folder, and {@code hooks/*.sample}. A repository the job makes has, as its "as it was", what
 * {@code git init} writes with nobody's settings.
 *
 * <p>Reading and putting back are done by {@code sandbox/gitguard.py} run through the sandbox with the job's own rules: it never follows
 * a link, and whatever a job does with links it cannot read or write anything the job's commands could not. Nothing put back is
 * thrown away: CodeZaiku cannot tell who wrote a file (the sandbox reports nothing, and a file's times say when, not who), so the
 * version taken out is kept in {@code ~/.codezaiku/git-put-back/} and said; in a chat the person is asked whether to keep it.
 */
public final class GitDirGuard {
    private GitDirGuard() { }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** How often a running job's places are looked at, by their sizes, times and inodes. */
    static volatile long pollMillis = 2000;

    /**
     * How long one run of the helper may take, reading or putting back, from its start (ProgramOutput); past it, it is ended and the look
     * is no reading. So the job's end waits for the guard at most its own last look and its put-back: twice this, 120 seconds.
     */
    static volatile long helperMillis = 60_000;

    /** The helper's exit when a name it opened was no longer the file it had looked at (a pipe or another file swapped in): no reading. */
    static final int CHANGED = 3;

    /** What a look that met a name changed under it says: the helper's answer names it. */
    static String changedWhy(byte[] answer) {
        String name = "";
        try { name = JSON.readTree(answer).path("changed").asText(""); } catch (IOException | RuntimeException e) { /* none named */ }
        return (name.isEmpty() ? "a place" : name) + " was no longer the file it had looked at when it was opened (something was swapped in)";
    }

    /** What a look says whose guarded files are more than one answer carries: the helper's answer names the file it stopped at. */
    static String tooMuchWhy(byte[] answer) {
        String name = "";
        long most = 0;
        try { JsonNode d = JSON.readTree(answer); name = d.path("toomuch").asText(""); most = d.path("most").asLong(0); }
        catch (IOException | RuntimeException e) { /* none named */ }
        return "the repository's guarded files together are more than the " + (most > 0 ? most / (1024 * 1024) + " MB " : "")
                + "one look carries" + (name.isEmpty() ? "" : " (it stopped at " + name + ")");
    }

    /**
     * One entry as read: what it is, its mode, its identity, its bytes (a file), its target (a link), and the time its inode last changed
     * (ctime, which no program sets back: an end that cannot read tells by it, and the inode, whether a name still holds this entry).
     */
    record Entry(String kind, int mode, long ino, long dev, long mtime, long size, byte[] bytes, String target, boolean big, long ctime) {
        boolean same(Entry o) {
            if (o == null || !kind.equals(o.kind)) return false;
            if (kind.equals("file")) return big || o.big ? size == o.size && mtime == o.mtime : Arrays.equals(bytes, o.bytes) && (mode & 0111) == (o.mode & 0111);
            if (kind.equals("link")) return String.valueOf(target).equals(String.valueOf(o.target));
            if (kind.equals("dir")) return true;
            return true;
        }
    }

    /** The places as read: entries by their path in the project, the git folders, and the project's top-level folders' identities. */
    record State(Map<String, Entry> entries, List<String> gitdirs, List<String> dotgits, Map<String, long[]> top, boolean complete) { }

    /**
     * Something put back: when, which project, the path, the change in words, where the job's version is kept, and that version;
     * {@code lastJob} when it was put back at a job's start because the last job here could not check its own end.
     */
    public record PutBack(long at, Path project, String path, String change, String copy, boolean whileCommand, Entry jobs, boolean lastJob) {
        public PutBack(long at, Path project, String path, String change, String copy, boolean whileCommand, Entry jobs) {
            this(at, project, path, change, copy, whileCommand, jobs, false);
        }
    }

    /** Whoever is asked whether to keep a change: the person in a chat. Null means keep it. */
    public interface Asker { String ask(String key, String what, List<String> preview); }

    private static final class Job {
        final Path project;
        volatile State start;
        volatile boolean active;
        volatile Thread poller;
        volatile String signature = "";
        volatile boolean retry;                  // something could not be put back: look again after the next command and at the end
        final List<PutBack> pending = new CopyOnWriteArrayList<>();
        final List<PutBack> all = new CopyOnWriteArrayList<>();
        final List<String> startLines = new CopyOnWriteArrayList<>();
        volatile String unguarded;              // why the guard does not run, or runs only in part, for this job; null when it runs whole
        volatile boolean unguardedSaid;
        volatile int running;
        volatile Asker asker;
        volatile String startFailed;            // why this job's first look could not be made, its helper having run: said at its end
        volatile boolean commandRan;            // a command of this job started
        volatile ObjectNode endNote;            // what the job's end did when its last look could not be made ({@link #endField}); null when it looked
        volatile Gits startGits;                // every .git name at any depth when the job began ({@link #gits}); null names: not known
        volatile Set<String> deep = Set.of();   // of those, the ones a look's own walk does not reach: every look of the job takes them
        final List<String> endLines = new CopyOnWriteArrayList<>();
        Job(Path project) { this.project = project; }
    }

    private static final Map<String, Job> JOBS = new ConcurrentHashMap<>();

    private static String key(Path project) { return SandboxRules.real(project).toString(); }

    // ── the job's start and end ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * Said when a job begins ({@link Sandbox#model}, which a chat also says at every turn): the first time for this project while no
     * job runs for it, the places are read and are "as it was", and compared with what CodeZaiku left here last time. Where this
     * job runs no commands there is nothing to guard.
     */
    public static void began(Path project) {
        if (project == null || !Sandbox.commandsRun(project)) return;
        Job j = JOBS.computeIfAbsent(key(project), k -> new Job(project));
        synchronized (j) {
            if (j.active) return;
            if (j.startFailed == null) { j.endNote = null; j.endLines.clear(); j.commandRan = false; }   // a new job (not a chat's next turn after a failed look)
            // every .git name in the project, at any depth and in every folder (a look's own walk goes four folders deep and leaves out
            // node_modules, build and the like): each is looked at too, at this start and at every look of the job
            Gits g = gits(project);
            Set<String> deep = g.names() == null ? Set.of() : g.names();
            Look look = lookAgain(project, deep);
            if (look.state() == null) {
                // a guard that cannot run says so, where the job's sandbox lines and its document are read ({@link #unguarded})
                j.unguarded = "the repository's own settings, hooks and info were not guarded for this job, so what its commands change there stays: "
                        + look.why();
                // a look its helper ran and could not make (not a guard that cannot run here at all): the job's end says what that leaves
                if (look.ran() && j.startFailed == null) j.startFailed = look.why();
                return;
            }
            String git = GitRemotes.git();
            j.unguarded = git.startsWith(GitRemotes.NOT_RUN) ? "the repository's settings files were guarded only whole: git was not run outside the sandbox "
                    + "to read them setting by setting (" + git.substring(GitRemotes.NOT_RUN.length()) + "), so any change to one is put back, git's "
                    + "ordinary ones too (an upstream branch)" : null;
            State s = look.state();
            j.startGits = g;
            j.deep = deep;
            Unchecked u = unchecked(project);
            if (u != null && u.state() != null) {
                // the last job here could not check its end: what changed since it began is not taken as anyone's; it is put back to what
                // that job began with, said, and its versions kept, as a change found while a job runs is
                j.start = u.state();
                compare(j, s, false, true);
                List<PutBack> back = new ArrayList<>();
                for (PutBack p : j.all) if (p.lastJob()) back.add(p);
                j.startLines.addAll(lastJobLines(u, back, s));
                if (!j.retry) forgetUnchecked(project);   // all of it put back: the settings are as that job began, checked by this reading
            } else {
                j.start = s;
                if (u != null) {
                    // nothing kept to put back to: what stands is taken, as there is nothing else, and that is said with every setting
                    // and hook there that makes git run a program (lastJobLines); nothing is called the person's
                    j.startLines.addAll(lastJobLines(u, List.of(), s));
                    forgetUnchecked(project);
                } else {
                    String since = sinceLastTime(project, s);
                    if (since != null) j.startLines.add(since);
                }
            }
            j.active = true;
            j.signature = signature(project, j.start);
            Thread t = Thread.ofVirtual().name("git-guard").start(() -> poll(j));
            j.poller = t;
        }
    }

    /**
     * The job's end: one last look, the poller stopped, what was left written down for next time. The lines to print: everything put back
     * since {@code sinceMillis} ({@code all}: a job that asked nobody), or only what nobody was asked about yet (a chat); empty when nothing.
     */
    public static List<String> ended(Path project, long sinceMillis, boolean all) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null) return List.of();
        // a look the poller has under way gives way first (its helper is ended, the look is no reading), so the end never waits for it:
        // it waits only for its own last look and put-back below, each held to helperMillis
        Thread poller = j.poller;
        if (poller != null) poller.interrupt();
        // the end's own look and put-back are made whatever interrupted the job (a cancel): each is held to helperMillis, and an
        // interrupted thread would have both cut at once and leave what a command wrote
        boolean interrupted = Thread.interrupted();
        try {
            synchronized (j) {
                // first, while the record still holds what CodeZaiku left before this job: commands of it ran unguarded (its first look,
                // or a chat's first turns' looks, could not be made)
                if (j.startFailed != null) {
                    if (j.commandRan) startNotLooked(j);
                    j.startFailed = null;
                }
                if (j.active) {
                    // every .git name made during the job, at any depth and in any folder: what it leads to is looked at as a repository
                    // made during the job, whether or not anything a look's own walk reaches changed
                    Searched found = searched(j, gits(project));
                    boolean changed = j.retry || !found.made().isEmpty() || !signature(project, j.start).equals(j.signature);
                    String notLooked = changed ? check(j, false, true, found.made()) : null;
                    j.active = false;
                    if (j.poller != null) j.poller.interrupt();
                    if (notLooked != null) putBackUnread(j, notLooked);   // its last look could not be made: never silent, never "yours"
                    if (found.notWhole() != null) notWhole(j, found);     // the search itself could not be whole: said
                    remember(project, j.start);
                }
                List<String> out = new ArrayList<>();
                if (!all) {
                    List<PutBack> left = new ArrayList<>(j.pending);
                    j.pending.clear();
                    if (!left.isEmpty()) out.addAll(linesOf(left));
                } else {
                    j.pending.clear();
                    out.addAll(lines(project, sinceMillis));
                }
                out.addAll(j.endLines);
                j.endLines.clear();
                return out;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * The program is ending while jobs have not ended (a shutdown hook: SIGTERM, an interrupt, the end of its input): for every project
     * a job began in, one last look and what a command changed put back, as {@link #ended} does, asking nobody. Until 0.3.21 that was
     * done only on the job's own thread, which the program does not wait for when it is ended, so a command that wrote into the
     * repository's settings and was then killed left what it wrote. The lines for a person, or none.
     */
    public static List<String> endAll() {
        List<String> out = new ArrayList<>();
        for (Job j : JOBS.values()) {
            if (!j.active && j.startFailed == null) continue;
            try { out.addAll(ended(j.project, 0, false)); } catch (RuntimeException e) { /* the next project */ }
        }
        return out;
    }

    /**
     * Why the git guard does not run for the job in {@code project}, or runs only in part, in a sentence: its helper's Python or the helper
     * could not be run, or git could not; null when it runs whole. For the job's document; {@link #unguardedLine} for its sandbox lines.
     */
    public static String unguarded(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        return j == null ? null : j.unguarded;
    }

    /** The {@code sandbox:} line of {@link #unguarded}, said once a job; empty when the guard runs whole. */
    public static List<String> unguardedLine(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null || j.unguarded == null || j.unguardedSaid) return List.of();
        j.unguardedSaid = true;
        return List.of("sandbox: " + j.unguarded + ".");
    }

    /** The first lines a job prints about its git folders; said once. */
    public static List<String> startLines(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null) return List.of();
        List<String> out = new ArrayList<>(j.startLines);
        j.startLines.clear();
        return out;
    }

    /** The person in a chat, asked whether to keep a change; null takes them away. */
    public static void asker(Path project, Asker a) {
        if (project == null) return;
        Job j = JOBS.computeIfAbsent(key(project), k -> new Job(project));
        j.asker = a;
    }

    /** A command of the job starts and ends: a change found while one runs is said to be the job's. */
    public static void commandStarted(Path project) { Job j = project == null ? null : JOBS.get(key(project)); if (j != null) j.running++; }

    /** A program of the job's own was launched (Sandbox), not one of CodeZaiku's: its end knows the guard had something to guard. */
    static void launched(Path project) { Job j = project == null ? null : JOBS.get(key(project)); if (j != null) j.commandRan = true; }

    /** Whether a process this program started is alive, besides the network keepers: a command, a background task, a language server, a build. */
    static boolean jobProcessesAlive() {
        Set<Long> keepers = NetProxy.keeperPids();
        Set<Long> own = JobGroup.ownPids();   // a job's group's holder and init: this program's own, not a command (what runs in it is)
        return ProcessHandle.current().descendants().anyMatch(p -> p.isAlive() && !keepers.contains(p.pid()) && !own.contains(p.pid()));
    }

    /**
     * After a command of the job, before its result goes back: the places are looked at, a change is put back (its version kept), and
     * in a chat the person is asked whether to keep it. The note for the model; empty when nothing changed.
     */
    public static String afterCommand(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null) return "";
        List<PutBack> found;
        synchronized (j) {
            if (j.running > 0) j.running--;
            if (!j.active) return "";
            if (j.retry || !signature(project, j.start).equals(j.signature)) check(j, true);
            found = new ArrayList<>(j.pending);
            j.pending.clear();
        }
        if (found.isEmpty()) return "";
        Asker a = j.asker;
        boolean kept = false;
        if (a != null) {
            String no;
            try { no = a.ask("git settings", "keep this change to the project's own git settings", question(found)); } catch (RuntimeException e) { no = "no answer"; }
            if (no == null) kept = keep(j, found);
        }
        return note(found, kept);
    }

    // ── looking ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The look while a job runs: a change is acted on once the places have stayed the same for one interval, so a git command still
     * writing (git init copies its template file by file) is not caught half way.
     */
    private static void poll(Job j) {
        String seen = null;
        while (j.active) {
            try { Thread.sleep(pollMillis); } catch (InterruptedException e) { return; }
            try {
                synchronized (j) {
                    if (!j.active) return;
                    String now = signature(j.project, j.start);
                    boolean settled = now.equals(seen);
                    seen = now;
                    if (!now.equals(j.signature) && settled) check(j, j.running > 0 || jobProcessesAlive());
                }
            } catch (RuntimeException e) {
                // the next look
            }
        }
    }

    /**
     * The places' sizes, times, inodes and the names in their folders, read outside without following a link and without reading a
     * file: a change starts a real look. The project's top-level folder's entries count too (a new folder may hold a repository).
     */
    static String signature(Path project, State s) {
        StringBuilder b = new StringBuilder();
        List<String> look = new ArrayList<>(s.entries().keySet());
        for (String g : s.gitdirs()) for (String sub : List.of("", "/hooks", "/info", "/worktrees", "/modules", "/remotes", "/branches", "/objects/info", "/config", "/config.worktree", "/commondir"))
            look.add(g + sub);
        look.add(".git");
        for (String rel : new LinkedHashSet<>(look)) {
            Path p = project.resolve(rel);
            try {
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                b.append(rel).append(' ').append(a.size()).append(' ').append(a.lastModifiedTime().toMillis()).append(' ').append(a.fileKey()).append(a.isSymbolicLink() ? " L" : "")
                        .append(' ').append(ctime(p)).append('\n');
                if (a.isDirectory()) try (var list = Files.list(p)) { list.map(x -> x.getFileName().toString()).sorted().forEach(n -> b.append("  ").append(n).append('\n')); }
            } catch (IOException | RuntimeException e) {
                b.append(rel).append(" -\n");
            }
        }
        try (var list = Files.list(project)) { list.map(x -> x.getFileName().toString()).sorted().forEach(n -> b.append("top ").append(n).append('\n')); } catch (IOException e) { /* - */ }
        return b.toString();
    }

    /** The time a file's inode last changed, which no program can set back (a job's {@code touch -r} sets the time it was written): "" where the system has none. */
    private static String ctime(Path p) {
        try { return String.valueOf(Files.getAttribute(p, "unix:ctime", LinkOption.NOFOLLOW_LINKS)); } catch (IOException | RuntimeException e) { return ""; }
    }

    /**
     * Reads the places, with the helper outside the sandbox: it reaches every folder from the project one at a time with O_NOFOLLOW,
     * so it reads nothing through a link and nothing outside the project, whatever a job swaps while it runs. Null when it could not run.
     */
    static State read(Path project) { return look(project).state(); }

    /**
     * The places as read ({@link #read}), or null and why they could not be, in words; {@code ran}: the helper ran (a look it could not
     * make), not a guard that cannot run here at all (no Python, no helper).
     */
    record Look(State state, String why, boolean ran, boolean passing) {
        Look(State state, String why) { this(state, why, true, false); }
        Look(State state, String why, boolean ran) { this(state, why, ran, false); }
    }

    /** How often a look that met a name swapped under it (the person's own git rewriting a file at that second) is made again, and the pause. */
    static final int AGAIN = 3;
    static volatile long againMillis = 300;

    /**
     * A look, made again up to {@link #AGAIN} times, {@link #againMillis} apart, while it met a name swapped under it: the job's first
     * look and its last. Any other failure counts at once (a helper that ran out of its time would cost minutes); a pipe standing still
     * at a name is no failure at all (it is read as "other").
     */
    static Look lookAgain(Path project) { return lookAgain(project, List.of()); }

    static Look lookAgain(Path project, Collection<String> extra) {
        Look l = look(project, extra);
        for (int i = 0; i < AGAIN && l.state() == null && l.passing(); i++) {
            try { Thread.sleep(againMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return l; }
            l = look(project, extra);
        }
        return l;
    }

    /**
     * Every .git name under the project, at any depth and in every folder (gitguard.py's "gits": names alone, nothing but folders
     * opened, no link followed), the folders it could not list, and whether it listed them all within its bound; null names: the
     * search could not be made, and why.
     */
    record Gits(Set<String> names, List<String> unlisted, boolean complete, String why) { }

    /** What the search at a job's end found against its start: the .git names made during the job; and why it is not whole, or null. */
    record Searched(Set<String> made, List<String> unlisted, String notWhole) { }

    /** The bound on the folders the search lists (gitguard.py's GITS_MOST): 55,000 folders take it 0.2 seconds. */
    static final int GITS_MOST = 200_000;

    /**
     * The .git names at the job's end ({@code now}) that its start did not have. A start whose search did not list every folder cannot
     * tell a new one from an old one past its bound, so nothing is taken as made then; folders the end could not list, that the start
     * could, hide what may have been made in them. Either is said ({@link #notWhole}).
     */
    static Searched searched(Job j, Gits now) {
        Gits start = j.startGits;
        int most = gitsMostForTests > 0 ? gitsMostForTests : GITS_MOST;
        if (start == null || start.names() == null) return new Searched(Set.of(), List.of(), "the search for repositories at any depth could not be made when the job began");
        if (now.names() == null) return new Searched(Set.of(), List.of(), "the search for repositories at any depth could not be made at the job's end (" + now.why() + ")");
        if (!start.complete()) return new Searched(Set.of(), List.of(), "the search for repositories at any depth stopped at its bound of " + most + " folders when the job began");
        Set<String> made = new TreeSet<>();
        for (String n : now.names()) if (!start.names().contains(n)) made.add(n);
        List<String> unlisted = new ArrayList<>();
        for (String u : now.unlisted()) if (!start.unlisted().contains(u)) unlisted.add(u.isEmpty() ? "." : u);
        String why = !now.complete() ? "the search for repositories made during the job stopped at its bound of " + most + " folders"
                : !unlisted.isEmpty() ? "folders the job's commands made unreadable could not be searched for repositories made during the job" : null;
        return new Searched(made, unlisted, why);
    }

    /** A search at the job's end that was not whole: a line in plain words, and the document's field says "part". */
    private static void notWhole(Job j, Searched found) {
        String where = found.unlisted().isEmpty() ? "a folder of the project" : String.join(", ", found.unlisted().subList(0, Math.min(6, found.unlisted().size())));
        j.endLines.add("git settings: " + found.notWhole() + ", so a repository the job made " + (found.unlisted().isEmpty() ? "deep in the project" : "in " + where)
                + " may not have been looked at. git, or a prompt that shows git's state, in such a folder may run a program the job put there.");
        ObjectNode n = j.endNote != null ? j.endNote : JSON.createObjectNode().put("why", found.notWhole()).put("putBack", "part");
        n.put("putBack", "part");
        ArrayNode np = n.has("notPutBack") ? (ArrayNode) n.get("notPutBack") : n.putArray("notPutBack");
        if (found.unlisted().isEmpty()) np.addObject().put("path", ".").put("why", found.notWhole());
        else for (String u : found.unlisted()) np.addObject().put("path", u).put("why", "could not be listed, so a repository made in it was not looked at");
        j.endNote = n;
    }

    /** For tests: the bound on the folders the search lists, in place of the helper's own. */
    static volatile int gitsMostForTests;

    static Gits gits(Path project) {
        try {
            List<String> cmd = new ArrayList<>(List.of(python(), "-I", "-S", helper().toString(), "gits", SandboxRules.real(project).toString()));
            if (gitsMostForTests > 0) cmd.add(String.valueOf(gitsMostForTests));
            ProcessBuilder pb = Programs.builder(project, cmd);
            pb.environment().clear();
            pb.environment().putAll(Programs.environment(project, GitRemotes.quietEnv()));
            pb.redirectError(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(new File(GitRemotes.nullFile())));
            ProgramOutput.Read r = ProgramOutput.within(pb.start(), helperMillis);
            if (r.cutOff() || r.exit() != 0 || r.over()) return new Gits(null, List.of(), false, r.cutOff() ? "it did not end within " + helperMillis / 1000 + " seconds" : "its helper stopped with exit " + r.exit());
            JsonNode d = JSON.readTree(r.out());
            Set<String> names = new TreeSet<>();
            d.path("gits").forEach(x -> names.add(x.asText()));
            List<String> unlisted = new ArrayList<>();
            d.path("unlisted").forEach(x -> unlisted.add(x.asText()));
            return new Gits(names, unlisted, d.path("complete").asBoolean(false), null);
        } catch (IOException | RuntimeException e) {
            return new Gits(null, List.of(), false, "its helper could not be run (" + e.getMessage() + ")");
        }
    }

    /** The helper's exit when the guarded files together are more than one answer carries (its CARRY_MOST): no reading. */
    static final int TOO_MUCH = 4;

    static Look look(Path project) { return look(project, List.of()); }

    /** A look; {@code extra}: .git names found by {@link #gits} deeper than a look's own walk, or in a folder it leaves out, looked at too. */
    static Look look(Path project, Collection<String> extra) {
        Path helper;
        try { helper = helper(); }
        catch (IOException e) { return new Look(null, "its helper could not be written in " + Config.home().resolve("sandbox") + " (" + e.getMessage() + ")", false); }
        try {
            // the python where no job writes, run isolated (-I: no PYTHON* variable, no folder of the script's or the working folder's on
            // its path; -S: no site, so no sitecustomize); the helper is CodeZaiku's own file in ~/.codezaiku/sandbox (Programs)
            List<String> cmd = new ArrayList<>(List.of(pythonForLookTests != null ? pythonForLookTests : python(), "-I", "-S", helper.toString(),
                    "read", SandboxRules.real(project).toString()));
            cmd.addAll(new TreeSet<>(extra));
            ProcessBuilder pb = Programs.builder(project, cmd);
            pb.environment().clear();
            pb.environment().putAll(Programs.environment(project, GitRemotes.quietEnv()));
            pb.redirectError(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(new File(GitRemotes.nullFile())));
            Process p = pb.start();
            // the helper's limit runs from its start, its answer read on a thread: one that never ends (a pipe at a name it opens, in
            // 0.3.21's helper) is ended at the limit, and the look is no reading (ProgramOutput)
            ProgramOutput.Read r = ProgramOutput.within(p, helperMillis);
            if (r.cutOff()) return new Look(null, Thread.currentThread().isInterrupted() ? "it was interrupted"
                    : r.exit() >= 0 ? "its helper ended, and its answer was still held open" : "its helper did not answer within " + helperMillis / 1000 + " seconds");
            if (r.exit() == CHANGED) return new Look(null, changedWhy(r.out()), true, true);
            if (r.exit() == TOO_MUCH) return new Look(null, tooMuchWhy(r.out()));
            if (r.exit() != 0) return new Look(null, "its helper stopped with exit " + r.exit());
            if (r.over()) return new Look(null, "its helper's answer was longer than " + ProgramOutput.MOST / (1024 * 1024) + " MB");
            byte[] out = r.out();
            try { return new Look(parse(JSON.readTree(out)), null); }
            catch (IOException | RuntimeException e) { return new Look(null, "its helper's answer could not be read"); }
        } catch (Programs.NotFound e) {
            return new Look(null, "its helper's " + e.getMessage(), false);
        } catch (IOException e) {
            return new Look(null, "its helper could not be started (" + e.getMessage() + ")", false);
        }
    }

    static State parse(JsonNode d) {
        Map<String, Entry> entries = new TreeMap<>();
        d.path("entries").fields().forEachRemaining(e -> {
            JsonNode n = e.getValue();
            if (n == null || n.isNull()) return;
            entries.put(e.getKey(), new Entry(n.path("kind").asText("missing"), n.path("mode").asInt(0), n.path("ino").asLong(0), n.path("dev").asLong(0),
                    n.path("mtime").asLong(0), n.path("size").asLong(0), n.has("b64") ? Base64.getDecoder().decode(n.path("b64").asText()) : null,
                    n.has("target") ? n.path("target").asText() : null,
                    n.path("big").asBoolean(false) || n.path("unread").asBoolean(false) || n.path("described").asBoolean(false),
                    n.path("ctime").asLong(0)));
        });
        List<String> gitdirs = new ArrayList<>(), dotgits = new ArrayList<>();
        d.path("gitdirs").forEach(x -> gitdirs.add(x.asText()));
        d.path("dotgits").forEach(x -> dotgits.add(x.asText()));
        Map<String, long[]> top = new LinkedHashMap<>();
        d.path("top").fields().forEachRemaining(e -> top.put(e.getKey(), new long[]{e.getValue().path(0).asLong(), e.getValue().path(1).asLong()}));
        return new State(entries, gitdirs, dotgits, top, d.path("complete").asBoolean(true));
    }

    // ── comparing and putting back ──────────────────────────────────────────────────────────────────────────────────

    /**
     * One look: what differs from the start, put back, kept, recorded. Must hold the job's lock. Null when the look was made; why it
     * could not be otherwise (then the flag to look again stays as it was).
     */
    private static String check(Job j, boolean whileCommand) { return check(j, whileCommand, false, List.of()); }

    /**
     * {@code again}: made again while it met a name swapped under it ({@link #lookAgain}): the job's last look. Every look takes the .git
     * names the job's start found deeper than a look's walk ({@link Job#deep}), and {@code more}: those the job's end found made during it.
     */
    private static String check(Job j, boolean whileCommand, boolean again, Collection<String> more) {
        Set<String> extra = new TreeSet<>(j.deep);
        extra.addAll(more);
        Look look = again ? lookAgain(j.project, extra) : look(j.project, extra);
        if (look.state() == null) return look.why();
        compare(j, look.state(), whileCommand, false);
        return null;
    }

    /**
     * What differs in {@code now} from the job's start, put back, kept, recorded; {@code lastJob}: at a job's start, against what the
     * last job here began with, that job's end having been unable to check ({@link #began}). Must hold the job's lock.
     */
    private static void compare(Job j, State now, boolean whileCommand, boolean lastJob) { compare(j, now, whileCommand, lastJob, null); }

    /** {@code again}: a second compare after git's lock on the settings was let go: words added to each change it puts back; null: the first. */
    private static void compare(Job j, State now, boolean whileCommand, boolean lastJob, String again) {
        j.retry = false;
        Path project = j.project;
        State start = j.start;
        Map<String, Entry> template = null;
        List<Map<String, Object>> removes = new ArrayList<>(), dirs = new ArrayList<>(), writes = new ArrayList<>();
        List<String[]> changes = new ArrayList<>();                     // path, words
        Map<String, Entry> jobs = new LinkedHashMap<>();                // the job's version of each path put back (null entry: it had none)
        Map<String, Entry> newStart = new TreeMap<>(start.entries());
        List<String> gitdirs = new ArrayList<>(start.gitdirs());
        for (String g : now.gitdirs()) if (!gitdirs.contains(g)) gitdirs.add(g);
        TreeMap<String, Entry> both = new TreeMap<>();
        both.putAll(start.entries());
        both.putAll(now.entries());
        Set<String> paths = new LinkedHashSet<>(both.keySet());
        paths.addAll(start.entries().keySet());
        for (String path : paths) {
            Entry was = start.entries().get(path), is = now.entries().get(path);
            String g = gitdirOf(path, gitdirs, now.dotgits());
            boolean fresh = g != null && !start.gitdirs().contains(g) && !start.entries().containsKey(path);
            if (fresh && was == null) {
                if (template == null) template = template();
                String inside = g.equals(path) ? "" : path.substring(g.length());
                was = template.get(".git" + inside);
                if (inside.isEmpty()) was = is != null && is.kind().equals("dir") ? is : null;       // the new folder itself is the job's to make
            }
            if (was == null && is == null) continue;
            if (path.equals(".git") && was != null && is != null && was.kind().equals("dir") && (!is.kind().equals("dir") || is.ino() != was.ino())) {
                Map<String, Object> op = new LinkedHashMap<>();
                op.put("op", "swapback"); op.put("path", ".git"); op.put("ino", was.ino()); op.put("dev", was.dev());
                writes.add(0, op);
                changes.add(new String[]{".git", "the project's .git is not the folder it was when the job began"});
                jobs.put(".git", is);
                continue;
            }
            if (was != null && was.same(is)) { if (fresh) newStart.put(path, is); continue; }        // a new repository's part as git init writes it
            // ordinary work, found by trial; a folder by itself runs nothing (what is put in it is looked at on its own)
            if (path.endsWith("/info/refs")) { newStart.put(path, is); continue; }
            if (was == null && is != null && is.kind().equals("dir")) { newStart.put(path, is); continue; }
            // a new .git file in a folder of the project (a linked worktree's, a submodule's): the folder it names is a git folder looked at on its own
            if (was == null && is != null && is.kind().equals("file") && (path.equals(".git") || path.endsWith("/.git")) && now.dotgits().contains(path)) { newStart.put(path, is); continue; }
            // a hook's sample git never runs, made, changed or taken away (git init writes them; it is told by its size and times only)
            if (path.contains("/hooks/") && path.endsWith(".sample") && (is == null || is.kind().equals("file")) && (was == null || was.kind().equals("file"))) {
                if (is == null) newStart.remove(path); else newStart.put(path, is);
                continue;
            }
            if (isWorktreeAdmin(path, g) && was == null && is != null && worktreeAdminOk(path, is)) { newStart.put(path, is); continue; }
            if ((path.endsWith("/config") || path.equals("config")) && is != null && is.kind().equals("file") && (was == null || was.kind().equals("file")) && isSettings(path, gitdirs)) {
                Settings c = settings(path, was == null ? null : was.bytes(), is.bytes(), fresh, start);
                if (c.notAllowed().isEmpty()) { newStart.put(path, is); continue; }
                writes.add(op("write", path, c.desired(), was == null ? 0644 : was.mode()));
                for (String w : c.notAllowed()) changes.add(new String[]{path, w});
                jobs.put(path, is);
                newStart.put(path, new Entry("file", was == null ? 0644 : was.mode(), 0, 0, 0, c.desired().length, c.desired(), null, false, 0));
                continue;
            }
            jobs.put(path, is);
            if (was == null) {
                if (!isUnderNew(path, jobs.keySet(), now)) removes.add(op("remove", path, null, 0));
                changes.add(new String[]{path, describeAdded(path, is)});
                newStart.remove(path);
            } else if (was.kind().equals("dir")) {
                if (is == null || !is.kind().equals("dir")) { dirs.add(op("mkdir", path, null, was.mode())); changes.add(new String[]{path, is == null ? "removed" : "replaced by a " + is.kind()}); }
            } else if (was.kind().equals("file") && !was.big()) {
                writes.add(op("write", path, was.bytes(), was.mode()));
                changes.add(new String[]{path, is == null ? "removed" : describeChanged(path, is)});
            } else if (was.kind().equals("link")) {
                Map<String, Object> o = op("link", path, null, 0);
                o.put("target", was.target());
                writes.add(o);
                changes.add(new String[]{path, is == null ? "removed" : "changed"});
            } else {
                changes.add(new String[]{path, "changed, and too large to put back"});
            }
        }
        if (changes.isEmpty()) {
            j.start = new State(newStart, gitdirs, now.dotgits(), start.top(), now.complete());
            j.signature = signature(project, j.start);
            return;
        }
        removes.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("path")).length()).reversed());
        dirs.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("path")).length()));
        List<Map<String, Object>> ops = new ArrayList<>();
        for (Map<String, Object> w : writes) if ("swapback".equals(w.get("op"))) ops.add(w);
        ops.addAll(removes);
        ops.addAll(dirs);
        for (Map<String, Object> w : writes) if (!"swapback".equals(w.get("op"))) ops.add(w);
        Map<String, String> failed = new LinkedHashMap<>(), notes = new LinkedHashMap<>();
        Applied applied = run(project, ops);
        if (applied.results() == null) for (Map<String, Object> o : ops) failed.put(String.valueOf(o.get("path")), applied.why());
        else for (JsonNode x : applied.results()) {
            if (!x.path("ok").asBoolean()) failed.put(x.path("path").asText(), x.path("error").asText("?"));
            if (x.hasNonNull("note")) notes.put(x.path("path").asText(), x.path("note").asText());
        }
        // git's lock stood and was not obeyed: the git that held it may yet rename its version, built on the job's settings, into place.
        // It is waited for (a short bound), then the settings are looked at once more and what came back is put back again; a lock that
        // still stands is said, with what it means
        String lockAfter = null;
        boolean relook = false;
        if (again == null && !notes.isEmpty()) {
            long gone = locksGone(project, notes.keySet());
            if (gone >= 0) { lockAfter = "once it was let go, " + seconds(gone) + " later, the settings were looked at again"; relook = true; }
            else lockAfter = "it still stood " + whole(lockAfterMillis) + " later, so the job's settings may come back when the git holding it lets it go: look at "
                    + String.join(", ", notes.keySet()) + " before you run git here; a config.lock that no git of yours is using can be deleted";
        }
        String copyDir = keepCopies(project, jobs);
        long at = System.currentTimeMillis();
        for (String[] c : changes) {
            String path = c[0];
            String words = failed.containsKey(path) ? c[1] + " (could not be put back: " + failed.get(path) + ")"
                    : notes.containsKey(path) ? c[1] + " (put back; " + notes.get(path) + (lockAfter == null ? "" : "; " + lockAfter) + ")"
                    : again != null ? c[1] + again : c[1];
            PutBack pb = new PutBack(at, project, path, words, copyDir == null ? null : copyDir + "/" + path, whileCommand, jobs.get(path), lastJob);
            if (!lastJob) j.pending.add(pb);   // the last job's: said in the first lines (began), not to the model as this job's
            j.all.add(pb);
        }
        for (String path : failed.keySet()) if (!newStart.containsKey(path) && start.entries().containsKey(path)) newStart.put(path, start.entries().get(path));
        j.start = new State(newStart, gitdirs, now.dotgits(), start.top(), now.complete());
        j.signature = signature(project, j.start);
        // what could not be put back is still there, and its signature does not change by itself: the next command's look and the end's
        // read the places again rather than take that signature for "nothing new" (the poller does not, or it would try every 2 s)
        j.retry = !failed.isEmpty();
        if (relook) {
            Look l = look(project, j.deep);
            if (l.state() != null) compare(j, l.state(), whileCommand, lastJob, " (back again when git's lock was let go, and put back again)");
        }
    }

    private static Map<String, Object> op(String kind, String path, byte[] bytes, int mode) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("op", kind);
        o.put("path", path);
        if (bytes != null) o.put("b64", Base64.getEncoder().encodeToString(bytes));
        if (mode != 0) o.put("mode", mode);
        return o;
    }

    /** Whether a new path lies under another new path that is removed whole (its own remove would be done twice). */
    private static boolean isUnderNew(String path, Set<String> taken, State now) {
        for (String t : taken) if (!t.equals(path) && path.startsWith(t + "/")) { Entry e = now.entries().get(t); if (e != null && e.kind().equals("dir")) return true; }
        return false;
    }

    /** The git folder a path belongs to: the longest one that holds it, or the path itself when it is one. */
    static String gitdirOf(String path, List<String> gitdirs, List<String> dotgits) {
        String best = null;
        for (String g : gitdirs) if ((path.equals(g) || path.startsWith(g + "/")) && (best == null || g.length() > best.length())) best = g;
        return best;
    }

    private static boolean isSettings(String path, List<String> gitdirs) {
        for (String g : gitdirs) if (path.equals(g + "/config")) return true;
        return false;
    }

    private static boolean isWorktreeAdmin(String path, String g) {
        return path.matches("(.*/)?worktrees/[^/]+") || path.matches("(.*/)?worktrees/[^/]+/(gitdir|commondir)");
    }

    /** A linked worktree's folder that {@code git worktree add} made: its commondir is "../..", its gitdir anything (a pointer back). */
    private static boolean worktreeAdminOk(String path, Entry is) {
        if (path.endsWith("/commondir")) return is.kind().equals("file") && is.bytes() != null && new String(is.bytes(), StandardCharsets.UTF_8).strip().equals("../..");
        if (path.endsWith("/gitdir")) return is.kind().equals("file");
        return is.kind().equals("dir");
    }

    // ── settings files, key by key ──────────────────────────────────────────────────────────────────────────────────

    /** A settings file put back: the bytes to write, and every change that is not git's own ordinary work, in words. */
    record Settings(byte[] desired, List<String> notAllowed) { }

    /** The keys {@code git init} writes, which a repository the job makes may hold with any value. */
    static final Set<String> INIT_KEYS = Set.of("core.repositoryformatversion", "core.filemode", "core.bare", "core.logallrefupdates", "core.symlinks",
            "core.ignorecase", "core.precomposeunicode", "extensions.objectformat", "extensions.refstorage");

    static Settings settings(String path, byte[] was, byte[] is, boolean fresh, State start) {
        byte[] base = was != null ? was : templateConfig();
        String git = GitRemotes.git();
        if (git.startsWith(GitRemotes.NOT_RUN))   // no git to read it setting by setting: the whole file put back, and said so (began)
            return new Settings(base, List.of("changed, and put back whole: git was not run outside the sandbox to read it setting by setting"));
        Map<String, List<String>> before = list(base), after = list(is);
        if (after == null) return new Settings(base, List.of("the settings file was made unreadable"));
        if (before == null) before = new LinkedHashMap<>();
        Set<String> remotes = new LinkedHashSet<>(List.of("."));
        for (String k : before.keySet()) if (k.startsWith("remote.") && k.endsWith(".url")) remotes.add(k.substring(7, k.length() - 4));
        List<String> notAllowed = new ArrayList<>();
        List<String[]> keep = new ArrayList<>();                         // key, value (null: unset)
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String k : keys) {
            List<String> b = before.getOrDefault(k, List.of()), a = after.getOrDefault(k, List.of());
            if (b.equals(a)) continue;
            if (ordinary(k, a, remotes) || (fresh && INIT_KEYS.contains(k) && a.size() <= 1)) { keep.add(new String[]{k, a.isEmpty() ? null : a.get(a.size() - 1)}); continue; }
            String shown = a.isEmpty() ? k + " (removed)" : k + " = " + GitRemotes.clean(a.get(a.size() - 1), 200) + (b.isEmpty() ? " (added)" : " (changed)");
            String what = explain(k, a.isEmpty() ? null : a.get(a.size() - 1));
            notAllowed.add(what == null ? shown : shown + ": " + what);
        }
        if (notAllowed.isEmpty()) return new Settings(is, notAllowed);
        byte[] desired = base;
        if (!keep.isEmpty()) {
            try {
                Path tmp = Files.createTempFile(GitRemotes.neutralDir().getParent(), "settings-", ".tmp");
                try {
                    Files.write(tmp, base);
                    for (String[] kv : keep) {
                        List<String> cmd = kv[1] == null ? List.of(GitRemotes.git(), "config", "--file", tmp.toString(), "--unset-all", kv[0])
                                : List.of(GitRemotes.git(), "config", "--file", tmp.toString(), "--replace-all", kv[0], kv[1]);
                        GitRemotes.run(cmd, GitRemotes.neutralDir(), GitRemotes.quietEnv(), 10);
                    }
                    desired = Files.readAllBytes(tmp);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException e) {
                desired = base;
            }
        }
        return new Settings(desired, notAllowed);
    }

    /** What git writes in ordinary work: an upstream ({@code branch.<b>.remote} a remote the repository had or ".", {@code .merge} a branch, {@code .rebase} a mode). */
    static boolean ordinary(String key, List<String> values, Set<String> remotes) {
        if (!key.startsWith("branch.") || values.size() > 1) return false;
        String v = values.isEmpty() ? null : values.get(0);
        if (key.endsWith(".remote")) return v == null || remotes.contains(v);
        if (key.endsWith(".merge")) return v == null || v.matches("refs/heads/[^\\s]+");
        if (key.endsWith(".rebase")) return v == null || List.of("true", "false", "merges", "interactive", "i", "m").contains(v.toLowerCase(Locale.ROOT));
        return false;
    }

    /** A settings file's keys and values, as data ({@code git config --file … --list -z}, no includes); null when git cannot read it. */
    static Map<String, List<String>> list(byte[] content) {
        if (content == null) return new LinkedHashMap<>();
        try {
            Path tmp = Files.createTempFile(GitRemotes.neutralDir().getParent(), "settings-", ".tmp");
            try {
                Files.write(tmp, content);
                GitRemotes.Ran r = GitRemotes.run(List.of(GitRemotes.git(), "config", "--file", tmp.toString(), "--no-includes", "--list", "-z"), GitRemotes.neutralDir(), GitRemotes.quietEnv(), 10);
                if (r.exit() != 0) return null;
                Map<String, List<String>> out = new LinkedHashMap<>();
                for (String e : r.out().split("\0")) {
                    if (e.isEmpty()) continue;
                    int nl = e.indexOf('\n');
                    String k = (nl < 0 ? e : e.substring(0, nl)).toLowerCase(Locale.ROOT), v = nl < 0 ? "" : e.substring(nl + 1);
                    out.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
                }
                return out;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            return null;
        }
    }

    // ── what git does with a change, in words ───────────────────────────────────────────────────────────────────────

    /** The values git reads as a boolean ("true" for a key written with no value). */
    private static final Set<String> BOOLEAN = Set.of("true", "false", "yes", "no", "on", "off", "1", "0", "");

    private static boolean isTrue(String v) { return Set.of("true", "yes", "on", "1", "").contains(v.strip().toLowerCase(Locale.ROOT)); }

    /**
     * What git on this machine does with a setting that runs a program or names a place, as git's own manual says (git-config(1),
     * gitattributes(5), gitcredentials(7); read against git 2.53's): null for a setting that does neither, and for a value that runs
     * nothing (a boolean that only switches a thing on or off, an empty list of credential helpers). Only what runs a program says
     * "will run".
     */
    static String explain(String key, String value) {
        if (value == null) return null;
        String k = key.toLowerCase(Locale.ROOT), v = GitRemotes.clean(value, 120);
        boolean bool = BOOLEAN.contains(value.strip().toLowerCase(Locale.ROOT));
        // true starts git's own file-monitor daemon, false none; any other value is the hook command git runs
        if (k.equals("core.fsmonitor")) return bool ? (isTrue(value) ? "git will start its own file-monitor daemon for this folder" : null)
                : "git will run " + v + " whenever you run git status, git diff, git commit and most other git commands here";
        if (k.equals("core.hookspath")) return "git will run the hooks in " + v + " in place of this repository's own, when you commit, merge, push or check out here";
        if (k.equals("core.sshcommand")) return "git will run " + v + " in place of ssh when you push to or fetch from an ssh address";
        if (k.equals("core.pager")) return "git will run " + v + " to show what it prints (git log, git diff)";
        if (k.startsWith("pager.")) return bool ? null : "git " + k.substring(6) + " will run " + v + " to show what it prints";   // a boolean turns paging on or off
        if (k.equals("core.editor")) return "git will run " + v + " when it opens an editor (a commit without -m, a rebase)";
        if (k.equals("sequence.editor")) return "git rebase -i will run " + v + " to edit its list of steps";
        if (k.equals("core.askpass")) return "git will run " + v + " when it needs a password";
        // of the credential settings only a helper runs a program (a username, useHttpPath and the like do not); an empty one empties the list
        if (k.equals("credential.helper") || k.startsWith("credential.") && k.endsWith(".helper"))
            return value.isBlank() ? null : "git will run the credential helper " + v + " when it needs a password, and give it your credentials";
        if (k.equals("core.gitproxy")) return "git will run " + v + " to reach git:// addresses";
        if (k.equals("core.alternaterefscommand")) return "git will run " + v + " when it fetches or pushes in a repository that borrows another's objects";
        if (k.startsWith("alias.")) return v.startsWith("!") ? "git " + k.substring(6) + " will run the shell command " + v.substring(1) : null;
        if (k.startsWith("filter.") && (k.endsWith(".clean") || k.endsWith(".smudge") || k.endsWith(".process")))   // .required is a boolean
            return "git will run " + v + " on the files the attributes give this filter, when you add, check out or diff them";
        if (k.equals("diff.external") || k.startsWith("diff.") && (k.endsWith(".command") || k.endsWith(".textconv")) || k.startsWith("merge.") && k.endsWith(".driver")
                || k.equals("interactive.difffilter"))
            return "git will run " + v + " when it compares or merges files here";
        if ((k.startsWith("difftool.") || k.startsWith("mergetool.")) && (k.endsWith(".cmd") || k.endsWith(".path")))
            return "git " + k.substring(0, k.indexOf('.')) + " will run " + v;
        if (k.equals("gpg.program") || k.startsWith("gpg.") && k.endsWith(".program") || k.equals("gpg.ssh.defaultkeycommand"))   // gpg.format names a kind
            return "git will run " + v + " when it signs or checks a signature";
        if (k.startsWith("hook.")) return k.endsWith(".command") ? "git will run " + v + " on the hook events its settings name" : "a hook event for a program in the settings";
        if (k.equals("gc.recentobjectshook")) return "git will run " + v + " when it tidies the repository (git gc)";
        if (k.startsWith("trailer.") && (k.endsWith(".cmd") || k.endsWith(".command"))) return "git will run " + v + " when it adds trailers to a commit message";
        if (k.equals("imap.tunnel")) return "git imap-send will run " + v;
        if ((k.startsWith("man.") || k.startsWith("browser.")) && (k.endsWith(".cmd") || k.endsWith(".path"))) return "git help will run " + v;
        if (k.startsWith("guitool.") && k.endsWith(".cmd")) return "git gui will run " + v + " from its Tools menu";
        if (k.equals("instaweb.httpd")) return "git instaweb will run " + v;
        if (k.equals("sendemail.sendmailcmd") || k.equals("sendemail.smtpserver") && value.strip().startsWith("/")) return "git send-email will run " + v + " to send mail";
        if (k.equals("include.path") || k.startsWith("includeif.")) return "git will also read the settings in " + v + ", which can name programs";
        if (k.startsWith("url.") && (k.endsWith(".insteadof") || k.endsWith(".pushinsteadof")))
            return "git will send what you fetch or push to addresses beginning " + v + " to " + k.substring(4, k.lastIndexOf('.')) + " instead";
        if (k.startsWith("remote.") && (k.endsWith(".url") || k.endsWith(".pushurl"))) return "git push and fetch for this remote will go to " + v;
        if (k.startsWith("remote.") && (k.endsWith(".uploadpack") || k.endsWith(".receivepack")))
            return "git will run " + v + " as this remote's side of a fetch or push (on this machine, for a remote that is a folder here)";
        if (k.startsWith("remote.") && k.endsWith(".proxy")) return "git will reach this remote through " + v;
        if (k.startsWith("remote.") && k.endsWith(".vcs")) return "git will run git-remote-" + v + " to reach this remote";
        if (k.startsWith("submodule.") && k.endsWith(".update") && v.startsWith("!")) return "git submodule update will run the shell command " + v.substring(1);
        if (k.startsWith("submodule.") && k.endsWith(".url")) return "git submodule will fetch from " + v;
        if (k.equals("core.attributesfile")) return "git will read attributes, which can switch on filter programs, from " + v;
        if (k.equals("core.excludesfile")) return "git will leave out of git status what " + v + " lists";
        if (k.equals("core.worktree")) return "git will take " + v + " as this repository's working folder";
        if (k.equals("protocol.allow") || k.equals("protocol.ext.allow")) return "git will allow the ways of reaching a remote this names, ext:: among them, which runs a command";
        if (k.startsWith("protocol.")) return "git will allow this way of reaching a remote";
        return null;   // uploadpack.packObjectsHook among them: git ignores it in a repository's own settings
    }

    static String describeAdded(String path, Entry is) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (path.contains("/hooks/") && is != null && is.kind().equals("file")) return "a new hook: " + hookWhen(name);
        if (path.endsWith("/info/attributes")) return "attributes for this repository, which can make git run a filter or driver program";
        if (path.endsWith("/info/exclude")) return "files git status here leaves out";
        if (path.endsWith("/objects/info/alternates") || path.endsWith("/http-alternates")) return "git here will borrow objects from another place";
        if (path.contains("/remotes/") || path.contains("/branches/")) return "a remote's address for git fetch and push";
        if (path.endsWith("/commondir")) return "where git here finds this repository's settings and history";
        if (path.endsWith("/config.worktree")) return "settings for a working folder, which can name programs";
        if (path.endsWith("/hooks") && is != null && is.kind().equals("link")) return "the hooks folder is now a link to " + GitRemotes.clean(is.target(), 120);
        if (path.endsWith(".git") || path.equals(".git")) return "a repository in a folder of the project, whose settings git here would obey";
        return "added";
    }

    static String describeChanged(String path, Entry is) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (path.contains("/hooks/")) return "a hook changed: " + hookWhen(name);
        return describeAdded(path, is).replace("a new hook", "a hook").replace("added", "changed");
    }

    static String hookWhen(String name) {
        return switch (name) {
            case "pre-commit", "prepare-commit-msg", "commit-msg", "post-commit" -> "git will run it whenever you commit here";
            case "pre-push" -> "git will run it whenever you push from here";
            case "post-checkout" -> "git will run it whenever you check out or switch branches here";
            case "post-merge" -> "git will run it after every merge or pull here";
            case "pre-rebase", "post-rewrite" -> "git will run it when you rebase or amend here";
            case "reference-transaction" -> "git will run it whenever a branch or tag changes here";
            case "fsmonitor-watchman" -> "git will run it when the settings switch on a file monitor";
            case "pre-auto-gc" -> "git will run it when git tidies the repository";
            default -> name.endsWith(".sample") ? "a sample git does not run" : "git will run it when it reaches that step here";
        };
    }

    // ── putting back, keeping, asking ───────────────────────────────────────────────────────────────────────────────

    /** For tests: a program in place of the Python that puts back (one that answers nothing), null for the usual one. */
    static volatile String pythonForApplyTests;

    /** For tests: the program the look runs in place of the python found (a stand-in helper that never ends, say); null forgets it. */
    static volatile String pythonForLookTests;

    /** For a test of a whole run in another package: {@link #pythonForLookTests}. */
    public static void lookForTests(String program) { pythonForLookTests = program; }

    /**
     * Runs the operations through the helper in the sandbox; the paths that failed, with why. The helper is given the project's real
     * path, as the reading outside is: the sandbox's rules hold real paths. An answer that is not one result per operation (the helper
     * could not run, or stopped) fails every operation, with the helper's own last line: put back is said only of what was.
     */
    static Map<String, String> apply(Path project, List<Map<String, Object>> ops) {
        Map<String, String> failed = new LinkedHashMap<>();
        if (ops.isEmpty()) return failed;
        Applied a = run(project, ops);
        if (a.results() == null) {
            for (Map<String, Object> o : ops) failed.put(String.valueOf(o.get("path")), a.why());
            return failed;
        }
        for (JsonNode x : a.results()) if (!x.path("ok").asBoolean()) failed.put(x.path("path").asText(), x.path("error").asText("?"));
        return failed;
    }

    /** The helper's answer to a list of operations, one result for each; or null and why there is none. */
    record Applied(JsonNode results, String why) { }

    static Applied run(Path project, List<Map<String, Object>> ops) {
        try {
            Path helper = helper();
            ProcessBuilder pb = Sandbox.in(project).fixed().read(helper).named("git settings guard (CodeZaiku)")
                    .command(pythonForApplyTests != null ? pythonForApplyTests : python(), "-I", "-S", helper.toString(), "apply", SandboxRules.real(project).toString());
            Process p = pb.start();
            byte[] in = JSON.writeValueAsBytes(ops);
            Thread.ofVirtual().start(() -> { try (var o = p.getOutputStream()) { o.write(in); } catch (IOException e) { /* ended */ } });
            ProgramOutput.Read got = ProgramOutput.within(p, helperMillis);   // the limit from its start, both streams read on threads (ProgramOutput)
            String err = got.err();
            byte[] out = got.out();
            JsonNode r = got.cutOff() || got.over() || out.length == 0 ? null : JSON.readTree(out);
            if (r == null || !r.isArray() || r.size() != ops.size()) {
                String last = "";
                for (String line : err.split("\n")) if (!line.isBlank() && !line.contains("xcodebuild") && !line.contains("xcrun")) last = line.strip();
                if (last.isEmpty() && got.cutOff()) last = Thread.currentThread().isInterrupted() ? "it was interrupted" : "not within " + helperMillis / 1000 + " seconds";
                return new Applied(null, "the helper did not answer" + (last.isEmpty() ? "" : " (" + (last.length() > 200 ? last.substring(0, 200) + "…" : last) + ")"));
            }
            return new Applied(r, null);
        } catch (IOException e) {
            return new Applied(null, e.getMessage() == null ? "the helper did not run" : e.getMessage());
        }
    }

    /** The job's versions of what was put back, kept whole under CodeZaiku's folder, never executable. The folder, or null. */
    private static String keepCopies(Path project, Map<String, Entry> jobs) { return keepCopies(project, jobs, ""); }

    /**
     * {@code versions} kept whole in a folder of their own under CodeZaiku's, its name the time and {@code label}: each file written beside
     * its name and moved into place, so a program ended while it writes leaves it whole or absent, never short. (An interrupt does not cut
     * {@code Files.write}, whose stream, unlike a file channel, is not interruptible: measured on Java 21 and 25.) The folder, or null.
     */
    static String keepCopies(Path project, Map<String, Entry> versions, String label) {
        try {
            Path real = SandboxRules.real(project);
            String name = real.getFileName() == null ? "root" : real.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
            Path dir = Config.home().resolve("git-put-back").resolve(name + "-" + hash(real.toString()))
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + label);
            for (Map.Entry<String, Entry> e : versions.entrySet()) {
                Entry v = e.getValue();
                Path to = dir.resolve(e.getKey()).normalize();
                if (!to.startsWith(dir)) continue;
                Files.createDirectories(to.getParent());
                if (v == null) whole(to.resolveSibling(to.getFileName() + ".removed-by-the-job"), new byte[0]);
                else if (v.kind().equals("file") && v.bytes() != null) whole(to, v.bytes());
                else if (v.kind().equals("link")) whole(to.resolveSibling(to.getFileName() + ".link-to"), String.valueOf(v.target()).getBytes(StandardCharsets.UTF_8));
                else if (v.kind().equals("dir")) Files.createDirectories(to);
            }
            return dir.toString();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** {@code bytes} at {@code to}, written beside it and moved into place: whole or not there. */
    private static void whole(Path to, byte[] bytes) throws IOException {
        Path part = to.resolveSibling(to.getFileName() + ".part");
        try {
            Files.write(part, bytes);
            Files.move(part, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** A yes: the job's version of each change put back in place, and taken as the start. True when every one was. */
    private static boolean keep(Job j, List<PutBack> found) {
        synchronized (j) {
            List<Map<String, Object>> ops = new ArrayList<>();
            Map<String, Entry> start = new TreeMap<>(j.start.entries());
            Set<String> done = new LinkedHashSet<>();
            for (PutBack pb : found) {
                if (!done.add(pb.path())) continue;
                Entry v = pb.jobs();
                if (pb.path().equals(".git")) continue;                          // a swapped .git is not taken back on a yes
                if (v == null) { ops.add(op("remove", pb.path(), null, 0)); start.remove(pb.path()); }
                else if (v.kind().equals("file") && v.bytes() != null) { ops.add(op("write", pb.path(), v.bytes(), v.mode())); start.put(pb.path(), v); }
                else if (v.kind().equals("dir")) { ops.add(op("mkdir", pb.path(), null, v.mode())); start.put(pb.path(), v); }
                else if (v.kind().equals("link")) { Map<String, Object> o = op("link", pb.path(), null, 0); o.put("target", v.target()); ops.add(o); start.put(pb.path(), v); }
            }
            Map<String, String> failed = apply(j.project, ops);
            j.start = new State(start, j.start.gitdirs(), j.start.dotgits(), j.start.top(), j.start.complete());
            j.signature = signature(j.project, j.start);
            for (PutBack pb : found) if (pb.path().endsWith("/config") && (pb.change().startsWith("remote.") || pb.change().startsWith("url."))) GitRemotes.reread(j.project);
            return failed.isEmpty();
        }
    }

    /** The question in a chat: what was put back, what git would do with it, and what a yes does. */
    static List<String> question(List<PutBack> found) {
        List<String> q = new ArrayList<>();
        boolean during = found.stream().anyMatch(PutBack::whileCommand), between = found.stream().anyMatch(p -> !p.whileCommand());
        q.add("This project's own git settings were changed" + (during && !between ? " by a command of this chat" : between && !during
                ? " while no command of this chat was running (perhaps by you)" : ", during and between this chat's commands") + ". git on this machine obeys them "
                + "whenever you run it here, outside the sandbox, so CodeZaiku has put them back as they were:");
        for (PutBack p : found) q.add("  " + p.path() + ": " + p.change());
        String copy = found.get(0).copy();
        q.add("With a yes, CodeZaiku puts the changed version back in place, and git here will do what is said above. With a no they stay as they were."
                + (copy == null ? "" : " The changed version is kept in " + copy.substring(0, copy.length() - found.get(0).path().length() - 1) + " either way."));
        return q;
    }

    /** The note the model reads after the command. */
    static String note(List<PutBack> found, boolean kept) {
        LinkedHashSet<String> where = new LinkedHashSet<>();
        for (PutBack p : found) where.add(p.path() + (p.change().contains(" = ") || p.change().contains(" (removed)") ? " (" + p.change().split("[ :]")[0] + ")" : ""));
        if (kept) return "\n[note: the person kept the change to the repository's own settings (" + String.join(", ", where) + ").]";
        return "\n[note: CodeZaiku put back what changed in the repository's own git settings (" + String.join(", ", where) + "): those settings switch "
                + "programs on for git on this machine, which is the person's to decide. A hook or setting the project shares goes into a file of the "
                + "project that you commit (.githooks/, .pre-commit-config.yaml, .gitattributes); say in your summary what the person should switch on, and how.]";
    }

    /** What was put back since {@code sinceMillis}, for the job's last lines and the run's document. */
    public static List<PutBack> since(Path project, long sinceMillis) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null) return List.of();
        List<PutBack> out = new ArrayList<>();
        for (PutBack p : j.all) if (p.at() >= sinceMillis) out.add(p);
        return out;
    }

    /** The job's last lines; empty when nothing was put back. What was put back at its start for the last job is said at the start. */
    public static List<String> lines(Path project, long sinceMillis) {
        List<PutBack> all = new ArrayList<>();
        for (PutBack p : since(project, sinceMillis)) if (!p.lastJob()) all.add(p);
        if (all.isEmpty()) return List.of();
        return linesOf(all);
    }

    private static List<String> linesOf(List<PutBack> all) {
        List<String> out = new ArrayList<>();
        out.add("git settings: commands of this job changed this project's own git settings, which git on this machine obeys; CodeZaiku put back:");
        for (PutBack p : all) out.add("  " + p.path() + ": " + p.change());
        String copy = all.get(0).copy();
        if (copy != null) out.add("git settings: the changed versions are kept in " + copy.substring(0, copy.length() - all.get(0).path().length() - 1));
        return out;
    }

    /**
     * For the run's document: {@code [{"path", "change", "copy"}]}, or null when nothing; {@code "lastJob": true} on one put back at the
     * job's start because the last job here could not check its own end.
     */
    public static ArrayNode document(List<PutBack> all) {
        if (all == null || all.isEmpty()) return null;
        ArrayNode a = JSON.createArrayNode();
        for (PutBack p : all) {
            ObjectNode o = a.addObject();
            o.put("path", p.path()).put("change", p.change());
            if (p.copy() != null) o.put("copy", p.copy()); else o.putNull("copy");
            if (p.lastJob()) o.put("lastJob", true);
        }
        return a;
    }

    // ── an end that could not look ──────────────────────────────────────────────────────────────────────────────────

    /** How long a git lock on the settings that stood is waited for, once the settings were put back regardless; tests set less. */
    static volatile long lockAfterMillis = 5_000;

    /** Milliseconds until git's lock beside each of {@code paths} was gone, or -1 when one still stands after {@link #lockAfterMillis}. */
    static long locksGone(Path project, Collection<String> paths) {
        long t0 = System.currentTimeMillis();
        while (true) {
            boolean any = false;
            for (String p : paths) any |= Files.exists(project.resolve(p + ".lock"), LinkOption.NOFOLLOW_LINKS);
            long waited = System.currentTimeMillis() - t0;
            if (!any) return waited;
            if (waited >= lockAfterMillis) return -1;
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return -1; }
        }
    }

    private static String seconds(long ms) { return ms < 1000 ? "under a second" : String.format(Locale.ROOT, "%.1f seconds", ms / 1000.0); }

    private static String whole(long ms) { long sec = Math.max(1, ms / 1000); return sec + (sec == 1 ? " second" : " seconds"); }

    /** The names of a git folder the guard reads one by one, and the folders it reads whole (to three levels). */
    private static final List<String> SINGLE = List.of("config", "config.worktree", "commondir", "objects/info/alternates", "objects/info/http-alternates");
    private static final List<String> TREES = List.of("hooks", "info", "remotes", "branches");

    /**
     * What the job's end did when its last look could not be made, for {@code run}'s document ({@code gitGuardEnd}): {@code why}, {@code
     * putBack} ("whole", "part", or "none" for a job whose first look could not be made), {@code changed} (put back), {@code movedAside}
     * and {@code aside} (what stood there, moved unread), {@code notPutBack} ({@code [{"path", "why"}]}), {@code kept} (what the job began
     * with, for those), {@code next} (what the next job here does). Null when the end looked, as it does but for this.
     */
    public static ObjectNode endField(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        return j == null ? null : j.endNote;
    }

    /**
     * The job's end could not look ({@code why}): everything the job's start kept is put back, opening nothing that stands at a name.
     * Each name the start read is asked what it is (lstat): the very one the start read (its inode, and an inode not changed since, by
     * its ctime) is left; anything else there is moved, by rename, into a folder the helper makes itself in the git folder (a mkdir that
     * fails when anything stands at the name, so no link or folder a job prepared is ever used) and holds by its descriptor, and the
     * start's version is put in its place. A settings file moved is then read from that folder the safe way, so the lines say which of
     * its settings differ from the start. In the folders the start read whole (hooks, info, remotes, branches) and at the names it reads
     * one by one, a name the start did not have is moved aside too. A linked worktree's own folder made during the job stays, with the
     * commondir git writes and no settings of its own. The repositories of the project are found again as a look finds them, each .git
     * file read the safe way for the folder it names: one made during the job is named, not looked at. Put back whole: said in the
     * job's last lines and its document. Not whole: the same, and the state is recorded as not checked: the next job here puts back what
     * this one began with and says what ({@link #began}). Must hold the job's lock.
     */
    private static void putBackUnread(Job j, String why) {
        Path project = j.project;
        State start = j.start;
        List<Map<String, Object>> ops = unreadOps(start, asideIn(start), j.startGits);
        Applied a = run(project, ops);
        List<String> changed = new ArrayList<>(), moved = new ArrayList<>(), added = new ArrayList<>();
        Map<String, String> fresh = new LinkedHashMap<>();           // a repository made during the job: the folder git runs in, and its git folder where that lies elsewhere (or null)
        Map<String, String> notPutBack = new LinkedHashMap<>();
        Map<String, List<String>> differs = new LinkedHashMap<>();   // a settings file put back: what in the job's version differs from the start
        Map<String, String> notes = new LinkedHashMap<>();             // a settings file put back with git's lock standing
        Map<String, Map<String, Object>> putOps = new LinkedHashMap<>(); // such a file's own op, and the identity of what it put
        Map<String, JsonNode> putNow = new LinkedHashMap<>();
        String made = null;                                          // the folder the helper made, as it made it
        if (a.results() == null) notPutBack.put("all of it", a.why());
        else for (int i = 0; i < ops.size(); i++) {
            JsonNode x = a.results().get(i);
            String op = String.valueOf(ops.get(i).get("op")), path = String.valueOf(ops.get(i).get("path"));
            if (made == null && x.hasNonNull("into")) made = x.path("into").asText();
            boolean newNames = op.equals("prune") || op.equals("absent") || op.equals("worktrees");
            x.path("moved").forEach(m -> { moved.add(m.asText()); if (newNames) added.add(m.asText()); });
            if (op.equals("find")) {
                // a repository made during the job, named by the folder git runs in, and its git folder where that lies elsewhere
                x.path("new").forEach(n -> {
                    String g = n.path("git").asText(), at = n.hasNonNull("at") ? n.path("at").asText() : null;
                    if (at == null) fresh.put(g, null);                                   // a bare one, or a submodule's git folder
                    else if (g.equals(at.equals(".") ? ".git" : at + "/.git")) fresh.put(at, null);
                    else fresh.put(at, g);
                });
                x.path("unread").forEach(n -> notPutBack.put(n.asText(), "a .git file made during the job, which could not be read for the folder it names"));
                x.path("unlisted").forEach(n -> notPutBack.put(n.asText().isEmpty() ? "." : n.asText(), "could not be listed, so a repository made in it was not looked at"));
                if (x.path("new").isEmpty() && x.path("unread").isEmpty() && x.path("unlisted").isEmpty() && !x.path("ok").asBoolean())
                    notPutBack.put("the repositories of the project", x.path("error").asText("?"));
                continue;
            }
            if (!x.path("ok").asBoolean()) notPutBack.put(path, x.path("error").asText("?"));
            else if ((op.equals("put") || op.equals("swapback")) && !x.path("same").asBoolean()) changed.add(path);
            if (x.hasNonNull("note")) { notes.put(path, x.path("note").asText()); putOps.put(path, ops.get(i)); putNow.put(path, x.path("put")); }
            if (x.hasNonNull("was_b64")) {
                Entry was = start.entries().get(path);
                differs.put(path, keyChanges(was == null ? null : was.bytes(), Base64.getDecoder().decode(x.path("was_b64").asText())));
            }
        }
        // git's lock stood and was not obeyed: once it is let go (a short bound), each file put is asked whether it is still the one put
        // (by its identity, unopened); one another git renamed into place is moved aside and put back again
        if (!notes.isEmpty()) {
            long gone = locksGone(project, notes.keySet());
            if (gone < 0) {
                for (String p : notes.keySet()) notes.put(p, notes.get(p) + "; it still stood " + whole(lockAfterMillis) + " later, so the job's "
                        + "settings may come back when the git holding it lets it go: look at " + p + " before you run git here; a config.lock that no git of "
                        + "yours is using can be deleted");
            } else {
                List<Map<String, Object>> again = new ArrayList<>();
                for (String p : notes.keySet()) {
                    JsonNode put = putNow.get(p);
                    if (put == null || put.isMissingNode()) continue;
                    Map<String, Object> o = new LinkedHashMap<>(putOps.get(p));
                    o.put("ino", put.path("ino").asLong()); o.put("dev", put.path("dev").asLong()); o.put("ctime", put.path("ctime").asLong());
                    again.add(o);
                }
                Applied b = again.isEmpty() ? new Applied(JSON.createArrayNode(), null) : run(project, again);
                for (int i = 0; b.results() != null && i < again.size(); i++) {
                    JsonNode x = b.results().get(i);
                    String p = String.valueOf(again.get(i).get("path"));
                    String into = x.hasNonNull("into") ? project.resolve(x.path("into").asText()).toString() : null;
                    notes.put(p, notes.get(p) + (x.path("same").asBoolean() ? "; once it was let go, " + seconds(gone) + " later, the settings were still as put back"
                            : x.path("ok").asBoolean() ? "; the job's settings were back once it was let go, " + seconds(gone) + " later, and were put back again"
                              + (into == null ? "" : ", the version that came back moved to " + into)
                            : "; once it was let go they could not be looked at again (" + x.path("error").asText("?") + "): look at " + p + " before you run git here"));
                }
            }
        }
        boolean whole = notPutBack.isEmpty() && fresh.isEmpty();
        String aside = made == null ? null : project.resolve(made).toString();
        List<String> lines = new ArrayList<>();
        if (whole && changed.isEmpty() && moved.isEmpty()) {
            lines.add("git settings: the guard's last look at this job's end could not be made: " + why + ". Nothing of the repository's own git "
                    + "settings, hooks and info had changed since the job began (each name was asked what it is, none was opened), so nothing was put back.");
        } else if (a.results() == null) {
            lines.add("git settings: the guard's last look at this job's end could not be made: " + why + ". What it had kept from the job's start "
                    + "could not be put back either: " + a.why() + ".");
        } else {
            lines.add("git settings: the guard's last look at this job's end could not be made: " + why + ". CodeZaiku put back what it had kept "
                    + "from the job's start, opening nothing that stood there" + (whole ? ":" : ", but not all of it:"));
            for (String p : changed) {
                List<String> d = differs.getOrDefault(p, List.of());
                lines.add("  " + p + ": " + (moved.contains(p) || p.equals(".git") ? "changed" : "removed") + " since the job began, put back"
                        + (notes.containsKey(p) ? " (" + notes.get(p) + ")" : "") + (d.isEmpty() ? "" : ". What differs from the job's start:"));
                for (String k : d) lines.add("    " + k);
            }
            for (String p : added) lines.add("  " + p + ": " + (p.endsWith("/commondir") ? "rewritten as git writes it" : "new since the job began, moved aside"));
            for (Map.Entry<String, String> e : notPutBack.entrySet()) lines.add("  " + e.getKey() + ": not put back: " + e.getValue());
            for (Map.Entry<String, String> f : fresh.entrySet())
                lines.add("  " + f.getKey() + ": a repository made during the job" + (f.getValue() == null ? "" : " (its git folder, " + f.getValue() + ")") + ", not looked at");
        }
        String kept = null;
        if (!whole) {
            Map<String, Entry> began = new LinkedHashMap<>();
            for (Map.Entry<String, Entry> e : start.entries().entrySet())
                if ((a.results() == null || notPutBack.containsKey(e.getKey())) && !e.getValue().kind().equals("dir")) began.put(e.getKey(), e.getValue());
            kept = began.isEmpty() ? null : keepCopies(project, began, "-as-the-job-began");
            List<String> look = new ArrayList<>(a.results() == null ? List.of(".git/config", ".git/hooks", ".git/info") : notPutBack.keySet());
            for (Map.Entry<String, String> f : fresh.entrySet()) look.add(f.getKey() + (f.getValue() == null ? "" : " (its git folder, " + f.getValue() + ")"));
            lines.add("git settings: what this job changed in the repository's own git settings may still be there. Before you run git here, look at "
                    + String.join(", ", look.subList(0, Math.min(6, look.size()))) + (look.size() > 6 ? " and " + (look.size() - 6) + " more" : "")
                    + (kept == null ? "" : "; what the job began with is kept in " + kept) + ". The next job here puts back what this one began with, and says what.");
        }
        if (aside != null) {
            boolean settings = false;
            for (String p : changed) settings |= p.endsWith("/config") || p.equals("config");
            lines.add("git settings: what stood there is moved to " + aside + ". Those files hold this job's changes as well as any you made meanwhile: "
                    + "copy back only what you wrote yourself, never a whole file, then delete that folder."
                    + (settings ? " A change git itself makes in ordinary work (a branch's upstream) was put back with the rest; set it again if you want it." : ""));
        }
        j.endLines.addAll(lines);
        ObjectNode n = JSON.createObjectNode();
        n.put("why", why).put("putBack", whole ? "whole" : "part");
        n.set("changed", JSON.valueToTree(changed));
        n.set("movedAside", JSON.valueToTree(moved));
        if (aside != null) n.put("aside", aside);
        if (!differs.isEmpty()) n.set("differs", JSON.valueToTree(differs));
        if (!whole) {
            ArrayNode np = n.putArray("notPutBack");
            for (Map.Entry<String, String> e : notPutBack.entrySet()) np.addObject().put("path", e.getKey()).put("why", e.getValue());
            for (Map.Entry<String, String> f : fresh.entrySet()) {
                ObjectNode o = np.addObject().put("path", f.getKey()).put("why", "a repository made during the job, not looked at");
                if (f.getValue() != null) o.put("gitFolder", f.getValue());
            }
            if (kept != null) n.put("kept", kept); else n.putNull("kept");
            n.put("next", "the next job here puts back what this job began with, and says what");
            markUnchecked(project, start, "its end could not look (" + why + "), and could not put back all it had kept", "what that job began with");
        }
        j.endNote = n;
    }

    /** What differs in a settings file's {@code after} from its {@code before}, key by key, in the words of a put-back; null before: none. */
    static List<String> keyChanges(byte[] before, byte[] after) {
        Map<String, List<String>> b = list(before), a = list(after);
        if (a == null || b == null) return List.of("(it could not be read setting by setting)");
        List<String> out = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>(b.keySet());
        keys.addAll(a.keySet());
        for (String k : keys) {
            List<String> was = b.getOrDefault(k, List.of()), is = a.getOrDefault(k, List.of());
            if (was.equals(is)) continue;
            String shown = is.isEmpty() ? k + " (removed)" : k + " = " + GitRemotes.clean(is.get(is.size() - 1), 200) + (was.isEmpty() ? " (added)" : " (changed)");
            String what = explain(k, is.isEmpty() ? null : is.get(is.size() - 1));
            out.add(what == null ? shown : shown + ": " + what);
        }
        return out;
    }

    /**
     * The job's first look could not be made and its commands ran unguarded: said at its end, and recorded as not checked. With a record
     * of what CodeZaiku last left here, the next job puts back to it. Without one there is nothing to put back to, and nothing is taken
     * away (the settings and hooks there may all be the person's): the end and the next job's first lines list every setting and hook
     * there that makes git run a program, with when, and say that CodeZaiku cannot tell which are the person's; the next job takes them
     * as they stand and says so.
     */
    private static void startNotLooked(Job j) {
        Path project = j.project;
        Last last = last(project);
        String when = last == null || last.state() == null ? null : WHEN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(last.at()), ZoneId.systemDefault()));
        markUnchecked(project, last == null ? null : last.state(), "its commands ran without the guard, its first look having failed (" + j.startFailed + ")",
                when == null ? null : "what CodeZaiku last left here (" + when + ")");
        String head = "git settings: this job's commands ran without the guard (its first look could not be made: " + j.startFailed + ")";
        ObjectNode n = JSON.createObjectNode();
        n.put("why", "its first look could not be made: " + j.startFailed).put("putBack", "none");
        if (when != null) {
            String next = "the next job here puts back what CodeZaiku last left here (" + when + "), and says what";
            j.endLines.add(head + ", so what they changed in the repository's own git settings, hooks and info is still there. Look at them before you "
                    + "run git here. " + cap(next) + ".");
            n.put("next", next);
        } else {
            Gits g = gits(project);
            Look now = lookAgain(project, g.names() == null ? Set.of() : g.names());
            if (now.state() == null) {
                j.endLines.add(head + ", and CodeZaiku has no earlier reading of this repository's own git settings to compare with, and could not "
                        + "read them at the job's end either (" + now.why() + "). Look at .git/config, .git/hooks and .git/info before you run git here. "
                        + "The next job here lists what in them makes git run a program.");
            } else {
                List<String> programs = programs(now.state());
                j.endLines.addAll(programsLines(head + ", and CodeZaiku has no earlier reading of this repository's own git settings to compare with, "
                        + "so it cannot tell which of these are yours.", programs));
                j.endLines.add("git settings: look at each before you run git here. CodeZaiku took none of them away; the next job here takes them as "
                        + "they stand, having nothing else to go by, and says so.");
                n.set("runsPrograms", JSON.valueToTree(programs.stream().map(String::strip).toList()));
            }
            n.put("next", "the next job here takes them as they stand, and says so");
        }
        j.endNote = n;
    }

    /** The head, then each line of {@code programs}, or that none of the settings and hooks makes git run a program. */
    private static List<String> programsLines(String head, List<String> programs) {
        List<String> out = new ArrayList<>();
        if (programs.isEmpty()) out.add(head + " None of the repository's own git settings or hooks makes git run a program.");
        else { out.add(head + " Each of these makes git run a program here:"); out.addAll(programs); }
        return out;
    }

    /**
     * Every setting and hook in the git folders of {@code s} that makes git run a program, with when, in the words of a put-back: the hooks
     * that are not git's samples, and the settings whose explanation says git will run something (a file monitor, a hooks folder, an ssh
     * program, filters, diff and merge drivers, aliases that run a shell command, a credential helper, an editor, a pager, a signing
     * program) or names more settings to read (include).
     */
    static List<String> programs(State s) {
        List<String> out = new ArrayList<>();
        for (String g : s.gitdirs()) {
            for (String f : List.of("config", "config.worktree")) {
                Entry cfg = s.entries().get(g + "/" + f);
                if (cfg == null || !cfg.kind().equals("file")) continue;
                Map<String, List<String>> keys = cfg.bytes() == null ? null : list(cfg.bytes());
                if (keys == null) { out.add("  " + g + "/" + f + ": could not be read setting by setting"); continue; }
                for (Map.Entry<String, List<String>> k : keys.entrySet()) {
                    String v = k.getValue().isEmpty() ? "" : k.getValue().get(k.getValue().size() - 1), what = explain(k.getKey(), v);
                    if (what != null && (what.contains("will run") || k.getKey().equals("include.path") || k.getKey().startsWith("includeif.")))
                        out.add("  " + g + "/" + f + ": " + k.getKey() + " = " + GitRemotes.clean(v, 200) + ": " + what);
                }
            }
            for (Map.Entry<String, Entry> e : s.entries().entrySet()) {
                String p = e.getKey();
                if (!p.startsWith(g + "/hooks/") || p.endsWith(".sample") || e.getValue().kind().equals("dir")) continue;
                if (gitdirOf(p, s.gitdirs(), s.dotgits()) == null || !gitdirOf(p, s.gitdirs(), s.dotgits()).equals(g)) continue;
                out.add("  " + p + ": a hook: " + hookWhen(p.substring(p.lastIndexOf('/') + 1)));
            }
        }
        return out;
    }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** For tests: the name of the put-aside folder, in place of one with the time and a random part. */
    static volatile String asideNameForTests;

    /**
     * Where an end that could not look moves what stood: a new folder in the project's .git (or the first git folder of the project, or the
     * project itself when it has none), named with the time and a part no job can foresee. The helper makes it, or another name if anything
     * stands there, and says which.
     */
    static String asideIn(State start) {
        Entry dot = start.entries().get(".git");
        String g = dot != null && dot.kind().equals("dir") ? ".git" : null;
        for (String x : start.gitdirs()) if (g == null && start.entries().get(x) != null && start.entries().get(x).kind().equals("dir")) g = x;
        byte[] r = new byte[4];
        RANDOM.nextBytes(r);
        String name = asideNameForTests != null ? asideNameForTests
                : "codezaiku-put-aside-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + HexFormat.of().formatHex(r);
        return g == null ? name : g + "/" + name;
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /** The operations of {@link #putBackUnread}: none opens what stands at a name (gitguard.py, "put" and the rest). */
    static List<Map<String, Object>> unreadOps(State start, String into) { return unreadOps(start, into, null); }

    /** {@code gits}: every .git name the job's start found at any depth, for the end's search to know what is new; null when not known. */
    static List<Map<String, Object>> unreadOps(State start, String into, Gits gits) {
        Map<String, Entry> es = start.entries();
        List<Map<String, Object>> first = new ArrayList<>(), folders = new ArrayList<>(), files = new ArrayList<>(), checks = new ArrayList<>();
        Entry dot = es.get(".git");
        if (dot != null && dot.kind().equals("dir")) {
            Map<String, Object> o = op("swapback", ".git", null, 0);
            o.put("ino", dot.ino()); o.put("dev", dot.dev()); o.put("ifmoved", true);
            first.add(o);
        }
        Set<String> roots = new LinkedHashSet<>(start.gitdirs());   // a git folder itself is not made again: what is in it is put back
        List<String> paths = new ArrayList<>(es.keySet());
        paths.sort(Comparator.comparingInt((String p) -> p.split("/").length).thenComparing(Comparator.naturalOrder()));
        for (String path : paths) {
            Entry e = es.get(path);
            if (roots.contains(path)) continue;
            if (path.contains("/hooks/") && path.endsWith(".sample") || path.endsWith("/info/refs")) continue;   // git never runs them
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("op", e.kind().equals("dir") || e.kind().equals("link") || e.kind().equals("file") && e.bytes() != null && !e.big() ? "put" : "check");
            o.put("path", path); o.put("kind", e.kind()); o.put("ino", e.ino()); o.put("dev", e.dev()); o.put("ctime", e.ctime()); o.put("into", into);
            if (e.mode() != 0) o.put("mode", e.mode());
            if ("put".equals(o.get("op")) && e.kind().equals("file")) o.put("b64", Base64.getEncoder().encodeToString(e.bytes()));
            if (e.kind().equals("link")) o.put("target", e.target());
            if (e.kind().equals("dir")) {
                folders.add(o);
                if (readWhole(path, start.gitdirs())) folders.add(names("prune", path, under(path, es), into));
            } else if ("put".equals(o.get("op"))) files.add(o);
            else checks.add(o);
        }
        for (String g : start.gitdirs()) {
            Entry ge = es.get(g);
            if (ge == null || !ge.kind().equals("dir")) continue;
            for (String n : SINGLE) if (!es.containsKey(g + "/" + n)) folders.add(names("absent", g + "/" + n, List.of(), into));
            for (String n : TREES) if (!es.containsKey(g + "/" + n)) folders.add(names("absent", g + "/" + n, List.of(), into));
            String wt = g + "/worktrees";
            folders.add(names("worktrees", wt, under(wt, es), into));
            for (String w : under(wt, es)) {
                Entry we = es.get(wt + "/" + w);
                if (we == null || !we.kind().equals("dir")) continue;
                for (String n : List.of("commondir", "config.worktree")) if (!es.containsKey(wt + "/" + w + "/" + n)) folders.add(names("absent", wt + "/" + w + "/" + n, List.of(), into));
            }
        }
        List<Map<String, Object>> ops = new ArrayList<>(first);
        ops.addAll(folders);
        ops.addAll(files);
        ops.addAll(checks);
        Map<String, Object> find = op("find", "", null, 0);
        find.put("gitdirs", start.gitdirs());
        find.put("dotgits", start.dotgits());
        if (gits != null && gits.names() != null && gits.complete()) { find.put("gits", gits.names()); find.put("unlisted", gits.unlisted()); }
        ops.add(find);
        return ops;
    }

    private static Map<String, Object> names(String kind, String path, List<String> keep, String into) {
        Map<String, Object> o = op(kind, path, null, 0);
        o.put("keep", keep);
        o.put("into", into);
        return o;
    }

    /** The names directly under {@code folder} the start read. */
    private static List<String> under(String folder, Map<String, Entry> es) {
        List<String> out = new ArrayList<>();
        for (String k : es.keySet()) if (k.startsWith(folder + "/") && k.indexOf('/', folder.length() + 1) < 0) out.add(k.substring(folder.length() + 1));
        return out;
    }

    /** Whether the start read {@code folder} whole: hooks, info, remotes, branches of a git folder and their folders, three levels down. */
    private static boolean readWhole(String folder, List<String> gitdirs) {
        for (String g : gitdirs) {
            if (!folder.startsWith(g + "/")) continue;
            String[] rest = folder.substring(g.length() + 1).split("/");
            if (TREES.contains(rest[0]) && rest.length <= 3) return true;
        }
        return false;
    }

    // ── between runs ────────────────────────────────────────────────────────────────────────────────────────────────

    private static Path lastFile(Path project) {
        Path real = SandboxRules.real(project);
        return Config.home().resolve("git-guard").resolve(hash(real.toString()) + ".json");
    }

    /** The mark of settings not checked: an end that could not look and could not put back all of it, or a job whose commands ran unguarded. */
    private static Path uncheckedFile(Path project) {
        Path real = SandboxRules.real(project);
        return Config.home().resolve("git-guard").resolve(hash(real.toString()) + ".unchecked.json");
    }

    /**
     * What CodeZaiku left here, for the next job's start: each entry's digest ({@code entries}, as before 0.3.23), and the whole state
     * ({@code state}), which a job whose first look cannot be made leaves to the next to put back to. Written beside and moved into place.
     */
    private static void remember(Path project, State s) {
        try {
            ObjectNode o = JSON.createObjectNode();
            o.put("at", System.currentTimeMillis());
            ObjectNode e = o.putObject("entries");
            for (Map.Entry<String, Entry> x : s.entries().entrySet()) e.put(x.getKey(), digest(x.getValue()));
            o.set("state", stateJson(s));
            Files.createDirectories(lastFile(project).getParent());
            whole(lastFile(project), JSON.writeValueAsBytes(o));
        } catch (IOException e) {
            // the next start says nothing of the time between
        }
    }

    /** What CodeZaiku last left here: when, and the whole state (null from a record before 0.3.23). */
    record Last(long at, State state) { }

    private static Last last(Path project) {
        Path f = lastFile(project);
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            JsonNode d = JSON.readTree(Files.readAllBytes(f));
            return new Last(d.path("at").asLong(0), d.has("state") ? parse(d.path("state")) : null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Settings standing not checked: since when, why, and the state to put back to, in words and whole (both null when none was kept). */
    record Unchecked(long at, String why, String to, State state) { }

    static Unchecked unchecked(Path project) {
        Path f = uncheckedFile(project);
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            JsonNode d = JSON.readTree(Files.readAllBytes(f));
            return new Unchecked(d.path("at").asLong(0), d.path("why").asText(""), d.path("to").asText("what that job began with"),
                    d.has("state") ? parse(d.path("state")) : null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Recorded: the settings stand not checked. One standing already is kept: what it holds is the older, and so the safer, state. */
    private static void markUnchecked(Path project, State state, String why, String to) {
        Path f = uncheckedFile(project);
        if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            ObjectNode o = JSON.createObjectNode();
            o.put("at", System.currentTimeMillis()).put("why", why);
            if (state != null && to != null) { o.put("to", to); o.set("state", stateJson(state)); }
            Files.createDirectories(f.getParent());
            whole(f, JSON.writeValueAsBytes(o));
        } catch (IOException e) {
            // the job's last lines and document say it all the same
        }
    }

    private static void forgetUnchecked(Path project) {
        try { Files.deleteIfExists(uncheckedFile(project)); } catch (IOException e) { /* said again at the next start */ }
    }

    /**
     * The first lines of a job that found the settings standing not checked: with what it put back to what that job began with; or, when
     * nothing was kept to put back to, every setting and hook standing in {@code now} that makes git run a program, and that this job takes
     * them as they stand.
     */
    private static List<String> lastJobLines(Unchecked u, List<PutBack> back, State now) {
        String when = WHEN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(u.at()), ZoneId.systemDefault()));
        String head = "git settings: the last job here (" + when + ") could not check this repository's own git settings: " + u.why() + ".";
        List<String> out = new ArrayList<>();
        if (u.state() == null) {
            out.addAll(programsLines(head + " CodeZaiku has no earlier reading of them to compare with, so it cannot tell which of these are yours.", programs(now)));
            out.add("git settings: this job takes them as they stand, having nothing else to go by: CodeZaiku takes none of them away, and puts back "
                    + "only what this job's own commands change.");
            return out;
        }
        if (back.isEmpty()) {
            out.add(head + " Nothing there needed putting back to " + u.to() + ".");
            return out;
        }
        out.add(head + " What changed there since may be that job's, so CodeZaiku does not take it as yours: it put back " + u.to() + ":");
        for (PutBack p : back) out.add("  " + p.path() + ": " + p.change());
        String copy = back.get(0).copy();
        out.add("git settings: " + (copy == null ? "the versions it found could not be kept. " : "the versions it found are kept in "
                + copy.substring(0, copy.length() - back.get(0).path().length() - 1) + "; to keep one, copy it back once this job has ended."));
        return out;
    }

    /** A state as {@link #parse} reads it back. */
    static ObjectNode stateJson(State s) {
        ObjectNode o = JSON.createObjectNode();
        ObjectNode es = o.putObject("entries");
        for (Map.Entry<String, Entry> x : s.entries().entrySet()) {
            Entry e = x.getValue();
            ObjectNode n = es.putObject(x.getKey());
            n.put("kind", e.kind()).put("mode", e.mode()).put("ino", e.ino()).put("dev", e.dev()).put("mtime", e.mtime()).put("size", e.size()).put("ctime", e.ctime());
            if (e.bytes() != null) n.put("b64", Base64.getEncoder().encodeToString(e.bytes()));
            if (e.target() != null) n.put("target", e.target());
            if (e.big()) n.put("big", true);
        }
        o.set("gitdirs", JSON.valueToTree(s.gitdirs()));
        o.set("dotgits", JSON.valueToTree(s.dotgits()));
        ObjectNode top = o.putObject("top");
        for (Map.Entry<String, long[]> t : s.top().entrySet()) top.putArray(t.getKey()).add(t.getValue()[0]).add(t.getValue()[1]);
        o.put("complete", s.complete());
        return o;
    }

    /** A line for the first lines when the places changed since CodeZaiku last left them here; null when not, or when it never did. */
    private static String sinceLastTime(Path project, State now) {
        Path f = lastFile(project);
        if (!Files.isRegularFile(f)) return null;
        try {
            JsonNode was = JSON.readTree(Files.readAllBytes(f)).path("entries");
            List<String> changed = new ArrayList<>();
            Set<String> paths = new LinkedHashSet<>();
            was.fieldNames().forEachRemaining(paths::add);
            paths.addAll(now.entries().keySet());
            for (String p : paths) {
                String a = was.path(p).asText(null), b = now.entries().containsKey(p) ? digest(now.entries().get(p)) : null;
                if (a == null ? b != null : !a.equals(b)) changed.add(p);
            }
            if (changed.isEmpty()) return null;
            return "git settings: since CodeZaiku last worked here, " + String.join(", ", changed.subList(0, Math.min(8, changed.size())))
                    + (changed.size() > 8 ? " and " + (changed.size() - 8) + " more" : "") + " changed. CodeZaiku did not make these changes and takes them as yours; "
                    + "if you did not make them either, look at them before you run git here.";
        } catch (IOException e) {
            return null;
        }
    }

    private static String digest(Entry e) {
        if (e == null) return "-";
        String body = e.kind() + " " + (e.mode() & 0111) + " " + (e.bytes() != null ? HexFormat.of().formatHex(sha256(e.bytes())) : e.target() != null ? e.target() : e.size() + "/" + e.mtime());
        return e.kind().equals("dir") ? "dir" : body;
    }

    // ── what git init writes ────────────────────────────────────────────────────────────────────────────────────────

    private static volatile Map<String, Entry> template;

    /** What {@code git init} writes with nobody's settings, read once: the "as it was" of a repository a job makes. */
    static Map<String, Entry> template() {
        Map<String, Entry> t = template;
        if (t != null) return t;
        Map<String, Entry> out = new TreeMap<>();
        try {
            Path dir = Files.createTempDirectory(GitRemotes.neutralDir().getParent(), "init-");
            try {
                GitRemotes.run(List.of(GitRemotes.git(), "init", "-q", dir.resolve("t").toString()), GitRemotes.neutralDir(), GitRemotes.quietEnv(), 30);
                ProcessBuilder pb = Programs.builder(null, List.of(python(), "-I", "-S", helper().toString(), "read", dir.resolve("t").toString())).redirectError(ProcessBuilder.Redirect.DISCARD);
                ProgramOutput.Read r = ProgramOutput.within(pb.start(), 30_000);   // the limit from its start (ProgramOutput)
                if (!r.cutOff() && r.exit() == 0) out.putAll(parse(JSON.readTree(r.out())).entries());
            } finally {
                try (var walk = Files.walk(dir)) { for (Path x : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x); }
            }
        } catch (IOException e) {
            // an empty one: everything a new repository holds is put back
        }
        template = out;
        return out;
    }

    static byte[] templateConfig() {
        Entry e = template().get(".git/config");
        return e == null || e.bytes() == null ? new byte[0] : e.bytes();
    }

    // ── small things ────────────────────────────────────────────────────────────────────────────────────────────────

    private static volatile Path helperFile;

    static Path helper() throws IOException {
        Path h = helperFile;
        if (h != null && Files.isRegularFile(h)) return h;
        byte[] content;
        try (InputStream in = GitDirGuard.class.getResourceAsStream("/sandbox/gitguard.py")) {
            if (in == null) throw new IOException("this build of CodeZaiku does not carry sandbox/gitguard.py");
            content = in.readAllBytes();
        }
        Path dir = Config.home().resolve("sandbox");
        Files.createDirectories(dir);
        Path f = dir.resolve("gitguard-" + HexFormat.of().formatHex(sha256(content)).substring(0, 16) + ".py");
        if (!Files.isRegularFile(f) || Files.size(f) != content.length) {
            Path part = Files.createTempFile(dir, "gitguard-", ".part");
            Files.write(part, content);
            Files.move(part, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        helperFile = f;
        return f;
    }

    /** The Python that runs the sandbox's own helper; python3 on PATH otherwise. */
    static String python() {
        Sandbox.Found f = Sandbox.found();
        if (f.kind() == Sandbox.Kind.LANDLOCK && f.launcher() != null) return f.launcher();
        for (String p : List.of("/usr/bin/python3", "/usr/local/bin/python3", "/opt/homebrew/bin/python3")) if (Files.isExecutable(Path.of(p))) return p;
        Programs.Found py = Programs.find(null, "python3");   // on the PATH, where no job writes
        return py.found() ? py.path().toString() : "python3";
    }

    private static byte[] sha256(byte[] b) {
        try { return MessageDigest.getInstance("SHA-256").digest(b); } catch (NoSuchAlgorithmException e) { return new byte[0]; }
    }

    private static String hash(String s) { return HexFormat.of().formatHex(sha256(s.getBytes(StandardCharsets.UTF_8))).substring(0, 12); }

    /**
     * For tests: every job forgotten, its poller stopped, nothing looked at or put back; how many pollers were still running. A job run
     * inside a test's program (not a program of its own, whose end ends its guards) or a chat left waiting would otherwise go on looking,
     * and start the guard's helper in a later class's time once the test's folder is gone.
     */
    public static int forgetForTests() {
        int running = 0;
        for (Job j : JOBS.values()) {
            Thread t = j.poller;
            if (t != null) t.interrupt();   // first: a look under way gives way, so the lock below is never waited for long
            synchronized (j) {
                if (j.active && t != null && t.isAlive()) running++;
                j.active = false;
            }
        }
        JOBS.clear();
        return running;
    }
}
