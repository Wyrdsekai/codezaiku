package org.codezaiku;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * A test's reads of what a child program writes, bounded (round 8c): a read of a pipe that something still holds open blocks in a native
 * read, which JUnit's own time-out does not end, and one such read hung a whole suite for hours. Each read here is done on a thread of
 * its own and waited for a set time; past it the child and what it started are ended by their handles, and the test FAILS, saying so.
 */
public final class ChildOutput {
    private ChildOutput() { }

    /** All that {@code p} writes until its output closes, within {@code millis}. */
    public static String all(Process p, long millis) {
        AtomicReference<Object> got = new AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try { got.set(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)); } catch (IOException e) { got.set(e); }
        });
        join(t, millis);
        Object o = got.get();
        if (o == null) { end(p); fail("the child's output was still open after " + millis + " ms: " + p.info().commandLine().orElse("?")); }
        if (o instanceof IOException e) fail("the child's output could not be read: " + e);
        return (String) o;
    }

    /** The next line {@code p} writes ({@code r} reads its output), within {@code millis}; null at the end of its output. */
    public static String line(BufferedReader r, Process p, long millis) {
        AtomicReference<Object> got = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        Thread t = Thread.ofVirtual().start(() -> {
            try { got.set(r.readLine()); } catch (IOException e) { got.set(e); }
            done.set(true);
        });
        join(t, millis);
        if (!done.get()) { end(p); fail("no line from the child within " + millis + " ms: " + p.info().commandLine().orElse("?")); }
        if (got.get() instanceof IOException e) fail("the child's output could not be read: " + e);
        return (String) got.get();
    }

    /**
     * {@code call}, which reads a child's output inside the program under test, within {@code millis}; past it, every process this test
     * program started since the call began (by its start time) is ended by its handle, and the test fails.
     */
    public static <T> T within(long millis, Callable<T> call) {
        Instant began = Instant.now();
        AtomicReference<Object> got = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        Thread t = Thread.ofVirtual().start(() -> {
            try { got.set(call.call()); } catch (Throwable e) { got.set(new Thrown(e)); }
            done.set(true);
        });
        join(t, millis);
        if (!done.get()) {
            List<ProcessHandle> mine = ProcessHandle.current().descendants()
                    .filter(h -> h.info().startInstant().map(s -> !s.isBefore(began.minusSeconds(1))).orElse(false)).toList();
            mine.forEach(ProcessHandle::destroyForcibly);
            fail("not done within " + millis + " ms; " + mine.size() + " process(es) it started ended");
        }
        if (got.get() instanceof Thrown th) {
            if (th.e() instanceof RuntimeException re) throw re;
            if (th.e() instanceof Error er) throw er;
            throw new IllegalStateException(th.e());
        }
        @SuppressWarnings("unchecked") T r = (T) got.get();
        return r;
    }

    private record Thrown(Throwable e) { }

    private static void join(Thread t, long millis) {
        try { t.join(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void end(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }
}
