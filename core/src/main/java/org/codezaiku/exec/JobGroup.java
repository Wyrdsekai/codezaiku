package org.codezaiku.exec;

import org.codezaiku.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One group of processes for the whole job, ended when the job ends: what a command leaves running (a server, a watcher, a writer
 * that went off with {@code setsid} or a double fork) is there for the job's next command, as before, and is gone when the job is.
 *
 * <p>On Linux, where this account may make a user namespace, the group is a user namespace and a PID namespace made for the job
 * (the sandbox's helper, {@code --group}), whose first process, its init, does nothing but reap what is left to it. It is made at the
 * job's first command, so a job that runs none makes none. Every launch of the job in the sandbox (its commands, and what this
 * program starts in the sandbox for it: git, a folder made, the done check, the project's environment) runs in it ({@code
 * --in-group}). The holder of the group is a process of this program's whose standard input this program holds: the job's end
 * closes it and ends the init, and every process of the PID namespace ends with the init; when this program dies without its end
 * (killed outright), the kernel closes that input and the holder does the same; and the init ends when the holder is gone, however
 * that happens (a pipe only the holder writes to, and the parent-death signal of a single-threaded holder). Nothing here leans on the
 * parent-death signal of a JVM's thread.
 *
 * <p>Where no group can be made (a Linux that refuses this account a user namespace, macOS, a machine with no sandbox), each command
 * of the job carries a tag of the job in its environment ({@link #TAG}), and the job's end ends every process that still carries it,
 * looked for three times (a process that forks in a loop): one that went off on its own and cleared its environment is not found,
 * and the job's sandbox line says so. On macOS, which shows no environment of its own programs, each command also runs in a session
 * of its own kept by a process of CodeZaiku's ({@link #LEAD}), and the job's end ends what is still in it; nothing is ever signalled
 * by a session's or a group's number unless that keeper, known by its number and start time, has been in it without a break.
 *
 * <p>A job is what {@link RulePaths#jobBegins} counts: its group is ended when no other job of the project runs in this program.
 */
public final class JobGroup {
    private JobGroup() { }

    private static final Logger log = LoggerFactory.getLogger(JobGroup.class);

    /** Why a job whose commands ran with no sandbox had no group. */
    static final String NO_SANDBOX = "its commands ran with no sandbox";

    /** The variable a command of a job with no group carries: the job's tag, by which its end finds what it left. */
    public static final String TAG = "CODEZAIKU_JOB";

    /**
     * A group: its holder (this program holds its standard input), its init's number as seen here, its namespaces' inodes; and
     * {@code held}, the group's PID namespace held open by this program from the group's making to its end (null where it could not be
     * held), so that the system cannot give the namespace's number to another while CodeZaiku may take a process as the job's by it.
     */
    record Group(Path project, Process holder, long init, String initStart, long userIno, long pidIno, long made, Held held) {
        String spec() { return init + ":" + userIno + ":" + pidIno; }
        /** Its holder runs, and its first process, known by number and start time, runs and is no zombie. */
        boolean alive() { return holder.isAlive() && same(init, initStart); }
    }

    /**
     * The group's PID namespace as this program holds it: an open descriptor on it, and its identity read from that descriptor (the
     * device and inode of what it is open on), against which a look compares each process's namespace.
     */
    record Held(FileChannel channel, long dev, long ino) { }

    /** A process seen at a look: its number here, its start time then (so that a later signal reaches it and no other), its name, cleaned. */
    record Seen(long pid, String start, String name) { }

    /**
     * What a job's end found still running and ended: how many, their names (a bounded list), and whether it had a group. What a command
     * left running; on the kill path, the command it cut short as well. {@code groupsOnly}: on macOS, a launch of the job was taken by its
     * process group ({@link #LEAD}: a perl without syscall, which cannot ask a session's members), so its end did not find what moved to
     * another group. {@code gone}: a sentence when a group of the job was ended from outside CodeZaiku before its end, so that nothing
     * was looked for in it; null otherwise. {@code byCancel}: what a cancel of a prompt in the folder had ended before the job's end
     * ({@link #stop}), its count and names, and its own failed look if it had one; null when no cancel ended or met anything. It is not in {@code count} and {@code names},
     * which hold what was still running at the end: a process a cancel ended earlier was not.
     */
    public record Ended(int count, List<String> names, boolean grouped, String noGroup, String failed, boolean groupsOnly, String gone, Ended byCancel) {
        public Ended(int count, List<String> names, boolean grouped, String noGroup, String failed, boolean groupsOnly, String gone) {
            this(count, names, grouped, noGroup, failed, groupsOnly, gone, null);
        }
        public Ended(int count, List<String> names, boolean grouped, String noGroup, String failed, boolean groupsOnly) {
            this(count, names, grouped, noGroup, failed, groupsOnly, null);
        }
        public Ended(int count, List<String> names, boolean grouped, String noGroup, String failed) { this(count, names, grouped, noGroup, failed, false); }
        public Ended(int count, List<String> names, boolean grouped, String noGroup) { this(count, names, grouped, noGroup, null); }
        public boolean any() { return count > 0; }
        /** A cancel of a prompt in the folder ended something before the job's end. */
        public boolean anyByCancel() { return byCancel != null && byCancel.count() > 0; }
    }

    /**
     * What one look found: the job's processes with their start times, and how many it found of the job's (by its tag or in one of its
     * launches) whose start it could not match to the one the look itself read (round 8c): such a process is left alone, and a look that
     * found some and could match none failed, which is said, never a silent nothing.
     */
    record Look(Map<Long, Seen> found, int unread) { }

    /** A first look that found processes of the job and could match the start of none of them failed: what is said then; null otherwise. */
    static String failedOf(Look first) {
        return first.found().isEmpty() && first.unread() > 0 ? unreadSentence(first.unread()) : null;
    }

    /** What the job's end says when its look found the job's processes but could match the start of none of them. */
    static String unreadSentence(int n) {
        return END_FOUND + n + " process" + (n == 1 ? "" : "es") + OF_ITS + " but could not read "
                + (n == 1 ? "its start time" : "their start times") + ", so it ended none of them; " + (n == 1 ? "it" : "they") + " may still be running.";
    }

    private static final String END_FOUND = "the job's end found ", OF_ITS = " of its commands still running";

    /** {@link #unreadSentence} said of a cancel's look, which is not the job's end: for what a cancel could not end ({@link #withCancel}). */
    static String ofACancel(String failed) {
        return failed == null ? null : failed.replace(END_FOUND, "a cancel of a prompt in this folder found ").replace(OF_ITS, " of the job's commands still running");
    }

    private static final Map<String, Group> GROUPS = new ConcurrentHashMap<>();
    private static final Map<String, String> TAGS = new ConcurrentHashMap<>();
    private static final Map<String, String> NONE = new ConcurrentHashMap<>();
    private static final Map<String, Ended> LAST = new ConcurrentHashMap<>();
    /** What an ACP cancel ended of each job ({@link #stop}): said at the job's end in its own words, beside what that end ends. */
    private static final Map<String, Ended> STOPPED = new ConcurrentHashMap<>();
    /** The jobs one of whose groups was ended from outside before their end ({@link #of}): their end says so. */
    private static final Map<String, Boolean> DIED = new ConcurrentHashMap<>();
    /** The jobs whose end has ended their group: what CodeZaiku still runs for that end (its git) runs in none, and makes none. */
    private static final Set<String> ENDED = ConcurrentHashMap.newKeySet();

    /** For tests: stands for a machine that refuses this account a user namespace. */
    static volatile boolean refuseForTests;

    private static String key(Path project) { return SandboxRules.real(project).toString(); }

    /**
     * The group of the job in {@code project}, made at its first command where the sandbox is Landlock; null where none can be made here
     * (then {@link #tag} is what the job's commands carry). Made again when the one made earlier is gone (an ACP cancel ends it).
     */
    static synchronized Group of(Path project, Sandbox.Found f) {
        String k = key(project);
        if (ENDED.contains(k)) return null;   // the job's end: its own git runs after the group is gone, and makes no other
        Group g = GROUPS.get(k);
        if (g != null && g.alive()) return g;
        if (g != null) {
            // its holder or its first process was ended from outside (a person's kill, the system's out-of-memory killer): the system has
            // ended or is ending everything in it, and it is not looked for; the job's end says so, and this command gets a new group
            GROUPS.remove(k);
            endDead(g);
            DIED.put(k, true);
        }
        if (NONE.containsKey(k)) return null;
        String why = refuseForTests ? "refused for this test, as on a machine that gives no user namespace"
                : f.kind() == Sandbox.Kind.SEATBELT ? "macOS's sandbox makes none" : f.kind() != Sandbox.Kind.LANDLOCK ? "the sandbox here makes none" : null;
        if (why == null) {
            try {
                Group made = make(project, f);
                GROUPS.put(k, made);
                return made;
            } catch (IOException e) {
                why = e.getMessage();
            }
        }
        NONE.put(k, why);
        log.info("no group for the job in {}: {}", project, why);
        return null;
    }

    private static Group make(Path project, Sandbox.Found f) throws IOException {
        Path helper = Sandbox.helper();
        // the sandbox's own python, at a system path or found where no job writes, with the helper of this program's own (Programs);
        // clear the environment so PID 1 of the group carries no host variables in /proc/1/environ
        ProcessBuilder pb = Programs.builder(project, List.of(f.launcher(), "-I", "-S", helper.toString(), "--group")).redirectErrorStream(true);
        pb.environment().clear();
        Process h = pb.start();
        String line = firstLine(h.getInputStream(), 10_000);
        String[] w = line == null ? new String[0] : line.strip().split("\\s+");
        if (w.length != 4 || !w[0].equals("group")) {
            h.destroyForcibly();
            // the helper's own words, with the kernel's number, go to the log; the person reads what it means
            log.info("the sandbox's helper made no group: {}", line == null || line.isBlank() ? "it said nothing" : line.strip());
            throw new IOException(whyNone(line));
        }
        long init, userIno, pidIno;
        try {   // everything the helper said, read before anything is opened
            init = Long.parseLong(w[1]);
            userIno = Long.parseLong(w[2]);
            pidIno = Long.parseLong(w[3]);
        } catch (NumberFormatException e) {
            h.destroyForcibly();
            log.info("the sandbox's helper's answer could not be read: {}", line.strip());
            throw new IOException("the sandbox's helper made none");
        }
        String start = startOf(init);
        Held held = hold(init, start, pidIno, h);
        if (held == null) log.info("the PID namespace of the job's group in {} could not be held: its processes are taken only between two looks that "
                + "find the group's first process in it", project);
        return new Group(project, h, init, start, userIno, pidIno, System.currentTimeMillis(), held);
    }

    /** For tests: false stands for a system where the group's namespace cannot be held (then the two looks of {@link #seen} decide). */
    static volatile boolean holdForTests = true;

    /** For tests: how many looks by a group's namespace were taken ({@link #seen}). */
    static final AtomicInteger LOOKS = new AtomicInteger();

    /**
     * The group's PID namespace held: opened by this program from its first process, {@code init}, known by its number and its start time
     * {@code start}. The open lies between two readings that find that process, by its number and start time, in the namespace the
     * holder reported ({@code pidIno}), so what was opened is that namespace; its device and inode are read from the process then, and
     * the holder, which pinned the group's namespaces from their making, must still live after it. While the descriptor is open the system
     * cannot give that namespace's number to another. Null where it cannot be had (no /proc, the first process or the holder already
     * gone, a namespace that is not the reported one); then nothing is open.
     */
    static Held hold(long init, String start, long pidIno, Process holder) {
        if (!holdForTests || start == null) return null;
        Path ns = Path.of("/proc/" + init + "/ns/pid");
        String want = "pid:[" + pidIno + "]";
        FileChannel ch = null;
        try {
            if (!start.equals(startOf(init)) || !Files.readSymbolicLink(ns).toString().equals(want)) return null;
            ch = FileChannel.open(ns, StandardOpenOption.READ);
            Map<String, Object> id = Files.readAttributes(ns, "unix:dev,ino");
            long dev = ((Number) id.get("dev")).longValue(), ino = ((Number) id.get("ino")).longValue();
            if (ino != pidIno || !Files.readSymbolicLink(ns).toString().equals(want) || !start.equals(startOf(init)))
                throw new IOException("the group's first process is not the one it was, or not in the namespace the holder reported");
            if (holder == null || !holder.isAlive()) throw new IOException("the group's holder is gone");
            return new Held(ch, dev, ino);
        } catch (IOException | RuntimeException e) {
            if (ch != null) try { ch.close(); } catch (IOException ignored) { /* closed */ }
            return null;
        }
    }

    /** The group's namespace let go: the descriptor closed, on every path that ends a group. */
    static void release(Group g) {
        if (g.held() != null) try { g.held().channel().close(); } catch (IOException ignored) { /* closed */ }
    }

    private static volatile boolean recordAfterEnd;
    private static final List<String> AFTER_END = new CopyOnWriteArrayList<>();

    /**
     * A launch for the job in {@code project} (Sandbox): after the job's end only CodeZaiku's own git is expected (the refs and the
     * repository's settings put back, a worktree's end, the document's reading); a test records what else comes, when it asks to.
     */
    static void launched(Path project, List<String> argv) {
        if (recordAfterEnd && project != null && ENDED.contains(key(project))) AFTER_END.add(String.join(" ", argv));
    }

    /** For tests: record, from now on, what is launched for a job after its end ({@link #launched}); the record so far cleared. */
    public static void recordAfterEndForTests(boolean on) { AFTER_END.clear(); recordAfterEnd = on; }

    /** For tests: what was launched for a job after its end since {@link #recordAfterEndForTests}. */
    public static List<String> afterEndForTests() { return List.copyOf(AFTER_END); }

    /** Why the helper made no group, in the words a person reads, from its first line (the kernel's number stays in the log). */
    static String whyNone(String line) {
        return line != null && line.startsWith("sandbox: no group for the job") ? "this account may not make a user namespace here" : "the sandbox's helper made none";
    }

    /** The tag a command of the job carries where the job has no group ({@link #TAG}); made at the first ask. */
    static String tag(Path project) {
        return TAGS.computeIfAbsent(key(project), x -> HexFormat.of().formatHex(SecureRandom.getSeed(8)));
    }

    /** The tag a launch with no group carries ({@link #tag}); none after the job's end, whose own git is CodeZaiku's and is waited for. */
    static String launchTag(Path project) {
        return ENDED.contains(key(project)) ? null : tag(project);
    }

    /** A job begins in {@code project} when none of it runs in this program ({@link RulePaths#jobBegins}): it gets a group of its own. */
    static void jobBegins(Path project) {
        String k = key(project);
        ENDED.remove(k);
        LAST.remove(k);      // a new job has ended nothing yet: its end never says an earlier job's
        STOPPED.remove(k);
    }

    /** Why the job in {@code project} has no group, in words; null when it has one or has run no command. */
    public static String noGroup(Path project) { return NONE.get(key(project)); }

    /** The holders and inits of the groups: this program's own, not a command of a job (for the git guard's look). */
    public static Set<Long> ownPids() {
        Set<Long> out = ConcurrentHashMap.newKeySet();
        for (Group g : GROUPS.values()) { out.add(g.holder.pid()); out.add(g.init); }
        return out;
    }

    /**
     * The job in {@code project} ends, when no other job of the project runs in this program: every process still running in its group
     * is ended with it, and counted; where it had none, every process that carries its tag. Before the job's own end does its git (the
     * put-back of a repository's settings, a worktree's end), so that no process a command left writes while it does. What was ended,
     * for the document and the job's last lines. Nothing to do: none.
     */
    public static Ended jobEnding(Path project) {
        if (project == null || RulePaths.othersRunning(project)) return null;
        return end(project);
    }

    /** As {@link #jobEnding}, whatever else runs: for the end of this program, and for a job's end that is known to be the last. */
    public static synchronized Ended end(Path project) {
        String k = key(project);
        ENDED.add(k);
        Group g = GROUPS.remove(k);
        // A session can start sandboxed (creating a group) and later switch to full-access mode
        // (creating a tag for unsandboxed commands), so both maps must always be drained together.
        String tag = TAGS.remove(k);
        boolean died = DIED.remove(k) != null;
        Ended stopped = STOPPED.remove(k);
        Ended e;
        if (g == null && tag == null) {
            if (!died && stopped == null) return LAST.get(k);   // this job's end said already (a second call), or nothing to say
            // its group ended from outside, or by a cancel, and no other made since: the end itself ended nothing
            e = died ? new Ended(0, List.of(), true, null, null, false, GONE)
                    : new Ended(0, List.of(), stopped.grouped(), stopped.noGroup(), null, stopped.groupsOnly());
        } else {
            Ended ge = g != null ? endGroup(g, k) : null;
            Ended te = tag != null ? endTagged(tag, NONE.getOrDefault(k, NO_SANDBOX)) : null;   // no NONE: the tag came from a launch with no sandbox
            e = ge != null && te != null ? merged(ge, te) : ge != null ? ge : te;
        }
        if (stopped != null) e = withCancel(e, stopped);   // what a cancel of the job ended, beside what its end ended
        if (died && e.gone() == null) e = new Ended(e.count(), e.names(), e.grouped(), e.noGroup(), e.failed(), e.groupsOnly(), GONE, e.byCancel());
        LAST.put(k, e);
        if (e.any()) log.info("the job in {} ended {} process(es) still running at its end: {}", project, e.count(), String.join(", ", e.names()));
        if (e.anyByCancel()) log.info("a cancel of a prompt in {} had ended {} process(es) before the job's end: {}", project,
                e.byCancel().count(), String.join(", ", e.byCancel().names()));
        return e;
    }

    /** Every job's group of this program ended: its end (a signal, its input closed), before what it does on the way out. */
    public static List<Ended> endAll() {
        List<Ended> out = new ArrayList<>();
        for (String k : new ArrayList<>(GROUPS.keySet())) { Group g = GROUPS.get(k); if (g != null) out.add(end(g.project)); }
        for (String k : new ArrayList<>(TAGS.keySet())) {
            if (TAGS.containsKey(k)) {
                Ended e = end(Path.of(k));
                if (e != null) out.add(e);
            }
        }
        return out;
    }

    /** What the last end of the job in {@code project} found and ended; null when none ended yet. */
    public static Ended lastEnded(Path project) { return project == null ? null : LAST.get(key(project)); }

    /**
     * The sentence a job's end says when a group of the job was ended from outside CodeZaiku before it (a person's kill of its holder,
     * the system's out-of-memory killer): nothing was looked for in that group.
     */
    static final String GONE = "the job's group was ended from outside CodeZaiku before the job's end, so the end did not look in it for what the "
            + "job's commands left running; the system ends every process of a group when the group's first process goes.";

    /**
     * A group ended: when it is alive, what is in it is looked at (by the namespace this program holds), the group's first process is
     * ended, which ends everything in it, and what that look saw and is still there is ended by number and start time; when its holder
     * or its first process is gone, nothing is looked for ({@link #endDead}). The namespace is let go on every path.
     */
    private static Ended endGroup(Group g, String k) {
        try {
            if (!g.alive()) {
                endDead(g);
                return new Ended(0, List.of(), true, null, null, false, GONE);
            }
            Map<Long, Seen> inside = seen(g);
            try { g.holder.getOutputStream().close(); } catch (IOException ignored) { /* closed: the holder ends the init */ }
            signal(g.init, g.initStart, true);
            long until = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < until && (anyAlive(inside.values()) || same(g.init, g.initStart))) sleep(20);
            try { if (!g.holder.waitFor(2, TimeUnit.SECONDS)) g.holder.destroyForcibly(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            NetProxy.groupEnded(g.project, g.spec());
            int left = 0;
            for (Seen p : inside.values()) if (same(p.pid(), p.start()) && signal(p.pid(), p.start(), true)) left++;
            if (left > 0) log.warn("{} process(es) of the job's group in {} were still there after its end, and were ended by their numbers", left, g.project);
            return new Ended(inside.size(), named(inside.values().stream().map(Seen::name).toList()), true, null);
        } finally {
            release(g);
        }
    }

    /**
     * A group whose holder or first process is gone: no look by its namespace. Its first process, if it still runs (known by number and
     * start time), is ended, which ends everything in its namespace; the holder's input is closed and the holder ended; the namespace let go.
     */
    private static void endDead(Group g) {
        try {
            try { g.holder.getOutputStream().close(); } catch (IOException ignored) { /* closed */ }
            signal(g.init, g.initStart, true);
            try { if (!g.holder.waitFor(2, TimeUnit.SECONDS)) g.holder.destroyForcibly(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            NetProxy.groupEnded(g.project, g.spec());
            log.info("the job's group in {} was ended from outside CodeZaiku (its holder or its first process was gone); nothing was looked for in it", g.project);
        } finally {
            release(g);
        }
    }

    /**
     * An ACP cancel: what the job in {@code project} runs in its group ends now (the group's first process ended, which ends everything
     * in it), or, where it has no group, what carries its tag; the job goes on, and its next command makes a new group. Nothing of
     * another job's is touched. What was ended; null when nothing was there.
     */
    public static synchronized Ended stop(Path project) {
        String k = key(project);
        Group g = GROUPS.remove(k);
        // Mixed sandboxed + full-access sessions hold both a group and a tag; stop both while keeping
        // the tag registered until end() because the job goes on after a cancel.
        String tag = TAGS.get(k);
        Ended ge = g != null ? endGroup(g, k) : null;
        Ended te = tag != null ? endTagged(tag, NONE.getOrDefault(k, NO_SANDBOX)) : null;
        Ended e = ge != null && te != null ? merged(ge, te) : ge != null ? ge : te;
        if (e != null) STOPPED.merge(k, e, JobGroup::merged);   // two cancels of one job are said as one, at the job's end
        return e;
    }

    /**
     * A job's end with what a cancel had ended before it: the end's count, names and failed look stay its own (what was still running
     * at the end), the cancel's count and names are kept beside them with the cancel's own failed look, said as the cancel's, and a
     * group ended from outside that only the cancel met is still said.
     */
    static Ended withCancel(Ended end, Ended cancel) {
        boolean said = cancel.any() || cancel.failed() != null;
        return new Ended(end.count(), end.names(), end.grouped() || cancel.grouped(), end.noGroup(), end.failed(), end.groupsOnly(),
                end.gone() != null ? end.gone() : cancel.gone(),
                said ? new Ended(cancel.count(), cancel.names(), cancel.grouped(), cancel.noGroup(), ofACancel(cancel.failed())) : null);
    }

    /** Two cancels of one job said as one: how many and what, together; the later one's other words. */
    static Ended merged(Ended earlier, Ended later) {
        List<String> all = new ArrayList<>();
        for (Ended x : List.of(earlier, later)) {
            for (String n : x.names()) {
                if (n.equals("…")) continue;
                Matcher m = NAMED.matcher(n);
                if (m.matches()) for (int i = Integer.parseInt(m.group(2)); i > 0; i--) all.add(m.group(1));
                else all.add(n);
            }
        }
        return new Ended(earlier.count() + later.count(), named(all), earlier.grouped() || later.grouped(), later.noGroup(),
                later.failed() != null ? later.failed() : earlier.failed(), earlier.groupsOnly() || later.groupsOnly(),
                later.gone() != null ? later.gone() : earlier.gone());
    }

    /** A name as {@link #named} writes one seen more than once: "sleep (3)". */
    private static final Pattern NAMED = Pattern.compile("^(.*) \\((\\d+)\\)$");

    /** For tests: whether the job in {@code project} has a group now that is alive. */
    public static boolean liveGroup(Path project) {
        Group g = GROUPS.get(key(project));
        return g != null && g.alive();
    }

    /**
     * The processes in the group but its init, by their numbers here, with their names; read from /proc. In the group: in its PID
     * namespace, or in one a command made inside it (a process there is a child of one in the group, or of the init, by its parent's
     * number here); the init's end ends those too.
     */
    static Map<Long, String> members(Group g) {
        Map<Long, String> out = new TreeMap<>();
        for (Seen p : seen(g).values()) out.put(p.pid(), p.name());
        return out;
    }

    /**
     * As {@link #members}, each with its start time as the look saw it. A process is taken as the group's by its PID namespace only while
     * this program holds that namespace ({@link Held}): each process's namespace compared with the held one's identity, never with a
     * number remembered. Where it is not held, only between two readings that find the group's first process in that namespace, by its
     * number and start time (a zombie counts: it still holds the namespace); otherwise the look is empty.
     */
    static Map<Long, Seen> seen(Group g) {
        LOOKS.incrementAndGet();
        if (g.held() == null && !firstThere(g)) return new TreeMap<>();
        Map<Long, Seen> out = look(g);
        if (g.held() == null && !firstThere(g)) return new TreeMap<>();
        return out;
    }

    /** Whether the group's first process, by its number and start time (a zombie too), is in the group's PID namespace now. */
    static boolean firstThere(Group g) {
        try {
            return g.initStart != null && g.initStart.equals(startOf(g.init))
                    && Files.readSymbolicLink(Path.of("/proc/" + g.init + "/ns/pid")).toString().equals("pid:[" + g.pidIno + "]")
                    && g.initStart.equals(startOf(g.init));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Whether the process {@code p} (its /proc folder) is in the group's PID namespace: by what is held, or by the number between two readings. */
    private static boolean inGroup(Group g, Path p) throws IOException {
        if (g.held() == null) return Files.readSymbolicLink(p.resolve("ns/pid")).toString().equals("pid:[" + g.pidIno + "]");
        Map<String, Object> id = Files.readAttributes(p.resolve("ns/pid"), "unix:dev,ino");
        return ((Number) id.get("dev")).longValue() == g.held().dev() && ((Number) id.get("ino")).longValue() == g.held().ino();
    }

    private static Map<Long, Seen> look(Group g) {
        Map<Long, Seen> out = new TreeMap<>();
        Map<Long, Long> parents = new LinkedHashMap<>();
        Map<Long, Seen> others = new LinkedHashMap<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(Path.of("/proc"))) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
                long pid;
                try { pid = Long.parseLong(n); } catch (NumberFormatException e) { continue; }
                if (pid == g.init) continue;
                try {
                    String text = procText(p.resolve("stat"));
                    Seen one = seenOf(pid, text);
                    if (inGroup(g, p)) out.put(pid, one);
                    else { parents.put(pid, Long.parseLong(stat(text)[1])); others.put(pid, one); }
                } catch (IOException | RuntimeException e) {
                    // gone, or not this account's
                }
            }
        } catch (IOException e) {
            // no /proc here
        }
        for (boolean grew = true; grew; ) {   // a namespace made inside the group: what descends from the group's processes
            grew = false;
            for (Map.Entry<Long, Long> e : parents.entrySet()) {
                if (out.containsKey(e.getKey()) || !(out.containsKey(e.getValue()) || e.getValue() == g.init)) continue;
                out.put(e.getKey(), others.get(e.getKey()));
                grew = true;
            }
        }
        return out;
    }

    /** A process as a look at /proc sees it, from its stat: its number, its start time, its name cleaned ({@link #cleanName}). */
    static Seen seenOf(long pid, String statText) {
        String[] st = stat(statText);
        return new Seen(pid, st[2], cleanName(st[0]));
    }

    /**
     * A line of /proc/<pid>/stat read: the name (between the first '(' and the last ')', as the process set it, which may hold either and
     * a line break), the parent's number, the start time. A line cut short (no ')' after the name, or fewer fields than the start time's)
     * is refused in a sentence, and the look skips that process for that reason alone.
     */
    static String[] stat(String text) {
        int open = text.indexOf('('), close = text.lastIndexOf(')');
        if (open < 0 || close <= open || close + 2 > text.length()) throw new IllegalArgumentException("a stat line cut short: no end to its name");
        String[] f = text.substring(close + 2).split(" ");
        if (f.length < 20) throw new IllegalArgumentException("a stat line cut short: " + f.length + " fields after its name");
        return new String[]{text.substring(open + 1, close), f[1], f[19].strip()};
    }

    /** A file of /proc read as bytes and decoded ({@link #decoded}): what a process named itself can never make the read fail. */
    static String procText(Path file) throws IOException {
        return decoded(Files.readAllBytes(file));
    }

    /**
     * Bytes of /proc as text: UTF-8, each byte sequence that is not UTF-8 made U+FFFD (which {@link #cleanName} shows as '?') rather than
     * an error, so that a process is never skipped for the bytes of its name.
     */
    static String decoded(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * A process's name as the job's process set it (up to 15 bytes of its own choosing), as text that may be printed: every control
     * character, line break, invisible format character and anything else that is not printable text made '?', then passed through the
     * cleaner of git's and gh's output ({@link GitRemotes#clean}); at most 32 characters. Done where the name is read, so the sandbox
     * line, the log and the document get the same. Empty: "?".
     */
    static String cleanName(String raw) {
        if (raw == null) return "?";
        StringBuilder b = new StringBuilder();
        raw.codePoints().limit(32).forEach(c -> {
            int t = Character.getType(c);
            boolean bad = Character.isISOControl(c) || t == Character.FORMAT || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR
                    || t == Character.UNASSIGNED || t == Character.SURROGATE || t == Character.PRIVATE_USE || c == 0xFFFD;
            b.appendCodePoint(bad ? '?' : c);
        });
        String s = GitRemotes.clean(b.toString(), 32);
        return s.isEmpty() ? "?" : s;
    }

    /** The start time of the process {@code pid} now: from /proc on Linux, from the system elsewhere; null when there is none. */
    static String startOf(long pid) {
        if (Files.isDirectory(Path.of("/proc/self"))) {
            try { return stat(procText(Path.of("/proc/" + pid + "/stat")))[2]; } catch (IOException | RuntimeException e) { return null; }
        }
        return ProcessHandle.of(pid).flatMap(h -> h.info().startInstant()).map(Instant::toString).orElse(null);
    }

    /** Whether the process seen as {@code pid} with {@code start} still runs: the number has the same start time, and is not a zombie. */
    static boolean same(long pid, String start) {
        return start != null && start.equals(startOf(pid)) && !zombie(pid);
    }

    /**
     * A signal to the process seen as {@code pid} that started at {@code start}, and to no other: its start time compared again just
     * before, and the signal sent through a handle that carries it (the JDK compares it once more). False when another process has the
     * number now, or none.
     */
    static boolean signal(long pid, String start, boolean force) {
        if (start == null || !start.equals(startOf(pid))) return false;
        Optional<ProcessHandle> h = ProcessHandle.of(pid);
        if (h.isEmpty()) return false;
        try { return force ? h.get().destroyForcibly() : h.get().destroy(); } catch (IllegalStateException e) { return false; }
    }

    /**
     * Where the job had no group: every process that carries its tag in its environment, and on macOS every one still in a launch's
     * session while its keeper lives ({@link #living}), ended (politely, then outright), looked for three times; on Linux by /proc,
     * elsewhere by ps. Then the keepers. What was ended.
     */
    private static Ended endTagged(String tag, String why) {
        Map<Long, Seen> ended = new LinkedHashMap<>();
        String failed = null;
        for (int round = 0; round < 3; round++) {
            Look look = look(tag);
            Map<Long, Seen> found = look.found();
            if (round == 0 && look.unread() > 0) {
                failed = failedOf(look);
                log.warn("the end of job {} could not read the start time of {} process(es) of its commands, and left them alone{}", tag, look.unread(),
                        found.isEmpty() ? "; it found none it could end" : "");
            }
            found.keySet().removeIf(ended::containsKey);
            if (found.isEmpty() && round > 0) break;
            for (Seen p : found.values()) signal(p.pid(), p.start(), false);
            sleep(200);
            for (Seen p : found.values()) signal(p.pid(), p.start(), true);
            ended.putAll(found);
            sleep(100);
        }
        // the keepers last, each by its number and start time, and only while in its launch; one gone is left alone
        List<Launch> recorded = launches(tag);   // none where no launch was led (Linux): no look
        if (!recorded.isEmpty()) for (Map.Entry<Launch, String> k : living(recorded, launchKeys(psGroups(), recorded)).entrySet()) signal(k.getKey().keeper(), k.getValue(), true);
        try { Files.deleteIfExists(launchesOf(tag)); } catch (IOException e) { /* gone with the home */ }
        boolean groupsOnly = Sandbox.isMac() && recorded.stream().anyMatch(l -> !l.bySession());
        return new Ended(ended.size(), named(ended.values().stream().map(Seen::name).toList()), false, why, failed, groupsOnly);
    }

    /** The processes whose environment holds {@code TAG=tag}, but this one: by /proc on Linux, by ps -E elsewhere. */
    static Map<Long, String> tagged(String tag) {
        Map<Long, String> out = new TreeMap<>();
        for (Seen p : taggedSeen(tag).values()) out.put(p.pid(), p.name());
        return out;
    }

    /** As {@link #tagged}, each with its start time as the look saw it (taken before its environment is read). */
    static Map<Long, Seen> taggedSeen(String tag) { return look(tag).found(); }

    /** One look for the job tagged {@code tag}: what it found ({@link #taggedSeen}), and how many of the job's it could not read ({@link Look}). */
    static Look look(String tag) {
        Map<Long, Seen> out = new TreeMap<>();
        byte[] want = (TAG + "=" + tag).getBytes(StandardCharsets.UTF_8);
        long me = ProcessHandle.current().pid();
        List<Launch> recorded = launches(tag);   // read before the look: a launch recorded after it is found by a later look
        Path proc = Path.of("/proc");
        if (Files.isDirectory(proc)) {
            Set<Long> keepers = new HashSet<>();   // a launch's keeper is CodeZaiku's own, never the job's (no launch is recorded on Linux)
            for (Launch l : recorded) if (keeperStart(l) != null) keepers.add(l.keeper());
            try (DirectoryStream<Path> s = Files.newDirectoryStream(proc)) {
                for (Path p : s) {
                    String n = p.getFileName().toString();
                    if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
                    long pid;
                    try { pid = Long.parseLong(n); } catch (NumberFormatException e) { continue; }
                    if (pid == me || keepers.contains(pid)) continue;
                    try {
                        Seen one = seenOf(pid, procText(p.resolve("stat")));   // first: the environment read after is this process's or none
                        byte[] env = Files.readAllBytes(p.resolve("environ"));
                        if (holds(env, want) && one.start().equals(startOf(pid))) out.put(pid, one);
                    } catch (IOException | RuntimeException e) {
                        // gone, or not this account's
                    }
                }
            } catch (IOException e) {
                // none
            }
            return new Look(out, 0);
        }
        int unread = 0;
        try {   // macOS: ps prints each process's environment after its command with -E; the start time is taken as each line is read
            // each process's start in the same look that finds it, in the C locale and in UTC (TZ=UTC0: one zone that no setting of the
            // person's bends; a Java zone's name is not always a POSIX TZ of the same meaning: Java's "GMT+09:00", from TZ=JST-9, is UTC-9
            // to ps, round 8c), compared with its start as the system gives it when it is taken (fromPs) and again at the signal: a number
            // that changed hands since the look is left alone
            ProcessBuilder look = Programs.builder(null, List.of("ps", "-A", "-E", "-ww", "-o", "pid=", "-o", "pgid=", "-o", "lstart=", "-o", "command="));
            look.environment().put("LC_ALL", "C");
            look.environment().put("TZ", "UTC0");
            Process ps = look.redirectErrorStream(true).start();
            String text = new String(ps.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            ps.waitFor(10, TimeUnit.SECONDS);
            // a launch's session is taken only when its keeper, known by its number and start time, was in it at the look and lives AFTER
            // the look: then it has been in the session's first group without a break since the launch, the system can have given that
            // number to no other process, nor so to a session, and every process in the session at the look is the launch's
            Map<Long, Long> key = launchKeys(text, recorded);
            Map<Long, Long> launched = new LinkedHashMap<>();
            Set<Long> own = new HashSet<>(Set.of(me));
            for (Launch l : living(recorded, key).keySet()) { launched.put(l.leader(), l.began()); own.add(l.keeper()); }
            Look l = fromPs(text, tag, own, pid -> ProcessHandle.of(pid).flatMap(h -> h.info().command()).orElse(null), JobGroup::startOf, key, launched);
            out.putAll(l.found());
            unread = l.unread();
        } catch (IOException e) {
            // no ps
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new Look(out, unread);
    }

    /**
     * The processes of {@code ps -A -E -ww -o pid= -o pgid= -o lstart= -o command=}'s output that are the job's, but {@code own}: those that carry
     * its tag, and those in one of its launches ({@code key}: each process's launch, its session on macOS; {@code launches}: a launch's
     * leader, and the second it began) that started after that launch. macOS shows no environment of its own programs (a shell, sleep,
     * perl, env: measured on macOS 26.5), so a leftover of those is found by its launch alone. Each with its start time ({@code start})
     * and the name of its own program ({@link #nameOf}, from {@code program}: the path of its executable as the system has it), never
     * ps's {@code comm} column, which macOS cuts to 16 characters (a Python of Xcode's was named "Xc" by the last part of
     * "/Applications/Xc": round 8, a real job). {@code launches} holds only those whose keeper was alive after the look
     * ({@link #living}); {@code own}, this program and those keepers, is never the job's.
     */
    static Look fromPs(String text, String tag, Set<Long> own, LongFunction<String> program, LongFunction<String> start,
                       Map<Long, Long> key, Map<Long, Long> launches) {
        Map<Long, Seen> out = new TreeMap<>();
        int unread = 0;
        for (String line : text.split("\n")) {
            Matcher m = PS_LINE.matcher(line);
            if (!m.matches()) continue;   // not a line of ps's
            long pid;
            try { pid = Long.parseLong(m.group(1)); } catch (NumberFormatException e) { continue; }
            if (own.contains(pid)) continue;
            boolean tagged = line.contains(TAG + "=" + tag);
            Long launch = key.get(pid);
            Long began = launch == null ? null : launches.get(launch);
            if (!tagged && began == null) continue;   // not the job's
            String st = start.apply(pid);
            if (st == null) continue;   // gone since the look
            if (!m.group(3).equals(lstart(st))) { unread++; continue; }   // its start now is not the one the look read: left alone, counted
            boolean grouped = began != null && startedBy(st, began);
            if (tagged || grouped) out.put(pid, new Seen(pid, st, cleanName(nameOf(program.apply(pid), m.group(4)))));
        }
        return new Look(out, unread);
    }

    /**
     * The launches whose keeper lives, each with the keeper's start time ({@link #keeperStart}): in its launch at the look ({@code key},
     * read before: {@link #launchKeys}), its number and second as recorded. Only through these is anything signalled by a launch's number.
     */
    static Map<Launch, String> living(List<Launch> recorded, Map<Long, Long> key) {
        Map<Launch, String> out = new LinkedHashMap<>();
        for (Launch l : recorded) {
            if (!Long.valueOf(l.leader()).equals(key.get(l.keeper()))) continue;
            String ks = keeperStart(l);
            if (ks != null) out.put(l, ks);
        }
        return out;
    }

    /** {@code ps -A -o pid= -o pgid=}, by the ps found where no job writes; empty when there is none. */
    static String psGroups() {
        try {
            Process ps = Programs.builder(null, List.of("ps", "-A", "-o", "pid=", "-o", "pgid=")).redirectErrorStream(true).start();
            String text = new String(ps.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            ps.waitFor(10, TimeUnit.SECONDS);
            return text;
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    /**
     * Each process of {@code ps -o pid= -o pgid= …}'s output with the launch it is in, taken the way that launch's record says its lead
     * took ({@link Launch#bySession}), as the lead's own keeper takes it: a session's processes by their session, asked of the system by
     * perl's getsid (system call 310) on the lead's perl ({@link #leadPerl}); a group's by their process group, as ps gives it. A process
     * in no recorded launch has none. Where it is not macOS, which only this program's tests lead, every process's group. A getsid that
     * cannot be asked (a perl without syscall) gives a session's launch no process, so it is not living: nothing is ended by its number.
     */
    static Map<Long, Long> launchKeys(String psText, List<Launch> recorded) {
        Map<Long, Long> pgid = pgids(psText);
        if (!Sandbox.isMac()) return pgid;
        Set<Long> sessions = new HashSet<>(), groups = new HashSet<>();
        for (Launch l : recorded) (l.bySession() ? sessions : groups).add(l.leader());
        Map<Long, Long> out = new LinkedHashMap<>();
        for (Map.Entry<Long, Long> e : pgid.entrySet()) if (groups.contains(e.getValue())) out.put(e.getKey(), e.getValue());
        Programs.Found perl = leadPerl();
        if (sessions.isEmpty() || !perl.found() || pgid.isEmpty()) return out;
        List<String> cmd = new ArrayList<>(List.of(perl.path().toString(), "-e", "for (@ARGV) { my $s = eval { syscall(310, $_ + 0) }; print \"$_ $s\\n\" if defined $s }"));
        for (Long p : pgid.keySet()) cmd.add(String.valueOf(p));
        try {
            ProcessBuilder asked = Programs.builder(null, cmd).redirectErrorStream(true);
            asked.environment().keySet().removeAll(PERL_VARS);   // the system's perl, not the person's: none of their perl's modules or switches
            Process sid = asked.start();
            String text = new String(sid.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            sid.waitFor(10, TimeUnit.SECONDS);
            for (String line : text.split("\n")) {
                String[] w = line.strip().split(" ");
                try { if (w.length == 2 && !w[1].startsWith("-") && sessions.contains(Long.parseLong(w[1]))) out.put(Long.parseLong(w[0]), Long.parseLong(w[1])); }
                catch (NumberFormatException e) { /* not a line of ours */ }
            }
        } catch (IOException e) {
            // none: nothing is taken by its launch
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    /** A line of {@code ps -o pid= -o pgid= -o lstart= -o command=} in the C locale: number, group, start ("Mon Dec  7 02:07:39 2026"), the rest. */
    static final Pattern PS_LINE = Pattern.compile("^\\s*(\\d+)\\s+(\\d+)\\s+([A-Z][a-z]{2} [A-Z][a-z]{2} [ \\d]\\d \\d\\d:\\d\\d:\\d\\d \\d{4})\\s+(.*)$", Pattern.DOTALL);

    private static final DateTimeFormatter LSTART = DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.US);

    /** A start time as the system gives it on macOS ({@link #startOf}, an instant) written as ps writes it there in the C locale with TZ=UTC0. */
    static String lstart(String instant) {
        try { return LSTART.format(Instant.parse(instant).atZone(ZoneOffset.UTC)); } catch (RuntimeException e) { return null; }
    }

    /** Each process's group in {@code ps -o pid= -o pgid= …}'s output: its number to its group's. */
    static Map<Long, Long> pgids(String text) {
        Map<Long, Long> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String[] w = line.strip().split(" +", 3);
            if (w.length < 2) continue;
            try { out.put(Long.parseLong(w[0]), Long.parseLong(w[1])); } catch (NumberFormatException e) { /* not a line of ps's */ }
        }
        return out;
    }

    /** Whether a process that started at {@code start} (an instant, as {@link #startOf} gives it on macOS) started in or after second {@code began}. */
    private static boolean startedBy(String start, long began) {
        try { return Instant.parse(start).getEpochSecond() >= began; } catch (RuntimeException e) { return false; }
    }

    /**
     * macOS: where each launch of the job in a job with no group records itself, as the leader of a process group of its own: a folder of
     * CodeZaiku's own, which no job's commands write. One line a launch ({@link Launch}); a keeper that ended adds a line of how
     * ({@link #LEAD}: "ended", "program-gone"), which a launch's reading passes over.
     */
    static Path launchesOf(String tag) { return Config.home().resolve("sandbox").resolve("groups").resolve(tag + ".launches"); }

    /**
     * A launch on macOS as recorded: its process id, which is its group's number; the second it began; its keeper's process id and the
     * second the keeper took as it started; and whether it has a session of its own or a process group of its own ({@link #LEAD}: the
     * way its perl could take). A record of four numbers, as leads wrote them before the way was written, is a session's.
     */
    record Launch(long leader, long began, long keeper, long keeperSecond, boolean bySession) {
        Launch(long leader, long began, long keeper, long keeperSecond) { this(leader, began, keeper, keeperSecond, true); }
    }

    /** The launches of the job tagged {@code tag} ({@link #launchesOf}); none where none was made. A line that is not four numbers and a way is not a launch. */
    static List<Launch> launches(String tag) {
        List<Launch> out = new ArrayList<>();
        try {
            for (String l : Files.readAllLines(launchesOf(tag))) {
                String[] w = l.strip().split(" ");
                boolean way = w.length == 5 && (w[4].equals("session") || w[4].equals("group"));
                try { if (w.length == 4 || way) out.add(new Launch(Long.parseLong(w[0]), Long.parseLong(w[1]), Long.parseLong(w[2]), Long.parseLong(w[3]), !way || w[4].equals("session"))); }
                catch (NumberFormatException e) { /* not a line of ours */ }
            }
        } catch (IOException e) {
            // none recorded
        }
        return out;
    }

    /**
     * The start time of a launch's keeper, as {@link #startOf} gives it, when the keeper still runs, its number started in the second it recorded or
     * up to two before (it reads the clock as it starts; on Linux the system gives a start counted from the boot's whole second, up to a
     * second earlier); null when it is gone. While the keeper runs it is in the launch's group, which it has been since the launch made
     * it, so the system can give the group's number to no other process: every process in the group is the launch's. A keeper gone: the
     * group's number may have come round to anyone, and nothing is ever signalled by it. A process under the keeper's number that is not
     * the keeper would have had to get that number within two seconds of the keeper's start, a whole round of the system's numbers.
     */
    static String keeperStart(Launch l) {
        Optional<ProcessHandle> h = ProcessHandle.of(l.keeper());
        if (h.isEmpty() || !h.get().isAlive()) return null;
        Optional<Instant> at = h.get().info().startInstant();
        if (at.isEmpty()) return null;
        long s = at.get().getEpochSecond();
        return s <= l.keeperSecond() && s >= l.keeperSecond() - 2 ? startOf(l.keeper()) : null;   // as signal() compares it, on each system
    }

    /**
     * Perl's part of a launch on macOS, outside the sandbox: the variables taken from it put back for the command; a session of its own
     * (macOS's setsid, system call 147), so that everything the command starts stays in it, whatever process group it moves to, unless
     * it makes a session of its own, and so that it has no terminal: a command that asks the terminal for a password fails at once rather
     * than stop in the background (where it is not macOS, which only this program's tests lead, a process group of its own). On a perl
     * without perl's syscall (one built without it dies of the call: "The syscall function is unimplemented") the call is made inside an
     * eval, so it never ends the launch, and the session is made by POSIX's setsid, a library call every perl has (the module is loaded
     * only then); as no getsid can be asked there, the launch's processes are taken by its process group, the session's first, and the
     * way is "group". A setsid the system refuses gives the launch a process group of its own, also "group". The way taken ("session"
     * or "group") is written in the launch's record, by which the keeper's looks and this program's ({@link #launchKeys}) both take the
     * launch's processes. Then its
     * KEEPER, a process of CodeZaiku's in the session's first group, outside the sandbox (which lets a command signal only what is inside
     * it), its standard streams on /dev/null and its folder "/", so it holds none of the command's output and no folder of the project.
     * The launch is recorded (its number, its second, its keeper's number and second, its way) before the launch runs in perl's place. The
     * keeper looks four times a second: once the launch has ended it looks at the launch once (a session by getsid, system call 310; a
     * group by ps's pgid), and when nobody
     * else is in it, it writes "ended" under its number and ends; when somebody is, it stays, and the job's end ends them and it. When
     * this program is gone (killed outright), the keeper writes "program-gone" and ends the session's processes: TERM, then KILL two
     * seconds later, itself last; each process is taken with its start time in the look that finds it, and signalled only if that
     * start is still its own just before the signal (round 8b). It writes only to a record that is still there. No module is loaded;
     * ps is /bin/ps, never one found on the command's PATH, run in the C locale and in UTC (TZ=UTC0), both looks the same way, so a
     * start is compared as text written in one zone that no setting of the person's bends; the ps it starts for a look is not counted.
     */
    static final String LEAD = """
            my $f = shift @ARGV; my $j = shift @ARGV;
            while (@ARGV && $ARGV[0] ne "--") { my ($k, $v) = split /=/, shift(@ARGV), 2; $ENV{$k} = $v }
            shift @ARGV;
            my $mac = $^O eq "darwin"; my $way = "group";
            if ($mac) { my $s = eval { syscall(147) }; if (defined $s && $s >= 0) { $way = "session" } elsif (!defined $s && eval { require POSIX; defined POSIX::setsid() }) { } else { setpgrp(0, 0) } } else { setpgrp(0, 0) }
            my $g = $$; my $b = time();
            sub mark { if (-e $f && open(my $h, ">>", $f)) { print $h "$$ $_[0]\\n"; close $h } }
            sub members { my %m; local $ENV{LC_ALL} = "C"; local $ENV{TZ} = "UTC0"; my $s = open(my $p, "-|", "/bin/ps", "-A", "-o", "pid=", "-o", "pgid=", "-o", "lstart="); if ($s) { while (<$p>) { my ($c, $q, $st) = /^\\s*(\\d+)\\s+(\\d+)\\s+(.*?)\\s*$/ or next; next if $c == $$ || $c == $s; $m{$c} = $st if ($way eq "session" ? (eval { syscall(310, $c + 0) } // -1) == $g : $q == $g) } close $p } %m }
            sub hit { my ($sig, %m) = @_; return unless %m; my %now; local $ENV{LC_ALL} = "C"; local $ENV{TZ} = "UTC0"; if (open(my $p, "-|", "/bin/ps", "-o", "pid=", "-o", "lstart=", "-p", join(",", keys %m))) { while (<$p>) { $now{$1} = $2 if /^\\s*(\\d+)\\s+(.*?)\\s*$/ } close $p } kill $sig, grep { defined $now{$_} && $now{$_} eq $m{$_} } keys %m }
            if (pipe(my $r, my $w)) {
              my $a = fork;
              if (defined $a && !$a) {
                close $r;
                my $k = fork;
                if (defined $k && !$k) {
                  my $t = time();
                  open STDIN, "<", "/dev/null"; open STDOUT, ">", "/dev/null"; open STDERR, ">", "/dev/null"; chdir "/";
                  print $w "$$ $t\\n"; close $w;
                  my $looked = 0;
                  while (1) {
                    select undef, undef, undef, 0.25;
                    if (!kill 0, $j) {
                      mark("program-gone"); my %m = members(); hit("TERM", %m);
                      for (1 .. 8) { %m = members(); exit 0 unless %m; select undef, undef, undef, 0.25 }
                      hit("KILL", %m); exit 0;
                    }
                    if (!$looked && !kill 0, $g) { $looked = 1; my %m = members(); unless (%m) { mark("ended"); exit 0 } }
                  }
                }
                exit 0;
              }
              close $w;
              my $l = <$r>; close $r;
              waitpid $a, 0 if $a;
              if (defined $l && $l =~ /^(\\d+) (\\d+)$/ && open(my $h, ">>", $f)) { print $h "$g $b $1 $2 $way\\n"; close $h }
            }
            exec { $ARGV[0] } @ARGV or exit 127;
            """;

    /** macOS's own perl: a folder of the system's, which no job writes, and a perl whose syscall answers (round 9). */
    static final Path SYSTEM_PERL = Path.of("/usr/bin/perl");

    private static volatile Path leadPerlForTests;

    /** For tests: the perl a launch's lead and the reading of its sessions run on, in place of {@link #leadPerl}'s; null forgets it. */
    public static void leadPerlForTests(Path perl) { leadPerlForTests = perl; }

    /**
     * The perl a launch's lead ({@link #LEAD}) and the reading of its sessions ({@link #launchKeys}) run on, one for both: on macOS the
     * system's own, {@link #SYSTEM_PERL}, where it is there; otherwise the first on the person's PATH where no job writes ({@link
     * Programs#find}), which may be a perl built without syscall (a package manager's, before /usr/bin on the PATH: the lead then takes a
     * process group, {@link #LEAD}). The timeout CodeZaiku places for a job's commands on a machine with none runs on it too.
     */
    public static Programs.Found leadPerl() {
        Path t = leadPerlForTests;
        if (t != null) return new Programs.Found("perl", t, null);
        if (Sandbox.isMac() && Files.isExecutable(SYSTEM_PERL)) return new Programs.Found("perl", SYSTEM_PERL, null);
        return Programs.find(null, "perl");
    }

    /** What perl itself would read of the environment (an option string, a library path), taken away for perl and given back to the command. */
    public static final List<String> PERL_VARS = List.of("PERL5OPT", "PERL5LIB", "PERLLIB", "PERL5DB");

    /**
     * macOS: a launch of the job tagged {@code tag} as the leader of a process group of its own with a keeper in it ({@link #LEAD}),
     * recorded where no job writes ({@link #launchesOf}), so that the job's end finds what the command left in that group though macOS
     * shows no environment of its own programs. Perl is found where no job writes ({@link Programs}); none: the launch as it is, found
     * by its tag alone.
     */
    static List<String> leading(String tag, List<String> launch, Map<String, String> env) {
        Programs.Found perl = leadPerl();
        if (!perl.found()) return launch;
        Path f = launchesOf(tag);
        try { Files.createDirectories(f.getParent()); } catch (IOException e) { return launch; }
        List<String> out = new ArrayList<>(List.of(perl.path().toString(), "-e", LEAD, f.toString(), String.valueOf(ProcessHandle.current().pid())));
        for (String k : PERL_VARS) { String v = env.remove(k); if (v != null) out.add(k + "=" + v); }
        out.add("--");
        out.addAll(launch);
        return out;
    }

    /**
     * A process's own name: the last part of its program's path as the system has it, whatever the path's length or the spaces in it;
     * where that is not to be had, the last part of the first word of its command line.
     */
    static String nameOf(String programPath, String command) {
        if (programPath != null && !programPath.isBlank()) {
            try { Path f = Path.of(programPath).getFileName(); if (f != null) return f.toString(); } catch (RuntimeException e) { /* below */ }
        }
        String first = command == null ? "" : command.strip().split("\\s+", 2)[0];
        int slash = first.lastIndexOf('/');
        return slash >= 0 ? first.substring(slash + 1) : first;
    }

    private static boolean holds(byte[] env, byte[] want) {
        for (int start = 0; start < env.length; ) {
            int end = start;
            while (end < env.length && env[end] != 0) end++;
            if (end - start == want.length) {
                boolean same = true;
                for (int i = 0; i < want.length && same; i++) same = env[start + i] == want[i];
                if (same) return true;
            }
            start = end + 1;
        }
        return false;
    }

    /** At most ten names, each once with how many: "sleep (3), python3". */
    static List<String> named(Collection<String> names) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (String s : names) n.merge(s, 1, Integer::sum);
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : n.entrySet()) {
            if (out.size() == 10) { out.add("…"); break; }
            out.add(e.getValue() == 1 ? e.getKey() : e.getKey() + " (" + e.getValue() + ")");
        }
        return out;
    }

    /**
     * The {@code sandbox:} line of a job's end: what was ended, and where the job had no group, that what a command left may outlive it.
     * Null when nothing was left running and the job had its group, or ran its commands with no sandbox.
     */
    public static String line(Ended e) {
        if (e == null) return null;
        String end = endLine(e), cancelled = cancelled(e);
        if (cancelled == null) return end;
        return end == null ? "sandbox: " + cancelled : end + " " + capital(cancelled);
    }

    private static String capital(String sentence) { return Character.toUpperCase(sentence.charAt(0)) + sentence.substring(1); }

    /**
     * What a cancel of a prompt in the folder had ended before the job's end, as a sentence; null when it ended nothing. Said apart
     * from what the end ended: a process a cancel ended was not "still running at the job's end".
     */
    static String cancelled(Ended e) {
        if (e == null || e.byCancel() == null) return null;
        Ended c = e.byCancel();
        String ended = c.count() == 0 ? null : c.count() + " process" + (c.count() == 1 ? " was" : "es were")
                + " ended before the job's end, when a prompt working in this folder was cancelled: " + String.join(", ", c.names()) + ".";
        if (c.failed() == null) return ended;   // a cancel's look that failed is said as the cancel's, never as the end's
        return ended == null ? c.failed() : ended + " " + capital(c.failed());
    }

    private static String endLine(Ended e) {
        if (e.failed() != null) return "sandbox: " + e.failed();   // a look that failed is said, never a silent nothing
        if (e.gone() != null) {   // a group ended from outside: what was ended since (a later group), then the sentence
            String said = e.any() ? "sandbox: " + e.count() + " process" + (e.count() == 1 ? "" : "es") + " still running at the job's end "
                    + (e.count() == 1 ? "was" : "were") + " ended with it: " + String.join(", ", e.names()) + ". " : "sandbox: ";
            return said + (e.any() ? "T" : "t") + e.gone().substring(1);
        }
        if (!e.grouped() && Sandbox.isMac() && !e.any()) return null;   // macOS: nothing ended, nothing said
        String said = e.any() ? "sandbox: " + e.count() + " process" + (e.count() == 1 ? "" : "es") + " still running at the job's end " + (e.count() == 1 ? "was" : "were")
                + " ended with it: " + String.join(", ", e.names()) + "." : null;
        String note = note(e);
        if (note == null) return said;
        // with no sandbox at all the job's first line has said its commands are not sandboxed: the sentence comes only with what was ended
        if (said == null) return NO_SANDBOX.equals(e.noGroup()) ? null : "sandbox: t" + note.substring(1);
        return said + " " + note;
    }

    /** Where the job had no group: why, and what that leaves, as a sentence; null where it had one. */
    public static String note(Ended e) {
        if (e != null && e.gone() != null) return Character.toUpperCase(e.gone().charAt(0)) + e.gone().substring(1);
        if (e == null || e.grouped()) return null;
        if (Sandbox.isMac()) return e.groupsOnly() ? MAC_GROUP_NOTE : MAC_NOTE;
        return "This machine gives the job no group of its own (" + e.noGroup() + "), so a process a command left running that clears its environment, "
                + "or that a program started outside the sandbox, may outlive the job; those found by the job's tag were ended with it.";
    }

    /**
     * macOS: what its end cannot find, in one plain sentence (SECURITY.md has the whole of it). It finds what carries the job's tag (a
     * Python, node, Java: macOS shows their environment) and whatever is still in one of its commands' sessions while that session's
     * keeper lives ({@link #LEAD}), whatever process group it moved to; it does not find one of macOS's own programs, or one that cleared
     * its environment, that made a session of its own, nor what a program outside the sandbox started (round 8b).
     */
    static final String MAC_NOTE = "On macOS a process that put itself in a session of its own, or that a program outside the sandbox started, "
            + "may still be running.";

    /**
     * macOS, where a launch of the job was taken by its process group (the perl found has no syscall to ask a session's members, {@link
     * #LEAD}): what is in a launch's process group is found and ended as before; one of macOS's own programs that moved to another
     * group is not.
     */
    static final String MAC_GROUP_NOTE = "On macOS a process that put itself in a process group or a session of its own, or that a program outside "
            + "the sandbox started, may still be running.";

    private static boolean anyAlive(Collection<Seen> seen) {
        for (Seen p : seen) if (same(p.pid(), p.start())) return true;
        return false;
    }

    private static boolean zombie(long pid) {
        try {
            String stat = procText(Path.of("/proc/" + pid + "/stat"));
            return stat.substring(stat.lastIndexOf(')') + 2).startsWith("Z");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String firstLine(InputStream in, long millis) {
        AtomicReference<String> got = new AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            StringBuilder b = new StringBuilder();
            try {
                int c;
                while ((c = in.read()) >= 0 && c != '\n') b.append((char) c);
                got.set(b.toString());
            } catch (IOException e) {
                got.set(b.toString());
            }
        });
        try { t.join(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return got.get();
    }

    /** For tests: every group ended, every tag and refusal forgotten. */
    public static synchronized void forgetForTests() {
        endAll();
        GROUPS.clear(); TAGS.clear(); NONE.clear(); LAST.clear(); ENDED.clear(); DIED.clear(); STOPPED.clear();
    }
}
