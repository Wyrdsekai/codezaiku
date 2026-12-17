package org.codezaiku;

import org.codezaiku.SelfUpdate.Layout;
import org.codezaiku.SelfUpdate.Outcome;
import org.codezaiku.SelfUpdate.Result;
import org.codezaiku.SelfUpdate.Trial;
import org.codezaiku.exec.Programs;
import org.codezaiku.mcp.McpJobs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * When CodeZaiku updates itself, and in which process. Every use of the program (a chat, the web app, run, code, review, ask,
 * fix, serve, watch, mcp, acp, and the rest) takes the day's turn at its start, on a thread that never holds the program up (with
 * the check on, in check as in auto: where the install does not update itself, the process only makes the day's check):
 * when the day's ask for the latest release is due, or a newer release is known and not installed, it starts {@code codezaiku
 * update background}, a process of its own in a session of its own, with nothing on its standard input and its output in
 * {@code ~/.codezaiku/logs/update.log}. That process asks GitHub at most once a day, and installs a newer release beside the
 * one that runs ({@link SelfUpdate#install}); the program that started it goes on and ends as it would have, its answer, its
 * output and its exit code untouched. A program that runs for days takes the turn again every day.
 *
 * <p>The person is told once, where they look (a chat's first lines, the web app's page, {@code codezaiku update}, doctor,
 * setup, a command typed at a terminal, an assistant): that CodeZaiku now updates itself, with the command that turns it off, and
 * what an automatic update did. Which line is shown where is {@link Notice}'s.
 */
public final class AutoUpdate {

    private AutoUpdate() { }

    /** The commands that are not a use of the program: the update itself, the version, the help and the settings. */
    static final Set<String> NOT_A_USE = Set.of("update", "--version", "-v", "version", "help", "-h", "--help", "config", "init");

    /** The property that marks a job the MCP server started as a process of its own: its server took the turn. */
    static final String MCP_JOB_PROPERTY = "codezaiku.mcp.job";

    /** Whether a start with these arguments is a use of the program, which takes the day's turn. */
    static boolean aUse(String[] args) {
        return args.length > 0 && !NOT_A_USE.contains(args[0]) && System.getProperty(MCP_JOB_PROPERTY) == null;
    }

    /** Whether this install updates itself here: automatic updates are on, and the install can replace itself. */
    static boolean takesTheTurn() {
        try { return SelfUpdate.mode().equals("auto") && SelfUpdate.notHere() == null; }
        catch (RuntimeException e) { return false; }
    }

    /**
     * Whether the update process makes the day's check here, whether or not it installs: an install (not the source tree), with the check
     * on (auto or check). An install used only over MCP, only through run, or only in a typed command is checked from its first use, and
     * hears the project's message; a check made on a thread of a short command was cut off at its end, and spent the day's turn unasked.
     */
    static boolean checksHere() {
        try { return SelfUpdate.checks() && InstallCount.anInstall(); }
        catch (RuntimeException e) { return false; }
    }

    /**
     * At every start: the version this program runs from is marked in use ({@link #holdInUse}); on a use of an install that updates
     * itself, the day's turn starts on a daemon thread, which never keeps the program alive and never holds up its work. Nothing here
     * writes to stdout or stderr, and nothing here can end the program.
     */
    static void atStart(String[] args) {
        holdInUse();
        try {
            if (!aUse(args) || !checksHere()) return;
            Thread t = new Thread(AutoUpdate::daily, "codezaiku-update");
            t.setDaemon(true);
            t.start();
            // A program that ends at once (an MCP host that only greets it, a short command) would end the turn before it started the
            // update, and a short use would never update: its end waits for the first turn, a few file reads and at most the start of
            // one process, never for the update itself, and for three seconds at most. Its answer is out by then.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { FIRST_TURN.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            }, "codezaiku-update-turn"));
        } catch (Throwable ignored) { }
    }

    /** Counted down when the first turn has decided, and started the update process if it was due. */
    private static final CountDownLatch FIRST_TURN = new CountDownLatch(1);

    /** How often a program that runs for days looks whether the turn is due: a check nobody answered is tried again after its back-off. */
    static final long LOOK_MS = 3_600_000;

    /** The turn now, and again for as long as the program runs: it looks every hour, and the turn starts something only when it is due. */
    static void daily() {
        while (!Thread.currentThread().isInterrupted()) {
            try { turn(); } catch (Throwable ignored) { } finally { FIRST_TURN.countDown(); }
            try { Thread.sleep(LOOK_MS); } catch (InterruptedException e) { return; }
        }
    }

    /**
     * The turn: when something is due, the update process starts: the day's check, and where this install updates itself a release to
     * install. The setting is read again, so a change made since is kept.
     */
    static void turn() throws IOException {
        if (!checksHere() || SelfUpdate.updating()) return;
        if (!takesTheTurn()) { if (SelfUpdate.askDue()) start(); return; }
        Path root = SelfUpdate.root();
        if (!due(SelfUpdate.askDue(), SelfUpdate.cached(), SelfUpdate.installedVersion(root), SelfUpdate.held(), tried(), System.currentTimeMillis())) return;
        start();
    }

    /** Whether the update process has something to do: the day's ask, or a release to install. */
    static boolean due(boolean askDue, String latest, String installed, String held, Tried tried, long now) {
        return askDue || wanted(latest, installed, held, tried, now);
    }

    /**
     * Whether {@code latest} should be installed by itself: newer than the installed version, not the version that did not start here
     * (only that one: a newer release is taken), and not one whose install failed within the day (it is tried again tomorrow).
     */
    static boolean wanted(String latest, String installed, String held, Tried tried, long now) {
        if (latest == null || ResearchZoshoInstall.compareVersions(latest, installed) <= 0) return false;
        if (SelfUpdate.heldBack(latest, held)) return false;
        return tried == null || !tried.version().equals(latest) || now - tried.at() > SelfUpdate.DAY_MS;
    }

    // ── the update process ──────────────────────────────────────────────────────────────────────────────────────────

    /** The process ids of the update processes this program started: what its own end leaves alone. */
    private static final Set<Long> STARTED = ConcurrentHashMap.newKeySet();

    /** Whether a process is an update process this program started, which goes on after it ends. */
    public static boolean startedHere(ProcessHandle p) { return STARTED.contains(p.pid()); }

    /** The update processes this program started that are still its own, and what they started (a download, the new version's trial). */
    public static Set<Long> spared() {
        Set<Long> out = ConcurrentHashMap.newKeySet();
        for (Long pid : STARTED) ProcessHandle.of(pid).ifPresent(h -> { out.add(pid); h.descendants().forEach(d -> out.add(d.pid())); });
        return out;
    }

    static Path logFile() { return Config.home().resolve("logs").resolve("update.log"); }

    /**
     * Starts {@code codezaiku update background} as a process of its own. On Linux and macOS: this program's own Java and class path,
     * the home it reads, in a new session (Perl's setsid after a fork, so the process belongs to nobody's terminal and is no child of
     * this program; else setsid; else as it is), its input the null device, its output appended to the update log. On Windows a
     * throwaway PowerShell starts the launcher of this version with Start-Process, which gives it a hidden window and none of this
     * program's handles, so a host reading this program's output is not held by it.
     */
    static void start() throws IOException {
        Path log = logFile();
        Files.createDirectories(log.getParent());
        boolean windows = ResearchZoshoInstall.windows();
        List<String> cmd;
        ProcessBuilder.Redirect said;
        if (windows) {
            Path bat = SelfUpdate.runningHome().resolve("bin").resolve("codezaiku.bat");
            cmd = List.of("powershell", "-NoProfile", "-NonInteractive", "-Command",
                    "Start-Process -FilePath '" + bat.toString().replace("'", "''") + "' -ArgumentList 'update','background' -WindowStyle Hidden");
            said = ProcessBuilder.Redirect.DISCARD;
        } else {
            cmd = detached(program());
            said = ProcessBuilder.Redirect.appendTo(log.toFile());
        }
        // found where no job writes (Programs), with that PATH too: by its bare name Windows takes a powershell.exe from the folder this
        // program was started in, a project, before its own
        Process p = Programs.builderForThisProgram(null, cmd).redirectOutput(said).redirectError(said)
                .redirectInput(ProcessBuilder.Redirect.from(new File(windows ? "NUL" : "/dev/null"))).directory(Config.home().toFile()).start();
        STARTED.add(p.pid());
    }

    /**
     * This program again, as {@code update background}: the same Java, its options that are safe to repeat ({@link McpJobs#safeToRepeat}),
     * the home, the class path. The options are read off this process's own command line, which is quick; the management interface,
     * which McpJobs reads, takes longer to load than a short use of the program lasts.
     */
    static List<String> program() {
        List<String> cmd = new ArrayList<>();
        ProcessHandle.Info self = ProcessHandle.current().info();
        cmd.add(self.command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        List<String> given = self.arguments().map(List::of).orElse(null);
        cmd.addAll(given != null ? safeOptions(given) : safeOptions(ManagementFactory.getRuntimeMXBean().getInputArguments()));
        cmd.add("-Duser.home=" + System.getProperty("user.home"));
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(FamiliarMain.class.getName());
        cmd.add("update");
        cmd.add("background");
        return cmd;
    }

    /** The options of a Java command line, up to its main class, that are safe to give a second JVM ({@link McpJobs#safeToRepeat}). */
    static List<String> safeOptions(List<String> given) {
        List<String> out = new ArrayList<>();
        String main = FamiliarMain.class.getName();
        for (int i = 0; i < given.size(); i++) {
            String a = given.get(i);
            if (a.equals(main)) break;   // the program's own arguments follow
            if (a.equals("-cp") || a.equals("-classpath") || a.equals("--class-path")) { i++; continue; }
            // an option given with its value apart (--add-opens java.base/java.lang=ALL-UNNAMED, as the start scripts give it) is
            // judged and passed whole, in the form with "=", which Java takes as well
            if (a.startsWith("--") && !a.contains("=") && i + 1 < given.size() && !given.get(i + 1).startsWith("-") && !given.get(i + 1).equals(main))
                a = a + "=" + given.get(++i);
            if (McpJobs.safeToRepeat(a)) out.add(a);
        }
        return out;
    }

    /** {@code cmd} in a session of its own and no child of this program: Perl forks, the child calls setsid and runs it; else setsid; else as it is. */
    static List<String> detached(List<String> cmd) {
        List<String> out = new ArrayList<>();
        String perl = systemProgram("perl"), setsid = systemProgram("setsid");
        if (perl != null) { out.add(perl); out.add("-MPOSIX"); out.add("-e"); out.add("fork and exit 0; POSIX::setsid(); exec { $ARGV[0] } @ARGV or exit 127"); out.add("--"); }
        else if (setsid != null) out.add(setsid);
        out.addAll(cmd);
        return out;
    }

    /** A program in the system's own folders, where no job writes; null when none is there. */
    static String systemProgram(String name) {
        for (String d : List.of("/usr/bin", "/bin", "/usr/local/bin", "/opt/homebrew/bin")) {
            Path p = Path.of(d, name);
            if (Files.isExecutable(p)) return p.toString();
        }
        return null;
    }

    /**
     * {@code codezaiku update background}: the update process. Where this install does not update itself (check, or an install that
     * cannot replace itself) it makes the day's check and nothing else. Where it does, under the update lock it reads the latest release
     * (asked at most once a day) and installs it when it is wanted ({@link #wanted}). What it did goes to the update log, and once to the
     * person ({@link #news}). Ends 0, or with the update's own code.
     */
    static int background() {
        try {
            if (!takesTheTurn()) {   // check, or an install that does not replace itself: the day's check, and the message after it; nothing installed, nothing logged
                if (checksHere() && SelfUpdate.askDue()) SelfUpdate.askNow();
                return 0;
            }
        } catch (RuntimeException e) { return 1; }
        try { Files.createDirectories(logFile().getParent()); } catch (IOException e) { return 1; }
        try (PrintStream log = new PrintStream(new FileOutputStream(logFile().toFile(), true), true, StandardCharsets.UTF_8)) {
            Path root = SelfUpdate.root();
            Layout l = new Layout(root, ResearchZoshoInstall.windows());
            Outcome o = SelfUpdate.guarded(SelfUpdate.lockFile(),
                    () -> backgroundLocked(l, log, SelfUpdate::latestDaily, SelfUpdate.downloadBase(), SelfUpdate::trial, SelfUpdate.runningHome(), System.currentTimeMillis()));
            return o.result().code;
        } catch (IOException | RuntimeException e) {
            return 1;
        }
    }

    /** The update process's work under the lock: the latest release installed when it is wanted, what happened said. */
    static Outcome backgroundLocked(Layout l, PrintStream log, Supplier<String> latest, String base, Trial trial, Path running, long now) {
        String have = SelfUpdate.installedVersion(l);
        String v = latest.get();
        if (!wanted(v, have, SelfUpdate.held(), tried(), now)) return new Outcome(Result.CURRENT, have, have, "");
        String when = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        log.println(when + "  codezaiku: " + v + " is out; installing it beside " + have);
        Outcome o = SelfUpdate.nowLocked(l, v, () -> v, base, false, log, trial, running);
        log.println(when + "  " + o.note());
        if (o.result() == Result.UPDATED) {
            clearTried();
            news("CodeZaiku updated itself to " + v + " (from " + have + ").");
        } else if (o.result() == Result.FAILED) {
            if (v.equals(SelfUpdate.held())) news(o.note());
            else {
                Tried before = tried();
                if (before == null || !before.version().equals(v)) news("CodeZaiku " + v + " is out and could not be installed by itself (" + o.note() + "). It tries again tomorrow; codezaiku update now shows each step.");
                markTried(v, now);
            }
        }
        return o;
    }

    /** An automatic install that failed for a reason other than the version itself (the network, the disk): it is tried again after a day. */
    record Tried(String version, long at) { }

    static Path triedMark() { return Config.home().resolve("update-tried"); }

    static Tried tried() {
        try {
            if (!Files.isRegularFile(triedMark())) return null;
            String[] w = Files.readString(triedMark(), StandardCharsets.UTF_8).strip().split("\\s+");
            return w.length == 2 ? new Tried(w[0], Long.parseLong(w[1])) : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    static void markTried(String version, long at) {
        try { Files.createDirectories(triedMark().getParent()); Files.writeString(triedMark(), version + " " + at + "\n", StandardCharsets.UTF_8); } catch (IOException ignored) { }
    }

    static void clearTried() { try { Files.deleteIfExists(triedMark()); } catch (IOException ignored) { } }

    // ── the version in use ──────────────────────────────────────────────────────────────────────────────────────────

    /** The channel whose shared lock says this program runs from its version, held to the program's end: the system lets go of it then, however it ends. */
    private static volatile FileChannel inUse;

    /**
     * A shared lock on the {@code .in-use} file of the version this program runs from, so that an update does not remove that version
     * while it runs ({@link SelfUpdate#inUse}). Nothing when the program runs from the source tree or from a folder it cannot write.
     */
    static void holdInUse() {
        try {
            Path home = SelfUpdate.runningHome();
            if (home == null || inUse != null) return;
            Path f = home.resolve(SelfUpdate.IN_USE);
            if (!Files.exists(f)) {
                if (!Files.isWritable(home)) return;
                SelfUpdate.makeInUseFile(home);
            }
            FileChannel ch = FileChannel.open(f, StandardOpenOption.READ);
            FileLock l = ch.tryLock(0, Long.MAX_VALUE, true);
            if (l == null) { ch.close(); return; }
            inUse = ch;
        } catch (Throwable ignored) { }
    }

    // ── what the person is told ─────────────────────────────────────────────────────────────────────────────────────

    /** Said once to a person whose install now updates itself without having asked for it: an install from before this default, or a new one. */
    static final String TOLD = SelfUpdate.AUTO_SAID;

    static Path toldMark() { return Config.home().resolve("update-told"); }
    static Path newsFile() { return Config.home().resolve("update-news"); }

    /** A line for the person, shown once where they look next. */
    static void news(String line) {
        try {
            Files.createDirectories(newsFile().getParent());
            Files.writeString(newsFile(), line.replace('\n', ' ') + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
    }

    /** Whether the person is still to be told that CodeZaiku updates itself: they set nothing, it does, and nobody told them yet. */
    static boolean toldDue(boolean takesTheTurn) { return SelfUpdate.setting() == null && takesTheTurn && !Files.exists(toldMark()); }

    /** The person was told (the installer said it, or {@code codezaiku update} showed the mode). */
    static void markTold() {
        try { Files.createDirectories(toldMark().getParent()); Files.writeString(toldMark(), "", StandardCharsets.UTF_8); } catch (IOException ignored) { }
    }

    /**
     * What the person is told once, where they look: that CodeZaiku now updates itself, and what an automatic update did. What is
     * returned here is not returned again.
     */
    public static List<String> sayOnce() { return sayOnce(takesTheTurn()); }

    static List<String> sayOnce(boolean takesTheTurn) {
        List<String> out = pending(takesTheTurn);
        told(out);
        return out;
    }

    /** What is still to be told once, as {@link #sayOnce} would say it, without marking it told: a page shows it until its button is pressed. */
    static List<String> pending(boolean takesTheTurn) {
        List<String> out = new ArrayList<>();
        try {
            if (toldDue(takesTheTurn)) out.add(TOLD);
            Path f = newsFile();
            if (Files.isRegularFile(f)) for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) if (!l.isBlank()) out.add(l.strip());
        } catch (IOException | RuntimeException ignored) { }
        return out;
    }

    /** These lines told: the mark made when they carry it, and they leave the news, so a line an update wrote since stays to be told. */
    static void told(List<String> lines) {
        try {
            if (lines.contains(TOLD)) markTold();
            Path f = newsFile();
            if (!Files.isRegularFile(f)) return;
            List<String> left = new ArrayList<>();
            for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) if (!l.isBlank() && !lines.contains(l.strip())) left.add(l.strip());
            if (left.isEmpty()) Files.deleteIfExists(f);
            else Files.write(f, left, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ignored) { }
    }

}
