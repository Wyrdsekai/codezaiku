package org.codezaiku.exec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * A started program's output, read within a limit that runs from the moment it is asked for, the program's start: both of its streams
 * are read on threads of their own while the program is waited for with the limit, so a program that hangs, or one it started that keeps
 * its output open, never keeps the caller past the limit. Read first and waited for after, the limit never began: a hung git in round 6,
 * the git guard's helper in round 10. Past the limit, or when the waiting thread is interrupted, the program and what it started are
 * ended by their handles. The git guard's helper runs through it (GitDirGuard).
 *
 * <p>Memory: at most {@link #MOST} bytes (64 MiB) of each stream are kept. When a call hands its result back it holds, for that moment,
 * the copy it hands back as well, so a program that writes more than that on both streams can make one call hold up to about five times
 * MOST (320 MiB) then; one that writes little holds little. Past MOST the rest of that stream is still read, so the program is never
 * held on a full pipe, and let go: the caller gets the first MOST bytes and {@link Read#over()} true.
 */
public final class ProgramOutput {
    private ProgramOutput() { }

    /**
     * What a program gave: its exit, its standard output, its standard error, whether it was cut off, and whether a stream was longer
     * than {@link #MOST} (then only its first {@code MOST} bytes are here). {@code exit} is the program's own whenever it ended by
     * itself, -1 when it had not ended by the limit and was ended. Cut off: it was ended at the limit, or it ended and its output was
     * still held open by what it started when the time left ran out, so what is here may not be all of it.
     */
    public record Read(int exit, byte[] out, String err, boolean cutOff, boolean over) {
        public String text() { return new String(out, StandardCharsets.UTF_8); }
    }

    /** Once a program has ended, the rest of its output, both streams together, is waited for this long at most. */
    static final long AFTER_END_MS = 2_000;

    /** The most of one stream kept in memory. */
    public static final int MOST = 64 * 1024 * 1024;

    /**
     * {@code p}'s output and exit within {@code limitMs} from now. Not ended at the limit (or the waiting thread was interrupted; its flag
     * is set again): exit -1, cut off. Ended, but its output still held open by something it started after {@link #AFTER_END_MS}: its own
     * exit, cut off. Either way what holds its output is ended, and only that: on Linux the program and every process that has its pipes
     * open, found by the pipes themselves (an orphan in a session of its own among them; a process it started that closed its output,
     * a daemon, is left). Where the system does not show which process holds a pipe (macOS), at the limit the program and the processes
     * under it are ended, and after its end those seen under it while it was waited for that are still running. What was read until
     * then is given either way.
     */
    public static Read within(Process p, long limitMs) { return read(p, limitMs, new Kept()); }

    /**
     * As {@link #within}, its standard output handed to {@code line} a line at a time as it comes (without its line end), on a thread of
     * the reading's own, and kept nowhere: for a program whose output is read as it goes (a diff kept within its own limits). Once this
     * returns, {@code line} is called no more, whatever the program or what it started still writes. The result's {@code out} is empty.
     */
    public static Read lines(Process p, long limitMs, Consumer<String> line) { return read(p, limitMs, new Lines(line)); }

    private static Read read(Process p, long limitMs, Sink out) {
        try { return reading(p, limitMs, out); } finally { out.close(); }
    }

    private static Read reading(Process p, long limitMs, Sink out) {
        long until = System.currentTimeMillis() + Math.max(1, limitMs);
        Kept err = new Kept();
        Set<String> pipes = pipesOf(p.pid());   // read first: a program that ends at once leaves them nowhere to be read later
        Thread o = drain(p.getInputStream(), out), e = drain(p.getErrorStream(), err);
        Set<ProcessHandle> seen = new LinkedHashSet<>();
        boolean ended = false;
        try {
            // waited for in growing slices, each looking at what it started (once it has ended, what it left has another parent): what
            // holds the output is found by the pipes where /proc shows them, and among these elsewhere
            for (long slice = 5; !ended; slice = Math.min(slice * 2, 250)) {
                p.descendants().forEach(seen::add);
                long left = until - System.currentTimeMillis();
                if (left <= 0) break;
                ended = p.waitFor(Math.min(slice, left), TimeUnit.MILLISECONDS);
            }
            if (ended) {
                long stop = Math.min(until, System.currentTimeMillis() + AFTER_END_MS);   // the two streams share it
                o.join(Math.max(1, stop - System.currentTimeMillis()));
                e.join(Math.max(1, stop - System.currentTimeMillis()));
            }
        } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
            ended = false;
        }
        if (!ended) {
            endHolders(p, pipes, seen, o, e, true);
            return new Read(-1, out.bytes(), err.text(), true, out.over || err.over);
        }
        if (o.isAlive() || e.isAlive()) {
            endHolders(p, pipes, seen, o, e, false);
            return new Read(p.exitValue(), out.bytes(), err.text(), true, out.over || err.over);
        }
        return new Read(p.exitValue(), out.bytes(), err.text(), false, out.over || err.over);
    }

    /** {@code p} and every process it started, ended by their handles. */
    public static void end(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /**
     * What holds the output, ended, and only that where the system shows it (the processes that have the pipes open); elsewhere, at the
     * limit the program and the processes under it, after its end those seen under it still running. While the output is still held a
     * moment later (one found between two looks), the search is made again, three times at most.
     */
    private static void endHolders(Process p, Set<String> pipes, Set<ProcessHandle> seen, Thread o, Thread e, boolean atLimit) {
        Set<ProcessHandle> holders = holders(pipes);
        if (holders == null) {
            // no process shows which pipes it holds: at the limit the processes under the program, then the program (ended first, they
            // would have another parent already); after its end those seen under it that are still running; once, nothing to search again
            if (atLimit) end(p);
            else for (ProcessHandle h : seen) if (h.isAlive()) { h.descendants().forEach(ProcessHandle::destroyForcibly); h.destroyForcibly(); }
            return;
        }
        if (atLimit) p.destroyForcibly();
        for (int i = 0; ; i++) {
            holders.forEach(ProcessHandle::destroyForcibly);
            try { o.join(200); e.join(200); } catch (InterruptedException x) { Thread.currentThread().interrupt(); return; }
            if (i == 2 || !(o.isAlive() || e.isAlive())) return;
            holders = holders(pipes);   // one found between two looks: searched again
            if (holders == null) return;
        }
    }

    /**
     * The processes, this one aside, that have one of {@code pipes} open (Linux, by /proc: each process asked on its own, one that ends
     * or cannot be read as the search passes left out); null where they cannot be found that way (no pipes seen, or no /proc).
     */
    private static Set<ProcessHandle> holders(Set<String> pipes) {
        if (pipes.isEmpty()) return null;
        Set<ProcessHandle> holders = new LinkedHashSet<>();
        long self = ProcessHandle.current().pid();
        List<Path> procs;
        try (Stream<Path> list = Files.list(Path.of("/proc"))) {
            procs = list.toList();
        } catch (IOException | RuntimeException x) {
            return null;
        }
        for (Path proc : procs) {
            try {
                String name = proc.getFileName().toString();
                if (!name.chars().allMatch(Character::isDigit) || Long.parseLong(name) == self) continue;
                if (holdsOneOf(proc, pipes)) ProcessHandle.of(Long.parseLong(name)).ifPresent(holders::add);
            } catch (RuntimeException x) {
                // that one ended as it was asked
            }
        }
        return holders;
    }

    /** The pipes a process holds at its standard output and error ({@code pipe:[inode]}, Linux); none where /proc does not show them. */
    static Set<String> pipesOf(long pid) {
        Set<String> out = new LinkedHashSet<>();
        for (String fd : List.of("1", "2")) {
            try {
                String to = Files.readSymbolicLink(Path.of("/proc", Long.toString(pid), "fd", fd)).toString();
                if (to.startsWith("pipe:")) out.add(to);
            } catch (IOException | RuntimeException x) {
                // not Linux, or already gone
            }
        }
        return out;
    }

    private static boolean holdsOneOf(Path proc, Set<String> pipes) {
        try (Stream<Path> fds = Files.list(proc.resolve("fd"))) {
            for (Path fd : fds.toList()) {
                try { if (pipes.contains(Files.readSymbolicLink(fd).toString())) return true; } catch (IOException x) { /* closed meanwhile */ }
            }
        } catch (IOException | RuntimeException x) {
            // another account's, or gone
        }
        return false;
    }

    /** Where a stream's bytes go as they are read. */
    private abstract static class Sink {
        volatile boolean over;
        abstract void add(byte[] b, int n);
        abstract byte[] bytes();
        void close() { }
    }

    /** One stream's bytes, the first {@link #MOST} of them; {@code over} when there were more. */
    private static final class Kept extends Sink {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        @Override synchronized void add(byte[] b, int n) {
            int room = MOST - bytes.size();
            if (n > room) over = true;
            if (room > 0) bytes.write(b, 0, Math.min(n, room));
        }
        @Override synchronized byte[] bytes() { return bytes.toByteArray(); }
        synchronized String text() { return bytes.toString(StandardCharsets.UTF_8); }
    }

    /** A stream handed on a line at a time; none kept but the line being read (a line longer than {@link #MOST} is handed on in parts). */
    private static final class Lines extends Sink {
        final Consumer<String> line;
        final ByteArrayOutputStream part = new ByteArrayOutputStream();
        boolean open = true;
        Lines(Consumer<String> line) { this.line = line; }
        @Override synchronized void add(byte[] b, int n) {
            if (!open) return;
            int from = 0;
            for (int i = 0; i < n; i++) {
                if (b[i] != '\n') continue;
                part.write(b, from, i - from);
                hand();
                from = i + 1;
            }
            part.write(b, from, n - from);
            if (part.size() > MOST) hand();
        }
        private void hand() {
            String l = part.toString(StandardCharsets.UTF_8);
            part.reset();
            line.accept(l.endsWith("\r") ? l.substring(0, l.length() - 1) : l);
        }
        /** The stream's end: what is left after its last line end is its last line. */
        synchronized void end() { if (open && part.size() > 0) hand(); }
        @Override synchronized void close() { open = false; }
        @Override byte[] bytes() { return new byte[0]; }
    }

    private static Thread drain(InputStream in, Sink to) {
        return Thread.ofVirtual().start(() -> {
            byte[] b = new byte[8192];
            try (in) { for (int n; (n = in.read(b)) >= 0; ) to.add(b, n); } catch (IOException ignored) { /* ended */ }
            if (to instanceof Lines l) l.end();
        });
    }
}
