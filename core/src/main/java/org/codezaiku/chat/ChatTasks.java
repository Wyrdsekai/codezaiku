package org.codezaiku.chat;

import org.codezaiku.exec.Descent;
import org.codezaiku.exec.Sandbox;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Background work and schedules for a chat session: local shell commands, remote detached jobs,
 * async subagents, ResearchZosho jobs, and one-shot/recurring timers.
 *
 * <p>Each job tracks its own log file, elapsed duration, cancellation handle, and optional live
 * status provider so {@code manage_task} and {@code /tasks} control every kind uniformly. When
 * a job completes or a timer fires, {@link #onWake} delivers a structured {@link WakeEvent} so
 * {@link ChatRepl} can reactively wake up under {@link WakeupPolicy} without shell {@code sleep}
 * polling.
 */
public final class ChatTasks {

    public enum Kind { SHELL, REMOTE, SUBAGENT, RZ_JOB, TIMER }

    public enum State { RUNNING, DONE, FAILED, CANCELLED }

    /** Structured event delivered to {@link #onWake} listeners when a job finishes or a timer ticks. */
    public record WakeEvent(
            int taskId,
            Kind kind,
            String label,
            State state,
            String prompt,
            String summary,
            boolean routineHeartbeat
    ) { }

    public static final class Job {
        public final int id;
        public final Kind kind;
        public final String label;
        public final Path outFile;
        public final Instant startedAt = Instant.now();
        final Thread runner;
        volatile Process process;
        volatile Runnable killer;
        volatile Supplier<String> statusSupplier;
        volatile String cancelOn = "";
        volatile Instant finishedAt;
        volatile State state = State.RUNNING;
        volatile int exit = -1;
        volatile String result = "";     // short completion summary for the digest
        volatile boolean announced = false; // the console push happened
        volatile boolean digested = false;  // the model has seen it in a restate

        Job(int id, Kind kind, String label, Path outFile, Thread runner) {
            this.id = id;
            this.kind = kind == null ? Kind.SHELL : kind;
            this.label = label;
            this.outFile = outFile;
            this.runner = runner;
        }

        public State state() { return state; }
        public int exitCode() { return exit; }

        public long elapsedSeconds() {
            Instant end = finishedAt != null ? finishedAt : Instant.now();
            return Math.max(0L, Duration.between(startedAt, end).getSeconds());
        }

        public String elapsedText() {
            long s = elapsedSeconds();
            if (s < 60) return s + "s";
            long m = s / 60;
            long rem = s % 60;
            if (m < 60) return m + "m" + (rem > 0 ? rem + "s" : "");
            return (m / 60) + "h" + (m % 60) + "m";
        }
    }

    /** Minimum allowed timer interval in seconds (lowerable only by package tests). */
    static volatile int minScheduleSeconds = 5;
    static volatile long probeIntervalMillis = 2000L;

    private final Map<Integer, Job> jobs = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Path workDir;
    private final Consumer<String> notify;
    private final Path project;
    private volatile Consumer<WakeEvent> wakeListener = ev -> { };
    private volatile ScheduledExecutorService scheduler;

    /** @param notify receives one console line per completion — ChatIo::notifyLine. */
    public ChatTasks(Path workDir, Consumer<String> notify) { this(workDir, notify, null); }

    /** {@code project}: the folder a background command starts in and is sandboxed to; null for the folder this program was started in. */
    public ChatTasks(Path workDir, Consumer<String> notify, Path project) {
        this.workDir = workDir;
        this.notify = notify == null ? s -> { } : notify;
        this.project = project;
    }

    /** Subscribe to reactive wake events emitted when jobs complete or timers fire. */
    public void onWake(Consumer<WakeEvent> listener) {
        this.wakeListener = listener == null ? ev -> { } : listener;
    }

    private synchronized ScheduledExecutorService scheduler() {
        if (scheduler == null || scheduler.isShutdown()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cz-schedule");
                t.setDaemon(true);
                return t;
            });
        }
        return scheduler;
    }

    /** Start a shell command in the background. Returns the job (id is what the model quotes). */
    public Job startShell(String command, String label) throws IOException {
        Files.createDirectories(workDir);
        int id = nextId.getAndIncrement();
        Path out = workDir.resolve("task-" + id + ".log");
        // The log is a new file of this program's own, in a folder no task may write: what stood at its name (an earlier session's log,
        // or a link a task left when this folder was open to tasks) is removed as itself first, never written through. The task may
        // write its own log and nothing else here, so /dev/stdout can be opened by name, and nothing can be put at a name of this folder.
        Files.deleteIfExists(out);
        Files.newByteChannel(out, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)).close();
        ProcessBuilder pb = Sandbox.in(project).write(out).shell(command)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(out.toFile()));
        Sandbox.firstCommand(project);                   // a closed network's first command: the Gradle fetch, once
        Process p = pb.start();
        Job[] ref = new Job[1];
        Thread t = new Thread(() -> {
            int rc;
            try {
                rc = p.waitFor();
            } catch (InterruptedException e) {
                p.destroyForcibly();
                rc = -1;
            }
            Job j = ref[0];
            if (j == null) return;
            if (j.state == State.CANCELLED) {
                j.finishedAt = Instant.now();
                return;
            }
            j.exit = rc;
            j.state = rc == 0 ? State.DONE : State.FAILED;
            j.finishedAt = Instant.now();
            j.result = "exit " + rc + tail(out, 200);
            j.announced = true;
            notify.accept("[task " + id + " " + j.state + "] " + label + " (exit " + rc
                    + ") — output " + out + "  · /tasks for details");
            emitWake(new WakeEvent(id, Kind.SHELL, label, j.state,
                    "Background shell task-" + id + " (" + label + ") finished with exit " + rc + ".",
                    j.result, false));
        }, "cz-task-" + id);
        t.setDaemon(true);
        Job j = new Job(id, Kind.SHELL, label, out, t);
        j.process = p;
        j.killer = () -> {
            p.destroy();
            try {
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        };
        ref[0] = j;
        jobs.put(id, j);
        t.start();
        return j;
    }

    /** Register an already-running piece of work (a delegated sub-loop). The caller completes it. */
    public Job startExternal(String label, Path outFile, Thread runner) {
        return startManaged(Kind.SUBAGENT, label, outFile, runner, null, null);
    }

    /** Register a managed background job (remote detached command, subagent, or async RZ research job). */
    public Job startManaged(
            Kind kind,
            String label,
            Path outFile,
            Thread runner,
            Runnable killer,
            Supplier<String> statusSupplier
    ) {
        int id = nextId.getAndIncrement();
        Job j = new Job(id, kind, label, outFile, runner);
        j.killer = killer;
        j.statusSupplier = statusSupplier;
        jobs.put(id, j);
        return j;
    }

    /** Completion callback for {@link #startExternal} and {@link #startManaged} jobs. */
    public void complete(Job j, boolean ok, String result) {
        if (j == null || j.state == State.CANCELLED) return;
        j.exit = ok ? 0 : 1;
        j.state = ok ? State.DONE : State.FAILED;
        j.finishedAt = Instant.now();
        j.result = result == null ? "" : result;
        j.announced = true;
        notify.accept("[task " + j.id + " " + j.state + "] " + j.label + " · /tasks for details");
        emitWake(new WakeEvent(j.id, j.kind, j.label, j.state,
                "Background " + j.kind.name().toLowerCase(Locale.ROOT) + " task-" + j.id + " (" + j.label + ") "
                        + (ok ? "finished" : "failed") + ".",
                j.result, false));
    }

    /**
     * Schedules a one-shot timer with optional early cancellation ({@code cancelOn}: {@code "never"},
     * {@code "any"}, or {@code "task-N"}) and optional $0 file-probe trigger ({@code probePath}).
     */
    public Job scheduleOneShot(int durationSeconds, String prompt, String cancelOn, Path probePath) {
        int minSec = Math.max(0, minScheduleSeconds);
        if (durationSeconds < minSec || durationSeconds > 86_400) {
            throw new IllegalArgumentException("duration_seconds must be between " + minSec + " and 86400.");
        }
        String cleanPrompt = prompt == null ? "" : prompt.strip();
        if (cleanPrompt.isEmpty()) throw new IllegalArgumentException("prompt is required.");
        String label = "timer(" + durationSeconds + "s): " + trimLabel(cleanPrompt);
        int id = nextId.getAndIncrement();
        Job j = new Job(id, Kind.TIMER, label, null, null);
        j.cancelOn = cancelOn == null ? "" : cancelOn.strip().toLowerCase(Locale.ROOT);

        long[] baseline = probeSignature(probePath);
        ScheduledFuture<?>[] probeFuture = new ScheduledFuture<?>[1];
        ScheduledFuture<?> mainFuture = scheduler().schedule(() -> {
            if (probeFuture[0] != null) probeFuture[0].cancel(false);
            if (j.state != State.RUNNING) return;
            j.state = State.DONE;
            j.exit = 0;
            j.finishedAt = Instant.now();
            j.result = "timer fired after " + durationSeconds + "s";
            j.announced = true;
            notify.accept("[timer task-" + id + " fired] " + trimLabel(cleanPrompt));
            emitWake(new WakeEvent(id, Kind.TIMER, label, State.DONE, cleanPrompt, j.result, true));
        }, Math.max(10L, durationSeconds * 1000L), TimeUnit.MILLISECONDS);

        if (probePath != null && project != null) {
            long periodMs = Math.max(50L, probeIntervalMillis);
            probeFuture[0] = scheduler().scheduleAtFixedRate(() -> {
                if (j.state != State.RUNNING) {
                    if (probeFuture[0] != null) probeFuture[0].cancel(false);
                    return;
                }
                long[] now = probeSignature(probePath);
                if (now[0] != baseline[0] || now[1] != baseline[1] || now[2] != baseline[2]) {
                    mainFuture.cancel(false);
                    if (probeFuture[0] != null) probeFuture[0].cancel(false);
                    j.state = State.DONE;
                    j.exit = 0;
                    j.finishedAt = Instant.now();
                    j.result = "probe path changed early: " + probePath;
                    j.announced = true;
                    notify.accept("[timer task-" + id + " probe tripped] " + probePath);
                    emitWake(new WakeEvent(id, Kind.TIMER, label, State.DONE,
                            cleanPrompt + "\n[Triggered early because " + probePath + " appeared or changed.]",
                            j.result, false));
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }

        j.killer = () -> {
            mainFuture.cancel(false);
            if (probeFuture[0] != null) probeFuture[0].cancel(false);
        };
        jobs.put(id, j);
        return j;
    }

    /** Schedules a bounded recurring check-in ({@code everySeconds}, {@code 1..60} ticks). */
    public Job scheduleRecurring(int everySeconds, int maxIterations, String prompt) {
        int minSec = Math.max(0, minScheduleSeconds);
        if (everySeconds < minSec || everySeconds > 86_400) {
            throw new IllegalArgumentException("every_seconds must be between " + minSec + " and 86400.");
        }
        String cleanPrompt = prompt == null ? "" : prompt.strip();
        if (cleanPrompt.isEmpty()) throw new IllegalArgumentException("prompt is required.");
        int cap = Math.max(1, Math.min(60, maxIterations));
        String label = "every " + everySeconds + "s (x" + cap + "): " + trimLabel(cleanPrompt);
        int id = nextId.getAndIncrement();
        Job j = new Job(id, Kind.TIMER, label, null, null);
        AtomicInteger ticks = new AtomicInteger(0);
        ScheduledFuture<?>[] handle = new ScheduledFuture<?>[1];
        long periodMs = Math.max(50L, everySeconds * 1000L);
        handle[0] = scheduler().scheduleAtFixedRate(() -> {
            if (j.state != State.RUNNING) {
                if (handle[0] != null) handle[0].cancel(false);
                return;
            }
            int n = ticks.incrementAndGet();
            boolean last = n >= cap;
            if (last) {
                j.state = State.DONE;
                j.exit = 0;
                j.finishedAt = Instant.now();
                if (handle[0] != null) handle[0].cancel(false);
            }
            j.result = "tick " + n + "/" + cap;
            j.announced = true;
            notify.accept("[schedule task-" + id + " tick " + n + "/" + cap + "] " + trimLabel(cleanPrompt));
            emitWake(new WakeEvent(id, Kind.TIMER, label, j.state,
                    cleanPrompt + " [tick " + n + "/" + cap + "]", j.result, true));
        }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        j.killer = () -> {
            if (handle[0] != null) handle[0].cancel(false);
        };
        jobs.put(id, j);
        return j;
    }

    private long[] probeSignature(Path probePath) {
        if (probePath == null || project == null) return new long[] {0, 0, 0};
        BasicFileAttributes attrs = Descent.lookIn(project, probePath);
        if (attrs == null) return new long[] {0, 0, 0};
        return new long[] {1, attrs.lastModifiedTime().toMillis(), attrs.size()};
    }

    private void emitWake(WakeEvent ev) {
        // Cancel any matching one-shot fallback timers when a non-timer completion arrives.
        if (ev.kind() != Kind.TIMER) {
            String idTok = "task-" + ev.taskId();
            String numTok = Integer.toString(ev.taskId());
            for (Job j : jobs.values()) {
                if (j.kind == Kind.TIMER && j.state == State.RUNNING && j.cancelOn != null && !j.cancelOn.isEmpty()) {
                    if ("any".equals(j.cancelOn) || idTok.equals(j.cancelOn) || numTok.equals(j.cancelOn)) {
                        cancelQuietly(j, "cancelled early by " + idTok);
                    }
                }
            }
        }
        try {
            wakeListener.accept(ev);
        } catch (RuntimeException ignored) { }
    }

    private void cancelQuietly(Job j, String reason) {
        j.state = State.CANCELLED;
        j.finishedAt = Instant.now();
        j.result = reason;
        Runnable k = j.killer;
        if (k != null) {
            try { k.run(); } catch (RuntimeException ignored) { }
        }
    }

    /** Send a line of text to stdin of a running interactive shell task. */
    public String sendInput(int id, String input) {
        Job j = jobs.get(id);
        if (j == null) return "ERROR: no task with id " + id + ".";
        if (j.state != State.RUNNING) return "ERROR: task-" + id + " is not running (state=" + j.state + ").";
        Process p = j.process;
        if (p == null || !p.isAlive()) return "ERROR: task-" + id + " does not accept stdin.";
        try {
            OutputStream os = p.getOutputStream();
            String payload = input.endsWith("\n") ? input : input + "\n";
            os.write(payload.getBytes(StandardCharsets.UTF_8));
            os.flush();
            return "Sent " + payload.length() + " bytes to task-" + id + " stdin.";
        } catch (IOException e) {
            return "ERROR: failed writing to task-" + id + " stdin: " + e.getMessage();
        }
    }

    /** Stop a running task or cancel an active schedule. */
    public String kill(int id) {
        Job j = jobs.get(id);
        if (j == null) return "ERROR: no task with id " + id + ".";
        if (j.state != State.RUNNING) return "task-" + id + " is already " + j.state + ".";
        j.state = State.CANCELLED;
        j.finishedAt = Instant.now();
        j.result = "cancelled by request";
        Runnable k = j.killer;
        if (k != null) {
            try { k.run(); } catch (RuntimeException ignored) { }
        }
        if (j.runner != null && j.runner.isAlive()) {
            j.runner.interrupt();
        }
        return "Cancelled task-" + id + " (" + j.label + ").";
    }

    /** Cancel all active timers without disturbing running background jobs. */
    public int cancelAllTimers() {
        int n = 0;
        for (Job j : jobs.values()) {
            if (j.kind == Kind.TIMER && j.state == State.RUNNING) {
                cancelQuietly(j, "cancelled");
                n++;
            }
        }
        return n;
    }

    /** Detailed status + tail output for {@code manage_task(action='status'|'tail')} and {@code /tasks}. */
    public String statusDetail(int id, int tailLines) {
        Job j = jobs.get(id);
        if (j == null) return "ERROR: no task with id " + id + ".";
        StringBuilder sb = new StringBuilder();
        sb.append("task-").append(j.id)
          .append(" [").append(j.kind.name().toLowerCase(Locale.ROOT)).append("] ")
          .append(j.state)
          .append(" · elapsed ").append(j.elapsedText())
          .append(" · ").append(j.label);
        if (j.state != State.RUNNING && j.kind != Kind.TIMER) {
            sb.append(" (exit ").append(j.exit).append(')');
        }
        if (j.result != null && !j.result.isBlank()) {
            sb.append("\nsummary: ").append(j.result.strip());
        }
        Supplier<String> sup = j.statusSupplier;
        if (sup != null) {
            try {
                String live = sup.get();
                if (live != null && !live.isBlank()) sb.append("\nlive:\n").append(live.strip());
            } catch (RuntimeException e) {
                sb.append("\nlive status error: ").append(e.getMessage());
            }
        }
        if (j.outFile != null) {
            sb.append("\nlog: ").append(j.outFile);
            String recent = readTailLines(j.outFile, tailLines);
            if (!recent.isEmpty()) {
                sb.append("\n--- last ").append(tailLines).append(" line(s) ---\n").append(recent);
            }
        }
        return sb.toString();
    }

    public List<Job> all() {
        return new ArrayList<>(jobs.values().stream()
                .sorted((a, b) -> Integer.compare(a.id, b.id)).toList());
    }

    public Job get(int id) {
        return jobs.get(id);
    }

    public boolean anyRunning() {
        return jobs.values().stream().anyMatch(j -> j.state == State.RUNNING);
    }

    /**
     * Completed-but-not-yet-seen jobs, rendered for the next turn's restate — then marked seen.
     * Empty string when there is nothing new, so the caller can plain-concatenate.
     */
    public String digestInto() {
        StringBuilder b = new StringBuilder();
        for (Job j : all()) {
            if (j.state != State.RUNNING && !j.digested) {
                j.digested = true;
                b.append("background task ").append(j.id).append(" (").append(j.label)
                 .append(") finished: ").append(j.state).append(", ").append(j.result.strip());
                if (j.outFile != null) b.append(" — full output in ").append(j.outFile);
                b.append('\n');
            }
        }
        return b.isEmpty() ? "" : "Since the last turn:\n" + b;
    }

    /** Stop everything still running (REPL exit). Artifacts stay on disk. */
    public void shutdown() {
        ScheduledExecutorService s = scheduler;
        if (s != null) s.shutdownNow();
        for (Job j : jobs.values()) {
            if (j.state == State.RUNNING) {
                cancelQuietly(j, "session ended");
                if (j.runner != null && j.runner.isAlive()) {
                    j.runner.interrupt();
                }
            }
        }
    }

    /** How much of a log's end {@link #tail} reads: a task may write any amount into its log, and only its last characters are shown. */
    static final int TAIL_BYTES = 16 * 1024;

    static String readEnd(Path f, int maxBytes) {
        try (SeekableByteChannel c = Files.newByteChannel(f, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = c.size();
            int n = (int) Math.min(size, maxBytes);
            if (n <= 0) return "";
            c.position(size - n);
            ByteBuffer b = ByteBuffer.allocate(n);
            while (b.hasRemaining() && c.read(b) > 0) { /* the end of the log */ }
            return new String(b.array(), 0, b.position(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static String tail(Path f, int chars) {
        String s = readEnd(f, TAIL_BYTES).strip();
        return s.isEmpty() ? "" : "; tail: " + s.substring(Math.max(0, s.length() - chars))
                .replaceAll("\\s+", " ");
    }

    static String readTailLines(Path f, int maxLines) {
        String s = readEnd(f, TAIL_BYTES);
        if (s.isEmpty()) return "";
        String[] lines = s.split("\r?\n");
        int start = Math.max(0, lines.length - Math.max(1, maxLines));
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            if (i > start) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString().stripTrailing();
    }

    private static String trimLabel(String s) {
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= 60 ? one : one.substring(0, 57) + "...";
    }

    static String stamp() {
        return Instant.now().toString();
    }
}
