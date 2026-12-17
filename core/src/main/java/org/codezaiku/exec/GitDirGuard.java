package org.codezaiku.exec;

import org.codezaiku.AutoUpdate;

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
import java.util.HashMap;
import java.util.HashSet;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
        volatile Set<String> startKnown = Set.of();   // the git folders the job's start knew
        final List<String> endLines = new CopyOnWriteArrayList<>();
        final Set<String> made = ConcurrentHashMap.newKeySet();   // git folders made during the job from which something was put back
        volatile Map<String, Entry> lockJobs = Map.of();        // the job's versions of the files put back while git's lock stood
        volatile boolean ending;                                // the end's own look: the job's commands have ended
        final Path sandbox;                     // the project whose sandbox a put-back runs in: this one, or the project an outside folder is reached from
        final String one;                       // for a git folder outside the project: its name in {@code project} (then its parent), read alone
        volatile Map<String, Outside> outside = Map.of();   // the git folders outside the project reached from it at the job's start, as read then
        volatile Map<String, String> startReach = Map.of(); // where each path that leads git elsewhere led at the job's start
        volatile List<Pointed> pointedStart;                 // the places the person's own settings sent git to at the job's start
        volatile Map<String, JsonNode> readStart = Map.of(); // and what stood at each then
        volatile ArrayNode told;                             // what the job's end told of them (run's gitTold)
        Job(Path project) { this(project, project, null); }
        Job(Path project, Path sandbox, String one) { this.project = project; this.sandbox = sandbox; this.one = one; }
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
            if (j.startFailed == null) { j.endNote = null; j.endLines.clear(); j.commandRan = false; j.told = null; }   // a new job (not a chat's next turn after a failed look)
            // every .git name in the project, at any depth and in every folder (a look's own walk goes four folders deep and leaves out
            // node_modules, build and the like): each is looked at too, at this start and at every look of the job
            Gits g = gits(project);
            // and where each link and .git file in it leads git: a git folder inside the project that a link leads to and the walk does not
            // find is looked at too; one outside it that the job's commands may write is read now, to be compared at the job's end
            List<Reach> reached = reach(project, pointers(g));
            Set<String> deep = new TreeSet<>(g.names() == null ? Set.of() : g.names());
            deep.addAll(linkedInside(project, reached, null));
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
            j.startKnown = new TreeSet<>(s.gitdirs());
            j.outside = outsideNow(project, reached);
            j.startReach = reachMap(reached);
            // the places the person's own settings send git to (a hooks folder of the project, an included settings file, a script a
            // setting runs): noted now, told at the end if the job's commands changed them
            Map<String, JsonNode> readSettings = new LinkedHashMap<>();
            List<Pointed> pts = pointed(project, s, readSettings, g.named());
            j.pointedStart = pts;
            j.readStart = readPointed(project, pts, readSettings);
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
            } else if (u != null && u.known() != null) {
                // the last job's search for repositories could not reach all of the project: a git folder found now that its start did
                // not know is not taken as the person's; it is put back as a repository made during that job, and said
                Set<String> made = new TreeSet<>(s.gitdirs());
                made.removeAll(u.known());
                j.start = without(s, made);
                compare(j, s, false, true);
                List<PutBack> back = new ArrayList<>();
                for (PutBack p : j.all) if (p.lastJob()) back.add(p);
                // nothing found that CodeZaiku had not seen: nothing to say (the last job's end said what it could not search)
                if (!made.isEmpty()) j.startLines.addAll(placesLines(u, made, back, g));
                String since = sinceLastTime(project, without(s, made));   // the person's changes elsewhere, as at any start
                if (since != null) j.startLines.add(since);
                if (g.complete() && g.unlisted().isEmpty() && !j.retry) forgetUnchecked(project);   // reached now: what is there was looked at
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
                    Gits now = gits(project, j.startGits == null || j.startGits.names() == null ? null : j.startGits.inodes());
                    Searched found = searched(j, now);
                    List<Reach> reached = reach(project, pointers(now, j.startGits));
                    // and a git folder in the project that no look reads, made during the job, that a link leads git to: looked at as one
                    Set<String> more = new TreeSet<>(found.made());
                    more.addAll(linkedMade(j, reached));
                    boolean changed = j.retry || !more.isEmpty() || !signature(project, j.start).equals(j.signature);
                    j.ending = true;
                    String notLooked;
                    try { notLooked = changed ? check(j, false, true, more) : null; } finally { j.ending = false; }
                    j.active = false;
                    if (j.poller != null) j.poller.interrupt();
                    if (notLooked != null) putBackUnread(j, notLooked);   // its last look could not be made: never silent, never "yours"
                    // where the person's git ends up from a path in the project that leads elsewhere: outside the project, compared and put
                    // back, or named; inside it, a git folder no look reads that a link made during the job leads to, named
                    outsideEnd(j, reached, j.startReach);
                    linkedNamed(j, reached);
                    toldEnd(j, now);   // the person's own files their settings send git to: told, not put back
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
        Set<Long> update = AutoUpdate.spared();   // an update of the program is no command of a job
        return ProcessHandle.current().descendants().anyMatch(p -> p.isAlive() && !keepers.contains(p.pid()) && !own.contains(p.pid()) && !update.contains(p.pid()));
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
    record Gits(Set<String> names, List<String> unlisted, boolean complete, String why, List<Link> links, String stopped, String stopWhy,
                List<String> made, Map<String, Integer> madeCounts, boolean inMade, Set<Long> inodes, int listed, List<String> named) {
        Gits(Set<String> names, List<String> unlisted, boolean complete, String why) {
            this(names, unlisted, complete, why, List.of(), null, null, List.of(), Map.of(), false, Set.of(), 0, List.of());
        }
    }

    /** A link the search met in the project: its path, and its text as the link holds it (null when it could not be read). */
    record Link(String path, String text) { }

    /** What the search at a job's end found against its start: the .git names made during the job; why it is not whole, and where, or null. */
    record Searched(Set<String> made, List<String> unlisted, String notWhole, List<String> places, String brief) { }

    /** The bounds of the search (gitguard.py's GITS_MOST, GITS_SECONDS): 55,000 folders take it 0.2 seconds on a local disk. */
    static final int GITS_MOST = 200_000;

    /** The folders a look's own walk leaves out (gitguard.py's SKIP; a test holds the two alike). */
    static final Set<String> WALK_SKIPS = Set.of("node_modules", ".venv", "venv", "env", "target", "build", "dist", ".gradle", "__pycache__", ".tox",
            ".mypy_cache", ".pytest_cache", ".next", ".cache", "out", ".idea", ".vscode", "vendor", "bower_components", ".terraform");
    static final double GITS_SECONDS = 5.0;

    private static String bound(Gits g) {
        int most = gitsMostForTests > 0 ? gitsMostForTests : GITS_MOST;
        double secs = gitsSecondsForTests > 0 ? gitsSecondsForTests : GITS_SECONDS;
        return "time".equals(g.stopWhy()) ? "its bound of " + (secs == Math.floor(secs) ? String.valueOf((long) secs) : String.valueOf(secs)) + " seconds"
                : "its bound of " + most + " folders";
    }

    /**
     * The .git names at the job's end ({@code now}) that its start did not have. The end searches every folder the start listed before
     * any made since (gits, given the start's folders), so a job that makes folders in bulk keeps the search from nothing that was there;
     * where the end's search is cut in the folders the job made, the job made the difference, and those folders are the places left
     * unsearched. A start whose search was not whole cannot tell a new repository past its bound from an old one, so nothing is taken as
     * made then. Folders the end could not list, that the start could, are unsearched places too. Either is said ({@link #notWhole}) and
     * recorded, so that the next job does not take what appears there as the person's.
     */
    static Searched searched(Job j, Gits now) {
        Gits start = j.startGits;
        if (start == null || start.names() == null)
            return new Searched(Set.of(), List.of(), "the search for repositories at any depth could not be made when the job began, so a repository made "
                    + "during the job deeper than a look's own walk was not looked at", List.of("."), "its search for repositories could not be made when it began");
        if (now.names() == null)
            return new Searched(Set.of(), List.of(), "the search for repositories at any depth could not be made at the job's end (" + now.why() + "), so a "
                    + "repository made during the job deeper than a look's own walk was not looked at", List.of("."), "its search for repositories could not be made at its end");
        List<String> unlisted = new ArrayList<>();
        for (String u : now.unlisted()) if (!start.unlisted().contains(u)) unlisted.add(u.isEmpty() ? "." : u);
        List<String> places = new ArrayList<>(unlisted);
        if (!start.complete())
            return new Searched(Set.of(), unlisted, "the search for repositories at any depth stopped at " + start.stopped() + " when the job began, after "
                    + start.listed() + " folders (" + bound(start) + "), so a repository made past that could not be told from one that was there, and was "
                    + "not looked at", List.of("."), "its search for repositories stopped at its bound when it began");
        Set<String> made = new TreeSet<>();
        for (String n : now.names()) if (!start.names().contains(n)) made.add(n);
        String why = null, brief = null;
        if (!now.complete()) {
            if (now.inMade()) {
                List<String> where = new ArrayList<>();
                Set<String> tops = new LinkedHashSet<>();
                for (String m : now.made()) tops.add(m.contains("/") ? m.substring(0, m.indexOf('/')) : m);
                for (String t : tops) {
                    int n = now.madeCounts().getOrDefault(t, 0);
                    where.add(t + (n > 0 ? " (" + n + (n == 1 ? " folder" : " folders") + " searched)" : WALK_SKIPS.contains(t) ? " (not reached)"
                            : " (not reached by this search; the end's own look went four folders deep there, node_modules and the like left out)"));
                }
                why = "the search for repositories was whole when the job began and is not now: the job made the difference. It searched every folder "
                        + "that was there before the job, then the folders the job made, under " + String.join(", ", where.subList(0, Math.min(6, where.size())))
                        + (where.size() > 6 ? " and more" : "") + ", and stopped at " + now.stopped() + " (" + bound(now) + "), so a repository the job made "
                        + "past that was not looked at";
                brief = "it made more folders than its search for repositories lists";
                places.addAll(now.made());
            } else {
                why = "the search for repositories stopped at " + now.stopped() + " after " + now.listed() + " folders (" + bound(now) + "), so a "
                        + "repository the job made past that was not looked at";
                brief = "its search for repositories stopped at its bound";
                places.add(".");
            }
        } else if (!unlisted.isEmpty()) {
            why = "the job's commands made " + String.join(", ", unlisted.subList(0, Math.min(6, unlisted.size()))) + (unlisted.size() > 6 ? " and more" : "")
                    + " unreadable, so a repository the job made there was not looked at";
            brief = "its commands made " + (unlisted.size() == 1 ? "it" : "them") + " unreadable";
        }
        return new Searched(made, unlisted, why, places, brief);
    }

    /**
     * A search at the job's end that was not whole: a line in plain words, the document's field says "part", and the places it could not
     * search are recorded as not checked: the next job takes no repository it finds there as the person's.
     */
    private static void notWhole(Job j, Searched found) {
        j.endLines.add("git settings: " + found.notWhole() + ". git, or a prompt that shows git's state, in such a folder may run a program the job put "
                + "there. The next job here takes nothing it finds there as yours.");
        ObjectNode n = j.endNote != null ? j.endNote : JSON.createObjectNode().put("why", found.notWhole()).put("putBack", "part");
        n.put("putBack", "part");
        ArrayNode np = n.has("notPutBack") ? (ArrayNode) n.get("notPutBack") : n.putArray("notPutBack");
        if (found.unlisted().isEmpty()) np.addObject().put("path", found.places().isEmpty() ? "." : found.places().get(0)).put("why", found.notWhole());
        else for (String u : found.unlisted()) np.addObject().put("path", u).put("why", "could not be listed, so a repository made in it was not looked at");
        n.put("next", "the next job here takes nothing it finds there as yours");
        j.endNote = n;
        // known: the git folders this job's start read and those its end looked at; any other found by the next job is not the person's
        markPlaces(j.project, found.places(), found.brief(), j.start == null ? j.startKnown : j.start.gitdirs());
    }

    // ── files the person's own settings send git to: told, not put back ─────────────────────────────────────────────

    /**
     * A file or folder that the person's own git settings send git to, in the project or in a folder the job's commands could write.
     * {@code path}: its real path; {@code shown}: as a person reads it; {@code role}: what it is to git ("hooks": a hooks folder, each file
     * in it a hook; "husky": the folder beside husky's "_", whose hook-named scripts its hooks run; "template": init.templateDir's hooks
     * folder, copied into each repository made; "template-settings": init.templateDir's settings file, copied the same way; "settings": a
     * settings file git reads; "program": a program a setting runs; "framework": a configuration file of a hook framework whose own hook
     * script is there; "framework-named": one of a framework a hand-written hook names by its command; "framework-folder": a framework's
     * folder of scripts or plugins). {@code key}, {@code value}, {@code in}: what sends git there and the file it stands in (the setting
     * as git lists it; "link" and its text for a .git/hooks that is a link; "framework" and its name for a framework's file, the hook
     * script that names it); {@code through}: the shell or interpreter a setting gives the script to; {@code linked}: where the path as
     * written led through a link (as a person reads it), or null; {@code top}: the working folder of its repository.
     */
    record Pointed(String path, String shown, String role, String key, String value, String in, String through, String linked, String top) { }

    /** How deep included settings files are followed (an included file's own includes, and theirs); git's own limit is ten. */
    static final int INCLUDE_DEPTH = 3;
    /** The places followed at most, together. */
    static final int POINTED_MOST = 100;
    /** A hooks folder looked at this deep, and this many entries in all (gitguard.py's FOLDER_DEPTH, ENTRIES_MOST). */
    static final int FOLDER_DEPTH = 8, ENTRIES_MOST = 1000;
    /** The files of one folder named in a job's last lines and in gitTold; the rest are counted in one line, which names the setting. */
    static final int PER_PLACE = 20;

    /** The names of git's hooks: a file with one of them in a hooks folder is run by git, or by husky's hook of the same name. */
    static final Set<String> HOOK_NAMES = Set.of("applypatch-msg", "pre-applypatch", "post-applypatch", "pre-commit", "pre-merge-commit",
            "prepare-commit-msg", "commit-msg", "post-commit", "pre-rebase", "post-checkout", "post-merge", "pre-push", "pre-receive", "update",
            "proc-receive", "post-receive", "post-update", "reference-transaction", "push-to-checkout", "pre-auto-gc", "post-rewrite",
            "sendemail-validate", "fsmonitor-watchman", "p4-changelist", "p4-prepare-changelist", "p4-post-changelist", "p4-pre-submit",
            "post-index-change");

    /** The names lint-staged reads its configuration from, at any depth (its lib/configFiles.js; gitguard.py's NAMED, held alike by a test). */
    static final List<String> LINT_STAGED = List.of("package.json", "package.yaml", "package.yml", ".lintstagedrc", ".lintstagedrc.json",
            ".lintstagedrc.yaml", ".lintstagedrc.yml", ".lintstagedrc.mjs", ".lintstagedrc.mts", ".lintstagedrc.js", ".lintstagedrc.ts",
            ".lintstagedrc.cjs", ".lintstagedrc.cts", "lint-staged.config.mjs", "lint-staged.config.mts", "lint-staged.config.js",
            "lint-staged.config.ts", "lint-staged.config.cjs", "lint-staged.config.cts");

    /**
     * A hook framework, by what its current version's own source reads: the command a hand-written hook runs it by ({@code command}),
     * what its own hook script carries ({@code own}; null: it writes none), the section of package.json or package.yaml it reads
     * ({@code section}), the files it reads at the repository's top ({@code configs}), the folders of scripts or plugins it runs from
     * there ({@code folders}, "%s" the hook's name), whether it reads its files at any depth ({@code anyDepth}) or from the folder its
     * own hook changes into and each one above it ({@code upward}), and what a file is to the person: its own hook's words
     * ({@code reads}), a hand-written hook's ({@code namedReads}; "%1$s" the hook's name, "%2$s" the file), a file of its folders'
     * ({@code folderFile}). A short, fixed list; what a hook script itself runs besides is the project's own code.
     */
    record Framework(String name, String command, Pattern own, String section, List<String> configs, List<String> folders, boolean anyDepth,
                     boolean upward, String reads, String namedReads, String folderFile) { }

    /** lefthook's names (its internal/config/loader.go): main and local, at the top and in .config, each with its five extensions. */
    private static List<String> lefthookNames() {
        List<String> out = new ArrayList<>();
        for (String n : List.of("lefthook", ".lefthook", ".config/lefthook", "lefthook-local", ".lefthook-local", ".config/lefthook-local"))
            for (String x : List.of(".yml", ".yaml", ".json", ".jsonc", ".toml")) out.add(n + x);
        return List.copyOf(out);
    }

    static final List<Framework> FRAMEWORKS = List.of(
            new Framework("pre-commit", "pre-commit", Pattern.compile("File generated by pre-commit"), null, List.of(".pre-commit-config.yaml"),
                    List.of(), false, false, "your %1$s hook runs what %2$s lists", "your %1$s hook names pre-commit, and if the hook runs it, pre-commit runs what %2$s lists", null),
            new Framework("lefthook", "lefthook", Pattern.compile("call_lefthook"), null, lefthookNames(), List.of(".lefthook/%s", ".lefthook-local/%s"),
                    false, false, "your %1$s hook runs what %2$s lists", "your %1$s hook names lefthook, and if the hook runs it, lefthook runs what %2$s lists",
                    "a file in lefthook's script folder for your %1$s hook, which it may run"),
            new Framework("husky 4", "husky", Pattern.compile("Created by Husky v4|dirname \"\\$0\"\\)/husky\\.sh"), "husky", List.of("package.json",
                    ".huskyrc", ".huskyrc.json", ".huskyrc.yaml", ".huskyrc.yml", ".huskyrc.js", ".huskyrc.cjs", "husky.config.js", "husky.config.cjs"),
                    List.of(), false, true, "your %1$s hook runs what %2$s lists", "your %1$s hook names husky, and if the hook runs it, husky runs what %2$s lists", null),
            new Framework("lint-staged", "lint-staged", null, "lint-staged", LINT_STAGED, List.of(), true, false, null,
                    "your %1$s hook names lint-staged, and if the hook runs it, lint-staged runs what %2$s lists for the files you commit", null),
            new Framework("simple-git-hooks", "simple-git-hooks", Pattern.compile("SKIP_SIMPLE_GIT_HOOKS"), "simple-git-hooks", List.of(
                    ".simple-git-hooks.cjs", ".simple-git-hooks.js", ".simple-git-hooks.mjs", "simple-git-hooks.cjs", "simple-git-hooks.js",
                    "simple-git-hooks.mjs", ".simple-git-hooks.json", "simple-git-hooks.json", "package.json"), List.of(), false, false,
                    "simple-git-hooks writes your %1$s hook from what %2$s lists the next time it runs",
                    "your %1$s hook names simple-git-hooks, and if the hook runs it, simple-git-hooks writes your hooks from what %2$s lists", null),
            new Framework("overcommit", "overcommit", Pattern.compile("Entrypoint for Overcommit hook integration"), null, List.of(".overcommit.yml",
                    ".local-overcommit.yml"), List.of(".git-hooks"), false, false, "your %1$s hook runs what %2$s lists, once you sign it with overcommit --sign",
                    "your %1$s hook names overcommit, and if the hook runs it, overcommit runs what %2$s lists once you sign it with overcommit --sign",
                    "a file in overcommit's plugin folder, which your hooks may run"));

    /** The configuration files {@code f} reads for its own hook script with {@code text}: pre-commit's own --config where the script names one. */
    static List<String> configsOf(Framework f, String text) {
        if (f.name().equals("pre-commit")) {
            Matcher m = Pattern.compile("--config[= ]([^\\s\"')]+)").matcher(text);
            if (m.find()) return List.of(m.group(1));
        }
        return f.configs();
    }

    /**
     * Whether a hook script names {@code command} in a line that is not a comment: as a word of the line wherever it stands ("exec
     * pre-commit run", "npx --no-install lint-staged", "yarn run lint-staged"), as the last part of a path
     * ("./node_modules/.bin/lint-staged"), or as the Python module of that name ("python3 -m pre_commit"). A hand-written hook that
     * runs a framework. A line that only mentions the word ("lefthook run pre-commit", a case label) is taken too: where a hook can be
     * written in any way, this names a file too many and never one too few. A longer word that holds it (my-lint-staged, husky.sh,
     * pre-commit.sh) is another name and is not taken.
     */
    static boolean namesCommand(String text, String command) {
        Pattern word = Pattern.compile("(?<![A-Za-z0-9_.-])(?:" + Pattern.quote(command) + "|" + Pattern.quote(command.replace('-', '_'))
                + ")(?![A-Za-z0-9_.-])");
        for (String line : text.split("\n")) {
            String l = line.strip().replaceFirst("(^|\\s)#.*$", "");
            if (!l.isEmpty() && word.matcher(l).find()) return true;
        }
        return false;
    }

    /** The folder husky 4's hook changes into, from husky.local.sh beside it ({@code cd "packages/app"}); the top when it names none. */
    static Path huskyFolder(String local, Path top) {
        if (local == null) return top;
        Matcher m = Pattern.compile("(?m)^cd \"([^\"]*)\"").matcher(local);
        if (!m.find()) return top;
        Path d = top.resolve(m.group(1)).normalize();
        return d.startsWith(top) ? d : top;
    }

    /** Whether package.json or package.yaml's bytes hold {@code section} at their top (a framework reads such a file for it alone). */
    static boolean holdsSection(byte[] b, String name, String section) {
        if (b == null) return false;
        if (name.equals("package.json")) {
            try { return JSON.readTree(b).has(section); } catch (IOException | RuntimeException e) { return true; }   // not JSON: cannot tell
        }
        return Pattern.compile("(?m)^[\"']?" + Pattern.quote(section) + "[\"']?\\s*:").matcher(new String(b, StandardCharsets.UTF_8)).find();
    }

    private static boolean isPackageFile(String path) {
        String n = path.substring(path.lastIndexOf('/') + 1);
        return n.equals("package.json") || n.equals("package.yaml") || n.equals("package.yml");
    }

    /** What {@code gitTold}'s {@code change} holds: one of these, nothing else (DEPLOYING_AS_A_BACKEND.md lists them). */
    static final List<String> CHANGES = List.of("changed", "made", "removed", "made-executable", "made-not-executable", "now-a-link", "now-a-folder",
            "now-a-file", "now-something-else", "now-used", "cut", "more", "unread");
    /** The fields of a {@code gitTold} entry, in their order; each entry holds path, kind, change, key, value, in and what, the rest when they apply. */
    static final List<String> TOLD_FIELDS = List.of("path", "kind", "change", "target", "cutAt", "more", "key", "value", "in", "tracked", "active", "what",
            "settings");
    /** What {@code gitTold}'s {@code kind} holds. */
    static final List<String> KINDS = List.of("hook", "hooks-file", "hooks-folder", "template-hook", "template-settings", "settings", "program",
            "framework-config", "framework-file", "framework-folder");

    /** For a test: the python that runs the helper for {@link #files} alone (a stand-in that fails), in place of the one found. */
    static volatile String pythonForFilesTests;

    /**
     * What stands at each place, read by the helper ({@code gitguard.py files}): absolute path to its reading. When the helper could not
     * run or answer, each place reads {"kind": "unread"} with why: a reading that failed is never taken for a place that is gone.
     */
    static Map<String, JsonNode> files(Path project, List<Map<String, Object>> items) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (items.isEmpty()) return out;
        String why;
        try {
            ProgramOutput.Read r = outside(project, List.of("files", SandboxRules.real(project).toString()), JSON.writeValueAsBytes(items),
                    pythonForFilesTests);
            if (!r.cutOff() && r.exit() == 0 && !r.over()) {
                JSON.readTree(r.out()).fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
                return out;
            }
            why = r.cutOff() ? "its reading did not end within " + helperMillis / 1000 + " seconds" : r.over() ? "its reading was larger than it can carry"
                    : "its reading stopped with exit " + r.exit();
        } catch (IOException | RuntimeException e) {
            why = "its reading could not be run";
        }
        for (Map<String, Object> it : items) out.put(String.valueOf(it.get("path")), JSON.createObjectNode().put("kind", "unread").put("why", why));
        return out;
    }

    private static boolean isUnread(JsonNode r) { return r != null && r.path("kind").asText().equals("unread"); }

    private static Map<String, Object> item(String path, boolean dir, boolean keep) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        if (dir) m.put("dir", true);
        if (keep) m.put("keep", true);
        return m;
    }

    /** A path in a setting as git takes it: "~/" from the person's home, absolute as it is, else from {@code base}; no link followed. */
    static Path resolve(String value, Path base, String home) {
        String v = value.strip();
        if (v.isEmpty()) return null;
        try {
            if (v.startsWith("~/")) return home == null ? null : Path.of(home).resolve(v.substring(2)).normalize();
            Path p = Path.of(v);
            return p.isAbsolute() ? p.normalize() : base.resolve(v).normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The shells and interpreters a setting may name before what it runs: the script they are given is followed, a shell command is not. */
    static final Set<String> SHELLS = Set.of("sh", "bash", "dash", "zsh", "ksh"), INTERPRETERS = Set.of("python", "python3", "node", "perl", "ruby");

    /**
     * What a setting that runs a program runs, as far as CodeZaiku follows it: {@code path}, the program git runs by its path (after a
     * "!"), or the script a shell or an interpreter is given; null for a name looked up on PATH. {@code notFollowed}: a shell command
     * (sh -c '…') or a shell function, whose program is not followed: what it runs is left to the person's reading. {@code through}: the
     * shell or interpreter that runs the script.
     */
    record Program(String path, String notFollowed, String through) { }

    static Program programOf(String key, String value) {
        String v = value.strip();
        if (v.startsWith("!")) v = v.substring(1).strip();
        if (v.matches("(?s)^[A-Za-z_][A-Za-z0-9_]*\\s*\\(\\s*\\).*")) return new Program(null, "a shell function", null);
        List<String> w = new ArrayList<>();
        for (Matcher m = Pattern.compile("'([^']*)'|\"([^\"]*)\"|(\\S+)").matcher(v); m.find(); )
            w.add(m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3));
        if (w.isEmpty()) return new Program(null, null, null);
        String first = w.get(0).substring(w.get(0).lastIndexOf('/') + 1);
        if (SHELLS.contains(first) || INTERPRETERS.contains(first)) {
            for (int i = 1; i < w.size(); i++) {
                if (w.get(i).equals("-c") || w.get(i).equals("-e")) return new Program(null, "a command given to " + first, null);
                if (!w.get(i).startsWith("-")) return new Program(w.get(i), null, first);
            }
            return new Program(null, "a command given to " + first, null);
        }
        return new Program(w.get(0).contains("/") ? w.get(0) : null, null, null);
    }

    /** A hook script read for the frameworks it names: where it stands as a person reads it, its text, its repository, and husky's local script beside it. */
    private record Script(String path, String text, Path top, String local) { }

    /**
     * The places the person's own git settings send git to, in the project or in a folder the job's commands could write: the hooks
     * folder (core.hooksPath, or a .git/hooks that is a link; a path through a link followed to its real place when that lies in the
     * project or a folder the job could write), husky's scripts beside its "_", init.templateDir's hooks and settings file, every
     * include.path and includeIf path (followed to INCLUDE_DEPTH), the programs settings run by a path (and the scripts a shell or an
     * interpreter in them is given), and the files and folders of the hook frameworks a hook script is (or names by its command). From
     * the settings of each repository in {@code s} with a working folder, and the person's own (global) settings. {@code named}: the
     * files of the project the search noted by lint-staged's names. {@code read}: filled with the readings made here.
     */
    static List<Pointed> pointed(Path project, State s, Map<String, JsonNode> read, Collection<String> named) {
        Path real = SandboxRules.real(project);
        List<Path> writable = writable(project);
        Map<String, String> login = Sandbox.loginEnv();
        String home = login.get("HOME") == null ? null : SandboxRules.real(Path.of(login.get("HOME"))).toString();   // the person's: links in it followed
        record Cfg(String label, Path dir, byte[] bytes, Path top, int depth, boolean global) { }
        List<Cfg> level = new ArrayList<>();
        Map<String, Path> tops = new LinkedHashMap<>();   // each repository's git folder, its working folder
        for (String g : s.gitdirs()) {
            if (!g.equals(".git") && !g.endsWith("/.git")) continue;
            Path top = g.equals(".git") ? real : real.resolve(g.substring(0, g.length() - "/.git".length()));
            tops.put(g, top);
            for (String f : List.of("config", "config.worktree")) {
                Entry e = s.entries().get(g + "/" + f);
                if (e != null && e.kind().equals("file") && e.bytes() != null) level.add(new Cfg(g + "/" + f, real.resolve(g), e.bytes(), top, 0, false));
            }
        }
        // the person's own settings: GIT_CONFIG_GLOBAL, or ~/.gitconfig and git's file under XDG_CONFIG_HOME (~/.config)
        List<String> globals = new ArrayList<>();
        String given = login.get("GIT_CONFIG_GLOBAL");
        if (given != null && !given.isBlank()) globals.add(given);
        else if (home != null) {
            globals.add(Path.of(home, ".gitconfig").toString());
            String xdg = login.get("XDG_CONFIG_HOME");
            globals.add((xdg != null && !xdg.isBlank() ? Path.of(xdg) : Path.of(home, ".config")).resolve("git/config").toString());
        }
        List<Map<String, Object>> want = new ArrayList<>();
        // by their real paths (a ~/.gitconfig that is a link to a dotfiles folder is common): the person's own, which no job writes
        List<String> realGlobals = new ArrayList<>();
        for (String g : globals) if (Path.of(g).isAbsolute()) realGlobals.add(SandboxRules.real(Path.of(g)).toString());
        for (String g : realGlobals) want.add(item(g, false, true));
        Map<String, JsonNode> got = files(project, want);
        for (String g : realGlobals) {
            byte[] b = bytesOf(got.get(g));
            if (b != null) level.add(new Cfg(g, Path.of(g).getParent(), b, real, 0, true));
        }
        List<Pointed> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<Path> hooked = new HashSet<>();   // the repositories (working folders) whose hooks a core.hooksPath sends elsewhere
        boolean hookedAll = false;            // a global core.hooksPath: every repository's
        while (!level.isEmpty() && out.size() < POINTED_MOST) {
            List<Path> includes = new ArrayList<>(), written = new ArrayList<>();   // each included file's real path, and its path as written
            List<Cfg> from = new ArrayList<>();
            for (Cfg c : level) {
                Map<String, List<String>> m = list(c.bytes());
                if (m == null) continue;
                String in = shown(real, c.label());
                for (Map.Entry<String, List<String>> e : m.entrySet()) {
                    String k = e.getKey();
                    for (String v : e.getValue()) {
                        Path p = null;
                        String role = null, through = null;
                        if (k.equals("core.hookspath")) {
                            p = resolve(v, c.top(), home);
                            role = "hooks";
                            if (c.global()) hookedAll = true; else hooked.add(c.top());
                        } else if (k.equals("init.templatedir")) {
                            Path t = v.strip().startsWith("~/") || Path.of(v.strip()).isAbsolute() ? resolve(v, c.top(), home) : null;
                            if (t != null) {
                                // git copies the template's settings file too, into each repository it makes: followed as a settings file is
                                Pointed ts = place(real, writable, t.resolve("config"), "template-settings", k, v, in, null, c.top());
                                if (ts != null && seen.add("template-settings:" + ts.path())) out.add(ts);
                                p = t.resolve("hooks");
                            }
                            role = "template";
                        } else if (k.equals("include.path") || k.startsWith("includeif.") && k.endsWith(".path")) {
                            p = resolve(v, c.dir(), home);
                            role = "settings";
                            Path r = p == null ? null : SandboxRules.real(p);   // read where it lies, through a link as git reads it
                            if (r != null && c.depth() < INCLUDE_DEPTH && seen.add("read:" + r)) { includes.add(r); written.add(p); from.add(c); }
                        } else if (runs(k, List.of(v))) {
                            Program prog = programOf(k, v);
                            if (prog.path() != null) { p = resolve(prog.path(), c.top(), home); role = "program"; through = prog.through(); }
                        }
                        if (p == null || role == null) continue;
                        Pointed pt = place(real, writable, p, role, k, v, in, through, c.top());
                        if (pt == null || !seen.add(role + ":" + pt.path())) continue;
                        out.add(pt);
                        Path at = Path.of(pt.path());
                        if (role.equals("hooks") && at.getFileName() != null && at.getFileName().toString().equals("_") && at.getParent() != null) {
                            Pointed husky = place(real, writable, at.getParent(), "husky", k, v, in, null, c.top());
                            if (husky != null && seen.add("husky:" + husky.path())) out.add(husky);
                        }
                    }
                }
            }
            // the next level: the settings files included, read the safe way, each read from where it lies (followed wherever it lies)
            List<Map<String, Object>> next = new ArrayList<>();
            for (Path p : includes) next.add(item(p.toString(), false, true));
            Map<String, JsonNode> r = files(project, next);
            read.putAll(r);
            level = new ArrayList<>();
            for (int i = 0; i < includes.size(); i++) {
                byte[] b = bytesOf(r.get(includes.get(i).toString()));
                Cfg c = from.get(i);
                // its own relative includes from its folder as written, as git takes them
                if (b != null) level.add(new Cfg(includes.get(i).toString(), written.get(i).getParent(), b, c.top(), c.depth() + 1, c.global()));
            }
        }
        // a repository whose hooks no core.hooksPath sends elsewhere runs those in its .git/hooks: where that is a link, git follows it
        for (Map.Entry<String, Path> t : tops.entrySet()) {
            if (hookedAll || hooked.contains(t.getValue())) continue;
            Entry link = s.entries().get(t.getKey() + "/hooks");
            if (link == null || !link.kind().equals("link") || link.target() == null) continue;
            Path p = resolve(link.target(), real.resolve(t.getKey()), null);   // a link's text has no "~"
            Pointed pt = p == null ? null : place(real, writable, p, "hooks", "link", link.target(), t.getKey() + "/hooks", null, t.getValue());
            if (pt != null && seen.add("hooks:" + pt.path())) out.add(pt);
        }
        // the hooks folders read now (each hook script's bytes kept, and husky 4's local script beside it, to tell the framework)
        Set<String> scriptNames = new TreeSet<>(HOOK_NAMES);
        scriptNames.add("husky.local.sh");
        List<Map<String, Object>> folders = new ArrayList<>();
        for (Pointed p : out) if (isFolder(p)) { Map<String, Object> it = item(p.path(), true, false); it.put("scripts", scriptNames); folders.add(it); }
        read.putAll(files(project, folders));
        // the hook scripts: of each hooks folder, and of each repository's own .git/hooks where no core.hooksPath sends git elsewhere
        List<Script> scripts = new ArrayList<>();
        for (Pointed p : out) {
            if (!p.role().equals("hooks") && !p.role().equals("husky")) continue;
            Map<String, JsonNode> es = entries(read.get(p.path()));
            for (Map.Entry<String, JsonNode> e : es.entrySet()) {
                byte[] b = bytesOf(e.getValue());
                if (b == null || e.getKey().endsWith("husky.local.sh")) continue;
                String folder = e.getKey().contains("/") ? e.getKey().substring(0, e.getKey().lastIndexOf('/') + 1) : "";
                byte[] local = bytesOf(es.get(folder + "husky.local.sh"));
                scripts.add(new Script(p.shown() + "/" + e.getKey(), new String(b, StandardCharsets.UTF_8), Path.of(p.top()),
                        local == null ? null : new String(local, StandardCharsets.UTF_8)));
            }
        }
        for (Map.Entry<String, Path> t : tops.entrySet()) {
            if (hookedAll || hooked.contains(t.getValue())) continue;
            Entry localEntry = s.entries().get(t.getKey() + "/hooks/husky.local.sh");
            String local = localEntry == null || localEntry.bytes() == null ? null : new String(localEntry.bytes(), StandardCharsets.UTF_8);
            for (Map.Entry<String, Entry> e : s.entries().entrySet()) {
                String path = e.getKey();
                if (!path.startsWith(t.getKey() + "/hooks/") || path.endsWith(".sample") || e.getValue().bytes() == null) continue;
                scripts.add(new Script(path, new String(e.getValue().bytes(), StandardCharsets.UTF_8), t.getValue(), local));
            }
        }
        // the frameworks each hook script is, or names by its command, and their files and folders
        for (Script sc : scripts) {
            String hook = sc.path().substring(sc.path().lastIndexOf('/') + 1);
            if (!HOOK_NAMES.contains(hook)) continue;
            for (Framework f : FRAMEWORKS) {
                boolean own = f.own() != null && f.own().matcher(sc.text()).find();
                if (!own && !namesCommand(sc.text(), f.command())) continue;
                String role = own ? "framework" : "framework-named";
                Set<Path> files = new LinkedHashSet<>();
                if (f.anyDepth()) {
                    // every file of this repository so named, at any depth (not those of a repository inside it), as the framework reads them
                    for (String n : named == null ? List.<String>of() : named) {
                        Path abs = real.resolve(n);
                        if (abs.startsWith(sc.top()) && deepestTop(abs, tops.values()).equals(sc.top())) files.add(abs);
                    }
                    for (String c : f.configs()) files.add(sc.top().resolve(c));
                } else if (f.upward() && own) {
                    // from the folder the hook changes into, and each folder above it, up to the repository's top
                    for (Path d = huskyFolder(sc.local(), sc.top()); d != null && d.startsWith(sc.top()); d = d.getParent())
                        for (String c : f.configs()) files.add(d.resolve(c));
                } else {
                    for (String c : own ? configsOf(f, sc.text()) : f.configs()) files.add(sc.top().resolve(c));
                }
                for (Path file : files) {
                    Pointed pt = place(real, writable, file, role, "framework", f.name(), sc.path(), null, sc.top());
                    if (pt != null && seen.add("framework:" + f.name() + ":" + pt.path())) out.add(pt);
                }
                for (String folder : f.folders()) {
                    Pointed pt = place(real, writable, sc.top().resolve(folder.formatted(hook)), "framework-folder", "framework", f.name(), sc.path(), null, sc.top());
                    if (pt != null && seen.add("framework-folder:" + pt.path())) out.add(pt);
                }
            }
        }
        return out;
    }

    /** The working folder of the deepest repository that holds {@code abs}. */
    private static Path deepestTop(Path abs, Collection<Path> tops) {
        Path best = null;
        for (Path t : tops) if (abs.startsWith(t) && (best == null || t.getNameCount() > best.getNameCount())) best = t;
        return best == null ? abs.getRoot() : best;
    }

    private static boolean isFolder(Pointed p) {
        return p.role().equals("hooks") || p.role().equals("husky") || p.role().equals("template") || p.role().equals("framework-folder");
    }

    private static boolean isFramework(Pointed p) { return p.role().equals("framework") || p.role().equals("framework-named"); }

    private static String shown(Path real, String path) {
        return path.startsWith("/") && Path.of(path).startsWith(real) ? real.relativize(Path.of(path)).toString().replace(File.separatorChar, '/') : path;
    }

    /**
     * A place a setting sends git to, as git reaches it: a path through a link followed to its real place, once, and taken where that lies
     * in the project or a folder the job's commands could write; null elsewhere.
     */
    private static Pointed place(Path real, List<Path> writable, Path p, String role, String key, String value, String in, String through, Path top) {
        Path r = SandboxRules.real(p);
        if (!(r.startsWith(real) || inside(r, writable))) return null;
        String linked = throughLink(real, writable, p) ? shown(real, r.toString()) : null;
        return new Pointed(r.toString(), shown(real, r.toString()), role, key, value, in, through, linked, top.toString());
    }

    /**
     * Whether the path as written goes through a link that lies in the project or a folder the job's commands could write: the one a
     * person reads about. A link of the system's on the way (macOS's /var, its /tmp) is followed and not counted.
     */
    private static boolean throughLink(Path real, List<Path> writable, Path p) {
        Path cur = p.toAbsolutePath().getRoot();
        if (cur == null) return false;
        boolean linked = false;
        for (Path c : p.toAbsolutePath().normalize()) {
            Path next = cur.resolve(c.toString());
            if (Files.isSymbolicLink(next)) {
                if (next.startsWith(real) || inside(next, writable)) linked = true;
                next = SandboxRules.real(next);
            }
            cur = next;
        }
        return linked;
    }

    private static byte[] bytesOf(JsonNode n) {
        if (n == null || !n.path("kind").asText().equals("file") || !n.has("b64")) return null;
        try { return Base64.getDecoder().decode(n.path("b64").asText()); } catch (IllegalArgumentException e) { return null; }
    }

    /**
     * The readings of {@code pointed} not read yet: each place (a folder with everything in it), a settings file with its bytes, and a
     * package.json or package.yaml a framework reads with its bytes (to see whether it holds the framework's section).
     */
    static Map<String, JsonNode> readPointed(Path project, List<Pointed> pointed, Map<String, JsonNode> already) {
        List<Map<String, Object>> want = new ArrayList<>();
        Set<String> asked = new HashSet<>();
        for (Pointed p : pointed) {
            if (already.containsKey(p.path()) || !asked.add(p.path())) continue;
            want.add(item(p.path(), isFolder(p), p.role().equals("settings") || p.role().equals("template-settings")
                    || isFramework(p) && isPackageFile(p.path())));
        }
        Map<String, JsonNode> out = new LinkedHashMap<>(already);
        out.putAll(files(project, want));
        return out;
    }

    /** A change as gitTold holds it ({@link #CHANGES}), with a link's target, and what a thing that is not a file is ("a named pipe"). */
    record Change(String code, String target, String type) {
        Change(String code, String target) { this(code, target, null); }
    }

    /** One reading against another: what changed, by its code; null when they are the same. Readings that failed are not compared here. */
    private static Change changeOf(JsonNode was, JsonNode is) {
        String a = was == null ? "missing" : was.path("kind").asText("missing"), b = is == null ? "missing" : is.path("kind").asText("missing");
        String target = is == null ? null : is.path("target").asText(null);
        if (!a.equals(b)) {
            if (a.equals("missing")) return new Change("made", b.equals("link") ? target : null, b.equals("other") ? otherWords(is) : null);
            if (b.equals("missing")) return new Change("removed", null);
            return switch (b) {
                case "link" -> new Change("now-a-link", target);
                case "dir" -> new Change("now-a-folder", null);
                case "file" -> new Change("now-a-file", null);
                default -> new Change("now-something-else", null, otherWords(is));
            };
        }
        if (b.equals("link")) return was.path("target").asText().equals(is.path("target").asText()) ? null : new Change("now-a-link", target);
        if (!b.equals("file")) return null;
        if (was.path("size").asLong() != is.path("size").asLong() || !was.path("sha").asText().equals(is.path("sha").asText())
                || was.path("mtime").asLong() != is.path("mtime").asLong()) return new Change("changed", null);
        if (was.path("mode").asInt() != is.path("mode").asInt())
            return new Change((is.path("mode").asInt() & 0111) != 0 ? "made-executable" : "made-not-executable", null);
        return null;
    }

    /** What a reading that is not a file, a folder or a link is, in a person's words ("a named pipe"). */
    private static String otherWords(JsonNode r) { return r == null ? "something that is not a file" : r.path("type").asText("something that is not a file"); }

    /** A change in the words of a line. */
    private static String changeWords(Change c, String role) {
        return switch (c.code()) {
            case "made" -> c.target() == null ? "made" : "made, a link to " + c.target();
            case "now-a-link" -> "now a link to " + c.target();
            case "now-a-folder" -> "now a folder";
            case "now-a-file" -> "now a file";
            case "now-something-else" -> "now " + (c.type() != null ? c.type() : "something that is not a file");
            case "made-executable" -> "made executable";
            case "made-not-executable" -> "made not executable";
            case "unread" -> "not read";
            case "now-used" -> role.equals("settings") ? "now read by git" : role.equals("program") ? "now run by git" : "now used by git";
            default -> c.code();
        };
    }

    /** Whether the place still stands for git to use after the change (a file, or a link). */
    private static boolean stands(Change c) {
        return !c.code().equals("removed") && !c.code().equals("now-a-folder") && !c.code().equals("now-something-else");
    }

    /** When git runs a hook named {@code base}: "whenever you commit here", from {@link #hookWhen}'s words. */
    private static String trigger(String base) {
        String w = hookWhen(base);
        if (w.startsWith("git will run it ")) return w.substring("git will run it ".length());
        return base.equals("sendemail-validate") ? "before git send-email sends each patch" : "when it reaches that step here";
    }

    /** Whether git runs what a reading shows as a hook: a file it may execute, or a link (git runs what it leads to). */
    private static boolean runnable(JsonNode r) {
        if (r == null) return false;
        String k = r.path("kind").asText("missing");
        return k.equals("link") || k.equals("file") && (r.path("mode").asInt() & 0111) != 0;
    }

    /** What git does NOW with a file of a hooks folder, from what stood there before ({@code was}) and stands now ({@code is}). */
    private static String hookNow(String role, String n, Change c, JsonNode was, JsonNode is) {
        String base = n.contains("/") ? n.substring(n.lastIndexOf('/') + 1) : n;
        boolean hook = !n.contains("/") && HOOK_NAMES.contains(base);
        String kind = is == null ? "missing" : is.path("kind").asText("missing");
        boolean stands = kind.equals("file") || kind.equals("link");
        if (kind.equals("other")) {   // a pipe, a socket, a device: said as what it is
            if (role.equals("hooks") && hook) return "your " + base + " hook: git " + (runnable(was) ? "no longer runs it " : "does not run it ") + trigger(base)
                    + ", because it is " + otherWords(is);
            return otherWords(is) + " in the folder of " + (role.equals("template") ? "the hooks git copies into the repositories you make" : "your hooks");
        }
        if (role.equals("template"))
            return stands ? "git copies it into every repository you make with git init or git clone from now on" + (hook ? ", as its " + base + " hook" : "")
                    : "git no longer copies it into the repositories you make";
        if (role.equals("husky"))   // husky's hook runs the script with sh, whatever its mode
            return stands ? "husky's " + base + " hook runs it " + trigger(base) : "husky's " + base + " hook no longer runs it " + trigger(base) + ", because it is gone";
        if (!hook) return stands ? "a file in the folder of your hooks, which they may run" : "a file in the folder of your hooks, gone";
        String your = "your " + base + " hook: ";
        if (runnable(is)) return your + (kind.equals("link") ? "git will run what the link leads to " : "git will run it ") + trigger(base);
        String why = kind.equals("missing") ? "it is gone" : kind.equals("file") ? "it is not executable" : kind.equals("dir") ? "it is a folder now"
                : "it is not a file";
        return your + (runnable(was) ? "git no longer runs it " : "git does not run it ") + trigger(base) + ", because " + why;
    }

    /** Whether git uses the file now, for gitTold's {@code active}: null where the question has no answer (a link, a file a hook may run). */
    private static Boolean activeOf(String role, String n, JsonNode is, Pointed p) {
        String kind = is == null ? "missing" : is.path("kind").asText("missing");
        boolean file = kind.equals("file");
        switch (role) {
            case "hooks" -> {
                if (n == null || n.contains("/") || !HOOK_NAMES.contains(n)) return null;
                if (kind.equals("link")) return null;
                return file && (is.path("mode").asInt() & 0111) != 0;
            }
            case "husky" -> { return kind.equals("link") ? null : file; }
            case "template" -> { return kind.equals("link") ? null : file; }
            case "framework-folder" -> { return null; }
            case "program" -> {
                if (kind.equals("link")) return p.through() != null ? Boolean.TRUE : null;
                return file && (p.through() != null || (is.path("mode").asInt() & 0111) != 0);
            }
            default -> { return file; }   // a settings file git reads, a template's settings git copies, a framework's file read
        }
    }

    /** What {@code gitTold}'s {@code tracked} holds: how git stands to the file, present when that is known. */
    static final List<String> TRACKED = List.of("tracked", "untracked", "ignored", "git-folder", "outside");

    /** For a test: the command that stands for git when {@link #tracking} asks it (one that fails), in place of git. */
    static volatile List<String> gitForTrackingTests;

    /** What git said of the files of one repository: "tracked", "ignored" or "untracked" for each; or, where it could not say, why. */
    record Tracking(Map<String, String> of, String failed) { }

    /**
     * What git tracks of {@code rels} (paths in the repository whose working folder is {@code top}): "tracked" (in its index), "ignored"
     * (by the repository's own ignore rules: its .gitignore files and .git/info/exclude, with no global or home ignore file, nor any
     * settings of a home or the system, in the question), or "untracked". Asked of git in the job's sandbox (CodeZaiku runs no git in the
     * project outside it), its file monitor and hooks off, each question held to 10 seconds.
     */
    static Tracking tracking(Path project, Path top, Collection<String> rels) {
        Map<String, String> out = new HashMap<>();
        if (rels.isEmpty()) return new Tracking(out, null);
        try {
            Set<String> tracked = new HashSet<>(), ignored = new HashSet<>();
            for (String what : List.of("ls-files", "check-ignore")) {
                // check-ignore takes its paths on its input to answer with NULs between them (-z only with --stdin)
                List<String> cmd = new ArrayList<>(gitForTrackingTests != null ? gitForTrackingTests : List.of("git"));
                cmd.addAll(List.of("-C", top.toString(), "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", "-c", "core.excludesFile=/dev/null",
                        what, "-z"));
                if (what.equals("check-ignore")) cmd.addAll(List.of("--no-index", "--stdin"));
                else { cmd.add("--"); cmd.addAll(rels); }
                // no settings of a home or of the system: the job's home is not the person's, and only the repository's own rules are asked
                Process p = Sandbox.in(project).fixed().named("git " + what + " (CodeZaiku, what git tracks of what it names)")
                        .env(m -> { m.put("GIT_CONFIG_GLOBAL", "/dev/null"); m.put("GIT_CONFIG_NOSYSTEM", "1"); }).command(cmd).start();
                byte[] in = what.equals("check-ignore") ? (String.join("\0", rels) + "\0").getBytes(StandardCharsets.UTF_8) : new byte[0];
                Thread.ofVirtual().start(() -> { try (var o = p.getOutputStream()) { o.write(in); } catch (IOException e) { /* ended */ } });
                ProgramOutput.Read r = ProgramOutput.within(p, TRACKING_MILLIS);
                if (r.cutOff()) return new Tracking(null, "it did not answer within " + TRACKING_MILLIS / 1000 + " seconds");
                if (r.exit() > 1 || r.over()) return new Tracking(null, "it stopped with exit " + r.exit());
                for (String n : new String(r.out(), StandardCharsets.UTF_8).split("\0")) if (!n.isEmpty()) (what.equals("ls-files") ? tracked : ignored).add(n);
            }
            for (String rel : rels) out.put(rel, tracked.contains(rel) ? "tracked" : ignored.contains(rel) ? "ignored" : "untracked");
            return new Tracking(out, null);
        } catch (IOException | RuntimeException e) {
            return new Tracking(null, "it could not be run");
        }
    }

    /** How long each of the two questions to git about what it tracks may take. */
    static final int TRACKING_MILLIS = 10_000;

    /** How a place stands to git's record, in the words of a line: only what holds for the person's git as for the job's. */
    private static String trackWords(String t) {
        if (t == null) return "";
        return switch (t) {
            case "tracked" -> "; git tracks it";
            case "ignored" -> "; this repository's ignore rules leave it out of git status";
            case "untracked" -> "; git does not track it";
            case "git-folder" -> "; in a git folder: git status and git diff never show it";
            default -> "; outside the project: git here does not show it";
        };
    }

    /** One told place: its line (what git does now, the setting that sends git there, then {@code after}), and its entry for gitTold. */
    private record Told(String path, String kind, Change change, String what, Pointed by, List<String> settings, String after, String real,
                        Boolean active, Integer more) {
        Told(String path, String kind, Change change, String what, Pointed by) { this(path, kind, change, what, by, null, "", null, null, null); }
    }

    /** The settings that changed between two versions of a settings file, in the words of gitPutBack's lines. */
    private static List<String> settingsSaid(JsonNode was, JsonNode is, boolean template) {
        List<String> said = new ArrayList<>();
        Map<String, List<String>> before = was == null || bytesOf(was) == null ? new LinkedHashMap<>() : list(bytesOf(was));
        Map<String, List<String>> nowKeys = bytesOf(is) == null ? null : list(bytesOf(is));
        if (before == null) before = new LinkedHashMap<>();
        if (nowKeys == null) return said;
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(nowKeys.keySet());
        for (String k : keys) {
            List<String> x = before.getOrDefault(k, List.of()), y = nowKeys.getOrDefault(k, List.of());
            if (x.equals(y)) continue;
            if (y.isEmpty()) { said.add(k + " (removed)"); continue; }
            String v = y.get(y.size() - 1), what = explain(k, v);
            if (what != null && template) what = what.replaceAll("\\bhere\\b", "in such a repository");   // it runs in the repositories made from it
            String w = k + " = " + words(v, 200) + (x.isEmpty() ? " (added)" : " (changed)");
            Program prog = runs(k, List.of(v)) ? programOf(k, v) : null;
            String left = prog != null && prog.notFollowed() != null ? " (CodeZaiku does not follow what " + prog.notFollowed() + " runs: read it yourself)" : "";
            said.add((what == null ? w : w + ": " + what) + left);
        }
        return said;
    }

    /**
     * At the job's end: each place the person's own settings send git to (at the start or now) that the job's commands changed, made or
     * took away, named in the last lines with what git does with it now, whether git tracks it, and listed in {@code j.told}. Nothing is
     * put back: these are the person's own files. An included settings file and a template's settings file are compared setting by
     * setting, a framework's file whole. A folder names its first PER_PLACE files and counts the rest; one past its bounds says where its
     * look stopped; a place that could not be read says so. {@code now}: the end's search. Must hold the job's lock.
     */
    private static void toldEnd(Job j, Gits now) {
        if (j.pointedStart == null) return;
        Set<String> named = new TreeSet<>();
        if (j.startGits != null && j.startGits.named() != null) named.addAll(j.startGits.named());
        if (now != null && now.named() != null) named.addAll(now.named());
        Map<String, JsonNode> readNow = new LinkedHashMap<>();
        List<Pointed> nowPointed = pointed(j.project, j.start, readNow, named);
        Map<String, Pointed> all = new LinkedHashMap<>();
        for (Pointed p : j.pointedStart) all.putIfAbsent(p.role() + ":" + p.key() + ":" + p.value() + ":" + p.path(), p);
        for (Pointed p : nowPointed) all.putIfAbsent(p.role() + ":" + p.key() + ":" + p.value() + ":" + p.path(), p);
        if (all.isEmpty()) return;
        Map<String, JsonNode> after = readPointed(j.project, new ArrayList<>(all.values()), readNow);
        List<Told> told = new ArrayList<>();
        Set<String> framed = new HashSet<>();
        Map<String, List<Pointed>> frameworkFiles = new LinkedHashMap<>();   // a framework's file, by its path: every framework that reads it
        for (Pointed p : all.values()) {
            JsonNode was = j.readStart.get(p.path()), is = after.get(p.path());
            boolean noted = j.readStart.containsKey(p.path());   // a place a setting sends git to only now: what stands there is new to git
            if (isFramework(p)) { frameworkFiles.computeIfAbsent(p.path(), k -> new ArrayList<>()).add(p); continue; }
            // a reading that failed: said as one, never as a change
            if (isUnread(is) || noted && isUnread(was)) {
                if (isUnread(is) && noted && isUnread(was)) continue;
                if (framed.add("unread:" + p.path()))
                    told.add(new Told(p.shown(), isFolder(p) ? (p.role().equals("framework-folder") ? "framework-folder" : "hooks-folder") : kindOf(p),
                            new Change("unread", null), "CodeZaiku could not read it " + (isUnread(is) ? "at this job's end" : "when this job began")
                            + ", so it cannot say what the job changed there", p));
                continue;
            }
            switch (p.role()) {
                case "hooks", "husky", "template", "framework-folder" -> {
                    String of = p.role().equals("template") ? "the folder of the hooks git copies into the repositories you make"
                            : p.role().equals("framework-folder") ? p.value() + "'s folder" : "the folder of your hooks";
                    String folderKind = p.role().equals("framework-folder") ? "framework-folder" : "hooks-folder";
                    Change folder = noted ? changeOf(was, is) : null;
                    if (folder != null && !folder.code().equals("changed"))
                        told.add(new Told(p.shown(), folderKind, folder, stands(folder) ? of : of + ": gone, so " + (p.role().equals("template")
                                ? "git copies none of them now" : p.role().equals("framework-folder") ? p.value() + " runs none of them now"
                                : "git runs none of the hooks in it now"), p));
                    for (JsonNode r : new JsonNode[]{was, is}) {   // a folder larger than the look: where it stopped, said (a change past it is not seen)
                        if (r != null && r.path("more").asBoolean(false) && framed.add("cut:" + p.path()))
                            told.add(new Told(p.shown(), folderKind, new Change("cut", r.path("cut").asText("")), "CodeZaiku compares up to " + ENTRIES_MOST
                                    + " entries of " + of + " (" + p.shown() + "), " + FOLDER_DEPTH + " folders deep; it stopped at " + p.shown() + "/"
                                    + r.path("cut").asText("") + ", and any change this job made past that point was not looked at.", p));
                    }
                    Map<String, JsonNode> a = entries(was), b = entries(is);
                    // the hooks git runs first (a file at the folder's top with a hook's name), then the rest, each in name order
                    Set<String> both = new TreeSet<>(a.keySet());
                    both.addAll(b.keySet());
                    List<String> names = new ArrayList<>(both);
                    names.sort(Comparator.comparing((String n) -> !(!n.contains("/") && HOOK_NAMES.contains(n))).thenComparing(n -> n));
                    List<Told> files = new ArrayList<>();
                    for (String n : names) {
                        String base = n.contains("/") ? n.substring(n.lastIndexOf('/') + 1) : n;
                        if (p.role().equals("husky") && (n.contains("/") || !HOOK_NAMES.contains(base) || n.startsWith("_"))) continue;   // only husky's own scripts
                        if (isUnread(b.get(n)) || isUnread(a.get(n))) {
                            if (noted && !(isUnread(b.get(n)) && isUnread(a.get(n))))
                                files.add(new Told(p.shown() + "/" + n, entryKind(p, n), new Change("unread", null), "CodeZaiku could not read it "
                                        + (isUnread(b.get(n)) ? "at this job's end" : "when this job began") + ", so it cannot say what the job changed there",
                                        p, null, "", p.path() + "/" + n, null, null));
                            continue;
                        }
                        Change c = noted ? changeOf(a.get(n), b.get(n)) : b.containsKey(n) ? new Change("now-used", null) : null;
                        if (c == null) continue;
                        // a folder in the hooks folder runs nothing itself: its files have their own lines (a hook's name that is a folder now is said)
                        if ((!HOOK_NAMES.contains(base) || n.contains("/")) && (isDir(a.get(n)) || a.get(n) == null) && (isDir(b.get(n)) || b.get(n) == null)) continue;
                        String what = p.role().equals("framework-folder") ? String.format(frameworkNamed(p.value()).folderFile(), hookOf(p))
                                : hookNow(p.role(), n, c, noted ? a.get(n) : null, b.get(n));
                        files.add(new Told(p.shown() + "/" + n, entryKind(p, n), c, what, p, null, "", p.path() + "/" + n,
                                activeOf(p.role(), n, b.get(n), p), null));
                    }
                    told.addAll(files.subList(0, Math.min(PER_PLACE, files.size())));
                    if (files.size() > PER_PLACE) {   // the rest counted in one line, which names the setting that sends git there
                        int rest = files.size() - PER_PLACE;
                        told.add(new Told(p.shown(), folderKind, new Change("more", null), rest + " more file" + (rest == 1 ? "" : "s")
                                + " there that this job changed, made or took away", p, null, "", null, null, rest));
                    }
                }
                case "settings", "template-settings" -> {
                    boolean template = p.role().equals("template-settings");
                    Change c = noted ? changeOf(was, is) : is != null && is.path("kind").asText().equals("file") ? new Change("now-used", null) : null;
                    if (c == null) continue;
                    List<String> said = stands(c) ? settingsSaid(was, is, template) : new ArrayList<>();
                    String what = template ? (stands(c) ? "git copies its settings into every repository you make with git init or git clone from now on"
                            : "git no longer copies settings from it into the repositories you make")
                            : stands(c) ? "git reads it as settings of this repository" : "git no longer reads it as settings, though the setting that names it stays";
                    String tail = !stands(c) ? "" : said.isEmpty() ? (c.code().equals("changed") ? "; its settings are the same" : "") : "; it now says:";
                    told.add(new Told(p.shown(), template ? "template-settings" : "settings", c, what, p, said, tail, null, activeOf(p.role(), null, is, p), null));
                }
                default -> {
                    Change c = noted ? changeOf(was, is) : is != null && !is.path("kind").asText().equals("missing") ? new Change("now-used", null) : null;
                    if (c == null) continue;
                    String explained = explain(p.key(), p.value());
                    String by = p.through() != null ? "the script that " + settingWords(p) + " gives to " + p.through() : "the program that " + settingWords(p) + " names";
                    // what git does now: a script given to a shell or an interpreter runs whatever its mode; a program by its path, when executable
                    String kind = is == null ? "missing" : is.path("kind").asText("missing");
                    String why = kind.equals("missing") ? "it is gone" : kind.equals("dir") ? "it is a folder now" : kind.equals("other") ? "it is " + otherWords(is)
                            : !kind.equals("file") && !kind.equals("link") ? "it is not a file" : p.through() == null && !runnable(is) ? "it is not executable" : null;
                    String what = why == null ? by + (explained == null ? "" : ": " + explained)
                            : by + ": git " + (noted && (p.through() != null ? was != null && was.path("kind").asText().matches("file|link") : runnable(was))
                            ? "can no longer" : "cannot") + " run it, because " + why;
                    told.add(new Told(p.shown(), "program", c, what, p, null, "", null, activeOf("program", null, is, p), null));
                }
            }
        }
        // a framework's file: one line, every framework that reads it named (a package file for the frameworks whose section it holds, before or after)
        for (List<Pointed> ps : frameworkFiles.values()) {
            Pointed p = ps.get(0);
            JsonNode was = j.readStart.get(p.path()), is = after.get(p.path());
            boolean noted = j.readStart.containsKey(p.path());
            Change c;
            if (isUnread(is) || noted && isUnread(was)) {
                if (isUnread(is) && noted && isUnread(was)) continue;
                c = new Change("unread", null);
            } else {
                c = noted ? changeOf(was, is) : is != null && is.path("kind").asText().equals("file") ? new Change("now-used", null) : null;
            }
            if (c == null) continue;
            String name = p.path().substring(p.path().lastIndexOf('/') + 1);
            List<String> whats = new ArrayList<>(), names = new ArrayList<>(), ins = new ArrayList<>();
            for (Pointed q : ps) {
                Framework f = frameworkNamed(q.value());
                String sec = isPackageFile(q.path()) ? f.section() : null;
                if (sec != null && !c.code().equals("unread") && !holdsSection(bytesOf(was), name, sec) && !holdsSection(bytesOf(is), name, sec)) continue;
                if (names.contains(f.name())) continue;
                String hook = q.in().substring(q.in().lastIndexOf('/') + 1);
                boolean own = q.role().equals("framework");
                String file = sec == null ? "this file" : "its \"" + sec + "\" section";
                String w = stands(c) || c.code().equals("unread") ? String.format(own ? f.reads() : f.namedReads(), hook, file)
                        : f.name().equals("simple-git-hooks") ? "simple-git-hooks no longer finds this file the next time it runs"
                        : "your " + hook + " hook " + (own ? "runs " : "names ") + f.name() + ", which no longer finds this file";
                whats.add(w + " (" + f.name() + ", named by " + q.in() + ")");
                names.add(f.name());
                if (!ins.contains(q.in())) ins.add(q.in());
            }
            if (whats.isEmpty()) continue;
            Pointed by = new Pointed(p.path(), p.shown(), p.role(), p.key(), String.join(", ", names), String.join(", ", ins), null, p.linked(), p.top());
            String what = c.code().equals("unread") ? "CodeZaiku could not read it " + (isUnread(is) ? "at this job's end" : "when this job began")
                    + ", so it cannot say what the job changed there; " + String.join("; ", whats) : String.join("; ", whats);
            told.add(new Told(p.shown(), "framework-config", c, what, by, null, "", null, c.code().equals("unread") ? null : activeOf("framework", null, is, p), null));
        }
        if (told.isEmpty()) return;
        List<Told> cuts = told.stream().filter(t -> t.change().code().equals("cut")).toList();
        // how git stands to each: by its real path (git refuses a path through a link), asked of the repository it lies in
        Path realProject = SandboxRules.real(j.project);
        Map<Told, String> track = new HashMap<>();
        Map<Path, Map<String, List<Told>>> byTop = new LinkedHashMap<>();
        for (Told t : told) {
            String code = t.change().code();
            if (code.equals("cut") || code.equals("more") || code.equals("unread")) continue;
            Path r = Path.of(t.real() != null ? t.real() : t.by().path()), top = Path.of(t.by().top());
            if (!r.startsWith(realProject)) track.put(t, "outside");
            else if (Arrays.asList(realProject.relativize(r).toString().split("[/\\\\]")).contains(".git")) track.put(t, "git-folder");
            else if (r.startsWith(top)) byTop.computeIfAbsent(top, k -> new TreeMap<>())
                    .computeIfAbsent(top.relativize(r).toString().replace(File.separatorChar, '/'), k -> new ArrayList<>()).add(t);
        }
        List<String> notSaid = new ArrayList<>();
        for (Map.Entry<Path, Map<String, List<Told>>> e : byTop.entrySet()) {
            Tracking got = tracking(j.project, e.getKey(), e.getValue().keySet());
            if (got.of() == null) {   // the lines carry no tracking words for that repository, and one line says why
                String repo = e.getKey().equals(realProject) ? "this repository" : "the repository at " + shown(realProject, e.getKey().toString());
                notSaid.add("git settings: git could not say what it tracks in " + repo + " (" + got.failed() + "), so the lines above do not say "
                        + "whether git tracks each file there.");
                continue;
            }
            for (Map.Entry<String, List<Told>> f : e.getValue().entrySet()) for (Told t : f.getValue()) if (got.of().get(f.getKey()) != null) track.put(t, got.of().get(f.getKey()));
        }
        List<String> lines = new ArrayList<>();
        ArrayNode doc = JSON.createArrayNode();
        for (Told t : told) {
            String tr = track.get(t), code = t.change().code();
            String setting = settingWords(t.by());
            boolean noSetting = t.kind().equals("program") || t.kind().equals("framework-config");
            if (code.equals("more")) lines.add("  " + t.path() + ": " + t.what() + " (" + setting + ")");
            else if (!code.equals("cut")) lines.add("  " + t.path() + " (" + changeWords(t.change(), t.by().role()) + trackWords(tr) + "): " + t.what()
                    + (noSetting ? "" : " (" + setting + ")") + t.after());
            if (t.settings() != null) for (String x : t.settings()) lines.add("    " + x);
            ObjectNode e = doc.addObject().put("path", t.path()).put("kind", t.kind()).put("change", code);
            if (t.change().target() != null) e.put(code.equals("cut") ? "cutAt" : "target", t.change().target());
            if (t.more() != null) e.put("more", t.more());
            e.put("key", t.by().key()).put("value", t.by().value()).put("in", t.by().in());
            if (tr != null) e.put("tracked", tr);
            if (t.active() != null) e.put("active", t.active());
            e.put("what", t.what());
            if (t.settings() != null && !t.settings().isEmpty()) e.set("settings", JSON.valueToTree(t.settings()));
        }
        if (!lines.isEmpty()) {
            j.endLines.add("git settings: this job changed files that your own git settings send git to. CodeZaiku did not put them back: they are your "
                    + "files. Read each before you run git here:");
            j.endLines.addAll(lines);
        }
        j.endLines.addAll(notSaid);
        for (Told t : cuts) j.endLines.add("git settings: " + t.what());
        j.told = doc;
    }

    /** The kind of a place's own entry in gitTold. */
    private static String kindOf(Pointed p) {
        return switch (p.role()) {
            case "settings" -> "settings";
            case "template-settings" -> "template-settings";
            case "program" -> "program";
            default -> "framework-config";
        };
    }

    /** The kind of a file of a folder in gitTold. */
    private static String entryKind(Pointed p, String n) {
        String base = n.contains("/") ? n.substring(n.lastIndexOf('/') + 1) : n;
        if (p.role().equals("template")) return "template-hook";
        if (p.role().equals("framework-folder")) return "framework-file";
        return !n.contains("/") && HOOK_NAMES.contains(base) ? "hook" : "hooks-file";
    }

    private static Framework frameworkNamed(String name) {
        for (Framework f : FRAMEWORKS) if (f.name().equals(name)) return f;
        throw new IllegalArgumentException(name);
    }

    /** The hook a framework's place was named by: the last part of its hook script's path. */
    private static String hookOf(Pointed p) { return p.in().substring(p.in().lastIndexOf('/') + 1); }

    private static boolean isDir(JsonNode r) { return r != null && r.path("kind").asText().equals("dir"); }

    private static Map<String, JsonNode> entries(JsonNode reading) {
        Map<String, JsonNode> out = new TreeMap<>();
        if (reading != null) reading.path("entries").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    /** A setting's key in git's documented spelling, for the sentences a person reads (gitTold keeps it as git lists it). */
    private static String keyWords(String key) {
        return switch (key) {
            case "core.hookspath" -> "core.hooksPath";
            case "core.fsmonitor" -> "core.fsmonitor";
            case "core.sshcommand" -> "core.sshCommand";
            case "init.templatedir" -> "init.templateDir";
            default -> key;
        };
    }

    /** What sends git to a place, as the person wrote it, and where. */
    private static String settingWords(Pointed p) {
        if (p.key().equals("link")) return p.in() + " is a link to " + p.value();
        if (p.key().equals("framework")) return p.value() + ", named by " + p.in();
        return keyWords(p.key()) + " = " + words(p.value(), 300) + " in " + p.in() + (p.linked() != null ? ", which leads to " + p.linked() + " through a link" : "");
    }

    /** What the job's end told of the files the person's settings send git to, for {@code run}'s document (gitTold); null when nothing. */
    public static ArrayNode toldField(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        return j == null || j.told == null || j.told.isEmpty() ? null : j.told;
    }

    // ── repositories outside the project, reached from inside it ────────────────────────────────────────────────────

    /**
     * Where a path in the project leads the person's git ({@code gitguard.py reach}): a link's real target and the repository git finds
     * standing there, or a .git file's git folder; with that git folder's hooks that are not samples, by name. {@code unread}: a .git
     * file that could not be read the safe way.
     */
    record Reach(String from, String kind, String target, String git, String work, List<String> hooks, boolean unread) { }

    /** A git folder outside the project, reached from inside it at the job's start, as read then: its parent and name, and how it was reached. */
    record Outside(Path root, String rel, State state, Reach via) { }

    /**
     * The links and .git names the search met: the paths in the project that may lead git elsewhere. The .git names first (each is a
     * repository's), then the links.
     */
    static List<String> pointers(Gits g) { return pointers(g, null); }

    /**
     * At a job's end ({@code start}: its start's search): the links made or changed during the job first, then the .git names, then the
     * links that stood as they were, so that a bound reached among many links falls on those that stood.
     */
    static List<String> pointers(Gits g, Gits start) {
        List<String> out = new ArrayList<>();
        if (g == null || g.names() == null) return out;
        Map<String, String> was = new HashMap<>();
        if (start != null) for (Link l : start.links()) was.put(l.path(), String.valueOf(l.text()));
        List<String> stood = new ArrayList<>();
        for (Link l : g.links()) {
            if (start != null && String.valueOf(l.text()).equals(was.get(l.path()))) stood.add(l.path());
            else out.add(l.path());
        }
        out.addAll(g.names());
        out.addAll(stood);
        return out;
    }

    /** The paths whose lead is worked out, at most: past them, the rest is said not looked at. */
    static final int POINTERS_MOST = 20_000;
    static volatile int pointersMostForTests;

    /**
     * Where each path leads git ({@code gitguard.py reach}, held to the search's seconds). A path where it stopped, by time or past
     * POINTERS_MOST, is an item of kind "cut".
     */
    static List<Reach> reach(Path project, List<String> paths) {
        List<Reach> out = new ArrayList<>();
        if (paths.isEmpty()) return out;
        int most = pointersMostForTests > 0 ? pointersMostForTests : POINTERS_MOST;
        String cut = paths.size() > most ? paths.get(most) : null;
        if (cut != null) paths = paths.subList(0, most);
        try {
            ProgramOutput.Read r = outside(project, List.of("reach", SandboxRules.real(project).toString()), JSON.writeValueAsBytes(paths));
            if (r.cutOff() || r.exit() != 0 || r.over()) {
                out.add(new Reach(paths.get(0), "cut", null, null, null, List.of(), false));
                return out;
            }
            for (JsonNode x : JSON.readTree(r.out())) {
                if (x.has("cut")) { cut = x.path("cut").asText(); continue; }
                List<String> hooks = new ArrayList<>();
                x.path("hooks").forEach(h -> hooks.add(h.asText()));
                out.add(new Reach(x.path("from").asText(), x.path("kind").asText(), x.path("target").asText(null), x.path("git").asText(null),
                        x.path("work").asText(null), hooks, x.path("unread").asBoolean(false)));
            }
        } catch (IOException | RuntimeException e) {
            out.add(new Reach(paths.get(0), "cut", null, null, null, List.of(), false));
        }
        if (cut != null) out.add(new Reach(cut, "cut", null, null, null, List.of(), false));
        return out;
    }

    /**
     * The one git folder {@code rel} under {@code root} (a real path, as reach gave it), read as a look reads a project's: the guarded
     * entries, or why not. The helper reaches {@code root} from / one folder at a time with no link followed.
     */
    static Look one(Path root, String rel) {
        try {
            // the path as the helper worked it out (a real path): a folder on it since swapped for a link is refused, not followed
            ProgramOutput.Read r = outside(root, List.of("one", root.toAbsolutePath().normalize().toString(), rel), null);
            if (r.cutOff()) return new Look(null, "its helper did not answer within " + helperMillis / 1000 + " seconds");
            if (r.exit() == CHANGED) return new Look(null, changedWhy(r.out()), true, true);
            if (r.exit() == TOO_MUCH) return new Look(null, tooMuchWhy(r.out()));
            if (r.exit() != 0 || r.over()) return new Look(null, "its helper stopped with exit " + r.exit());
            return new Look(parse(JSON.readTree(r.out())), null);
        } catch (IOException | RuntimeException e) {
            return new Look(null, "its helper could not be run (" + e.getMessage() + ")");
        }
    }

    /** The folders that are the job's own ({@link Sandbox#ownedBy}): a repository there is the job's. */
    static List<Path> owned(Path project) { return Sandbox.ownedBy(project); }

    /** All the folders the job's commands may write: its own ({@link #owned}), the project's repository's own, and what sandbox.write adds. */
    static List<Path> writable(Path project) {
        List<Path> out = new ArrayList<>();
        for (Path p : Sandbox.writableBy(project)) out.add(SandboxRules.real(p));
        return out;
    }

    private static boolean inside(Path p, List<Path> places) {
        for (Path x : places) if (p.startsWith(x)) return true;
        return false;
    }

    /** The git folders outside the project that {@code reached} leads to and the job's commands may write, read now: what the job began with. */
    static Map<String, Outside> outsideNow(Path project, List<Reach> reached) {
        Map<String, Outside> out = new TreeMap<>();
        Path real = SandboxRules.real(project);
        List<Path> writable = writable(project);
        for (Reach r : reached) {
            if (r.git() == null || out.containsKey(r.git())) continue;
            Path g = Path.of(r.git());
            if (g.startsWith(real) || !inside(g, writable) || g.getParent() == null) continue;
            Look l = one(g.getParent(), g.getFileName().toString());
            if (l.state() != null) out.put(r.git(), new Outside(g.getParent(), g.getFileName().toString(), l.state(), r));
        }
        return out;
    }

    /** The git folders inside the project that a link leads git to and a look's own walk does not find (a bare one in a folder it leaves out). */
    static Set<String> linkedInside(Path project, List<Reach> reached, State seen) {
        Set<String> out = new TreeSet<>();
        Path real = SandboxRules.real(project);
        for (Reach r : reached) {
            if (!"link".equals(r.kind()) || r.git() == null) continue;
            Path g = Path.of(r.git());
            if (!g.startsWith(real) || g.equals(real)) continue;
            String rel = real.relativize(g).toString().replace(File.separatorChar, '/');
            if (seen == null || !seen.gitdirs().contains(rel)) out.add("gitdir:" + rel);
        }
        return out;
    }

    /**
     * At the job's end, every git folder outside the project that a path in it leads the person's git to ({@code reached}): one the job's
     * start read (the job's commands could write it) has what changed since put back; one in the job's own folders ({@link #owned}) is
     * taken as a repository the job made, and what in it would make git run a program is put back (git's own work kept, as in one made in
     * the project); either way its versions are kept and it is said. One the job could write but whose start was not read (a link made
     * during the job into a folder of sandbox.write), or that the job could not write but now reaches from a path made or changed during
     * the job, is named, with its hooks. Must hold the job's lock.
     */
    private static void outsideEnd(Job j, List<Reach> reached, Map<String, String> startReach) {
        Path project = j.project, real = SandboxRules.real(project);
        List<Path> owned = owned(project), writable = writable(project);
        Set<String> done = new TreeSet<>();
        ArrayNode named = JSON.createArrayNode();
        Map<String, List<Reach>> byGit = new LinkedHashMap<>();   // every path that leads to one repository, said together
        for (Reach r : reached) if (r.git() != null && !r.unread() && !r.kind().equals("cut")) byGit.computeIfAbsent(r.git(), x -> new ArrayList<>()).add(r);
        for (List<Reach> g : byGit.values()) g.sort(Comparator.comparing(Reach::from));
        for (Reach r : reached) {
            if (r.kind().equals("cut")) {
                j.endLines.add("git settings: CodeZaiku looks at where at most " + (pointersMostForTests > 0 ? pointersMostForTests : POINTERS_MOST)
                        + " links and .git files in the project lead, for at most " + whole((long) (GITS_SECONDS * 1000)) + ", and stopped at " + r.from()
                        + ": a repository outside the project that one after it leads to was not looked at.");
                named.addObject().put("path", r.from()).put("why", "where the links and .git files lead was worked out until here");
                continue;
            }
            if (r.unread()) {
                if (startReach.containsKey(r.from())) continue;
                j.endLines.add("git settings: " + r.from() + ", a .git file made during the job, could not be read for the git folder it names. Look at it "
                        + "before you run git in " + parentOf(r.from()) + ".");
                named.addObject().put("path", r.from()).put("why", "a .git file made during the job that could not be read");
                continue;
            }
            if (r.git() == null || done.contains(r.git())) continue;
            Path g = Path.of(r.git());
            if (g.startsWith(real) || g.getParent() == null) continue;
            done.add(r.git());
            List<Reach> group = byGit.getOrDefault(r.git(), List.of(r));
            String via = viaOf(group), lead = leadOf(group, null);
            Outside before = j.outside.get(r.git());
            boolean mine = inside(g, owned);
            if (before != null || mine) {
                Path root = g.getParent();
                String rel = g.getFileName().toString();
                Look now = one(root, rel);
                if (now.state() == null) {
                    j.endLines.add("git settings: " + lead + ", outside the project in a folder this job's commands write, and it could not be read ("
                            + now.why() + "). Look at its settings and hooks before you run git in " + via + hooksSaid(r) + ".");
                    named.addObject().put("path", via).put("why", "leads to " + r.git() + ", which could not be read");
                    continue;
                }
                Job oj = new Job(root, project, rel);
                oj.start = before != null ? before.state() : new State(new TreeMap<>(), List.of(), List.of(), Map.of(), true);
                compare(oj, now.state(), false, false);
                if (oj.all.isEmpty()) continue;
                j.endLines.add("git settings: " + lead + ", outside the project " + (before != null
                        ? "in a folder this job's commands could write: what changed there since the job began was put back:"
                        : "in a folder of this job's own, so it is a repository the job made: what git itself writes in one stays, and the rest was put back:"));
                boolean hooks = false;
                for (PutBack p : oj.all) {
                    PutBack abs = new PutBack(p.at(), project, root.resolve(p.path()).toString(), p.change(), p.copy(), p.whileCommand(), p.jobs(), false);
                    j.all.add(abs);
                    j.endLines.add("  " + abs.path() + ": " + abs.change());
                    hooks |= p.path().contains("/hooks/");
                }
                String copy = oj.all.get(0).copy();
                String kept = copy == null ? null : copy.substring(0, copy.length() - oj.all.get(0).path().length() - 1);
                if (kept != null) j.endLines.add("git settings: the changed versions are kept in " + kept + ". " + keepSentence(kept, rel, g.toString(), hooks));
            } else if (inside(g, writable)) {
                // a folder of the person's that sandbox.write opens to the job: a repository there is the person's, so nothing is taken from
                // it; what in it makes git run a program is listed
                Look now = one(g.getParent(), g.getFileName().toString());
                List<String> runs = now.state() == null ? null : programs(now.state());
                String head = "git settings: " + lead + ", outside the project in a folder this job's commands could write, which CodeZaiku did not read "
                        + "before the job, so it cannot tell what the job changed there and takes nothing away.";
                if (runs == null) j.endLines.add(head + " It could not be read either (" + now.why() + "): look at its settings and hooks before you run git in "
                        + via + hooksSaid(r) + ".");
                else if (runs.isEmpty()) j.endLines.add(head + " None of its git settings or hooks makes git run a program.");
                else {
                    j.endLines.add(head + " Each of these makes git run a program there; look at them before you run git in " + via + ":");
                    String prefix = "  " + g.getFileName() + "/";
                    for (String x : runs) j.endLines.add(x.startsWith(prefix) ? "  " + g + "/" + x.substring(prefix.length()) : x);
                }
                if (runs == null || !runs.isEmpty())
                    named.addObject().put("path", via).put("why", "leads to " + r.git() + ", which the job's commands could write and which was not read before the job");
            } else {
                List<Reach> fresh = new ArrayList<>();
                for (Reach x : group) if (!x.git().equals(startReach.get(x.from()))) fresh.add(x);
                if (fresh.isEmpty()) continue;
                j.endLines.add("git settings: " + leadOf(fresh, "made or changed during the job") + ", outside the project. This job's commands could not "
                        + "write that repository, so git in " + viaOf(fresh) + " runs only that repository's own settings and hooks" + hooksSaid(r) + ".");
                for (Reach x : fresh) named.addObject().put("path", "dotgit".equals(x.kind()) ? parentOf(x.from()) : x.from()).put("why", "leads to " + r.git() + ", outside the project");
            }
        }
        if (!named.isEmpty()) {
            ObjectNode n = j.endNote != null ? j.endNote : JSON.createObjectNode().put("why", "a path in the project leads git to a repository outside it").put("putBack", "part");
            ArrayNode np = n.has("notPutBack") ? (ArrayNode) n.get("notPutBack") : n.putArray("notPutBack");
            np.addAll(named);
            n.put("putBack", "part");
            j.endNote = n;
        }
    }

    /**
     * The git folders in the project that a link leads git to, that no look of the job read, and that were not there when the job began
     * (the start's search did not meet their folder): made during the job, as "gitdir:" names for a look.
     */
    static Set<String> linkedMade(Job j, List<Reach> reached) {
        Set<String> out = new TreeSet<>();
        Gits start = j.startGits;
        if (start == null || start.names() == null || !start.complete()) return out;
        Path real = SandboxRules.real(j.project);
        for (String x : linkedInside(j.project, reached, j.start)) {
            if (j.deep.contains(x)) continue;
            try {
                long ino = ((Number) Files.getAttribute(real.resolve(x.substring("gitdir:".length())), "unix:ino", LinkOption.NOFOLLOW_LINKS)).longValue();
                if (!start.inodes().contains(ino)) out.add(x);
            } catch (IOException | RuntimeException e) {
                // gone, or no inode here: named (linkedNamed)
            }
        }
        return out;
    }

    /** A link made or changed during the job that leads git to a git folder in the project that was there before it and that no look read: named. */
    private static void linkedNamed(Job j, List<Reach> reached) {
        Path real = SandboxRules.real(j.project);
        for (String x : linkedInside(j.project, reached, j.start)) {
            String g = x.substring("gitdir:".length());
            if (j.deep.contains(x)) continue;
            for (Reach r : reached) {
                if (r.git() == null || !Path.of(r.git()).equals(real.resolve(g)) || r.git().equals(j.startReach.get(r.from()))) continue;
                j.endLines.add("git settings: " + r.from() + ", a link made or changed during the job, leads git to " + g + ", a repository in the project that "
                        + "CodeZaiku did not read before the job. Look at its settings and hooks before you run git in " + r.from() + hooksSaid(r) + ".");
                ObjectNode n = j.endNote != null ? j.endNote : JSON.createObjectNode().put("why", "a link in the project leads git to a repository not read before the job").put("putBack", "part");
                (n.has("notPutBack") ? (ArrayNode) n.get("notPutBack") : n.putArray("notPutBack")).addObject().put("path", r.from()).put("why", "leads to " + g + ", not read before the job");
                n.put("putBack", "part");
                j.endNote = n;
                break;
            }
        }
    }

    /**
     * How to keep the job's version of a repository, in one command: the kept versions copied back over its git folder {@code g}
     * (relative to the kept folder) at {@code to}. A kept copy is never executable, so a hook kept needs its mode again.
     */
    static String keepSentence(String kept, String g, String to, boolean hooks) {
        return "To keep the job's version, copy them back: cp -R '" + kept + "/" + g + "/.' '" + to + "/'" + (hooks ? ", then chmod +x each hook you keep" : "") + ".";
    }

    /** A put-back's path outside the project: absolute (a repository a link or a .git file in the project leads to). */
    static boolean outsidePath(String path) { return path.startsWith("/") || path.matches("[A-Za-z]:[\\\\/].*"); }

    private static String parentOf(String rel) { int k = rel.lastIndexOf('/'); return k < 0 ? "." : rel.substring(0, k); }

    /** Where the person stands to run git, for each path of {@code rs}: a link itself, or the folder of a .git file. */
    private static String viaOf(List<Reach> rs) {
        List<String> out = new ArrayList<>();
        for (Reach r : rs) { String v = "dotgit".equals(r.kind()) ? parentOf(r.from()) : r.from(); if (!out.contains(v)) out.add(v); }
        return joined(out, "or");
    }

    /** The paths of {@code rs}, which lead to one repository, and where they lead; {@code when}: "made or changed during the job", or null. */
    private static String leadOf(List<Reach> rs, String when) {
        Reach r = rs.get(0);
        if (rs.size() == 1)
            return "dotgit".equals(r.kind()) ? r.from() + (when == null ? "" : ", " + when + ",") + " names the git folder " + r.git()
                    : r.from() + (when == null ? ", a link," : ", a link " + when + ",") + " leads git to the repository at " + (r.work() != null ? r.work() : r.git());
        List<String> names = new ArrayList<>();
        String to = null;
        for (Reach x : rs) { names.add(x.from()); if (to == null && "link".equals(x.kind()) && x.work() != null) to = x.work(); }
        return joined(names, "and") + (when == null ? "" : ", " + when + ",") + " lead git to the repository at " + (to != null ? to : r.git());
    }

    private static String joined(List<String> xs, String last) {
        if (xs.size() == 1) return xs.get(0);
        return String.join(", ", xs.subList(0, xs.size() - 1)) + " " + last + " " + xs.get(xs.size() - 1);
    }

    private static String hooksSaid(Reach r) { return r.hooks().isEmpty() ? "" : " (its hooks: " + String.join(", ", r.hooks()) + ")"; }

    /** Where each path that leads git outside the project led at the job's start: its path, the git folder. */
    static Map<String, String> reachMap(List<Reach> reached) {
        Map<String, String> out = new TreeMap<>();
        for (Reach r : reached) if (r.git() != null) out.put(r.from(), r.git());
        return out;
    }

    /** For tests: the bounds of the search, in place of the helper's own. */
    static volatile int gitsMostForTests;
    static volatile double gitsSecondsForTests;

    static Gits gits(Path project) { return gits(project, null); }

    /** {@code known}: the inodes of the folders the job's start listed, searched first (a job's end); null: a start, which says them. */
    static Gits gits(Path project, Set<Long> known) {
        try {
            List<String> args = new ArrayList<>(List.of("gits", SandboxRules.real(project).toString(),
                    String.valueOf(gitsMostForTests > 0 ? gitsMostForTests : GITS_MOST), String.valueOf(gitsSecondsForTests > 0 ? gitsSecondsForTests : GITS_SECONDS)));
            ObjectNode in = JSON.createObjectNode();
            if (known != null) { ArrayNode k = in.putArray("known"); for (long x : known) k.add(x); }
            ProgramOutput.Read r = outside(project, args, known == null ? null : JSON.writeValueAsBytes(in));
            if (r.cutOff() || r.exit() != 0 || r.over())
                return new Gits(null, List.of(), false, r.cutOff() ? "it did not end within " + helperMillis / 1000 + " seconds" : "its helper stopped with exit " + r.exit());
            JsonNode d = JSON.readTree(r.out());
            Set<String> names = new TreeSet<>();
            d.path("gits").forEach(x -> names.add(x.asText()));
            List<String> unlisted = new ArrayList<>(), made = new ArrayList<>();
            d.path("unlisted").forEach(x -> unlisted.add(x.asText()));
            d.path("made").forEach(x -> made.add(x.asText()));
            List<Link> links = new ArrayList<>();
            d.path("links").forEach(x -> links.add(new Link(x.path(0).asText(), x.path(1).isNull() ? null : x.path(1).asText())));
            Map<String, Integer> madeCounts = new TreeMap<>();
            d.path("madeCounts").fields().forEachRemaining(e -> madeCounts.put(e.getKey(), e.getValue().asInt()));
            Set<Long> inodes = new HashSet<>();
            d.path("inodes").forEach(x -> inodes.add(x.asLong()));
            List<String> named = new ArrayList<>();   // the files named as lint-staged's configuration, at any depth
            d.path("named").forEach(x -> named.add(x.asText()));
            return new Gits(names, unlisted, d.path("complete").asBoolean(false), null, links, d.path("stopped").asText(null), d.path("why").asText(null),
                    made, madeCounts, d.path("inMade").asBoolean(false), inodes, d.path("listed").asInt(0), named);
        } catch (IOException | RuntimeException e) {
            return new Gits(null, List.of(), false, "its helper could not be run (" + e.getMessage() + ")");
        }
    }

    /**
     * The helper run outside the sandbox, as a look runs it (the python where no job writes, -I -S, a cleaned environment), with
     * {@code args} after the helper's name and {@code in} on its input (none: an empty one); held to helperMillis from its start.
     */
    static ProgramOutput.Read outside(Path project, List<String> args, byte[] in) throws IOException { return outside(project, args, in, null); }

    /** {@code python}: the program that runs the helper (a test's stand-in), or null for the one found. */
    static ProgramOutput.Read outside(Path project, List<String> args, byte[] in, String python) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(python != null ? python : python(), "-I", "-S", helper().toString()));
        cmd.addAll(args);
        ProcessBuilder pb = Programs.builder(project, cmd);
        pb.environment().clear();
        pb.environment().putAll(Programs.environment(project, GitRemotes.quietEnv()));
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        if (in == null) pb.redirectInput(ProcessBuilder.Redirect.from(new File(GitRemotes.nullFile())));
        Process p = pb.start();
        if (in != null) Thread.ofVirtual().start(() -> { try (var o = p.getOutputStream()) { o.write(in); } catch (IOException e) { /* ended */ } });
        return ProgramOutput.within(p, helperMillis);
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
        Map<String, List<String>> kept = new LinkedHashMap<>();         // path, settings kept as the person's (the lock's second look at the end)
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
                Entry jobs0 = again == null || !j.ending ? null : j.lockJobs.get(path);
                Settings c = settings(path, was == null ? null : was.bytes(), is.bytes(), fresh, start, jobs0 == null ? null : jobs0.bytes());
                if (!c.keptYours().isEmpty()) kept.put(path, c.keptYours());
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
        for (Map.Entry<String, List<String>> k : kept.entrySet())
            j.endLines.add("git settings: in " + k.getKey() + ", " + String.join(", ", k.getValue()) + " arrived with the git that held its lock, after the "
                    + "job's commands had ended, and is not what the job wrote, so it is taken as yours and kept.");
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
        Applied applied = run(j.sandbox, project, ops);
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
            String gd = gitdirOf(path, gitdirs, now.dotgits());
            if (gd != null && !start.gitdirs().contains(gd)) j.made.add(gd);   // a repository made during the job: said as one (madeLines)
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
            j.lockJobs = new LinkedHashMap<>(jobs);   // the job's own versions: on the second look a setting not of them is the person's
            Look l = j.one != null ? one(project, j.one) : look(project, j.deep);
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
    record Settings(byte[] desired, List<String> notAllowed, List<String> keptYours) {
        Settings(byte[] desired, List<String> notAllowed) { this(desired, notAllowed, List.of()); }
    }

    /** The keys {@code git init} writes, which a repository the job makes may hold with any value. */
    static final Set<String> INIT_KEYS = Set.of("core.repositoryformatversion", "core.filemode", "core.bare", "core.logallrefupdates", "core.symlinks",
            "core.ignorecase", "core.precomposeunicode", "extensions.objectformat", "extensions.refstorage");

    static Settings settings(String path, byte[] was, byte[] is, boolean fresh, State start) { return settings(path, was, is, fresh, start, null); }

    /**
     * {@code jobs}: the job's own version of this file, when this look is the second, after git's lock on it was let go: a setting whose
     * value is not the job's arrived with the git that held the lock, after the job's commands had ended, and is kept as the person's
     * ({@code keptYours}) unless it would make git run a program, which is put back whoever wrote it; one whose value is the job's came
     * back with it and is put back. Given at the end's look only: while the job runs, its own commands may be the ones under the lock.
     */
    static Settings settings(String path, byte[] was, byte[] is, boolean fresh, State start, byte[] jobs) {
        byte[] base = was != null ? was : templateConfig();
        String git = GitRemotes.git();
        if (git.startsWith(GitRemotes.NOT_RUN))   // no git to read it setting by setting: the whole file put back, and said so (began)
            return new Settings(base, List.of("changed, and put back whole: git was not run outside the sandbox to read it setting by setting"));
        Map<String, List<String>> before = list(base), after = list(is);
        if (after == null) return new Settings(base, List.of("the settings file was made unreadable"));
        if (before == null) before = new LinkedHashMap<>();
        Set<String> remotes = new LinkedHashSet<>(List.of("."));
        for (String k : before.keySet()) if (k.startsWith("remote.") && k.endsWith(".url")) remotes.add(k.substring(7, k.length() - 4));
        List<String> notAllowed = new ArrayList<>(), keptYours = new ArrayList<>();
        List<String[]> keep = new ArrayList<>();                         // key, value (null: unset)
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        Map<String, List<String>> job = jobs == null ? null : list(jobs);
        for (String k : keys) {
            List<String> b = before.getOrDefault(k, List.of()), a = after.getOrDefault(k, List.of());
            if (b.equals(a)) continue;
            if (job != null && !a.equals(job.getOrDefault(k, List.of())) && !runs(k, a)) {
                keep.add(new String[]{k, a.isEmpty() ? null : a.get(a.size() - 1)});
                keptYours.add(a.isEmpty() ? k + " (removed)" : k + " = " + words(a.get(a.size() - 1), 200));
                continue;
            }
            if (ordinary(k, a, remotes) || (fresh && INIT_KEYS.contains(k) && a.size() <= 1) || (fresh && gitsOwn(k, a))) {
                keep.add(new String[]{k, a.isEmpty() ? null : a.get(a.size() - 1)});
                continue;
            }
            String shown = a.isEmpty() ? k + " (removed)" : k + " = " + words(a.get(a.size() - 1), 200) + (b.isEmpty() ? " (added)" : " (changed)");
            String what = explain(k, a.isEmpty() ? null : a.get(a.size() - 1));
            notAllowed.add(what == null ? shown : shown + ": " + what);
        }
        if (notAllowed.isEmpty()) return new Settings(is, notAllowed, keptYours);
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
        return new Settings(desired, notAllowed, keptYours);
    }

    /**
     * What git clone, git init and git submodule add write in a repository they make, which in a repository made during the job is git's
     * own work and stays (found by running each, git 2.53): a remote's address and fetch line, and what a partial or mirror clone adds;
     * a branch's upstream; a submodule's working folder (core.worktree) and its entries in its parent, and the submodule.active that
     * git clone --recurse-submodules writes; the sparse settings. A value that
     * would make git run a program is not git's own work, whatever its key, nor is an address of the form helper::address, which runs
     * git-remote-helper.
     */
    static boolean gitsOwn(String key, List<String> values) {
        if (values.size() > 1 || runs(key, values)) return false;
        String k = key.toLowerCase(Locale.ROOT);
        if (k.endsWith(".url") && !values.isEmpty() && values.get(0).contains("::")) return false;   // a remote helper's address runs it
        return k.matches("remote\\.[^\\s]+\\.(url|fetch|promisor|partialclonefilter|mirror|tagopt)") || k.matches("branch\\.[^\\s]+\\.(remote|merge|rebase)")
                || k.matches("submodule\\.[^\\s]+\\.(url|active)") || k.equals("submodule.active") || k.equals("core.worktree")
                || k.equals("extensions.partialclone")
                || k.equals("core.sparsecheckout") || k.equals("core.sparsecheckoutcone");
    }

    /**
     * A value as a person reads it in a line: what is not printable left out, and past {@code most} characters cut, with "…" in the
     * same line (a program's path on macOS runs past 120 characters, and the end of a path is the part that says what it is).
     */
    static String words(String v, int most) { return GitRemotes.clean(v, most).replace("\n…", "…"); }

    /** Whether any of the values would make git run a program, by the table of {@link #explain}. */
    static boolean runs(String key, List<String> values) {
        for (String v : values) { String what = explain(key, v); if (what != null && what.contains("will run")) return true; }
        return false;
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
        String k = key.toLowerCase(Locale.ROOT), v = words(value, 300);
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
        if (k.equals("sendemail.tocmd") || k.equals("sendemail.cccmd") || k.equals("sendemail.headercmd") || k.matches("sendemail\\.[^\\s]+\\.(tocmd|cccmd|headercmd)"))
            return "git send-email will run " + v + " on each patch it sends";
        // git-lfs's, read from the repository's settings wherever git-lfs is installed
        if (k.startsWith("lfs.extension.") && (k.endsWith(".clean") || k.endsWith(".smudge"))) return "git lfs will run " + v + " on large files when you add or check them out";
        if (k.startsWith("lfs.customtransfer.") && k.endsWith(".path")) return "git lfs will run " + v + " to push and pull large files";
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
        if (path.endsWith("/hooks") && is != null && is.kind().equals("link")) return "the hooks folder is now a link to " + words(is.target(), 120);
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
            case "pre-receive", "update", "proc-receive", "post-receive", "post-update", "push-to-checkout" -> "git will run it when someone pushes into this repository";
            case "applypatch-msg", "pre-applypatch", "post-applypatch" -> "git will run it when you apply patches with git am here";
            case "pre-merge-commit" -> "git will run it when a merge makes a commit here";
            case "sendemail-validate" -> "git send-email will run it before it sends each patch";
            case "post-index-change" -> "git will run it whenever the index changes here";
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

    static Applied run(Path project, List<Map<String, Object>> ops) { return run(project, project, ops); }

    /**
     * {@code root}: the folder the operations' paths are relative to; a git folder's parent outside the project, reached from it, which
     * the job's commands can write: the put-back runs under the job's own rules, so it writes nothing they do not allow.
     */
    static Applied run(Path project, Path root, List<Map<String, Object>> ops) {
        try {
            Path helper = helper();
            // a root outside the project is written only as the job's own rules allow: a folder swapped for a link to elsewhere is not
            ProcessBuilder pb = Sandbox.in(project).fixed().read(helper).named("git settings guard (CodeZaiku)")
                    .command(pythonForApplyTests != null ? pythonForApplyTests : python(), "-I", "-S", helper.toString(), "apply", SandboxRules.real(root).toString());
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
        // what was put back at the job's start for the last job is said at the start; what outside the project, under its own lines
        for (PutBack p : since(project, sinceMillis)) if (!p.lastJob() && !outsidePath(p.path())) all.add(p);
        if (all.isEmpty()) return List.of();
        Job j = project == null ? null : JOBS.get(key(project));
        return linesOf(all, j == null ? Set.of() : j.made);
    }

    private static List<String> linesOf(List<PutBack> all) { return linesOf(all, Set.of()); }

    /** {@code made}: the git folders made during the job: a line for each from which something was put back, with how to keep it. */
    private static List<String> linesOf(List<PutBack> all, Set<String> made) {
        List<String> out = new ArrayList<>();
        out.add("git settings: commands of this job changed this project's own git settings, which git on this machine obeys; CodeZaiku put back:");
        for (PutBack p : all) out.add("  " + p.path() + ": " + p.change());
        String copy = all.get(0).copy();
        String kept = copy == null ? null : copy.substring(0, copy.length() - all.get(0).path().length() - 1);
        if (kept != null) out.add("git settings: the changed versions are kept in " + kept);
        for (String g : new TreeSet<>(made)) {
            boolean from = false;
            for (PutBack p : all) from |= p.path().startsWith(g + "/") || p.path().equals(g);
            if (!from) continue;
            String work = g.endsWith("/.git") ? g.substring(0, g.length() - "/.git".length()) : g;
            boolean hooks = false;
            for (PutBack p : all) hooks |= p.path().startsWith(g + "/hooks/");
            String to = SandboxRules.real(all.get(0).project()).resolve(g).toString();   // the command works from any folder
            String what = g.matches("(.*/)?worktrees/[^/]+") ? g + " is the record of a worktree this job made; what was put back from it is listed above."
                    : work + " is a repository this job made. What git itself writes in one stays (a clone's remote and its branch's upstream); the rest, "
                    + "listed above, was put back.";
            out.add("git settings: " + what + (kept == null ? "" : " " + keepSentence(kept, g, to, hooks)));
        }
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
            String shown = is.isEmpty() ? k + " (removed)" : k + " = " + words(is.get(is.size() - 1), 200) + (was.isEmpty() ? " (added)" : " (changed)");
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
                        out.add("  " + g + "/" + f + ": " + k.getKey() + " = " + words(v, 200) + ": " + what);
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

    /**
     * Settings standing not checked: since when, why, and the state to put back to, in words and whole (both null when none was kept);
     * and, where the last job's search for repositories could not reach all of the project, the places it could not reach (for the
     * words) and the git folders its start knew ({@code known}): a git folder the next job finds that is not among them was made since,
     * and is not taken as the person's.
     */
    record Unchecked(long at, String why, String to, State state, List<String> places, String placesWhy, Set<String> known) { }

    static Unchecked unchecked(Path project) {
        Path f = uncheckedFile(project);
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            JsonNode d = JSON.readTree(Files.readAllBytes(f));
            List<String> places = new ArrayList<>();
            d.path("places").forEach(x -> places.add(x.asText()));
            Set<String> known = d.has("known") ? new TreeSet<>() : null;
            d.path("known").forEach(x -> known.add(x.asText()));
            return new Unchecked(d.path("at").asLong(0), d.path("why").asText(""), d.path("to").asText("what that job began with"),
                    d.has("state") ? parse(d.path("state")) : null, places, d.path("placesWhy").asText(null), known);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Recorded: places of the project a search could not reach, with the git folders the job's start knew; added to what stands not
     * checked (one standing keeps the rest, and the older known git folders).
     */
    private static void markPlaces(Path project, List<String> places, String why, Collection<String> known) {
        if (places.isEmpty()) return;
        Path f = uncheckedFile(project);
        try {
            ObjectNode o = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? (ObjectNode) JSON.readTree(Files.readAllBytes(f)) : JSON.createObjectNode();
            if (!o.has("at")) o.put("at", System.currentTimeMillis()).put("why", "its search for repositories could not reach all of the project");
            Set<String> all = new TreeSet<>();
            o.path("places").forEach(x -> all.add(x.asText()));
            all.addAll(places);
            o.set("places", JSON.valueToTree(all));
            if (!o.has("placesWhy")) o.put("placesWhy", why);
            if (!o.has("known")) o.set("known", JSON.valueToTree(new TreeSet<>(known)));
            Files.createDirectories(f.getParent());
            whole(f, JSON.writeValueAsBytes(o));
        } catch (IOException | RuntimeException e) {
            // the job's last lines and document say it all the same
        }
    }

    /** The first lines of a job whose last job's search could not reach all of the project: what was found there, and put back. */
    private static List<String> placesLines(Unchecked u, Set<String> made, List<PutBack> back, Gits now) {
        String when = WHEN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(u.at()), ZoneId.systemDefault()));
        List<String> places = u.places().contains(".") ? List.of("all of the project") : u.places();
        String head = "git settings: the last job here (" + when + ") could not search " + String.join(", ", places.subList(0, Math.min(6, places.size())))
                + (places.size() > 6 ? " and more" : "") + " for repositories made during it: " + u.placesWhy() + ".";
        List<String> out = new ArrayList<>();
        if (back.isEmpty()) out.add(head + " The repositories CodeZaiku had not seen before that job, " + String.join(", ", made)
                + ", hold only what git itself writes.");
        else {
            out.add(head + " A repository CodeZaiku had not seen before that job may be that job's, so it is not taken as yours: what in it "
                    + "differs from what git itself writes was put back:");
            for (PutBack p : back) out.add("  " + p.path() + ": " + p.change());
            String copy = back.get(0).copy();
            String kept = copy == null ? null : copy.substring(0, copy.length() - back.get(0).path().length() - 1);
            if (kept != null) out.add("git settings: the versions it found are kept in " + kept + ".");
            Path real = SandboxRules.real(back.get(0).project());
            for (String g : made) {
                boolean from = false, hooks = false;
                for (PutBack p : back) { from |= p.path().startsWith(g + "/"); hooks |= p.path().startsWith(g + "/hooks/"); }
                if (from && kept != null) out.add("git settings: to keep " + g + " as it was found, once this job has ended: " + keepSentence(kept, g, real.resolve(g).toString(), hooks)
                        .substring("To keep the job's version, copy them back: ".length()));
            }
        }
        if (!now.complete() || !now.unlisted().isEmpty())
            out.add("git settings: this job's search could not reach all of it either, so CodeZaiku still takes nothing it finds there as yours.");
        return out;
    }

    /** {@code s} without the git folders {@code made} and all in them: compared with it, each is a repository made since, not one begun with. */
    static State without(State s, Collection<String> made) {
        Map<String, Entry> keep = new TreeMap<>();
        for (Map.Entry<String, Entry> e : s.entries().entrySet()) {
            String g = gitdirOf(e.getKey(), s.gitdirs(), s.dotgits());
            if (g == null || !made.contains(g)) keep.put(e.getKey(), e.getValue());
        }
        List<String> gitdirs = new ArrayList<>();
        for (String g : s.gitdirs()) if (!made.contains(g)) gitdirs.add(g);
        return new State(keep, gitdirs, s.dotgits(), s.top(), s.complete());
    }

    private static boolean under(String path, List<String> places) {
        for (String p : places) if (path.equals(p) || path.startsWith(p + "/")) return true;
        return false;
    }

    /**
     * Recorded: the settings stand not checked. A state standing already is kept: what it holds is the older, and so the safer, state.
     * A mark that holds only places a search could not reach gets the state, and keeps its places.
     */
    private static void markUnchecked(Path project, State state, String why, String to) {
        Path f = uncheckedFile(project);
        try {
            ObjectNode o = JSON.createObjectNode();
            if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
                JsonNode was = JSON.readTree(Files.readAllBytes(f));
                if (was.has("state") || !was.has("places")) return;
                for (String k : List.of("places", "placesWhy", "known")) if (was.has(k)) o.set(k, was.get(k));
            }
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
