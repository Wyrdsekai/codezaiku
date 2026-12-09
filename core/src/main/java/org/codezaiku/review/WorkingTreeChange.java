package org.codezaiku.review;

import org.codezaiku.Config;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.redact.Redactor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The change in the working tree against HEAD, new files included, as one unified diff ({@code review --uncommitted}). What is generated
 * (lock files, vendored trees, minified bundles: {@link DiffBundler}'s rule) is set aside first and named; the rest is sent within limits:
 * on one file, on the number of new files, and on the whole. What is over a limit is not read whole and not sent; it is named with its
 * reason. A constant number of git commands, whatever the number of files: the new files the listing names are read here, plain files
 * only and never through a link, each up to the limit of one file. Nothing of the repository is written. Redacted as every diff is.
 */
public final class WorkingTreeChange {

    private WorkingTreeChange() { }

    /** A file of the change that was not sent, and why. */
    public record LeftOut(String file, String reason) { }

    /** The diff to send, and what was left out of it. */
    public record Collected(String diff, List<LeftOut> leftOut) { }

    /**
     * How long each git command of a collection may take from its start: a minute, which the diff of a large working tree on a slow
     * disk ends well within, and which a git waiting on a named pipe a job left where git reads (.git/HEAD, .gitignore) never ends.
     */
    public static volatile long GIT_MILLIS = 60_000;   // tests shorten it

    /** The change could not be read: git did not answer within {@link #GIT_MILLIS}. The message is the sentence a person reads. */
    public static final class NotRead extends RuntimeException {
        NotRead(String message) { super(message); }
    }

    /** The sentence of a change that could not be read. */
    private static NotRead notRead() {
        return new NotRead("the change in the working tree could not be read: git did not answer within " + GIT_MILLIS / 1000 + " seconds (something git "
                + "reads there, a named pipe a job left in .git perhaps, holds it), so nothing was reviewed");
    }

    /**
     * The limits, in bytes of one file, files, and characters of the whole diff. The shipped figures and why:
     * <ul>
     * <li>{@code CODEZAIKU_REVIEW_MAX_FILE_KB}, 256: past any hand-written source file in practice, while data, logs and dumps that
     * are not ignored are larger; and a review shows at most 12,000 characters of one file in a request anyway.</li>
     * <li>{@code CODEZAIKU_REVIEW_MAX_NEW_FILES}, 500: room for a new module or a scaffolded project; more new files than that is a
     * folder of dependencies or of output that is not ignored.</li>
     * <li>{@code CODEZAIKU_REVIEW_MAX_KB}, 512: about 12,000 lines of change, reviewed in some 43 parts of 12,000 characters, each
     * a model's run of its own; a change past it is almost always generated or copied in.</li>
     * </ul>
     */
    public record Limits(long fileBytes, int newFiles, long totalChars) {
        public static Limits fromSettings() {
            return new Limits(1024L * Math.max(1, Config.getInt("CODEZAIKU_REVIEW_MAX_FILE_KB", 256)),
                    Math.max(1, Config.getInt("CODEZAIKU_REVIEW_MAX_NEW_FILES", 500)),
                    1024L * Math.max(1, Config.getInt("CODEZAIKU_REVIEW_MAX_KB", 512)));
        }
    }

    public static final String TOO_LARGE = "too large";
    public static final String OVER_COUNT = "over the count of new files";
    public static final String OVER_WHOLE = "over the size of the whole change";
    public static final String OWN_REPOSITORY = "a repository of its own inside the project";
    public static final String NOT_TEXT = "not text";
    public static final String NOT_PLAIN = "not a plain file";
    /** What {@link DiffBundler} treats as generated (a lock file, a vendored tree, a minified bundle): set aside first, counted against no limit. */
    public static final String GENERATED = "generated";

    /** How long one new file may take to open and read: a file that blocks (a FIFO put there after the listing) is left out. */
    public static final long READ_MILLIS = 5_000;
    /**
     * The longest the reading of all the new files together may take: on slow storage (a folder kept in sync with a service, a network
     * mount) 500 files at {@link #READ_MILLIS} each would hold a review for most of an hour before it began. What is not read by then
     * is left out and named. Tests shorten it.
     */
    static long COLLECT_MILLIS = 30_000;
    public static final String NOT_IN_TIME = "not read in time";

    /** The reads of new files, each on a thread of its own that a file which blocks can hold without holding the review. */
    private static final ExecutorService READS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "review-new-file");
        t.setDaemon(true);
        return t;
    });

    /** How far into a file a NUL byte makes it not text: git's own measure. */
    private static final int TEXT_PROBE = 8000;

    public static Collected collect(Path root, Limits limits) {
        Path base = root.toAbsolutePath().normalize();
        List<LeftOut> left = new ArrayList<>();
        StringBuilder all = new StringBuilder();
        boolean head = !git(base, "rev-parse", "-q", "--verify", "HEAD").isBlank();
        if (head) tracked(base, limits, all, left);
        TreeSet<String> listed = new TreeSet<>(split0(git(base, "ls-files", "-z", "--others", "--exclude-standard")));
        if (!head) listed.addAll(split0(git(base, "ls-files", "-z", "--cached")));   // no commit yet: every file is new
        // what is generated is set aside first, named and counted against no limit: the limits are spent on what is sent
        TreeSet<String> written = new TreeSet<>();
        for (String f : listed) {
            if (!f.endsWith("/") && DiffBundler.isGenerated(f)) left.add(new LeftOut(f, GENERATED));
            else written.add(f);
        }
        Set<String> notText = notTextByAttributes(base, written);
        int seen = 0;
        long endBy = System.nanoTime() + COLLECT_MILLIS * 1_000_000L;
        for (String f : fewestFirst(written)) {
            if (f.endsWith("/")) { left.add(new LeftOut(f, OWN_REPOSITORY)); continue; }
            if (++seen > limits.newFiles()) { left.add(new LeftOut(f, OVER_COUNT)); continue; }
            if (notText.contains(f)) { left.add(new LeftOut(f, NOT_TEXT)); continue; }
            long leftMillis = (endBy - System.nanoTime()) / 1_000_000L;
            if (leftMillis <= 0) { left.add(new LeftOut(f, NOT_IN_TIME)); continue; }
            String piece = newFile(base, f, limits, left, Math.min(READ_MILLIS, leftMillis));
            if (piece == null) continue;
            if (all.length() + piece.length() > limits.totalChars()) { left.add(new LeftOut(f, OVER_WHOLE)); continue; }
            if (all.length() > 0 && all.charAt(all.length() - 1) != '\n') all.append('\n');
            all.append(piece);
        }
        return new Collected(Redactor.scrubDiff(all.toString()), List.copyOf(left));
    }

    /**
     * The new files in the order the count is spent in: the files of the folders that hold the fewest new files first, at every level
     * of the path, then by name. A folder of hundreds of new files nobody ignored (dependencies, output) is what goes over the count,
     * not the handful of files a person wrote beside it: in name order, deps/ came before door.py and took the whole count.
     */
    static List<String> fewestFirst(Collection<String> names) {
        Map<String, Integer> under = new HashMap<>();   // a folder (its path with the slash) → the new files anywhere under it
        for (String f : names) for (int i = f.indexOf('/'); i >= 0 && i < f.length() - 1; i = f.indexOf('/', i + 1)) under.merge(f.substring(0, i + 1), 1, Integer::sum);
        Map<String, int[]> keys = new HashMap<>();
        for (String f : names) {
            List<Integer> k = new ArrayList<>();
            for (int i = f.indexOf('/'); i >= 0 && i < f.length() - 1; i = f.indexOf('/', i + 1)) k.add(under.get(f.substring(0, i + 1)));
            k.add(1);   // the file itself
            keys.put(f, k.stream().mapToInt(Integer::intValue).toArray());
        }
        List<String> out = new ArrayList<>(names);
        out.sort((a, b) -> {
            int c = Arrays.compare(keys.get(a), keys.get(b));
            return c != 0 ? c : a.compareTo(b);
        });
        return out;
    }

    /**
     * The tracked files' change, by git, with the files over the limit of one file (either side: what HEAD holds, or what is on disk)
     * left out before git diffs them, and the files past the limit of the whole left out as their part of the diff arrives.
     */
    private static void tracked(Path base, Limits limits, StringBuilder all, List<LeftOut> left) {
        String topText = git(base, "rev-parse", "--show-toplevel").strip();
        Path top = topText.isEmpty() ? base : Path.of(topText);
        List<String> raw = split0(git(base, "diff", "--raw", "-z", "--no-abbrev", "HEAD"));
        // :<old mode> <new mode> <old sha> <new sha> <status>, then the path, or two for a rename or a copy
        Map<String, String> oldBlob = new HashMap<>();
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            String meta = raw.get(i);
            if (!meta.startsWith(":")) continue;
            String[] m = meta.substring(1).split(" ");
            if (m.length < 5 || i + 1 >= raw.size()) break;
            boolean two = m[4].startsWith("R") || m[4].startsWith("C");
            String first = raw.get(++i);
            String second = two && i + 1 < raw.size() ? raw.get(++i) : first;
            if (!m[2].matches("0+")) oldBlob.put(first, m[2]);
            paths.add(first);
            if (!second.equals(first)) paths.add(second);
        }
        Map<String, Long> oldSize = blobSizes(base, oldBlob);
        List<String> excluded = new ArrayList<>();
        for (String p : paths) {
            // generated: set aside first, named, counted against no limit and never diffed
            if (DiffBundler.isGenerated(p)) { if (!excluded.contains(p)) { excluded.add(p); left.add(new LeftOut(p, GENERATED)); } continue; }
            long size = Math.max(oldSize.getOrDefault(p, 0L), plainSize(top, p));
            if (size > limits.fileBytes() && !excluded.contains(p)) {
                excluded.add(p);
                left.add(new LeftOut(p, TOO_LARGE));
            }
        }
        List<String> cmd = new ArrayList<>(List.of("diff", "-U3", "HEAD", "--", ":(top)"));
        for (String p : excluded) cmd.add(":(top,exclude,literal)" + p);
        StringBuilder section = new StringBuilder();
        String[] name = {null};
        boolean[] open = {false}, dropped = {false};
        Runnable flush = () -> {
            if (!open[0]) return;
            if (dropped[0]) left.add(new LeftOut(name[0], TOO_LARGE));
            else if (all.length() + section.length() > limits.totalChars()) left.add(new LeftOut(name[0], OVER_WHOLE));
            else all.append(section);
            section.setLength(0);
            open[0] = false;
            dropped[0] = false;
        };
        try {
            Process proc = GitFolders.pinned(Sandbox.in(base), base, prefixed(cmd)).redirectErrorStream(false).start();
            proc.getOutputStream().close();
            // read a line at a time as it comes, within the limit from its start (ProgramOutput): no line is handed on after it returns
            ProgramOutput.Read r = ProgramOutput.lines(proc, GIT_MILLIS, line -> {
                if (line.startsWith("diff --git ")) {
                    flush.run();
                    name[0] = headerName(line);
                }
                open[0] = true;
                if (dropped[0]) return;
                section.append(line).append('\n');
                // a part larger than one file's may be (a file that grew after its size was read): not kept, and named
                if (section.length() > 2 * limits.fileBytes() + 4096) { dropped[0] = true; section.setLength(0); }
            });
            if (r.cutOff()) throw notRead();
            flush.run();
        } catch (NotRead e) {
            throw e;
        } catch (Exception e) {
            // as a git command that gives nothing: the tracked part is empty
        }
    }

    /** The name a {@code diff --git a/x b/x} line gives the file: its new side. */
    static String headerName(String line) {
        int b = line.lastIndexOf(" b/");
        if (b < 0) b = line.lastIndexOf(" \"b/");
        if (b < 0) return line.substring("diff --git ".length());
        String n = line.substring(b + 1);
        if (n.startsWith("\"")) n = n.substring(1, n.endsWith("\"") ? n.length() - 1 : n.length());
        return n.substring(2);
    }

    /** The sizes of the blobs named, by one {@code git cat-file --batch-check}; a path missing from the map is 0. */
    private static Map<String, Long> blobSizes(Path base, Map<String, String> blobs) {
        Map<String, Long> out = new HashMap<>();
        if (blobs.isEmpty()) return out;
        try {
            Process proc = GitFolders.pinned(Sandbox.in(base), base, prefixed(List.of("cat-file", "--batch-check"))).redirectErrorStream(false).start();
            List<String> order = new ArrayList<>(blobs.keySet());
            Thread feed = new Thread(() -> {
                try (OutputStream in = proc.getOutputStream()) {
                    for (String p : order) in.write((blobs.get(p) + "\n").getBytes(StandardCharsets.US_ASCII));
                } catch (Exception ignored) { }
            }, "review-blob-sizes");
            feed.setDaemon(true);
            feed.start();
            ProgramOutput.Read r = ProgramOutput.within(proc, GIT_MILLIS);   // the limit from its start (ProgramOutput)
            if (r.cutOff()) throw notRead();
            String[] lines = r.text().split("\n");
            for (int i = 0; i < lines.length && i < order.size(); i++) {
                String[] w = lines[i].strip().split(" ");
                if (w.length == 3) {
                    try { out.put(order.get(i), Long.parseLong(w[2])); } catch (NumberFormatException ignored) { }
                }
            }
        } catch (NotRead e) {
            throw e;
        } catch (Exception ignored) { }
        return out;
    }

    /**
     * The size of a plain file of the work tree, 0 for anything else (gone, a link, a folder): looked at by descent from the work tree,
     * no link followed out of it (Descent), so a folder a command swapped for a link tells nothing of a file of the person's.
     */
    private static long plainSize(Path top, String rel) {
        BasicFileAttributes a = Descent.lookAtIn(top, top.resolve(rel));
        return a != null && a.isRegularFile() ? a.size() : 0;
    }

    /**
     * One new file as git writes the diff of a new file, or null when it is left out (its reason added to {@code left}): a link is
     * its link's text, as git shows it, never what it points to; a plain file is read here up to the limit of one file.
     */
    private static String newFile(Path base, String rel, Limits limits, List<LeftOut> left, long millis) {
        Path p = base.resolve(rel).normalize();
        try {
            if (!p.startsWith(base) || throughALink(base, p)) { left.add(new LeftOut(rel, NOT_PLAIN)); return null; }
            BasicFileAttributes a = Descent.lookAtIn(base, p);   // by descent: a folder swapped for a link since is not looked through
            if (a == null) { left.add(new LeftOut(rel, NOT_PLAIN)); return null; }
            if (a.isSymbolicLink()) {
                String target = Files.readSymbolicLink(p).toString();
                return header(rel, "120000") + "--- /dev/null\n+++ " + quoted("b/" + rel) + "\n@@ -0,0 +1 @@\n+" + target + "\n\\ No newline at end of file\n";
            }
            if (!a.isRegularFile()) { left.add(new LeftOut(rel, NOT_PLAIN)); return null; }
            if (a.size() > limits.fileBytes()) { left.add(new LeftOut(rel, TOO_LARGE)); return null; }
            byte[] bytes = readPlain(p, a, limits.fileBytes() + 1, millis);
            if (bytes == null) { left.add(new LeftOut(rel, NOT_PLAIN)); return null; }   // it blocked, or was another file by the time it was read
            if (bytes.length > limits.fileBytes()) { left.add(new LeftOut(rel, TOO_LARGE)); return null; }
            for (int i = 0; i < Math.min(bytes.length, TEXT_PROBE); i++) if (bytes[i] == 0) { left.add(new LeftOut(rel, NOT_TEXT)); return null; }
            String mode = executable(p) ? "100755" : "100644";
            if (bytes.length == 0) return header(rel, mode);
            String text = new String(bytes, StandardCharsets.UTF_8);
            boolean endsWithNewline = text.endsWith("\n");
            String body = endsWithNewline ? text.substring(0, text.length() - 1) : text;
            String[] lines = body.split("\n", -1);
            StringBuilder sb = new StringBuilder(text.length() + lines.length + 128);
            sb.append(header(rel, mode)).append("--- /dev/null\n+++ ").append(quoted("b/" + rel)).append('\n')
                    .append("@@ -0,0 +1").append(lines.length == 1 ? "" : "," + lines.length).append(" @@\n");
            for (String l : lines) sb.append('+').append(l).append('\n');
            if (!endsWithNewline) sb.append("\\ No newline at end of file\n");
            return sb.toString();
        } catch (Exception e) {
            left.add(new LeftOut(rel, NOT_PLAIN));
            return null;
        }
    }

    private static String header(String rel, String mode) {
        return "diff --git " + quoted("a/" + rel) + " " + quoted("b/" + rel) + "\nnew file mode " + mode + "\n";
    }

    /** True when a folder on the way from {@code base} to {@code p} is a link: the file is then not read. */
    private static boolean throughALink(Path base, Path p) {
        Path at = base;
        Path rel = base.relativize(p);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            at = at.resolve(rel.getName(i));
            if (Files.isSymbolicLink(at)) return true;
        }
        return false;
    }

    /**
     * At most {@code max} bytes of the plain file {@code p} whose attributes were read as {@code before}, opened without following a
     * link, within {@code millis}; null when the open or the read does not end in that time (a FIFO or a device put there blocks), or
     * when the file read is not the one whose attributes were read (by its device and inode, before the open and after the read). Java
     * reads no attributes from an open file, so the file is held to be the plain file it was by being that same file on both sides.
     */
    public static byte[] readPlain(Path p, BasicFileAttributes before, long max, long millis) {
        Read r = readPlainTimed(p, before, max, millis);
        return r.bytes();
    }

    /** What {@link #readPlain} read, and whether it ran out of time (bytes null then). */
    private record Read(byte[] bytes, boolean timedOut) { }

    private static Read readPlainTimed(Path p, BasicFileAttributes before, long max, long millis) {
        Future<byte[]> f = READS.submit(() -> readUpTo(p, max));
        byte[] bytes;
        try {
            bytes = f.get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);   // a thread held in an open that never returns stays held; the review goes on without it
            return new Read(null, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Read(null, false);
        } catch (ExecutionException e) {
            return new Read(null, false);
        }
        try {
            BasicFileAttributes after = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object k1 = before == null ? null : before.fileKey(), k2 = after.fileKey();
            if (!after.isRegularFile() || k1 != null && !k1.equals(k2)) return new Read(null, false);
        } catch (IOException e) {
            return new Read(null, false);
        }
        return new Read(bytes, false);
    }

    /** A file read as text ({@link #readText}): its text, or why it was not read ({@code why}: one of the reasons below, or {@link #MISSING}). */
    public record Text(String text, String why) { }

    /** No file there. */
    public static final String MISSING = "no such file";

    /**
     * The file {@code rel} of {@code base} read as a review reads a new file: a plain file, never through a link (neither the file nor a
     * folder on the way to it), at most {@code maxBytes}, opened and read within {@code millis}; text by git's measure (no NUL byte in its
     * first 8,000), what is not UTF-8 in it read as the replacement character. Else why not: {@link #MISSING}, {@link #NOT_PLAIN},
     * {@link #TOO_LARGE}, {@link #NOT_TEXT}, {@link #NOT_IN_TIME}.
     */
    public static Text readText(Path base, String rel, long maxBytes, long millis) {
        Path b = base.toAbsolutePath().normalize();
        Path p = b.resolve(rel).normalize();
        try {
            if (!p.startsWith(b) || throughALink(b, p)) return new Text(null, NOT_PLAIN);
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return new Text(null, MISSING);
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile()) return new Text(null, NOT_PLAIN);
            if (a.size() > maxBytes) return new Text(null, TOO_LARGE);
            Read r = readPlainTimed(p, a, maxBytes + 1, millis);
            if (r.timedOut()) return new Text(null, NOT_IN_TIME);
            if (r.bytes() == null) return new Text(null, NOT_PLAIN);
            if (r.bytes().length > maxBytes) return new Text(null, TOO_LARGE);
            for (int i = 0; i < Math.min(r.bytes().length, TEXT_PROBE); i++) if (r.bytes()[i] == 0) return new Text(null, NOT_TEXT);
            return new Text(new String(r.bytes(), StandardCharsets.UTF_8), null);
        } catch (IOException | RuntimeException e) {
            return new Text(null, NOT_PLAIN);
        }
    }

    /**
     * The new files that the project's attributes ({@code .gitattributes}) say are not text: {@code binary}, or {@code -diff}. One
     * {@code git check-attr} for all of them.
     */
    static Set<String> notTextByAttributes(Path base, Collection<String> names) {
        Set<String> out = new HashSet<>();
        if (names.isEmpty()) return out;
        StringBuilder in = new StringBuilder();
        for (String n : names) if (!n.endsWith("/")) in.append(n).append('\0');
        try {
            Process proc = GitFolders.pinned(Sandbox.in(base), base, prefixed(List.of("check-attr", "-z", "--stdin", "diff", "binary"))).redirectErrorStream(false).start();
            byte[] stdin = in.toString().getBytes(StandardCharsets.UTF_8);
            Thread feed = new Thread(() -> {
                try (OutputStream o = proc.getOutputStream()) { o.write(stdin); } catch (IOException ignored) { }
            }, "review-check-attr");
            feed.setDaemon(true);
            feed.start();
            ProgramOutput.Read r = ProgramOutput.within(proc, GIT_MILLIS);   // the limit from its start (ProgramOutput)
            if (r.cutOff()) throw notRead();
            List<String> f = split0(r.text());
            // <path> NUL <attribute> NUL <value> NUL, for each path and attribute
            for (int i = 0; i + 2 < f.size(); i += 3) {
                String attr = f.get(i + 1), value = f.get(i + 2);
                if (attr.equals("diff") && value.equals("unset") || attr.equals("binary") && value.equals("set")) out.add(f.get(i));
            }
        } catch (NotRead e) {
            throw e;
        } catch (Exception ignored) {
            // no attributes read: every file is judged by its bytes, as before
        }
        return out;
    }

    /** At most {@code max} bytes of a plain file, opened without following a link. */
    private static byte[] readUpTo(Path p, long max) throws Exception {
        Path root = Descent.on() ? Descent.rootOf(p) : null;
        if (root != null) return Descent.read(root, p, max);   // by descent on open folders, no link followed on the way (Descent)
        try (SeekableByteChannel ch = Files.newByteChannel(p, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buf = ByteBuffer.allocate((int) Math.min(max, ch.size() + 1));   // one byte more than its size: a file that grew shows it
            while (buf.hasRemaining() && ch.read(buf) > 0) { }
            buf.flip();
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        }
    }

    private static boolean executable(Path p) {
        try {
            return Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS).contains(PosixFilePermission.OWNER_EXECUTE);
        } catch (Exception e) {
            return false;
        }
    }

    /** A path as git writes it in a diff's header: in quotes, with C escapes, when it holds a character git quotes. */
    static String quoted(String path) {
        boolean plain = true;
        for (char c : path.toCharArray()) if (c < 0x20 || c == '"' || c == '\\' || c >= 0x7f) { plain = false; break; }
        if (plain) return path;
        StringBuilder sb = new StringBuilder("\"");
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                case '\r' -> sb.append("\\r");
                default -> {
                    if (c < 0x20 || c >= 0x7f) sb.append('\\').append(String.format("%03o", c));
                    else sb.append((char) c);
                }
            }
        }
        return sb.append('"').toString();
    }

    private static List<String> split0(String s) {
        List<String> out = new ArrayList<>();
        for (String f : s.split("\u0000")) if (!f.isEmpty()) out.add(f);
        return out;
    }

    private static List<String> prefixed(List<String> args) {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(args);
        return cmd;
    }

    /** A git command's output in {@code base}, sandboxed; empty when it gives none; {@link NotRead} when it did not answer in time. */
    private static String git(Path base, String... args) {
        try {
            Process p = GitFolders.pinned(Sandbox.in(base), base, prefixed(List.of(args))).redirectErrorStream(false).start();
            p.getOutputStream().close();
            ProgramOutput.Read r = ProgramOutput.within(p, GIT_MILLIS);   // the limit from its start (ProgramOutput)
            if (r.cutOff()) throw notRead();
            return r.text();
        } catch (NotRead e) {
            throw e;
        } catch (Exception e) {
            return "";
        }
    }
}
