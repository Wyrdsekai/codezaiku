package org.codezaiku.mcp;

import org.codezaiku.exec.Programs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A job the MCP server starts for {@code code}, {@code review} or {@code ask}: the command itself ({@code codezaiku run|review|ask …}) as
 * a process of its own, in a session of its own, its state in a folder of its own under CodeZaiku's home ({@code mcp-jobs/<id>}, readable
 * by its owner alone): {@code job.json} (what was asked, and the job's secret part), {@code pid} (its process), {@code status.json} (its
 * status file: what it is doing, whole at every read), {@code document.json} (its one document, its standard output) and
 * {@code stderr.txt}. Nothing of a job lives in the server's memory: a server process that never saw the job reads it from its folder, by
 * its id. A job handed back as a task or started with {@code async} goes on when its server ends; a job a call waits for is tied to its
 * server ({@link #endWithServer}).
 *
 * <p>A job's id is {@code <name>.<part>}: its folder's name, and a part made with the secure random source and kept in its folder,
 * compared in constant time. An id that opens nothing (no such folder, another part, a folder of no job) is answered alike. A folder is
 * kept {@code mcp.job_days} days (7) after its job ended, then removed. At most {@code mcp.jobs} (4) jobs run at once in one home.
 *
 * <p>The program starts itself the way it runs: the Java it runs on ({@code ProcessHandle.current().info().command()}), the job's folder
 * named first ({@link #MARK}), the server's options that are safe to repeat ({@link #safeToRepeat}), the home it reads now, its class
 * path, and its main class. That is the same whether it was started by an installed release's launcher ({@code bin/codezaiku}, which runs
 * {@code java … -classpath lib/… org.codezaiku.FamiliarMain}) or by the tree's launcher, which runs the built classes the same way. A
 * session of its own: {@code setsid} where there is one (Linux), else Perl's {@code POSIX::setsid} (macOS has no setsid), else a plain
 * start (Windows). Neither forks: the process started is the job itself, and its id is the one kept in {@code pid}.
 */
public final class McpJobs {
    private McpJobs() { }

    private static final ObjectMapper M = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The setting: the days a job's folder is kept after the job ended. */
    public static final String DAYS = "CODEZAIKU_MCP_JOB_DAYS";
    /** The setting: how many jobs started over MCP run at once in one home. */
    public static final String JOBS = "CODEZAIKU_MCP_JOBS";
    /** The setting: the minutes a job started over MCP waits for a place in line when its caller gave no {@code wait}. */
    public static final String LINE_WAIT = "CODEZAIKU_MCP_LINE_WAIT";
    /** What an id that opens nothing is told, for every reason. */
    public static final String NO_SUCH_TASK = "No task has that id.";

    static int days() { return Math.max(1, Config.getInt(DAYS, 7)); }
    static long keptMs() { return days() * 86_400_000L; }
    static int most() { return Math.max(1, Config.getInt(JOBS, 4)); }
    static int lineWaitMinutes() { return Math.max(1, Config.getInt(LINE_WAIT, 30)); }

    static Path root() { return Config.home().resolve("mcp-jobs"); }

    /** A job: its folder's name, its secret part, its folder. */
    public record Job(String name, String part, Path dir) {
        /** The job's id as a task's and job_status's: its name and its part. */
        public String id() { return name + "." + part; }
        Path status() { return dir.resolve("status.json"); }
        Path document() { return dir.resolve("document.json"); }
        Path cancelled() { return dir.resolve("cancelled"); }
        Path pid() { return dir.resolve("pid"); }
    }

    /** Where a job stands: started (its process alive, no status file yet), running, ended (its document there), or dead (its process gone, no end written). */
    public enum Phase { STARTING, RUNNING, ENDED, DEAD }

    /**
     * A job as read now: its phase; its status file as last written (null before the first); its document (once ended; for a dead job, one
     * that says so); whether a cancel ended it; when it was created and last changed.
     */
    public record State(Phase phase, JsonNode status, ObjectNode document, boolean cancelled, Instant created, Instant updated) {
        /** Still going: starting or running. */
        public boolean live() { return phase == Phase.STARTING || phase == Phase.RUNNING; }
    }

    private static final Pattern NAME = Pattern.compile("j\\d{8}-\\d{6}-[0-9a-f]{8}");
    private static final Pattern ID = Pattern.compile("(" + NAME.pattern() + ")\\.([A-Za-z0-9_-]{32})");

    /** A new job's folder, made readable by its owner alone, with its secret part kept in it. */
    static Job create(String verb, List<String> argv, String project) throws IOException {
        Files.createDirectories(root());
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        String part = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        for (int tries = 0; tries < 5; tries++) {
            byte[] r = new byte[4];
            RANDOM.nextBytes(r);
            String name = "j" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now()) + "-" + HexFormat.of().formatHex(r);
            Path dir = root().resolve(name);
            try {
                if (root().getFileSystem().supportedFileAttributeViews().contains("posix"))
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                else Files.createDirectory(dir);
            } catch (FileAlreadyExistsException e) { continue; }
            ObjectNode j = M.createObjectNode();
            j.put("verb", verb);
            j.put("project", project);
            j.set("argv", M.valueToTree(argv));
            j.put("createdAt", Instant.now().toString());
            j.put("part", part);
            Files.writeString(dir.resolve("job.json"), M.writerWithDefaultPrettyPrinter().writeValueAsString(j) + "\n", StandardCharsets.UTF_8);
            return new Job(name, part, dir);
        }
        throw new IOException("no folder for the job could be made under " + root());
    }

    /** A new job's folder, or none when {@link #most} jobs already run in this home: those jobs. */
    record Made(Job job, List<Job> running) { }

    /**
     * A new job's folder when fewer than {@link #most} jobs run in this home, counted from the jobs' folders whose processes are alive, by
     * the check that guards a signal; counted and made under a lock of the home's, so two servers cannot both take the last place.
     */
    static Made createWithin(String verb, String project) throws IOException {
        Files.createDirectories(root());
        FileChannel ch = null;
        FileLock lock;
        try {
            ch = FileChannel.open(root().resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = ch.lock();
        } catch (IOException | UnsupportedOperationException | OverlappingFileLockException e) {
            // a file system that takes no lock: the count is not kept, as the line's is not in the same case, and the job starts
            if (ch != null) try { ch.close(); } catch (IOException ignored) { }
            if (!NO_LOCK_SAID.getAndSet(true))
                System.err.println("codezaiku mcp: the number of jobs started over MCP cannot be kept in " + root() + " (it takes no lock: " + e
                        + "); jobs start without that number (mcp.jobs)");
            return new Made(create(verb, List.of(), project), List.of());
        }
        try (FileChannel c = ch; FileLock l = lock) {
            List<Job> running = running();
            if (running.size() >= most()) return new Made(null, running);
            return new Made(create(verb, List.of(), project), running);
        }
    }

    /** The lock the count is taken under, in the jobs' folder. */
    static final String LOCK = ".count.lock";
    /** Whether this server said that the count cannot be kept: once. */
    static final AtomicBoolean NO_LOCK_SAID = new AtomicBoolean();

    /**
     * The jobs of this home whose processes are alive (starting or running), oldest first. A folder once found ended or dead is marked so
     * ({@link #OVER}) and is not read again: a week of ended jobs costs nothing here.
     */
    static List<Job> running() {
        List<Job> out = new ArrayList<>();
        for (Job j : all()) if (!Files.exists(j.dir().resolve(OVER)) && state(j).live()) out.add(j);
        return out;
    }

    /** The mark of a job found ended or dead: written once, and what it says ("ended" or "dead") is the job's phase from then on. */
    static final String OVER = "over";

    /** Every job's folder in this home, oldest first (a folder of another kind, or a link, is none). */
    private static List<Job> all() {
        List<Job> out = new ArrayList<>();
        if (!Files.isDirectory(root())) return out;
        try (Stream<Path> dirs = Files.list(root())) {
            for (Path d : dirs.sorted().toList()) {
                if (!NAME.matcher(d.getFileName().toString()).matches() || !Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) continue;
                try { out.add(new Job(d.getFileName().toString(), M.readTree(Files.readString(d.resolve("job.json"))).path("part").asText(""), d)); }
                catch (IOException | RuntimeException e) { /* not a job's folder */ }
            }
        } catch (IOException ignored) { }
        return out;
    }

    /** A file of the job's own, for a text the command reads with {@code @FILE} (a task, a question, rules, a brief): its path. */
    static Path text(Job j, String name, String text) throws IOException {
        Path f = j.dir().resolve(name);
        Files.writeString(f, text, StandardCharsets.UTF_8);
        return f;
    }

    /**
     * Starts {@code codezaiku <verb> <argv…>} for the job, as a process of its own: its document to the job's {@code document.json}, its
     * narration to {@code stderr.txt}, nothing on its standard input; its process id kept in {@code pid}. {@code attached}: a call waits
     * for it, and it ends when this server does ({@link #endWithServer}). {@code lineWait}: the minutes it waits for a place in line, when
     * its caller gave none (null: as the caller said).
     */
    static void launch(Job j, String verb, List<String> argv, boolean attached, Integer lineWait) throws IOException {
        List<String> cmd = detached(program(j, verb, argv, attached, lineWait));
        // this program's own Java: it gives what it starts outside the sandbox the environment Programs makes, and its job's commands the person's
        ProcessBuilder pb = Programs.builderForThisProgram(null, cmd).directory(j.dir().toFile())
                .redirectOutput(j.document().toFile()).redirectError(j.dir().resolve("stderr.txt").toFile());
        Process p = pb.start();
        STARTED_HERE.add(p.pid());
        p.getOutputStream().close();
        Files.writeString(j.pid(), p.pid() + "\n", StandardCharsets.UTF_8);
        Files.writeString(j.dir().resolve("launched"), String.join("\u0000", cmd), StandardCharsets.UTF_8);
    }

    /** The process ids of the jobs this program started: what its own end leaves alone, by what it holds of them, not by reading them. */
    private static final Set<Long> STARTED_HERE = ConcurrentHashMap.newKeySet();

    /** Whether a process is a job this program started (and so not one its own end stops: a task's goes on; a waited-for one is cancelled). */
    public static boolean startedHere(ProcessHandle p) { return STARTED_HERE.contains(p.pid()); }

    /** The property that names a job's folder first on its command line, where a short reading of a command line still finds it. */
    static final String MARK = "-Dcodezaiku.mcp.job=";
    /** The property that names the server a waiting call's job is tied to: its process id (the job is its child). */
    static final String SERVER = "-Dcodezaiku.mcp.server=";
    /** The property that bounds a job's wait for a place in line, in minutes, when its caller gave no wait. */
    public static final String LINE_WAIT_PROPERTY = "codezaiku.mcp.lineWait";

    /**
     * The command that runs this program again with {@code verb} and {@code argv} for job {@code j}: the same Java, its folder named first
     * ({@link #MARK}), the server's options that are safe to repeat, the home, the server it is tied to (when {@code attached}), its bound
     * on a wait for a place, the class path, the main class.
     */
    static List<String> program(Job j, String verb, List<String> argv, boolean attached, Integer lineWait) {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.add(MARK + j.dir());
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) if (safeToRepeat(a)) cmd.add(a);
        cmd.add("-Duser.home=" + System.getProperty("user.home"));   // the home this program reads now, which the job's folder is under
        if (attached) cmd.add(SERVER + ProcessHandle.current().pid());
        if (lineWait != null) cmd.add("-D" + LINE_WAIT_PROPERTY + "=" + lineWait);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add("org.codezaiku.FamiliarMain");
        cmd.add(verb);
        cmd.addAll(argv);
        return cmd;
    }

    private static final List<String> SAFE_PREFIXES = List.of(
            "--add-opens", "--enable-native-access",                                    // what the launchers give
            "-Xmx", "-Xms", "-Xss", "-XX:MaxRAMPercentage=", "-XX:InitialRAMPercentage=", "-XX:MinRAMPercentage=", "-XX:MaxRAM=",   // memory
            "-Dfile.encoding=", "-Dstdout.encoding=", "-Dstderr.encoding=", "-Dsun.jnu.encoding=",                                 // encoding
            "-Duser.language=", "-Duser.country=", "-Duser.region=", "-Duser.variant=", "-Duser.script=",                         // locale
            "-Djava.io.tmpdir=",                                                                                                   // temporary folder
            "-Dhttp.proxyHost=", "-Dhttp.proxyPort=", "-Dhttps.proxyHost=", "-Dhttps.proxyPort=", "-Dhttp.nonProxyHosts=",        // proxy
            "-DsocksProxyHost=", "-DsocksProxyPort=", "-Djava.net.useSystemProxies=",
            "-Djavax.net.ssl.trustStore");                                                                                        // trust store, its type, password, provider

    /**
     * Whether one of the server's own JVM options is given to a job it starts: those known to be safe to repeat in a second JVM, and
     * nothing else. They are the opens and native access the launchers give ({@code --add-opens}, {@code --enable-native-access}); memory
     * sizes ({@code -Xmx}, {@code -Xms}, {@code -Xss}, {@code -XX:MaxRAMPercentage=}, {@code -XX:InitialRAMPercentage=},
     * {@code -XX:MinRAMPercentage=}, {@code -XX:MaxRAM=}); the program's own {@code -Dcodezaiku.*} properties, but for a job's own
     * ({@code -Dcodezaiku.mcp.*}, given apart); file encoding ({@code file.encoding}, {@code stdout.encoding}, {@code stderr.encoding},
     * {@code sun.jnu.encoding}) and locale ({@code user.language}, {@code user.country}, {@code user.region}, {@code user.variant},
     * {@code user.script}); the temporary folder ({@code java.io.tmpdir}); the proxy settings ({@code http.proxyHost},
     * {@code http.proxyPort}, {@code https.proxyHost}, {@code https.proxyPort}, {@code http.nonProxyHosts}, {@code socksProxyHost},
     * {@code socksProxyPort}, {@code java.net.useSystemProxies}); the trust store's ({@code javax.net.ssl.trustStore},
     * {@code trustStoreType}, {@code trustStorePassword}, {@code trustStoreProvider}), so that a job reaches its model server as the server
     * does. The home is given apart. Anything else (a debugger or a profiler, a management port, a flight recording, a
     * system property of another program's) stays with the server: a second JVM would bind the same port or write the same file.
     */
    public static boolean safeToRepeat(String a) {
        if (a.startsWith("-Dcodezaiku.")) return !a.startsWith("-Dcodezaiku.mcp.");
        for (String p : SAFE_PREFIXES) if (a.startsWith(p)) return true;
        return false;
    }


    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /**
     * {@code cmd} in a session of its own: {@code setsid} (which, run by a process that leads no group, as a child of this program does
     * not, calls setsid and runs the command in its own process), else Perl's {@code POSIX::setsid} the same way, else as it is.
     */
    static List<String> detached(List<String> cmd) {
        if (WINDOWS) return cmd;
        List<String> out = new ArrayList<>();
        String setsid = onPath("setsid"), perl = onPath("perl");
        if (setsid != null) out.add(setsid);
        else if (perl != null) { out.add(perl); out.add("-MPOSIX"); out.add("-e"); out.add("POSIX::setsid(); exec { $ARGV[0] } @ARGV or exit 127"); out.add("--"); }
        out.addAll(cmd);
        return out;
    }

    /** A program on PATH where no job writes ({@link Programs}), or in /usr/bin, /bin; null when there is none. */
    static String onPath(String program) {
        Programs.Found f = Programs.find(null, program);
        if (f.found()) return f.path().toString();
        for (String d : List.of("/usr/bin", "/bin")) { Path p = Path.of(d, program); if (Files.isExecutable(p)) return p.toString(); }
        return null;
    }

    /** The job an id opens: its folder, and its part compared in constant time; null for anything else, alike. */
    public static Job open(String id) {
        Matcher m = ID.matcher(id == null ? "" : id);
        if (!m.matches()) return null;
        Path dir = root().resolve(m.group(1));
        try {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
            JsonNode j = M.readTree(Files.readString(dir.resolve("job.json")));
            String part = j.path("part").asText("");
            if (part.isEmpty() || !MessageDigest.isEqual(part.getBytes(StandardCharsets.US_ASCII), m.group(2).getBytes(StandardCharsets.US_ASCII))) return null;
            return new Job(m.group(1), part, dir);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** How long a job's folder may have no process id yet, its launch under way, before only a process that names it keeps it alive. */
    static final long LAUNCH_SECONDS = 30;

    /**
     * What the job's folder says now. A job is ended when its document (or its status file's end) is there; it is starting or running
     * while its process lives, by the check that guards a signal ({@link #stillThatJob}); it is dead only when that process is gone with
     * no end written, which is seen as soon as it is gone, whatever it wrote before.
     */
    public static State state(Job j) {
        State s = decided(j);
        if (s.phase() == Phase.ENDED || s.phase() == Phase.DEAD) markOver(j, s.phase());
        return s;
    }

    /** The mark of a job found ended or dead, once. */
    private static void markOver(Job j, Phase phase) {
        Path m = j.dir().resolve(OVER);
        if (Files.exists(m)) return;
        try { Files.writeString(m, phase.name().toLowerCase(Locale.ROOT) + "\n", StandardCharsets.UTF_8); } catch (IOException ignored) { }
    }

    private static State decided(Job j) {
        Instant created = created(j);
        boolean cancelled = Files.exists(j.cancelled());
        State over = over(j, created, cancelled);
        if (over != null) return over;
        JsonNode status = read(j.status());
        if (markedDead(j))   // found dead once: dead from then on, its process not looked for again
            return new State(Phase.DEAD, status, dead(j, status), cancelled, created, status == null ? created : modified(j.status(), created));
        long pid = status != null ? status.path("pid").asLong(-1) : launchedPid(j);
        if (pid > 0 && stillThatJob(pid, j)) return new State(status == null ? Phase.STARTING : Phase.RUNNING, status, null, cancelled, created,
                status == null ? created : modified(j.status(), created));
        if (pid <= 0 && (Instant.now().isBefore(created.plusSeconds(LAUNCH_SECONDS)) || namedBySomeProcess(j)))   // its launch under way
            return new State(Phase.STARTING, status, null, cancelled, created, created);
        over = over(j, created, cancelled);   // gone: read once more, in case it wrote its end as it went
        if (over != null) return over;
        status = read(j.status());
        return new State(Phase.DEAD, status, dead(j, status), cancelled, created, status == null ? created : modified(j.status(), created));
    }

    private static boolean markedDead(Job j) {
        try { return Files.readString(j.dir().resolve(OVER)).strip().equals("dead"); } catch (IOException e) { return false; }
    }

    /** The job's end, when it is written: its document, or its status file's last write; null before. */
    private static State over(Job j, Instant created, boolean cancelled) {
        JsonNode doc = read(j.document());
        JsonNode status = read(j.status());
        if (doc != null && doc.isObject() && doc.has("status")) return new State(Phase.ENDED, status, (ObjectNode) doc, cancelled, created, modified(j.document(), created));
        if (status != null && "ended".equals(status.path("state").asText())) {
            ObjectNode d = ((ObjectNode) status).deepCopy();
            for (String own : List.of("kind", "state", "waiting", "pid", "started", "written", "everySeconds", "turn", "maxTurns", "lastStep", "lastCheck")) d.remove(own);
            return new State(Phase.ENDED, status, d, cancelled, created, modified(j.status(), created));
        }
        return null;
    }

    /** The process id the job was started as, from its folder; -1 before it is written. */
    static long launchedPid(Job j) {
        try { return Long.parseLong(Files.readString(j.pid()).strip()); } catch (IOException | RuntimeException e) { return -1; }
    }

    /** The document of a dead job: what it was, that its process is gone with no end written, and what its status file last held. */
    static ObjectNode dead(Job j, JsonNode status) {
        ObjectNode d = M.createObjectNode();
        d.put("taskId", status == null ? j.name() : status.path("taskId").asText(j.name()));
        d.put("status", "failed");
        String last = status == null ? "it wrote no status file" : "its status file last said: " + said(status);
        String err = "";
        try {
            Path e = j.dir().resolve("stderr.txt");
            if (status == null && Files.exists(e)) { String t = Files.readString(e).strip(); if (!t.isEmpty()) err = " Its last words: " + tail(t, 400); }
        } catch (IOException ignored) { }
        d.put("error", "The job's process is gone and it wrote no end; " + last + "." + err);
        d.put("dead", true);
        if (status != null) d.set("lastStatus", status);
        return d;
    }

    private static String tail(String t, int n) { return t.length() <= n ? t : "…" + t.substring(t.length() - n); }

    /**
     * What is known of a process: whether it is alive; its command line read whole from {@code /proc} (null where there is none); its
     * command line and its arguments as Java reads them (null where the system does not show them); when it started (null where unknown).
     */
    public record Facts(boolean alive, String procCmdline, String commandLine, List<String> arguments, Instant start) { }

    /** Tests: as on a system whose JDK shows no command line (Windows), by the property codezaiku.mcp.noCommandLinesForTests. */
    static final boolean NO_COMMAND_LINES = Boolean.getBoolean("codezaiku.mcp.noCommandLinesForTests");

    static Facts factsOf(long pid) {
        Optional<ProcessHandle> h = ProcessHandle.of(pid);
        if (h.isEmpty() || !h.get().isAlive()) return new Facts(false, null, null, null, null);
        if (NO_COMMAND_LINES) return new Facts(true, null, null, null, h.get().info().startInstant().orElse(null));
        String proc = null;
        Path p = Path.of("/proc", String.valueOf(pid), "cmdline");
        if (Files.isReadable(p)) {
            try { proc = new String(Files.readAllBytes(p), StandardCharsets.UTF_8); } catch (IOException e) { /* gone as it was read */ }
        }
        ProcessHandle.Info info = h.get().info();
        return new Facts(h.get().isAlive(), proc, info.commandLine().orElse(null), info.arguments().map(Arrays::asList).orElse(null),
                info.startInstant().orElse(null));
    }

    /**
     * Whether a process is this job's, so that a process id the system gave to something else since is never signalled: it is alive, and
     * its command line names this job's folder ({@link #MARK}, as an argument of its own): read whole from {@code /proc} where there is one
     * (Java's own reading of a command line stops at a page, and a class path is longer), else as the system shows it, its command line or
     * its arguments; where the system shows neither and {@code byStart}, it started within a minute after the job's folder was made.
     */
    static boolean isThatJob(Facts f, Job j, Instant created, boolean byStart) {
        if (!f.alive()) return false;
        String mark = MARK + j.dir();
        if (f.procCmdline() != null) return ("\u0000" + f.procCmdline()).contains("\u0000" + mark + "\u0000");
        if (f.commandLine() != null) return (f.commandLine() + " ").contains(" " + mark + " ");
        if (f.arguments() != null) return f.arguments().contains(mark);
        if (!byStart || f.start() == null) return false;
        return !f.start().isBefore(created.minusSeconds(1)) && f.start().isBefore(created.plusSeconds(60));
    }

    /**
     * Whether the process {@code pid} is still this job's ({@link #isThatJob}). A process that is alive and does not name the job is read
     * again, up to three times a tenth of a second apart, before it is taken for another's: while it changes its program ({@code setsid}
     * becoming Java), and while it has ended and is not yet reaped, its command line reads empty or in part (measured: a few readings in
     * thousands).
     */
    static boolean stillThatJob(long pid, Job j) {
        Instant created = created(j);
        return stillThat(pid, f -> isThatJob(f, j, created, true));
    }

    /**
     * Whether the process {@code pid} is alive and still the one {@code is} says it is: this job's ({@link #stillThatJob}), or the job
     * that holds a worktree's branch (run.WorktreeBranch: its start time and its program). A process that is alive and does not answer
     * is read again, up to three times a tenth of a second apart, before it is taken for another's, as above.
     */
    public static boolean stillThat(long pid, Predicate<Facts> is) {
        if (pid <= 0) return false;
        for (int i = 0; ; i++) {
            Facts f = factsOf(pid);
            if (!f.alive()) return false;
            if (is.test(f)) return true;
            if (i == 3 || !sleep(100)) return false;
        }
    }

    /**
     * When process {@code pid} started, in clock ticks since the machine started ({@code /proc/<pid>/stat}, its 22nd field): a count no
     * step of the wall clock moves. Null where there is no {@code /proc} or the process is gone.
     */
    public static Long startTicks(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            return Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19]);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether process {@code pid} (as {@code f} found it) is the one that started at {@code ticks} ({@link #startTicks}), compared exactly
     * where both are known; else at the instant {@code at}, within a few seconds (a step of the wall clock moves an instant: the JDK
     * makes it from the time the machine started, read when it first asks); true where neither is known (its command line decides).
     */
    public static boolean sameStart(long pid, Facts f, Long ticks, Instant at) {
        Long now = ticks == null ? null : startTicks(pid);
        if (ticks != null && now != null) return ticks.equals(now);
        if (at == null || f.start() == null) return true;
        return Math.abs(f.start().toEpochMilli() - at.toEpochMilli()) < 5_000;
    }

    /** Whether any process names this job's folder (a launch whose process id was not kept): by its command line only. */
    private static boolean namedBySomeProcess(Job j) {
        Instant created = created(j);
        return ProcessHandle.allProcesses().anyMatch(p -> p.pid() != ProcessHandle.current().pid() && isThatJob(factsOf(p.pid()), j, created, false));
    }

    /** A job's status file in a few plain words: its state, the turn of how many, the last step, what is spent of the ceiling. */
    static String said(JsonNode s) {
        String st = s.path("state").asText("");
        StringBuilder sb = new StringBuilder();
        switch (st) {
            case "waiting" -> sb.append("waiting for ").append(s.path("waiting").path("for").asText("its turn"));
            case "starting" -> sb.append("starting");
            case "checking" -> sb.append("running its check");
            case "ending" -> sb.append("ending");
            case "ended" -> sb.append("ended");
            default -> sb.append("running");
        }
        int turn = s.path("turn").asInt(0);
        if (turn > 0 && !st.equals("waiting")) sb.append(", turn ").append(turn).append(" of ").append(s.path("maxTurns").asInt());
        String step = s.path("lastStep").asText("");
        if (!step.isEmpty() && !st.equals("waiting")) sb.append(", last step: ").append(step);
        JsonNode c = s.path("ceiling");
        if (c.isObject() && c.has("amount")) sb.append(", $").append(c.path("spent").asText("0")).append(" spent of $").append(c.path("amount").asText());
        return sb.toString();
    }

    /** The job's process id now: its status file's, else the one it was started as; -1 when neither is known. */
    static long pidOf(Job j, State s) {
        long pid = s.status() == null ? -1 : s.status().path("pid").asLong(-1);
        return pid > 0 ? pid : launchedPid(j);
    }

    /** Why a job was ended, as its folder's mark says it: by tasks/cancel, its waiting call given up, or the end of the server it was tied to. */
    static final String BY_CANCEL = "tasks/cancel", BY_CALL = "the call that waited for this job was given up",
            BY_SERVER = "the server that waited for this job ended";

    /** Ends the job's process, when it is still alive and still this job; true when it was signalled. A cancel is marked first. */
    public static boolean cancel(Job j) { return cancel(j, BY_CANCEL); }

    /** As {@link #cancel(Job)}, its mark saying {@code why}. */
    static boolean cancel(Job j, String why) {
        State s = state(j);
        if (!s.live()) return false;
        long pid = pidOf(j, s);
        for (int i = 0; i < 50 && pid <= 0 && sleep(100); i++) pid = launchedPid(j);   // its launch under way: its process id comes
        if (!stillThatJob(pid, j)) return false;
        try { Files.writeString(j.cancelled(), Instant.now() + " " + why + "\n", StandardCharsets.UTF_8); } catch (IOException e) { /* the signal still goes */ }
        return ProcessHandle.of(pid).map(ProcessHandle::destroy).orElse(false);
    }

    /** Waits for the job's first status file (or its end, or its death), at most {@code ms}; the state then. */
    static State started(Job j, long ms) {
        long until = System.currentTimeMillis() + ms;
        State s = state(j);
        while (s.phase() == Phase.STARTING && System.currentTimeMillis() < until && sleep(100)) s = state(j);
        return s;
    }

    /** Waits for the job to end (or die), or for {@code givenUp}, or for this thread to be interrupted; the state then. */
    static State ended(Job j, BooleanSupplier givenUp) {
        State s = state(j);
        while (s.live() && !givenUp.getAsBoolean() && sleep(500)) s = state(j);
        return s;
    }

    /** A pause; false when this thread was interrupted, so that a wait ends with it. */
    private static boolean sleep(long ms) {
        try { Thread.sleep(ms); return true; } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    private static JsonNode read(Path f) {
        try {
            if (!Files.isRegularFile(f) || Files.size(f) == 0) return null;
            return M.readTree(Files.readString(f, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static Instant created(Job j) {
        try { return Instant.parse(M.readTree(Files.readString(j.dir().resolve("job.json"))).path("createdAt").asText()); }
        catch (IOException | RuntimeException e) { return Instant.now(); }
    }

    private static Instant modified(Path f, Instant fallback) {
        try { return Files.getLastModifiedTime(f).toInstant(); } catch (IOException e) { return fallback; }
    }

    /** The folders of jobs that ended (or died) more than {@link #days()} days ago, removed; a running job's never. */
    public static void prune() {
        Instant before = Instant.now().minusMillis(keptMs());
        for (Job j : all()) {
            State s = state(j);
            if ((s.phase() == Phase.ENDED || s.phase() == Phase.DEAD) && s.updated().isBefore(before)) remove(j.dir());
        }
    }

    /** A job that was never started (its command refused): its folder taken away. */
    static void discard(Job j) { remove(j.dir()); }

    private static void remove(Path d) {
        try (Stream<Path> all = Files.walk(d)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException ignored) { }
    }

    /**
     * In a job an MCP server started for a call that waits for it ({@link #SERVER} on its command line): a watch that ends the job as a
     * cancel ends one (its folder marked, then the way out a signal takes, its document written) when that server is gone. The job is the
     * server's child: it is gone when the job's parent is no longer that process (on Linux and macOS a child whose parent ended is given
     * to another; on Windows the JDK names no parent that started after the child), which no step of the wall clock moves. Where the job
     * is not the server's child after all, the server's process id is watched while it lives. The server ends such a job itself when its
     * input closes, when it is signalled, or when the call is given up; this is for a server that could not (killed outright). Nothing for
     * any other job.
     */
    public static void endWithServer() {
        String v = System.getProperty(SERVER.substring(2, SERVER.length() - 1));
        if (v == null || !v.matches("\\d+(:.*)?")) return;
        long server = Long.parseLong(v.contains(":") ? v.substring(0, v.indexOf(':')) : v);
        boolean child = ProcessHandle.current().parent().map(p -> p.pid() == server).orElse(false);
        String folder = System.getProperty(MARK.substring(2, MARK.length() - 1));
        Thread t = new Thread(() -> {
            while (true) {
                boolean there = child ? ProcessHandle.current().parent().map(p -> p.pid() == server && p.isAlive()).orElse(false)
                        : ProcessHandle.of(server).map(ProcessHandle::isAlive).orElse(false);
                if (!there) {
                    if (folder != null) {
                        try { Files.writeString(Path.of(folder, "cancelled"), Instant.now() + " " + BY_SERVER + "\n", StandardCharsets.UTF_8); }
                        catch (IOException | RuntimeException e) { /* it ends all the same */ }
                    }
                    System.exit(143);   // the way out a signal takes: the shutdown hook writes the document
                    return;
                }
                if (!sleep(2_000)) return;
            }
        }, "codezaiku-mcp-server-watch");
        t.setDaemon(true);
        t.start();
    }

    /** For a test: a folder's times set back, as if the job ended {@code days} days ago. */
    static void agedForTests(Job j, int days) throws IOException {
        FileTime t = FileTime.from(Instant.now().minusSeconds(days * 86_400L));
        try (Stream<Path> all = Files.list(j.dir())) { for (Path p : all.toList()) Files.setLastModifiedTime(p, t); }
    }
}
