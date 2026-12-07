package org.codezaiku.exec;

import org.codezaiku.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotLinkException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * What this program itself reads and writes under a folder a job's commands can write (the project, the run's own folders), done so
 * that the act cannot leave that folder, whatever a command (or a process it left running) does to the names on the way.
 *
 * <p>A check of a path followed by an act on the same path is not enough: between the two a command can put a link where a name was,
 * and the act, made with the person's rights, follows it (a {@code write_file} that overwrote a file of the person's, a
 * {@code read_file} that handed one to the model). So nothing is done through a path string once a descent has begun:
 * <ul>
 *   <li>From a settled folder ({@link RulePaths}: the project's real path, a run's own folder, none of which a command can replace) the
 *       descent goes down one name at a time on open folders ({@link SecureDirectoryStream}: each step an open relative to the folder
 *       already held, no link followed), and the file is opened, read, written, renamed or deleted relative to its held folder, no link
 *       followed.</li>
 *   <li>A link met on the way is read as text and the descent starts again from the settled folder with what it says, at most
 *       {@link #MOST_LINKS} times (a loop of links is refused at that count); a link that leads outside the settled folder is refused,
 *       as {@code PathScope} refuses a path outside the project.</li>
 *   <li>A write opens the name itself in its held folder, no link followed, and writes in place (a new file is created by its own
 *       name): the file keeps its mode, owner, group, ACL, attributes, inode and hard-link twins, and a file that may not be written
 *       refuses, as before. A link at the name is taken as one on the way.</li>
 *   <li>An open is bounded in time ({@link #OPEN_MILLIS}), the name looked at again once it is open (a pipe or another file there by
 *       then is not read from: the descent starts again), a read bounded in size (the size seen, plus one byte) and a transfer in time
 *       ({@link #MOVE_MILLIS}): a named pipe put at a name cannot hold the program or fill its memory. Opens still waiting are counted,
 *       and at {@link #MOST_WAITING} no more files are opened in this process.</li>
 *   <li>The files the program reads of a project for the model, the document or its own decisions go the same way
 *       ({@link #readIn}, {@link #textIn}, {@link #streamIn}, {@link #walkIn}, {@link #lookIn}), from the project's real path, whether or
 *       not a job has settled its folders yet.</li>
 *   <li>A folder that has to be made is made by a command in the sandbox, with the job's own rules ({@code mkdir -p}), and the descent
 *       starts again: the JDK has no way to make a folder relative to an open one, and a command of the job's rules cannot make one
 *       outside the folders it may write.</li>
 * </ul>
 * Where commands run in no sandbox (they may do anything the person may), or the platform gives no such folders (Windows), the acts
 * are as before: on the path, after {@code PathScope}'s check.
 */
public final class Descent {
    private Descent() { }

    private static final Logger log = LoggerFactory.getLogger(Descent.class);

    /** How many links of the project's own a descent follows, each by starting again; more are refused (a loop of links). */
    public static final int MOST_LINKS = 40;

    /** The most bytes one read held whole can take (what a Java array holds); a file past it is refused with its size, or copied as a stream. */
    public static final int LARGEST = Integer.MAX_VALUE - 8;

    /** An act refused, in the sentence a tool answers with. */
    public static final class Refused extends IOException {
        public Refused(String sentence) { super(sentence); }
    }

    /**
     * A copy whose source and destination are one file (two names of it, a hard link; or one name spelt two ways): nothing is written,
     * so the file is as it was. The destination is not opened for writing at all, which would empty both names before the read.
     */
    public static final class SameFile extends IOException {
        public SameFile(Path from, Path to) { super(from + " and " + to + " are one file: nothing was copied, and it is as it was"); }
    }

    /** For tests: run just before each name is taken from a held folder (the folder, as the path it was reached by; the name). */
    static volatile BiConsumer<Path, String> seamForTests;

    private static final boolean SECURE = probe();

    private static boolean probe() {
        try (DirectoryStream<Path> d = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir", "/tmp")))) {
            return d instanceof SecureDirectoryStream;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether acts go by descent: commands run in a sandbox of this system's own kind (Landlock on Linux, Seatbelt on macOS: a folder
     * the descent has to make is made by such a command), and the platform gives folders held open.
     */
    public static boolean on() {
        Sandbox.Found f = Sandbox.found();
        return SECURE && f.on() && (f.kind() == Sandbox.Kind.SEATBELT) == Sandbox.isMac();
    }

    // ── the descent ──────────────────────────────────────────────────────────────────────────────────────────────

    /** A file's folder held open; the path it was reached by; the file's name in it; what stands at the name (null: nothing). */
    private record At(SecureDirectoryStream<Path> dir, Path folder, String name, BasicFileAttributes attrs, Path root) implements AutoCloseable {
        @Override public void close() throws IOException { dir.close(); }
        Path path() { return folder.resolve(name); }
    }

    /** {@code root} held open, as itself: a settled folder, which no command can replace. */
    @SuppressWarnings("unchecked")
    private static SecureDirectoryStream<Path> hold(Path root) throws IOException {
        DirectoryStream<Path> d = Files.newDirectoryStream(root);
        if (d instanceof SecureDirectoryStream<Path> s) return s;
        d.close();
        throw new IOException("this platform cannot hold a folder open");
    }

    private static BasicFileAttributes attrs(SecureDirectoryStream<Path> d, String name) throws IOException {
        try { return d.getFileAttributeView(Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes(); }
        catch (NoSuchFileException e) { return null; }
    }

    private static void seam(Path folder, String name) {
        BiConsumer<Path, String> s = seamForTests;
        if (s != null) s.accept(folder, name);
    }

    /**
     * Down from {@code root} to {@code file}'s folder, held. {@code followLast}: a link at the file's own name is followed (a read) or
     * left to be replaced (a write). {@code make}: folders that are not there are made, by a command in the sandbox of {@code project}.
     */
    private static At locate(Path root, Path file, boolean followLast, boolean make, Path project) throws IOException {
        return locate(root, file, followLast, make, project, false);
    }

    /** As above; {@code noLink}: any link on the way, the file's own name included, refuses the act (what the loop's own copies want). */
    private static At locate(Path root, Path file, boolean followLast, boolean make, Path project, boolean noLink) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        for (int round = 0; ; round++) {
            if (round > MOST_LINKS) throw new Refused(file + " passes more than " + MOST_LINKS + " links (a loop of links?): nothing was read or written there");
            if (!target.startsWith(root) || target.equals(root)) throw outside(file, target, root);
            List<String> names = new ArrayList<>();
            for (Path n : root.relativize(target)) names.add(n.toString());
            SecureDirectoryStream<Path> cur = hold(root);
            Path folder = root;
            Path next = null;
            boolean ok = false;
            try {
                for (int i = 0; i < names.size(); i++) {
                    String name = names.get(i);
                    boolean last = i == names.size() - 1;
                    seam(folder, name);
                    BasicFileAttributes a = attrs(cur, name);
                    if (noLink && a != null && a.isSymbolicLink()) throw new Refused(folder.resolve(name) + " is a link: nothing was read or written through it");
                    if (a != null && a.isSymbolicLink() && (!last || followLast)) {
                        seam(folder, "<link>");   // for tests: after the look found a link, before its text is read
                        try { next = followed(folder, name, names.subList(i + 1, names.size())); }
                        catch (NotLinkException | NoSuchFileException e) { next = target; }   // it stopped being a link since: start again
                        break;
                    }
                    if (last) { ok = true; return new At(cur, folder, name, a, root); }
                    if (a == null) {
                        if (!make) throw new NoSuchFileException(folder.resolve(name).toString(), null, "there is no such folder on the way");
                        seam(folder, "<make>");
                        makeFolders(project, folder.resolve(String.join("/", names.subList(i, names.size() - 1))));
                        next = target;
                        break;
                    }
                    if (!a.isDirectory()) throw new Refused(folder.resolve(name) + " is not a folder, and " + file + " lies beneath it: nothing was read or written there");
                    SecureDirectoryStream<Path> down;
                    try { down = cur.newDirectoryStream(Path.of(name), LinkOption.NOFOLLOW_LINKS); }
                    catch (IOException e) { next = target; break; }   // it changed since it was looked at: start again
                    cur.close();
                    cur = down;
                    folder = folder.resolve(name);
                }
            } finally {
                if (!ok) cur.close();
            }
            target = next;
        }
    }

    /** Where a link at {@code folder/name} leads, with the names after it: by its text, from the folder it lies in. */
    private static Path followed(Path folder, String name, List<String> rest) throws IOException {
        Path text = Files.readSymbolicLink(folder.resolve(name));   // only its text: what it leads to is taken by a new descent
        Path to = text.isAbsolute() ? text : folder.resolve(text);
        for (String r : rest) to = to.resolve(r);
        return to.normalize();
    }

    private static Refused outside(Path file, Path target, Path root) {
        return new Refused(file + " leads to " + target + ", which is outside " + root + " (a link on the way, or a parent reference): nothing was "
                + "read or written there. Use a path inside the project.");
    }

    /** {@code folder} and the folders above it inside the sandbox's writable folders, made by a command with the job's rules. */
    private static void makeFolders(Path project, Path folder) throws IOException {
        Process p = Sandbox.in(project).fixed().named("mkdir (CodeZaiku, a folder a file is written into)")
                .command(List.of("mkdir", "-p", "--", folder.toString())).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes()).strip();
        try {
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new Refused("the folder " + folder + " could not be made in time"); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new Refused("the folder " + folder + " was not made: interrupted");
        }
        if (p.exitValue() != 0) throw new Refused("the folder " + folder + " could not be made: " + (said.isEmpty() ? "exit " + p.exitValue() : said));
    }

    // ── the acts ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** What stands at {@code file} (a link at its own name followed, if it stays inside); null when nothing does. */
    public static BasicFileAttributes attributes(Path root, Path file) throws IOException {
        try (At at = locate(root, file, true, false, root)) { return at.attrs(); }
        catch (NoSuchFileException e) { return null; }
    }

    // ── opening a name in a held folder: bounded, so that a named pipe put there cannot hold the program ──────────────

    /** The setting for how long an open may wait, in seconds ({@code files.open_seconds}): a named pipe with nobody at its other end waits for ever. */
    public static final String OPEN_SECONDS = "CODEZAIKU_FILES_OPEN_SECONDS";
    /** The setting for how long a read or a write of a file once opened may take, in seconds, a second more for each 10 MB ({@code files.move_seconds}). */
    public static final String MOVE_SECONDS = "CODEZAIKU_FILES_MOVE_SECONDS";
    /** The open's bound when the setting is not given, in milliseconds. */
    public static final long OPEN_MILLIS = 5_000;
    /** The transfer's bound when the setting is not given, in milliseconds, before what the size adds ({@link #BYTES_PER_MILLI}). */
    public static final long MOVE_MILLIS = 30_000;
    /** A transfer is given a millisecond more for each of these bytes: 10 MB a second, a slow disk's pace. */
    public static final long BYTES_PER_MILLI = 10_000;
    /** How many opens given up may still be waiting for one job before every further open of that job is refused in a sentence. */
    public static final int MOST_WAITING = 16;
    /** How many may still be waiting in the whole process (each holds a thread and an open folder) before every open is refused. */
    public static final int MOST_WAITING_IN_PROCESS = 256;

    private static final AtomicInteger WAITING = new AtomicInteger();
    private static final Map<String, AtomicInteger> WAITING_BY_JOB = new ConcurrentHashMap<>();
    /** For tests: the bounds, shorter; -1 for the settings. */
    static volatile long openMillis = -1, moveMillis = -1;
    static volatile int mostWaiting = MOST_WAITING;
    private static final ExecutorService OPENER = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "codezaiku-descent-open");
        t.setDaemon(true);
        return t;
    });

    /** How long an open may wait, in milliseconds: the setting, else {@link #OPEN_MILLIS}. */
    static long openBound() {
        long t = openMillis;
        return t >= 0 ? t : seconds(OPEN_SECONDS, OPEN_MILLIS / 1000) * 1000;
    }

    /** How long a transfer of {@code bytes} may take, in milliseconds: the setting (else {@link #MOVE_MILLIS}), and a millisecond for each {@link #BYTES_PER_MILLI}. */
    static long moveBound(long bytes) {
        long t = moveMillis;
        long base = t >= 0 ? t : seconds(MOVE_SECONDS, MOVE_MILLIS / 1000) * 1000;
        return base + Math.max(0, bytes) / BYTES_PER_MILLI;
    }

    private static long seconds(String key, long dflt) {
        String v = Config.get(key);
        try {
            long s = v == null || v.isBlank() ? dflt : Long.parseLong(v.strip());
            return s > 0 ? s : dflt;
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** Opens given up whose threads still wait, in the whole process (for tests and for the sentence). */
    static int waiting() { return WAITING.get(); }

    /** Those of the job whose folders hold {@code file} ({@link RulePaths#jobOf}). */
    static int waiting(Path file) { return waitingFor(RulePaths.jobOf(file, null)); }

    /** Those of the job whose key is {@code key} (a project's real path). */
    static int waitingFor(String key) {
        AtomicInteger n = WAITING_BY_JOB.get(key);
        return n == null ? 0 : n.get();
    }

    /**
     * The job in {@code project} ended ({@link RulePaths#jobEnds}): its opens still waiting leave its count, so a later job, of this
     * project or another, opens files again; what they still cost the process is said once in the log.
     */
    static void jobEnded(String key, Path project) {
        AtomicInteger n = WAITING_BY_JOB.remove(key);
        if (n != null && n.get() > 0)
            log.warn("the job in {} ended with {} opens still waiting on named pipes: each holds a thread and an open folder of this program until "
                    + "the pipe is opened or the program ends", project, n.get());
    }

    /** Refused in a sentence when this job, or the whole process, has as many opens still waiting as it may carry. */
    private static void mayWait(Path file, Path root, String act) throws Refused {
        if (WAITING.get() >= MOST_WAITING_IN_PROCESS)
            throw new Refused(file + " was not " + act + ": this program holds " + WAITING.get() + " opens still waiting on named pipes, so it opens no more "
                    + "files until it is started again");
        AtomicInteger n = WAITING_BY_JOB.get(RulePaths.jobOf(file, root));
        if (n != null && n.get() >= mostWaiting)
            throw new Refused(file + " was not " + act + ": " + n.get() + " earlier opens of this job are still waiting on named pipes, so it opens no more "
                    + "files until the job ends");
    }

    /**
     * What stands at {@code name} in {@code dir} now, asked again after an open or a transfer ran out of time, as the reason it did: a
     * named pipe (or a socket, a device); nothing any more (what stood there was removed: a pipe made and taken away again); or null, a
     * plain file, where the disk may be slow.
     */
    private static String standing(SecureDirectoryStream<Path> dir, String name) {
        try {
            BasicFileAttributes a = attrs(dir, name);
            if (a == null) return GONE;
            return a.isOther() ? "a named pipe stands there" : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static final String GONE = "nothing stands at that name any more: what stood there when it was opened (a named pipe, perhaps) was removed";

    private static final String SLOW_OPEN = "the disk may be slow (files.open_seconds sets how long an open may take, files.move_seconds how long a read or a "
            + "write may)";
    private static final String SLOW_MOVE = "the disk may be slow (files.move_seconds sets how long a read or a write may take, a second more for each 10 MB)";

    /**
     * {@code name} opened in the held folder with {@code opts}, no link followed, on a thread of its own, waited for at most
     * {@link #openBound}. One that does not come back is given up in a sentence (a named pipe when one stands there when it is looked at
     * again, else a slow disk), and the waiting open is let go where that can be done: a pipe's waiting reader is let go when the same
     * name is opened for writing in the same held folder (and a waiting writer by an open for reading), which this does at once,
     * without writing or reading anything. A thread that is still waiting after that (the name was changed again) is counted for the
     * job ({@link #MOST_WAITING}) and the process ({@link #MOST_WAITING_IN_PROCESS}) until it comes back.
     */
    private static SeekableByteChannel open(At at, Set<OpenOption> opts, boolean forReading, Path file) throws IOException {
        SecureDirectoryStream<Path> dir = at.dir();
        String name = at.name();
        Path root = at.root();
        mayWait(file, root, "opened");
        // The open waits on the same folder held anew for it (its "." opened relative to the one held, no path): the JDK closes a held
        // folder only when no act on it is under way, so the descent's own folder must not be the one a waiting open is made on, or
        // closing it would wait as long as the open does. This one is closed when its open returns, whenever that is.
        SecureDirectoryStream<Path> own = dir.newDirectoryStream(Path.of("."), LinkOption.NOFOLLOW_LINKS);
        CompletableFuture<SeekableByteChannel> f = CompletableFuture.supplyAsync(() -> {
            try { return own.newByteChannel(Path.of(name), opts); } catch (IOException e) { throw new CompletionException(e); }
        }, OPENER);
        long bound = openBound();
        try {
            SeekableByteChannel ch = f.get(bound, TimeUnit.MILLISECONDS);
            own.close();
            return ch;
        } catch (ExecutionException e) {
            own.close();
            Throwable c = e.getCause() instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : e.getCause();
            if (c instanceof IOException io) throw io;
            throw new Refused(file + " was not opened: " + (c == null || c.getMessage() == null ? "it failed" : c.getMessage()));   // a sentence, no class name
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            given(f, own, file, root);
            throw new Refused(file + " was not opened: interrupted");
        } catch (TimeoutException e) {
            given(f, own, file, root);
            // let the waiting open go: the other end of the pipe, opened in the same folder held anew again, nothing written or read
            // through it; an open of the other end that waits too (the name changed again) is counted as well
            Set<OpenOption> other = forReading ? Set.of(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS) : Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            SecureDirectoryStream<Path> mine = dir.newDirectoryStream(Path.of("."), LinkOption.NOFOLLOW_LINKS);
            CompletableFuture<SeekableByteChannel> letGo = CompletableFuture.supplyAsync(() -> {
                try { return mine.newByteChannel(Path.of(name), other); } catch (IOException ignored) { return null; }   // nothing there now: the open waits on
            }, OPENER);
            try { letGo.get(500, TimeUnit.MILLISECONDS); } catch (Exception ignored) { /* waiting too: counted below */ }
            given(letGo, mine, file, root);
            try { f.get(500, TimeUnit.MILLISECONDS); } catch (Exception ignored) { /* still waiting: counted */ }
            String why = standing(dir, name);
            throw new Refused(file + " did not open within " + seconds(bound) + ": " + (why != null ? why : SLOW_OPEN)
                    + ". It was not " + (forReading ? "read" : "written"));
        }
    }

    private static String seconds(long millis) {
        long s = Math.max(1, (millis + 999) / 1000);
        return s + (s == 1 ? " second" : " seconds");
    }

    /**
     * An open given up: counted, for its job and the process, while it waits; when it returns, what it opened and the folder it was
     * made on are closed and the counts go down (a job that ended has left its count already: {@link #jobEnded}). One that has
     * returned already is closed now and not counted.
     */
    private static void given(CompletableFuture<SeekableByteChannel> f, SecureDirectoryStream<Path> on, Path file, Path root) {
        AtomicInteger job = counted(file, root);
        f.whenComplete((ch, err) -> {
            WAITING.decrementAndGet();
            if (job != null) job.decrementAndGet();
            if (ch != null) try { ch.close(); } catch (IOException ignored) { /* closed: nothing read or written through it */ }
            try { on.close(); } catch (IOException ignored) { /* its open has returned: nothing waits on it */ }
        });
    }

    /**
     * One more waiting, for the process and for the job of {@code file} ({@link RulePaths#jobOf}: from its first act, before its folders
     * are settled too; none outside a job): that job's count.
     */
    private static AtomicInteger counted(Path file, Path root) {
        WAITING.incrementAndGet();
        String key = RulePaths.jobOf(file, root);
        if (key.isEmpty()) return null;
        AtomicInteger n = WAITING_BY_JOB.computeIfAbsent(key, k -> new AtomicInteger());
        n.incrementAndGet();
        return n;
    }

    interface Work<T> { T run() throws IOException; }

    /**
     * {@code work} on the opened channel {@code c}, on a thread of its own, waited for at most {@link #moveBound} of {@code bytes}. One
     * that does not finish is given up in a sentence (a named pipe when {@code pipe} says one stands there now, else a slow disk) and its
     * channel closed, which lets a thread blocked in a read or a write of it go (the JDK signals it); until it has gone it is counted
     * with the opens still waiting.
     */
    static <T> T timed(SeekableByteChannel c, Work<T> work, Path file, boolean reading, long bytes, Supplier<String> standing) throws IOException {
        return timed(c, work, file, null, reading, bytes, standing);
    }

    /** As above, {@code root} the folder the file was reached from (for the count of its job, {@link RulePaths#jobOf}). */
    static <T> T timed(SeekableByteChannel c, Work<T> work, Path file, Path root, boolean reading, long bytes, Supplier<String> standing) throws IOException {
        String act = reading ? "read" : "written";
        mayWait(file, root, act);
        CompletableFuture<T> f = CompletableFuture.supplyAsync(() -> {
            try { return work.run(); } catch (IOException e) { throw new CompletionException(e); }
        }, OPENER);
        long bound = moveBound(bytes);
        try {
            return f.get(bound, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable t = e.getCause() instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : e.getCause();
            if (t instanceof IOException io) throw io;
            throw new Refused(file + " was not " + act + ": " + (t == null || t.getMessage() == null ? "it failed" : t.getMessage()));   // a sentence, no class name
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { c.close(); } catch (IOException ignored) { /* closing is what lets the thread go */ }
            throw new Refused(file + " was not " + act + ": interrupted");
        } catch (TimeoutException e) {
            AtomicInteger job = counted(file, root);
            f.whenComplete((v, err) -> { WAITING.decrementAndGet(); if (job != null) job.decrementAndGet(); });
            try { c.close(); } catch (IOException ignored) { /* closing is what lets the thread go */ }
            try { f.get(500, TimeUnit.MILLISECONDS); } catch (Exception ignored) { /* gone, or still waiting: counted */ }
            String why = standing.get();
            throw new Refused(file + " was not " + act + " within " + seconds(bound) + " of its opening: " + (why != null ? why : SLOW_MOVE)
                    + ". It was left " + (reading ? "unread" : "as it was, or written in part"));
        }
    }

    /** The file's bytes, read relative to its held folder, no link followed. */
    public static byte[] read(Path root, Path file) throws IOException { return read(root, file, Long.MAX_VALUE); }

    /**
     * At most {@code max} bytes of the file, and never more than the size seen when it was looked at, plus one: a file that grew past
     * that while it was read is refused in a sentence (a named pipe swapped in with a writer behind it would otherwise fill the memory).
     */
    public static byte[] read(Path root, Path file, long max) throws IOException {
        for (int round = 0; ; round++) {
            try (At at = locate(root, file, true, false, root)) {
                if (at.attrs() == null) throw new NoSuchFileException(file.toString(), null, "there is no such file (gone since it was looked at?)");
                if (!at.attrs().isRegularFile()) throw new Refused(file + " is not a plain file: it was not read");
                seam(at.folder(), at.name());
                SeekableByteChannel c;
                try { c = open(at, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), true, file); }
                catch (Refused r) { throw r; }
                catch (IOException e) {
                    if (round < MOST_LINKS && changed(at)) continue;   // it became a link (or went) since it was looked at: start again
                    throw new Refused(file + " changed while it was opened (a link put in its place?): it was not read");
                }
                if (changed(at)) {   // another file, a named pipe, stood at the name by the time it opened: nothing read from it, start again
                    c.close();
                    if (round < MOST_LINKS) continue;
                    throw new Refused(file + " kept changing while it was opened: it was not read");
                }
                long seen = at.attrs().size();
                long want = Math.min(max, seen + 1);
                if (want > LARGEST) {   // a read is held whole: one past what an array holds is refused with its size, never cut short
                    c.close();
                    throw new Refused(file + " is " + seen + " bytes, more than one read can take (" + LARGEST + "): it was not read. Read a part of it "
                            + "with a command (head, tail, sed -n)");
                }
                int bound = (int) want;
                try (c) {
                    byte[] b = timed(c, () -> Channels.newInputStream(c).readNBytes(bound), file, at.root(), true, bound, () -> standing(at.dir(), at.name()));
                    if (b.length > seen && max > seen) throw new Refused(file + " grew while it was read, past the " + seen + " bytes it held when it "
                            + "was looked at: it was not read");
                    return b;
                }
            }
        }
    }

    /** Whether what stands at the name is no longer the plain file the descent looked at (a link now, gone, another file). */
    private static boolean changed(At at) {
        try {
            BasicFileAttributes now = attrs(at.dir(), at.name());
            return now == null || !now.isRegularFile() || (at.attrs() != null && at.attrs().fileKey() != null && !at.attrs().fileKey().equals(now.fileKey()));
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * The folder an act on {@code p} descends from: the deepest folder settled for a job in this process ({@link RulePaths}) that holds
     * it; null when none does (then the act is on the path, as before).
     */
    public static Path rootOf(Path p) {
        Path q = p.toAbsolutePath().normalize(), best = null;
        for (Path f : RulePaths.settledFolders()) if (q.startsWith(f) && !q.equals(f) && (best == null || f.getNameCount() > best.getNameCount())) best = f;
        return best;
    }

    /**
     * {@code content} written as {@code file}, in place: an existing plain file is opened by its own name in its held folder, no link
     * followed, truncated and written (its mode, owner, group, ACL, attributes, inode and hard-link twins are what they were; a file
     * that may not be written refuses, as before); a new file is created by its own name there, never through anything that stands
     * there, with the mode the person's umask gives. A link at the name is taken as one on the way: the project's own is followed by
     * starting again, so a link whose target is missing makes the target; one leading outside is refused. Folders that are not there
     * are made ({@link #makeFolders}).
     */
    public static void write(Path root, Path project, Path file, byte[] content) throws IOException {
        write(root, project, file, out -> out.write(content), false, content.length);
    }

    private static void write(Path root, Path project, Path file, byte[] content, boolean noLink) throws IOException {
        write(root, project, file, out -> out.write(content), noLink, content.length);
    }

    /** Writes the content {@code body} gives to the stream, as {@link #write(Path, Path, Path, byte[])} does. */
    public interface Body {
        void to(OutputStream out) throws IOException;

        /** The content written to the opened file's channel: a body that can skip a run of zeros (a sparse copy) does it here. */
        default void to(SeekableByteChannel c) throws IOException { to(Channels.newOutputStream(c)); }
    }

    public static void write(Path root, Path project, Path file, Body body) throws IOException { write(root, project, file, body, false, -1); }

    private static void write(Path root, Path project, Path file, Body body, boolean noLink) throws IOException { write(root, project, file, body, noLink, -1); }

    /** {@code size}: how many bytes the body writes, for the time the transfer is given ({@link #moveBound}); -1 when not known. */
    private static void write(Path root, Path project, Path file, Body body, boolean noLink, long size) throws IOException {
        for (int round = 0; ; round++) {
            try (At at = locate(root, file, !noLink, true, project, noLink)) {
                if (at.attrs() != null && at.attrs().isDirectory()) throw new Refused(file + " is a folder: nothing was written");
                if (at.attrs() != null && !at.attrs().isRegularFile()) throw new Refused(file + " is not a plain file (a named pipe, a socket, a device): nothing was written");
                if (body instanceof Source src && src.key() != null && at.attrs() != null && src.key().equals(at.attrs().fileKey()))
                    throw new SameFile(src.file(), file);   // a hard-link twin of the source: truncating it would empty both
                Set<OpenOption> opts = at.attrs() == null
                        ? Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)
                        : Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
                seam(at.folder(), at.name());
                SeekableByteChannel c;
                try { c = open(at, opts, false, file); }
                catch (Refused r) { throw r; }
                catch (AccessDeniedException e) { throw new AccessDeniedException(file.toString()); }   // the answer of before: the path
                catch (FileAlreadyExistsException e) { if (round < MOST_LINKS) continue; throw new Refused(file + " kept changing while it was written: nothing was written"); }
                catch (IOException e) {
                    if (round < MOST_LINKS && (at.attrs() == null || changed(at))) continue;   // a link or something else put there since: start again
                    throw new Refused(file + " changed while it was opened (a link put in its place?): nothing was written");
                }
                if (at.attrs() != null && changed(at)) {   // another file, a named pipe, stood at the name by the time it opened: start again
                    c.close();
                    if (round < MOST_LINKS) continue;
                    throw new Refused(file + " kept changing while it was opened: nothing was written");
                }
                try (c) {
                    timed(c, () -> { body.to(c); return null; }, file, at.root(), false, size, () -> standing(at.dir(), at.name()));
                }
                return;
            }
        }
    }

    /** {@code from} (a plain file, read by descent) written as {@code to}, by descent, as a stream ({@link #copyIn}). */
    public static void copy(Path root, Path project, Path from, Path to) throws IOException {
        stream(root, from, false, src -> write(root, project, to, src, false, src.size()));
    }

    /** The file (or an empty folder) at {@code file} removed, relative to its held folder; nothing through a link. */
    public static boolean delete(Path root, Path file) throws IOException {
        try (At at = locate(root, file, false, false, root)) {
            if (at.attrs() == null) return false;
            if (at.attrs().isDirectory()) at.dir().deleteDirectory(Path.of(at.name())); else at.dir().deleteFile(Path.of(at.name()));
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * For the loop's own copies (a checkpoint's restore, the keep-best artifact): the file's bytes with no link anywhere on the way, its
     * own name included; null when a link stands there or nothing does.
     */
    public static byte[] readNoLink(Path root, Path file) throws IOException {
        try (At at = locate(root, file, false, false, root, true)) {
            if (at.attrs() == null || !at.attrs().isRegularFile()) return null;
            seam(at.folder(), at.name());
            SeekableByteChannel c;
            try { c = open(at, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), true, file); }
            catch (IOException e) { return null; }
            if (changed(at)) { c.close(); return null; }   // another file, a named pipe, stood there by the time it opened
            long seen = at.attrs().size();
            if (seen + 1 > LARGEST) { c.close(); return null; }   // a copy of such a file goes as a stream (copyIn)
            try (c) {
                byte[] b = timed(c, () -> Channels.newInputStream(c).readNBytes((int) (seen + 1)), file, at.root(), true, seen + 1, () -> standing(at.dir(), at.name()));
                return b.length > seen ? null : b;   // it grew while it was read: not copied
            }
        } catch (Refused | NoSuchFileException e) {
            return null;
        }
    }

    /**
     * For the loop's own copies: {@code content} written as {@code file} only where no link stands on the way, nor at its name (a link
     * the project keeps there is left as it is); false where one does. Folders are made as for {@link #write}.
     */
    public static boolean writeNoLink(Path root, Path project, Path file, byte[] content) throws IOException {
        try { write(root, project, file, content, true); return true; }
        catch (Refused e) { return false; }
    }

    /** The folder {@code dir} and everything beneath it removed, each entry relative to its held folder; a link is removed as itself. */
    public static void deleteTree(Path root, Path dir) throws IOException {
        try (At at = locate(root, dir, false, false, root, true)) {
            if (at.attrs() == null) return;
            if (!at.attrs().isDirectory()) { at.dir().deleteFile(Path.of(at.name())); return; }
            try (SecureDirectoryStream<Path> d = at.dir().newDirectoryStream(Path.of(at.name()), LinkOption.NOFOLLOW_LINKS)) { empty(d); }
            at.dir().deleteDirectory(Path.of(at.name()));
        } catch (NoSuchFileException | Refused e) {
            // nothing there, or a link on the way: nothing removed
        }
    }

    private static void empty(SecureDirectoryStream<Path> d) throws IOException {
        List<String> names = new ArrayList<>();
        for (Path e : d) names.add(e.getFileName().toString());
        for (String n : names) {
            BasicFileAttributes a = attrs(d, n);
            if (a == null) continue;
            if (a.isDirectory()) {
                try (SecureDirectoryStream<Path> down = d.newDirectoryStream(Path.of(n), LinkOption.NOFOLLOW_LINKS)) { empty(down); }
                catch (IOException e) { continue; }
                d.deleteDirectory(Path.of(n));
            } else d.deleteFile(Path.of(n));
        }
    }

    /** The plain files beneath {@code folder} (itself included when it is one), as paths: each folder opened relative to the one above it, no link followed. */
    public static List<Path> files(Path root, Path folder) throws IOException {
        List<Path> out = new ArrayList<>();
        Path f = folder.toAbsolutePath().normalize();
        if (f.equals(root)) { try (SecureDirectoryStream<Path> d = hold(root)) { gather(d, root, out); } return out; }
        try (At at = locate(root, f, true, false, root)) {
            if (at.attrs() == null) return out;
            if (at.attrs().isRegularFile()) { out.add(at.path()); return out; }
            if (!at.attrs().isDirectory()) return out;
            try (SecureDirectoryStream<Path> d = at.dir().newDirectoryStream(Path.of(at.name()), LinkOption.NOFOLLOW_LINKS)) { gather(d, at.path(), out); }
        } catch (NoSuchFileException e) {
            return out;
        }
        return out;
    }

    private static void gather(SecureDirectoryStream<Path> d, Path at, List<Path> out) throws IOException {
        List<String> names = new ArrayList<>();
        for (Path e : d) names.add(e.getFileName().toString());
        names.sort(null);
        for (String n : names) {
            BasicFileAttributes a = attrs(d, n);
            if (a == null || a.isSymbolicLink()) continue;
            if (a.isRegularFile()) out.add(at.resolve(n));
            else if (a.isDirectory()) {
                try (SecureDirectoryStream<Path> down = d.newDirectoryStream(Path.of(n), LinkOption.NOFOLLOW_LINKS)) { gather(down, at.resolve(n), out); }
                catch (IOException e) { /* changed since it was looked at: left out */ }
            }
        }
    }

    // ── a project's files, for what the program tells the model, the document or a decision of them ─────────────────
    //
    // The shape block, the overseer's and the localizer's files, a check's stamp, the dev predictions: each reads files of the
    // project for itself. They go by descent from the project's real path (a link of the project's own followed by starting again,
    // one leading out of it refused, a read bounded by the size seen), whether or not a job has settled its folders yet: a link a
    // job left in the project is there for the next job's first turn too. Where acts do not go by descent ({@link #on}), on the
    // path, as before. Each answers "nothing" (null, an empty list) where the act is refused: these readers skip what they cannot read.

    /** An entry a walk saw, no link followed: a folder, a plain file, a link (itself), or something else (a pipe, a socket). */
    public record Entry(Path path, boolean folder, boolean file, boolean link, long size, long modified) { }

    /** {@code project}'s real path: what a descent for its files holds first. */
    private static Path realOf(Path project) { return SandboxRules.real(project); }

    /** {@code file}, given under {@code project} as written, as it lies under the project's real path. */
    private static Path rebase(Path project, Path real, Path file) {
        Path pa = project.toAbsolutePath().normalize(), abs = file.toAbsolutePath().normalize();
        return abs.startsWith(pa) ? real.resolve(pa.relativize(abs).toString()).normalize() : abs;
    }

    /** What stands at {@code file} of {@code project}, a link of the project's own followed; null where nothing does, or the act is refused. */
    public static BasicFileAttributes lookIn(Path project, Path file) {
        try {
            if (!on()) return Files.readAttributes(file, BasicFileAttributes.class);
            Path real = realOf(project);
            Path f = rebase(project, real, file);
            if (f.equals(real)) return Files.readAttributes(real, BasicFileAttributes.class);
            return attributes(real, f);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * What stands at {@code file} of {@code project} itself, a link at its name not followed (its own attributes), the project's own
     * links on the way followed by starting again; null where nothing does, or the act is refused (a link on the way out of the project).
     */
    public static BasicFileAttributes lookAtIn(Path project, Path file) {
        try {
            if (!on()) return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Path real = realOf(project);
            Path f = rebase(project, real, file);
            if (f.equals(real)) return Files.readAttributes(real, BasicFileAttributes.class);
            try (At at = locate(real, f, false, false, real)) { return at.attrs(); }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Whether a plain file stands at {@code file} of {@code project} ({@link #lookIn}). */
    public static boolean isFileIn(Path project, Path file) { BasicFileAttributes a = lookIn(project, file); return a != null && a.isRegularFile(); }

    /** Whether a folder stands at {@code file} of {@code project} ({@link #lookIn}). */
    public static boolean isFolderIn(Path project, Path file) { BasicFileAttributes a = lookIn(project, file); return a != null && a.isDirectory(); }

    /**
     * At most {@code max} bytes of the plain file {@code file} of {@code project}, never more than its size when it was looked at; null
     * where it is no plain file, the act is refused, it did not open in time ({@link #OPEN_MILLIS}) or it grew while it was read.
     */
    public static byte[] readIn(Path project, Path file, long max) {
        try {
            if (!on()) {
                try (InputStream in = Files.newInputStream(file)) { return in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max)); }
            }
            Path real = realOf(project);
            return read(real, rebase(project, real, file), max);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The text of {@code file} of {@code project}, as {@link #readIn} reads it, decoded as UTF-8; null where it is not UTF-8 text (as
     * {@code Files.readString} refuses it) or was not read. A text cut at {@code max} bytes ends on a whole character.
     */
    public static String textIn(Path project, Path file, long max) {
        byte[] b = readIn(project, file, max);
        if (b == null) return null;
        int n = b.length;
        if (n >= max) n = wholeCharacters(b, n);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b, 0, n)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * At most {@code max} bytes of the plain file {@code file}, which may lie in a folder a job's commands can write (the project, its
     * git folders): by descent from the folder settled for a job that holds it ({@link #rootOf}), else from {@code project} where it
     * lies there ({@link #readIn}); elsewhere, in a folder no job writes, on the path, a link at its own name not followed. Null where it
     * is not read.
     */
    public static byte[] readUnder(Path project, Path file, long max) {
        Path f = file.toAbsolutePath().normalize();
        Path root = on() ? rootOf(f) : null;
        if (root != null) return readIn(root, f, max);
        if (project != null && f.startsWith(project.toAbsolutePath().normalize())) return readIn(project, f, max);
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
            try (InputStream in = Files.newInputStream(f, LinkOption.NOFOLLOW_LINKS)) { return in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max)); }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** What a reader of a file's bytes makes of them, read as a stream ({@link #streamIn}). */
    public interface Reading<T> { T from(InputStream in) throws IOException; }

    /**
     * What {@code r} makes of the plain file {@code file} of {@code project}, read as a stream by descent, no link followed out of the
     * project: never more than the bytes it held when it was looked at (what was added since is not seen), within {@link #MOVE_MILLIS}
     * of its opening. Null where it is no plain file, the act is refused, it did not open or was not read in time, or {@code r} failed
     * (a reader that refuses text that is not UTF-8, as {@code Files.lines} does, fails there).
     */
    public static <T> T streamIn(Path project, Path file, Reading<T> r) {
        try {
            if (!on()) {
                try (InputStream in = Files.newInputStream(file)) { return r.from(in); }
            }
            Path real = realOf(project);
            Path f = rebase(project, real, file);
            for (int round = 0; round <= MOST_LINKS; round++) {
                try (At at = locate(real, f, true, false, real)) {
                    if (at.attrs() == null || !at.attrs().isRegularFile()) return null;
                    seam(at.folder(), at.name());
                    SeekableByteChannel c;
                    try { c = open(at, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), true, file); }
                    catch (Refused e) { return null; }
                    catch (IOException e) { if (changed(at)) continue; return null; }   // it changed since it was looked at: start again
                    if (changed(at)) { c.close(); continue; }   // another file, a named pipe, stood there by the time it opened: start again
                    long seen = at.attrs().size();
                    try (c) {
                        return timed(c, () -> r.from(new UpTo(Channels.newInputStream(c), seen)), file, at.root(), true, seen, () -> standing(at.dir(), at.name()));
                    }
                }
            }
            return null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A stream that ends after {@code left} bytes. */
    private static final class UpTo extends InputStream {
        private final InputStream in;
        private long left;

        UpTo(InputStream in, long left) { this.in = in; this.left = left; }

        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    /**
     * For the loop's own copies out of the project: the bytes of the plain file {@code file} of {@code project} with no link anywhere on
     * the way, its own name included ({@link #readNoLink}); null where one stands, or nothing. Where acts do not go by descent, on the
     * path after the same look for links, as before.
     */
    public static byte[] readNoLinkIn(Path project, Path file) {
        try {
            if (!on()) {
                Path pa = project.toAbsolutePath().normalize(), f = file.toAbsolutePath().normalize();
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || !noLinkBetween(pa, f)) return null;
                try (InputStream in = Files.newInputStream(f, LinkOption.NOFOLLOW_LINKS)) { return in.readAllBytes(); }
            }
            Path real = realOf(project);
            return readNoLink(real, rebase(project, real, file));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * For the loop's own copies into the project: {@code content} written as {@code file} of {@code project} only where no link stands
     * on the way nor at its name ({@link #writeNoLink}); false where one does or the write failed. Where acts do not go by descent, on the
     * path after the same look for links, as before.
     */
    public static boolean writeNoLinkIn(Path project, Path file, byte[] content) {
        try {
            if (!on()) {
                Path pa = project.toAbsolutePath().normalize(), f = file.toAbsolutePath().normalize();
                if (!noLinkBetween(pa, f)) return false;
                Files.createDirectories(f.getParent());
                if (!noLinkBetween(pa, f)) return false;
                Files.write(f, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                return true;
            }
            Path real = realOf(project);
            return writeNoLink(real, real, rebase(project, real, file), content);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** For the loop's own copies: the folder {@code dir} of {@code project} and all beneath it removed ({@link #deleteTree}); nothing through a link. */
    public static void deleteTreeIn(Path project, Path dir) {
        try {
            if (!on()) {
                Path pa = project.toAbsolutePath().normalize(), d = dir.toAbsolutePath().normalize();
                if (!Files.exists(d, LinkOption.NOFOLLOW_LINKS) || !noLinkBetween(pa, d)) return;
                try (var w = Files.walk(d)) {
                    w.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try { if (p.equals(d) || noLinkBetween(d, p)) Files.delete(p); } catch (IOException ignore) { /* skip one entry */ }
                    });
                }
                return;
            }
            Path real = realOf(project);
            deleteTree(real, rebase(project, real, dir));
        } catch (IOException | RuntimeException e) {
            // what could be removed was
        }
    }

    /**
     * For the loop's own copies: {@code from} given the name {@code to} in the same folder of {@code project}, by one rename in that
     * folder held ({@code renameat}): no link anywhere on the way, the names included, is followed; a file at {@code to} is replaced
     * whole, at once, and a folder only where it is empty. Refused in a sentence otherwise.
     */
    public static void renameIn(Path project, Path from, Path to) throws IOException {
        Path f0 = from.toAbsolutePath().normalize(), t0 = to.toAbsolutePath().normalize();
        if (f0.getParent() == null || !f0.getParent().equals(t0.getParent())) throw new Refused(from + " and " + to + " are not in one folder: it was not renamed");
        if (!on()) {
            Path pa = project.toAbsolutePath().normalize();
            if (!noLinkBetween(pa, f0)) throw new Refused(from + " is reached through a link: it was not renamed");
            Files.move(f0, t0, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return;
        }
        Path real = realOf(project);
        Path f = rebase(project, real, from);
        try (At at = locate(real, f, false, false, real, true)) {
            if (at.attrs() == null) throw new NoSuchFileException(from.toString(), null, "there is no such file or folder");
            seam(at.folder(), at.name());
            at.dir().move(Path.of(at.name()), at.dir(), Path.of(t0.getFileName().toString()));   // a link at the new name is replaced, never followed
        }
    }

    /**
     * {@code content} written as {@code file} of {@code project}, in place, its folders made, as {@link #write} does it (the project's own
     * link at its name followed by starting again, one leading out refused in a sentence); on the path where acts are not by descent.
     */
    public static void writeIn(Path project, Path file, byte[] content) throws IOException {
        if (!on()) {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.write(file, content);
            return;
        }
        Path real = realOf(project);
        write(real, real, rebase(project, real, file), content);
    }

    /** The file at {@code file} of {@code project} removed as itself ({@link #delete}); false where nothing was, or a link stands on the way. */
    public static boolean deleteIn(Path project, Path file) {
        try {
            if (!on()) {
                Path pa = project.toAbsolutePath().normalize(), f = file.toAbsolutePath().normalize();
                Path parent = f.getParent();
                return f.startsWith(pa) && !f.equals(pa) && (parent.equals(pa) || noLinkBetween(pa, parent)) && Files.deleteIfExists(f);
            }
            Path real = realOf(project);
            return delete(real, rebase(project, real, file));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // ── copies, as streams: from a held file to a held file, nothing cut without a word ─────────────────────────────────

    /** How much a copy reads and writes at a time. */
    static final int CHUNK = 1 << 20;
    private static final byte[] ZEROS = new byte[CHUNK];

    /**
     * A plain file opened for a copy: its channel, and the size it had when it was looked at. Written into a file opened for writing, as
     * a stream ({@link Body}): a run of zeros is not written but skipped, so a sparse file stays sparse; a file that shrank or grew while
     * it was copied is refused in a sentence, never cut short in silence.
     */
    public record Source(SeekableByteChannel channel, long size, Path file, Object key) implements Body {
        @Override public void to(OutputStream out) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(CHUNK);
            long done = 0;
            while (done < size) {
                b.clear();
                b.limit((int) Math.min(CHUNK, size - done));
                int n = channel.read(b);
                if (n < 0) throw shrank(done);
                out.write(b.array(), 0, n);
                done += n;
            }
            grew();
        }

        @Override public void to(SeekableByteChannel out) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(CHUNK);
            long done = 0;
            boolean hole = false;
            while (done < size) {
                b.clear();
                b.limit((int) Math.min(CHUNK, size - done));
                int n = channel.read(b);
                if (n < 0) throw shrank(done);
                b.flip();
                if (Arrays.mismatch(b.array(), 0, n, ZEROS, 0, n) < 0) { out.position(out.position() + n); hole = true; }
                else { while (b.hasRemaining()) out.write(b); hole = false; }
                done += n;
            }
            if (hole) { out.position(size - 1); out.write(ByteBuffer.wrap(new byte[1])); }   // the length, when the copy ends in a hole
            grew();
        }

        private Refused shrank(long done) {
            return new Refused(file + " shrank while it was copied, to " + done + " of the " + size + " bytes it held when it was looked at: the copy was not finished");
        }

        private void grew() throws IOException {
            if (channel.read(ByteBuffer.allocate(1)) > 0)
                throw new Refused(file + " grew while it was copied, past the " + size + " bytes it held when it was looked at: the copy was not finished");
        }
    }

    private interface WithSource { void with(Source s) throws IOException; }

    /** {@code from}, a plain file under {@code root}, opened by descent (as {@link #read} opens it) and handed to {@code w}, held. */
    private static void stream(Path root, Path from, boolean noLink, WithSource w) throws IOException {
        for (int round = 0; ; round++) {
            try (At at = locate(root, from, !noLink, false, root, noLink)) {
                if (at.attrs() == null) throw new NoSuchFileException(from.toString(), null, "there is no such file (gone since it was looked at?)");
                if (!at.attrs().isRegularFile()) throw new Refused(from + " is not a plain file: it was not copied");
                seam(at.folder(), at.name());
                SeekableByteChannel c;
                try { c = open(at, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), true, from); }
                catch (Refused r) { throw r; }
                catch (IOException e) {
                    if (round < MOST_LINKS && changed(at)) continue;
                    throw new Refused(from + " changed while it was opened (a link put in its place?): it was not copied");
                }
                if (changed(at)) {
                    c.close();
                    if (round < MOST_LINKS) continue;
                    throw new Refused(from + " kept changing while it was opened: it was not copied");
                }
                try (c) { w.with(new Source(c, at.attrs().size(), from, at.attrs().fileKey())); }
                return;
            }
        }
    }

    /**
     * A copy within the project, by descent on both sides, as a stream with no size limit of its own and a time that grows with the
     * size ({@link #moveBound}): the project's own links followed as a read and a write follow them, or, {@code noLink}, none anywhere
     * on either side, the names included. Refused in a sentence. Where acts do not go by descent, as before, on the path.
     */
    public static void copyIn(Path project, Path from, Path to, boolean noLink) throws IOException {
        if (!on()) {
            Path pa = project.toAbsolutePath().normalize(), f = from.toAbsolutePath().normalize(), t = to.toAbsolutePath().normalize();
            if (noLink && (!noLinkBetween(pa, f) || !noLinkBetween(pa, t))) throw new Refused(from + " or " + to + " is reached through a link: it was not copied");
            if (t.getParent() != null) Files.createDirectories(t.getParent());
            if (Files.exists(t) && Files.isSameFile(f, t)) throw new SameFile(from, to);   // Files.copy would do nothing, and say nothing
            if (noLink) Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS); else Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Path real = realOf(project);
        Path t = rebase(project, real, to);
        stream(real, rebase(project, real, from), noLink, src -> write(real, real, t, src, noLink, src.size()));
    }

    /** A copy from a file of the project (by descent, as {@link #copyIn}) to {@code own}, a file in a folder of CodeZaiku's own that no job writes. */
    public static void copyOut(Path project, Path from, Path own, boolean noLink) throws IOException {
        if (!on()) {
            Path pa = project.toAbsolutePath().normalize(), f = from.toAbsolutePath().normalize();
            if (noLink && !noLinkBetween(pa, f)) throw new Refused(from + " is reached through a link: it was not copied");
            if (own.getParent() != null) Files.createDirectories(own.getParent());
            if (noLink) Files.copy(f, own, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS); else Files.copy(f, own, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Path real = realOf(project);
        stream(real, rebase(project, real, from), noLink, src -> {
            if (own.getParent() != null) Files.createDirectories(own.getParent());
            try (SeekableByteChannel c = Files.newByteChannel(own, Set.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS))) {
                timed(c, () -> { src.to(c); return null; }, own, false, src.size(), () -> null);
            }
        });
    }

    /** A copy from {@code own}, a file in a folder of CodeZaiku's own, back into the project (by descent, as {@link #copyIn}). */
    public static void copyBack(Path own, Path project, Path to, boolean noLink) throws IOException {
        if (!on()) {
            Path pa = project.toAbsolutePath().normalize(), t = to.toAbsolutePath().normalize();
            if (noLink && !noLinkBetween(pa, t)) throw new Refused(to + " is reached through a link: nothing was put back");
            if (t.getParent() != null) Files.createDirectories(t.getParent());
            Files.copy(own, t, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            return;
        }
        Path real = realOf(project);
        try (SeekableByteChannel c = Files.newByteChannel(own, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            Source src = new Source(c, c.size(), own, Files.readAttributes(own, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey());
            write(real, real, rebase(project, real, to), src, noLink, src.size());
        }
    }

    /** No folder or file from {@code base} (not included) down to {@code p} is a link; {@code p} lies beneath {@code base}. */
    private static boolean noLinkBetween(Path base, Path p) {
        if (!p.startsWith(base) || p.equals(base)) return false;
        for (Path at = p; at != null && !at.equals(base); at = at.getParent()) if (Files.isSymbolicLink(at)) return false;
        return true;
    }

    /** How many of the first {@code n} bytes end on a whole UTF-8 character (a sequence the cut split is left out). */
    private static int wholeCharacters(byte[] b, int n) {
        for (int back = 1; back <= 3 && n - back >= 0; back++) {
            int c = b[n - back] & 0xff;
            if ((c & 0xc0) == 0x80) continue;   // a continuation byte: look further back for its lead
            int len = c < 0x80 ? 1 : (c & 0xe0) == 0xc0 ? 2 : (c & 0xf0) == 0xe0 ? 3 : (c & 0xf8) == 0xf0 ? 4 : 1;
            return back < len ? n - back : n;
        }
        return n;
    }

    /**
     * The entries beneath {@code folder} of {@code project} (not itself), each folder opened relative to the one above it, no link
     * followed, in name order, a folder before what it holds: a folder {@code leaveOut} names is neither listed nor entered; at most
     * {@code depth} folders down ({@code folder}'s own entries are depth 1) and {@code max} entries. Paths are as {@code folder} was given.
     */
    public static List<Entry> walkIn(Path project, Path folder, Predicate<Path> leaveOut, int depth, int max) {
        List<Entry> out = new ArrayList<>();
        Path shown = folder.toAbsolutePath().normalize();
        try {
            if (!on()) { walkOnPath(shown, leaveOut, depth, max, out); return out; }
            Path real = realOf(project);
            Path start = rebase(project, real, shown);
            if (start.equals(real)) {
                try (SecureDirectoryStream<Path> d = hold(real)) { walkFrom(d, shown, leaveOut, 1, depth, max, out); }
                return out;
            }
            try (At at = locate(real, start, true, false, real)) {   // a link of the project's own at the folder's name: its target
                if (at.attrs() == null || !at.attrs().isDirectory()) return out;
                try (SecureDirectoryStream<Path> d = at.dir().newDirectoryStream(Path.of(at.name()), LinkOption.NOFOLLOW_LINKS)) {
                    walkFrom(d, shown, leaveOut, 1, depth, max, out);
                }
            }
        } catch (IOException | RuntimeException e) {
            // refused on the way, or changed while it was walked: what was seen until then
        }
        return out;
    }

    /** As {@link #walkIn}, every depth. */
    public static List<Entry> walkIn(Path project, Path folder, Predicate<Path> leaveOut, int max) {
        return walkIn(project, folder, leaveOut, Integer.MAX_VALUE, max);
    }

    /** The plain files {@link #walkIn} finds (no link among them), as paths. */
    public static List<Path> filesIn(Path project, Path folder, Predicate<Path> leaveOut, int depth, int max) {
        List<Path> out = new ArrayList<>();
        for (Entry e : walkIn(project, folder, leaveOut, depth, max)) if (e.file()) out.add(e.path());
        return out;
    }

    private static Entry entry(Path p, BasicFileAttributes a) {
        return new Entry(p, a.isDirectory(), a.isRegularFile(), a.isSymbolicLink(), a.size(), a.lastModifiedTime().toMillis());
    }

    /** False once {@code max} entries are had: the walk stops. */
    private static boolean walkFrom(SecureDirectoryStream<Path> d, Path at, Predicate<Path> leaveOut, int level, int depth, int max, List<Entry> out) {
        List<String> names = new ArrayList<>();
        for (Path e : d) names.add(e.getFileName().toString());
        names.sort(null);
        for (String n : names) {
            BasicFileAttributes a;
            try { a = attrs(d, n); } catch (IOException e) { continue; }
            if (a == null) continue;
            Path p = at.resolve(n);
            if (a.isDirectory() && leaveOut.test(p)) continue;
            out.add(entry(p, a));
            if (out.size() >= max) return false;
            if (!a.isDirectory() || level >= depth) continue;
            try (SecureDirectoryStream<Path> down = d.newDirectoryStream(Path.of(n), LinkOption.NOFOLLOW_LINKS)) {
                if (!walkFrom(down, p, leaveOut, level + 1, depth, max, out)) return false;
            } catch (IOException e) {
                // changed since it was looked at: left out
            }
        }
        return true;
    }

    /** Where acts do not go by descent: the same walk on the path, as the walks of before did it (no link followed). */
    private static void walkOnPath(Path start, Predicate<Path> leaveOut, int depth, int max, List<Entry> out) throws IOException {
        Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), depth, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                if (dir.equals(start)) return FileVisitResult.CONTINUE;
                if (leaveOut.test(dir)) return FileVisitResult.SKIP_SUBTREE;
                out.add(entry(dir, a));
                return out.size() >= max ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (a.isDirectory() && leaveOut.test(f)) return FileVisitResult.CONTINUE;   // a folder at the depth limit
                out.add(entry(f, a));
                return out.size() >= max ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
        });
    }
}
