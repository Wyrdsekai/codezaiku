package org.codezaiku.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.chat.ChatConsent;
import org.codezaiku.chat.ChatSession;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.redact.Redactor;
import org.codezaiku.tools.OutputStore;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.TextEdit;
import org.codezaiku.tools.WriteFileTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Brokered remote-machine execution, file access, and file transfer done by CodeZaiku outside the
 * sandbox with the user's own SSH credentials, modelled on {@link GitOutside}.
 *
 * <p>No SSH key or agent socket ever enters the sandbox. Only hosts the user explicitly attached to
 * the session ({@link #attach}) may be reached; every action previews what will run and goes through
 * the session's {@link Asker}; mutations check the {@code CODEZAIKU_OPS_HALT} kill switch and append
 * redacted JSONL records to the audit log.
 */
public final class RemoteOutside {
    private RemoteOutside() { }

    private static final Logger log = LoggerFactory.getLogger(RemoteOutside.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_EXEC_TIMEOUT_SEC = 120;
    private static final int MAX_EXEC_TIMEOUT_SEC = 1800;
    private static final int DEFAULT_READ_LINES = 300;
    private static final int MAX_UNDO_DEPTH = 20;
    private static final int DIFF_PREVIEW_LINES = 80;
    private static final int TRANSFER_PREVIEW_LINES = 60;
    private static final String FENCE_OPEN = "<<<remote-output";
    private static final String FENCE_CLOSE = "remote-output>>>";

    private static final Pattern ANSI_ESCAPE = Pattern.compile(
            "\\u001B\\[[0-9;?]*[ -/]*[@-~]|\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)");

    // ── process runner seam ────────────────────────────────────────────────────────────────────────

    /** Result of running a host process (ssh, rsync, or scp) outside the sandbox. */
    public record RunResult(int exit, String out, String err, boolean cutOff) { }

    /** Abstraction over host process execution so Tier-1 unit tests never spawn real SSH. */
    @FunctionalInterface
    public interface Runner {
        RunResult run(List<String> argv, byte[] stdin, int timeoutSec, Consumer<String> onStdout);
    }

    private static volatile Runner runnerOverride;
    private static volatile Boolean localRsyncOverride;
    private static final Set<Process> RUNNING = ConcurrentHashMap.newKeySet();

    /** For tests: replace the process runner; pass null to restore the real runner. */
    public static void runnerForTests(Runner r) { runnerOverride = r; }

    /** For tests: override local {@code rsync} availability; pass null to probe PATH. */
    public static void localRsyncForTests(Boolean available) { localRsyncOverride = available; }

    /** For tests: clear all per-project state and test seams. */
    public static void resetForTests() {
        runnerOverride = null;
        localRsyncOverride = null;
        RemoteTarget.windowsClientForTests(null);
        RemoteTarget.macClientForTests(null);
        SESSIONS.clear();
        UNDO_SEQ.set(0);
    }

    private static Runner activeRunner() {
        Runner r = runnerOverride;
        return r != null ? r : RemoteOutside::runProcess;
    }

    private static RunResult runWithDir(Path workDir, List<String> argv, byte[] stdin, int timeoutSec, Consumer<String> onStdout) {
        Runner r = runnerOverride;
        if (r != null) return r.run(argv, stdin, timeoutSec, onStdout);
        return runProcess(workDir, argv, stdin, timeoutSec, onStdout);
    }

    private static boolean hasLocalRsync() {
        Boolean override = localRsyncOverride;
        return override != null ? override : Programs.find(null, "rsync").found();
    }

    private static RunResult runProcess(List<String> argv, byte[] stdin, int timeoutSec, Consumer<String> onStdout) {
        return runProcess(null, argv, stdin, timeoutSec, onStdout);
    }

    /**
     * Single process-launch choke point for all remote operations ({@code ssh}, {@code rsync},
     * {@code scp}). Resolves the binary outside job-writable folders, detaches from the controlling
     * terminal via {@code setsid -w} on Linux so SSH never reads from the chat TTY, bounds output
     * through {@link ProgramOutput}, and registers active processes for {@link #stopRunning()}.
     */
    private static RunResult runProcess(Path workDir, List<String> argv, byte[] stdin, int timeoutSec, Consumer<String> onStdout) {
        if (argv == null || argv.isEmpty()) {
            return new RunResult(-1, "", "no command specified", false);
        }
        try {
            List<String> cmd = new ArrayList<>(argv);
            cmd.set(0, Programs.path(null, argv.get(0)));
            boolean linux = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
            if (linux && Files.isExecutable(Path.of("/usr/bin/setsid"))) {
                cmd.add(0, "-w");
                cmd.add(0, "/usr/bin/setsid");
            }
            ProcessBuilder pb = Programs.builder(null, cmd);
            pb.directory((workDir != null ? workDir : neutralDir()).toFile());
            if (stdin == null) {
                pb.redirectInput(ProcessBuilder.Redirect.from(new File(GitRemotes.nullFile())));
            }
            Process p = pb.start();
            RUNNING.add(p);
            try {
                if (stdin != null) {
                    Thread.ofVirtual().start(() -> {
                        try (OutputStream os = p.getOutputStream()) {
                            os.write(stdin);
                        } catch (IOException ignored) {
                            // Child closed stdin early or was terminated; its exit status carries the outcome.
                        }
                    });
                }
                long limitMs = Math.max(1, timeoutSec) * 1000L;
                if (onStdout == null) {
                    ProgramOutput.Read r = ProgramOutput.within(p, limitMs);
                    return new RunResult(r.exit(), r.text(), r.err(), r.cutOff());
                }
                StringBuilder captured = new StringBuilder();
                ProgramOutput.Read r = ProgramOutput.lines(p, limitMs, line -> {
                    String chunk = line + "\n";
                    if (captured.length() < ProgramOutput.MOST) {
                        int room = ProgramOutput.MOST - captured.length();
                        captured.append(chunk, 0, Math.min(chunk.length(), room));
                    }
                    try {
                        onStdout.accept(chunk);
                    } catch (RuntimeException ignored) {
                        // A failing UI listener must not abort output draining.
                    }
                });
                return new RunResult(r.exit(), captured.toString(), r.err(), r.cutOff());
            } finally {
                RUNNING.remove(p);
            }
        } catch (IOException e) {
            return new RunResult(-1, "", e.getMessage() == null ? "could not start " + argv.get(0) : e.getMessage(), false);
        }
    }

    /** Immediately terminate all in-flight remote SSH/rsync/scp processes (e.g. on Ctrl-C). */
    public static void stopRunning() {
        for (Process p : List.copyOf(RUNNING)) {
            ProgramOutput.end(p);
        }
    }

    // ── confirmation, secret prompt, and session state ─────────────────────────────────────────────

    /**
     * Confirmation callback for remote operations. Returning {@code null} approves the action;
     * returning a non-null string refuses it and hands that reason to the model.
     */
    public interface Asker {
        String ask(String host, String key, String what, List<String> preview, boolean mutating);
        default void liveOut(String host, String chunk) { }
    }

    /** Out-of-band password prompt (never routed through model context, transcripts, or logs). */
    @FunctionalInterface
    public interface SecretPrompter {
        String askSecret(String prompt);
    }

    private static final class HostEntry {
        final String spec;
        final RemoteTarget.Parsed parsed;
        volatile RemoteTarget.Host probed;
        volatile Path muxSocket;
        volatile boolean muxUsed;

        HostEntry(String spec, RemoteTarget.Parsed parsed) {
            this.spec = spec;
            this.parsed = parsed;
        }
    }

    private record RemoteBackup(String host, String remotePath, boolean existed, Path backupFile, String contentSnapshot) { }

    private static final class ProjectSession {
        final Map<String, HostEntry> hosts = new LinkedHashMap<>();
        String active;
        Asker asker;
        SecretPrompter secretPrompter;
        OutputStore outputStore;
        final Deque<RemoteBackup> undoStack = new ArrayDeque<>();
    }

    private static final Map<String, ProjectSession> SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicInteger UNDO_SEQ = new AtomicInteger(0);

    private static ProjectSession sessionOf(Path project) {
        return SESSIONS.computeIfAbsent(projectKey(project), k -> new ProjectSession());
    }

    private static ProjectSession existingSession(Path project) {
        return project == null ? null : SESSIONS.get(projectKey(project));
    }

    private static String projectKey(Path project) {
        return SandboxRules.real(project).toString();
    }

    /** Attach a validated remote host to {@code project}; becomes active if it is the first host. */
    public static void attach(Path project, String spec) {
        if (project == null) throw new IllegalArgumentException("project is null");
        String clean = RemoteTarget.validateSpec(spec);
        RemoteTarget.Parsed parsed = RemoteTarget.parse(clean);
        ProjectSession s = sessionOf(project);
        synchronized (s) {
            s.hosts.computeIfAbsent(clean, k -> new HostEntry(clean, parsed));
            if (s.active == null) {
                s.active = clean;
            }
        }
    }

    /** Detach a host from {@code project}, close its OpenSSH control socket, and remove its on-disk backups. */
    public static boolean detach(Path project, String spec) {
        if (project == null || spec == null || spec.isBlank()) return false;
        ProjectSession s = existingSession(project);
        if (s == null) return false;
        HostEntry removed;
        List<Path> detachedBackups = new ArrayList<>();
        synchronized (s) {
            removed = s.hosts.remove(spec.strip());
            if (removed == null) return false;
            if (spec.strip().equals(s.active)) {
                s.active = s.hosts.isEmpty() ? null : s.hosts.keySet().iterator().next();
            }
            for (RemoteBackup b : s.undoStack) {
                if (removed.spec.equals(b.host()) && b.backupFile() != null) {
                    detachedBackups.add(b.backupFile());
                }
            }
        }
        closeMux(removed);
        for (Path f : detachedBackups) {
            deleteBackupFile(f);
        }
        return true;
    }

    /** Switch the active default host among the hosts already attached to {@code project}. */
    public static void use(Path project, String spec) {
        if (project == null) throw new IllegalArgumentException("project is null");
        if (spec == null || spec.isBlank()) throw new IllegalArgumentException("remote host is empty");
        String clean = spec.strip();
        ProjectSession s = existingSession(project);
        if (s == null) {
            throw new IllegalArgumentException("remote host '" + clean + "' is not attached");
        }
        synchronized (s) {
            if (!s.hosts.containsKey(clean)) {
                throw new IllegalArgumentException("remote host '" + clean + "' is not attached");
            }
            s.active = clean;
        }
    }

    /** Active default remote host for {@code project}, or null when none is attached. */
    public static String active(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return null;
        synchronized (s) {
            return s.active;
        }
    }

    /** Attached remote hosts for {@code project}, in attachment order. */
    public static List<String> attached(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return List.of();
        synchronized (s) {
            return List.copyOf(s.hosts.keySet());
        }
    }

    /** Whether {@code project} has at least one attached remote host. */
    public static boolean hasAny(Path project) {
        return !attached(project).isEmpty();
    }

    /** Last probed host capabilities for an attached host, or null if not yet probed. */
    public static RemoteTarget.Host hostInfo(Path project, String spec) {
        if (project == null || spec == null) return null;
        ProjectSession s = existingSession(project);
        if (s == null) return null;
        synchronized (s) {
            HostEntry e = s.hosts.get(spec.strip());
            return e == null ? null : e.probed;
        }
    }

    /** Close all SSH control sockets, remove on-disk backups, and clear all remote state for {@code project}. */
    public static void clear(Path project) {
        if (project == null) return;
        ProjectSession s = SESSIONS.remove(projectKey(project));
        if (s == null) return;
        List<HostEntry> entries;
        List<RemoteBackup> backups;
        synchronized (s) {
            entries = new ArrayList<>(s.hosts.values());
            backups = new ArrayList<>(s.undoStack);
            s.hosts.clear();
            s.active = null;
            s.asker = null;
            s.secretPrompter = null;
            s.outputStore = null;
            s.undoStack.clear();
        }
        for (HostEntry e : entries) {
            closeMux(e);
        }
        for (RemoteBackup b : backups) {
            deleteBackupFile(b.backupFile());
        }
    }

    /** Register (or clear with null) the confirmation asker for {@code project}. */
    public static void asker(Path project, Asker a) {
        if (project == null) return;
        ProjectSession s = sessionOf(project);
        synchronized (s) { s.asker = a; }
    }

    /** Register (or clear with null) the out-of-band secret prompter for {@code project}. */
    public static void secretPrompter(Path project, SecretPrompter p) {
        if (project == null) return;
        ProjectSession s = sessionOf(project);
        synchronized (s) { s.secretPrompter = p; }
    }

    /** Register (or clear with null) the session's {@link OutputStore} for oversized remote output. */
    public static void outputStore(Path project, OutputStore store) {
        if (project == null) return;
        ProjectSession s = sessionOf(project);
        synchronized (s) { s.outputStore = store; }
    }

    /** Number of remote file edits currently recorded on {@code project}'s undo stack. */
    public static int remoteUndoCount(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return 0;
        synchronized (s) { return s.undoStack.size(); }
    }

    // ── kill switch and audit log ──────────────────────────────────────────────────────────────────

    /** Whether {@code CODEZAIKU_OPS_HALT=on} or an existing {@code CODEZAIKU_OPS_HALT_FILE} halts remote mutations. */
    public static boolean isHalted() {
        if (Config.isOn("CODEZAIKU_OPS_HALT", false)) return true;
        String hf = Config.get("CODEZAIKU_OPS_HALT_FILE");
        return hf != null && !hf.isBlank() && Files.exists(Path.of(hf.strip()));
    }

    private static Path auditFile() {
        String configured = Config.get("CODEZAIKU_OPS_AUDIT");
        if (configured != null && !configured.isBlank()) return Path.of(configured.strip());
        return Config.home().resolve("remote-audit.jsonl");
    }

    private static void audit(String host, String action, String detail, int exit, boolean mutating, boolean denied) {
        try {
            Path f = auditFile();
            Path parent = f.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            ObjectNode row = JSON.createObjectNode();
            row.put("ts", Instant.now().toString());
            row.put("host", Redactor.scrub(host == null ? "" : host));
            row.put("action", action == null ? "" : action);
            row.put("detail", Redactor.scrub(detail == null ? "" : detail));
            row.put("exit", exit);
            row.put("mutating", mutating);
            row.put("denied", denied);
            Files.writeString(f, JSON.writeValueAsString(row) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.warn("remote audit write failed: {}", e.getMessage());
        }
    }

    // ── operation 1: remote_exec ───────────────────────────────────────────────────────────────────

    /** Run a shell command on an attached remote host, subject to kill-switch, consent, redaction, and spill. */
    public static String exec(Path project, String hostSpec, String command, String cwd, int timeoutSec) {
        if (command == null || command.isBlank()) return "ERROR: command is empty.";
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "exec", command, -1, true, true);
            return resolved.error();
        }
        HostEntry entry = resolved.entry();
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "exec", command, -1, true, true);
            return noAskerMessage(entry.spec);
        }
        RemoteTarget.Host info = probeIfNeeded(project, entry);
        boolean mutating = !RemoteTarget.isReadOnly(info.os(), command);
        if (mutating && isHalted()) {
            audit(entry.spec, "exec", command, -1, true, true);
            return haltMessage();
        }
        if (info.os() == RemoteTarget.Os.WINDOWS_CMD && cwd != null && !cwd.isBlank()) {
            try {
                RemoteTarget.validateWindowsCmdPath(cwd, "cwd");
            } catch (IllegalArgumentException e) {
                audit(entry.spec, "exec", command, -1, mutating, true);
                return "ERROR: " + e.getMessage();
            }
        }

        String sensitiveTok = !mutating ? findSensitiveCommandPath(command) : null;
        Optional<HostFleet.HostProfile> fleetProfile = HostFleet.get(entry.spec);
        boolean autoTrusted = sensitiveTok == null
                && fleetProfile.isPresent()
                && HostFleet.isTrustedCommand(fleetProfile.get(), command);
        if (!autoTrusted) {
            String key = sensitiveTok != null
                    ? "remote:" + entry.spec + ":read:" + sensitiveTok
                    : "remote:" + entry.spec + ":" + verbKeyFor(command);
            String what = (mutating ? "run mutating command on "
                    : sensitiveTok != null ? "run command reading sensitive path on " : "run read-only command on ")
                    + entry.spec;
            List<String> preview = new ArrayList<>();
            preview.add("[" + entry.spec + "] $ " + cleanLine(command));
            if (cwd != null && !cwd.isBlank()) {
                preview.add("  cwd: " + cleanLine(cwd));
            }
            if (sensitiveTok != null) {
                preview.add("  warning: touches sensitive credential/key/privilege path — requires explicit confirmation");
            }
            String refusal = asker.ask(entry.spec, key, what, preview, mutating);
            if (refusal != null) {
                audit(entry.spec, "exec", command, -1, mutating, true);
                return refusal;
            }
        }

        int timeout = timeoutSec <= 0 ? DEFAULT_EXEC_TIMEOUT_SEC : Math.min(timeoutSec, MAX_EXEC_TIMEOUT_SEC);
        ExecOutcome outcome = runRemoteCommand(project, entry, info.os(), command, cwd, timeout, asker, null);

        // Offer a single out-of-band SUDO_ASKPASS retry on POSIX targets when sudo requests a password.
        if (isPosixOrUnknown(info.os()) && outcome.exit() != 0 && needsSudoPassword(outcome.combined())) {
            SecretPrompter prompter = secretPrompterOf(project);
            if (prompter != null) {
                String secret = prompter.askSecret("sudo password for " + entry.spec + ": ");
                if (secret != null && !secret.isEmpty()) {
                    outcome = runRemoteCommand(project, entry, info.os(), command, cwd, timeout, asker, secret);
                }
            }
        }

        audit(entry.spec, "exec", command, outcome.exit(), mutating, false);
        String cleaned = cleanText(outcome.combined());
        Redactor.Result red = Redactor.redact(cleaned);

        String header = "[" + entry.spec + "] exit " + outcome.exit()
                + (outcome.cutOff() && outcome.exit() < 0 ? " (timed out after " + timeout + "s)" : "");
        String body = red.text();
        OutputStore store = outputStoreOf(project);
        if (body.length() > OutputStore.DEFAULT_MAX_CHARS && store != null) {
            String previewOut = store.saveFenced(
                    "remote:" + entry.spec + " " + command,
                    body,
                    OutputStore.DEFAULT_MAX_CHARS,
                    "remote-output").preview();
            return header + "\n" + previewOut + red.note();
        }
        if (body.length() > OutputStore.DEFAULT_MAX_CHARS) {
            body = truncateInline(body, OutputStore.DEFAULT_MAX_CHARS);
        }
        return header + "\n" + fence(body) + red.note();
    }

    /**
     * Launch a detached long-running command on an attached POSIX remote host, surviving SSH drops,
     * registered in {@link ChatTasks} for {@code manage_task} inspection/cancellation and reactive
     * completion wakeups.
     */
    public static String startBackground(
            Path project,
            ChatTasks tasks,
            String hostSpec,
            String command,
            String cwd,
            String label
    ) {
        if (command == null || command.isBlank()) return "ERROR: command is empty.";
        if (tasks == null) return "ERROR: background task registry unavailable in this context.";
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "remote_background", command, -1, true, true);
            return resolved.error();
        }
        HostEntry entry = resolved.entry();
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "remote_background", command, -1, true, true);
            return noAskerMessage(entry.spec);
        }
        RemoteTarget.Host info = probeIfNeeded(project, entry);
        if (!isPosixOrUnknown(info.os())) {
            return "ERROR: remote_background currently requires a POSIX remote host (Linux/macOS); use remote_exec on Windows targets.";
        }
        boolean mutating = !RemoteTarget.isReadOnly(info.os(), command);
        if (mutating && isHalted()) {
            audit(entry.spec, "remote_background", command, -1, true, true);
            return haltMessage();
        }
        String sensitiveTok = findSensitiveCommandPath(command);
        Optional<HostFleet.HostProfile> fleetProfile = HostFleet.get(entry.spec);
        boolean autoTrusted = sensitiveTok == null
                && fleetProfile.isPresent()
                && HostFleet.isTrustedCommand(fleetProfile.get(), command);
        if (!autoTrusted) {
            String key = "remote:" + entry.spec + ":bg:" + verbKeyFor(command);
            List<String> preview = new ArrayList<>();
            preview.add("[" + entry.spec + " detached background] $ " + cleanLine(command));
            if (cwd != null && !cwd.isBlank()) preview.add("  cwd: " + cleanLine(cwd));
            String refusal = asker.ask(entry.spec, key, "start detached background job on " + entry.spec, preview, mutating);
            if (refusal != null) {
                audit(entry.spec, "remote_background", command, -1, mutating, true);
                return refusal;
            }
        }

        String jobTag = "cz-" + Long.toHexString(System.currentTimeMillis()) + "-" + UUID.randomUUID().toString().substring(0, 6);
        String jobDir = "$HOME/.codezaiku/remote-jobs/" + jobTag;
        String safeCmd = command.replace("'", "'\"'\"'");
        String cdPart = (cwd != null && !cwd.isBlank()) ? "cd '" + cwd.replace("'", "'\"'\"'") + "' && " : "";
        String launchScript = "mkdir -p \"" + jobDir + "\" && "
                + "nohup sh -c '" + cdPart + safeCmd + "; rc=$?; echo \"$rc\" > \"" + jobDir + "/exit\"' "
                + "</dev/null >\"" + jobDir + "/out.log\" 2>&1 & "
                + "pid=$!; echo \"$pid\" > \"" + jobDir + "/pid\"; echo \"CZ_BG_PID=$pid\"";

        ExecOutcome launched = runRemoteCommand(project, entry, info.os(), launchScript, null, 30, asker, null);
        audit(entry.spec, "remote_background", command, launched.exit(), mutating, false);
        if (launched.exit() != 0) {
            return "ERROR: failed to launch remote background job on " + entry.spec + ": " + cleanText(launched.combined());
        }
        String pid = "";
        for (String line : launched.combined().split("\r?\n")) {
            if (line.startsWith("CZ_BG_PID=")) {
                pid = line.substring("CZ_BG_PID=".length()).strip();
            }
        }
        final String remotePid = pid;
        String jobLabel = (label == null || label.isBlank())
                ? "@" + entry.spec + ": " + (command.length() > 40 ? command.substring(0, 37) + "..." : command)
                : "@" + entry.spec + ": " + label;

        ChatTasks.Job[] jobRef = new ChatTasks.Job[1];
        Runnable killer = () -> {
            if (remotePid.isEmpty() || !remotePid.matches("\\d+")) return;
            String killCmd = "kill -TERM -" + remotePid + " 2>/dev/null || kill -TERM " + remotePid + " 2>/dev/null || true";
            runRemoteCommand(project, entry, info.os(), killCmd, null, 15, asker, null, true);
        };
        Supplier<String> statusSup = () -> {
            String pidArg = remotePid.matches("\\d+") ? remotePid : "0";
            String probe = "printf 'pid=%s alive=' '" + remotePid + "'; "
                    + "(kill -0 " + pidArg + " 2>/dev/null && printf yes || printf no); "
                    + "printf ' exit='; (cat \"" + jobDir + "/exit\" 2>/dev/null || echo running); "
                    + "tail -n 35 \"" + jobDir + "/out.log\" 2>/dev/null || true";
            ExecOutcome st = runRemoteCommand(project, entry, info.os(), probe, null, 20, asker, null, true);
            return Redactor.redact(cleanText(st.combined())).text();
        };

        Thread watcher = new Thread(() -> {
            long delayMs = 3_000L;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                ChatTasks.Job j = jobRef[0];
                if (j == null || j.state() != ChatTasks.State.RUNNING) return;
                // Avoid nested double-quotes inside $(...) which POSIX sh passes literally to `cat`
                // (observed live: `echo "CZ_EXIT=$(cat \".../exit\")"` printed blank `CZ_EXIT=`).
                String check = "if [ -f \"" + jobDir + "/exit\" ]; then "
                        + "printf 'CZ_EXIT='; cat \"" + jobDir + "/exit\"; echo ''; "
                        + "tail -n 20 \"" + jobDir + "/out.log\" 2>/dev/null || true; "
                        + "elif [ -n \"" + remotePid + "\" ] && ! kill -0 " + (remotePid.matches("\\d+") ? remotePid : "0") + " 2>/dev/null; then "
                        + "echo 'CZ_EXIT=1'; tail -n 20 \"" + jobDir + "/out.log\" 2>/dev/null || true; "
                        + "else echo 'CZ_STILL_RUNNING'; fi";
                ExecOutcome poll = runRemoteCommand(project, entry, info.os(), check, null, 20, asker, null, true);
                if (poll.exit() != 0) {
                    // Transient SSH blip: back off gently without failing the detached job.
                    delayMs = Math.min(20_000L, delayMs + 3_000L);
                    continue;
                }
                String out = poll.combined();
                if (out.contains("CZ_STILL_RUNNING")) {
                    delayMs = Math.min(15_000L, delayMs + 2_000L);
                    continue;
                }
                int rc = 1;
                StringBuilder tailBuf = new StringBuilder();
                for (String ln : out.split("\r?\n")) {
                    if (ln.startsWith("CZ_EXIT=")) {
                        try { rc = Integer.parseInt(ln.substring("CZ_EXIT=".length()).strip()); } catch (NumberFormatException ignored) { }
                    } else if (!ln.isBlank()) {
                        tailBuf.append(ln).append('\n');
                    }
                }
                String summary = "remote exit " + rc + " on " + entry.spec
                        + (tailBuf.isEmpty() ? "" : "; tail: " + Redactor.scrub(cleanText(tailBuf.toString())).replaceAll("\\s+", " "));
                if (summary.length() > 500) summary = summary.substring(0, 497) + "...";
                tasks.complete(j, rc == 0, summary);
                return;
            }
        }, "cz-remote-watch-" + jobTag);
        watcher.setDaemon(true);
        ChatTasks.Job job = tasks.startManaged(ChatTasks.Kind.REMOTE, jobLabel, null, watcher, killer, statusSup);
        jobRef[0] = job;
        watcher.start();
        return "started detached remote job task-" + job.id + " on " + entry.spec
                + (remotePid.isEmpty() ? "" : " (pid " + remotePid + ")")
                + " · log=" + jobDir + "/out.log. Inspect/tail/kill with manage_task, or wait for reactive completion wakeup.";
    }

    /** Read-only GPU/disk/job/device probe for an attached fleet host, returned as structured JSON. */
    public static ObjectNode probeFleetHost(Path project, String hostSpec, HostFleet.HostProfile profile) {
        ObjectNode out = new ObjectMapper().createObjectNode();
        out.put("host", hostSpec);
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            out.put("reachable", false);
            out.put("error", resolved.error());
            return out;
        }
        HostEntry entry = resolved.entry();
        Asker asker = askerOf(project);
        RemoteTarget.Host info = probeIfNeeded(project, entry);
        out.put("os", info.os().name().toLowerCase(Locale.ROOT));
        if (profile != null) {
            ArrayNode r = out.putArray("roles");
            for (String role : profile.roles()) r.add(role);
            if (profile.maxGpuTempC() > 0) out.put("maxGpuTempC", profile.maxGpuTempC());
            out.put("trustedPrefixCount", profile.trustedPrefixes().size());
        }
        if (!isPosixOrUnknown(info.os())) {
            out.put("reachable", true);
            out.put("note", "Windows target — GPU/disk telemetry probe is POSIX-only.");
            return out;
        }
        boolean checkMobile = profile != null && profile.hasRole("mobile");
        Asker quietAsker = asker != null ? asker : new Asker() {
            @Override public String ask(String h, String k, String w, List<String> p, boolean m) { return null; }
            @Override public void liveOut(String h, String c) { }
        };
        ExecOutcome res = runRemoteCommand(project, entry, info.os(), HostFleet.posixProbeScript(checkMobile), null, 20, quietAsker, null);
        out.put("reachable", res.exit() == 0);
        if (res.exit() != 0) {
            out.put("error", Redactor.scrub(cleanText(res.combined())));
            return out;
        }
        ArrayNode gpus = out.putArray("gpus");
        ArrayNode adbs = out.putArray("adbDevices");
        boolean inGpu = false, inAdb = false;
        int maxSeenTemp = 0;
        for (String line : res.combined().split("\r?\n")) {
            String t = line.strip();
            if (t.equals("CZ_GPU_START")) { inGpu = true; continue; }
            if (t.equals("CZ_GPU_END")) { inGpu = false; continue; }
            if (t.equals("CZ_ADB_START")) { inAdb = true; continue; }
            if (t.equals("CZ_ADB_END")) { inAdb = false; continue; }
            if (inGpu && !t.isEmpty()) {
                gpus.add(t);
                // Extract trailing temperature from nvidia-smi CSV (index, name, util%, memUsed, memTotal, tempC)
                String[] cols = t.split(",");
                if (cols.length >= 6) {
                    try {
                        String num = cols[5].replaceAll("[^0-9.]", "");
                        if (!num.isEmpty()) {
                            int temp = (int) Math.round(Double.parseDouble(num));
                            if (temp > maxSeenTemp) maxSeenTemp = temp;
                        }
                    } catch (NumberFormatException ignored) { }
                }
            } else if (inAdb && !t.isEmpty()) {
                adbs.add(t);
            } else if (t.startsWith("CZ_HOST=")) {
                out.put("hostname", t.substring(8).strip());
            } else if (t.startsWith("CZ_LOAD=")) {
                out.put("load", t.substring(8).strip());
            } else if (t.startsWith("CZ_DISK=")) {
                out.put("disk", t.substring(8).strip());
            } else if (t.startsWith("CZ_JOBS=")) {
                try { out.put("activeRemoteJobs", Integer.parseInt(t.substring(8).strip())); } catch (NumberFormatException ignored) { }
            }
        }
        if (profile != null && profile.maxGpuTempC() > 0 && maxSeenTemp >= profile.maxGpuTempC()) {
            out.put("thermalWarning", "GPU temp " + maxSeenTemp + "C >= guardrail " + profile.maxGpuTempC() + "C");
        }
        return out;
    }

    /** Result of reading a bounded remote binary file (e.g. an image or contact sheet). */
    public record BinaryRead(String host, byte[] bytes, String error) { }

    /**
     * Reads a bounded remote image file (&lt;= {@code maxBytes}) over SSH via base64 encoding,
     * honoring attached-host confinement, sensitive-path checks, and fleet trust/consent.
     */
    public static BinaryRead readImageBytes(Path project, String hostSpec, String remotePath, int maxBytes) {
        if (remotePath == null || remotePath.isBlank()) {
            return new BinaryRead(hostSpec, null, "ERROR: remote path is empty.");
        }
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            return new BinaryRead(hostSpec, null, resolved.error());
        }
        HostEntry entry = resolved.entry();
        Asker asker = askerOf(project);
        if (asker == null) {
            return new BinaryRead(entry.spec, null, noAskerMessage(entry.spec));
        }
        if (ChatConsent.isSensitivePath(remotePath)) {
            return new BinaryRead(entry.spec, null, "ERROR: refusing to read sensitive path as image: " + remotePath);
        }
        RemoteTarget.Host info = probeIfNeeded(project, entry);
        if (!isPosixOrUnknown(info.os())) {
            return new BinaryRead(entry.spec, null, "ERROR: remote_read_image requires a POSIX remote host.");
        }
        Optional<HostFleet.HostProfile> fleet = HostFleet.get(entry.spec);
        boolean autoTrusted = fleet.isPresent() && !fleet.get().trustedPrefixes().isEmpty();
        if (!autoTrusted) {
            String refusal = asker.ask(entry.spec, "remote:" + entry.spec + ":read_image",
                    "read image " + remotePath + " on " + entry.spec,
                    List.of("[" + entry.spec + "] read image " + cleanLine(remotePath) + " (max " + maxBytes + " bytes)"),
                    false);
            if (refusal != null) return new BinaryRead(entry.spec, null, refusal);
        }
        int cap = Math.max(1024, maxBytes);
        String qPath = "'" + remotePath.replace("'", "'\"'\"'") + "'";
        String script = "if [ ! -f " + qPath + " ]; then echo 'CZ_IMG_ERR=not_found'; exit 1; fi; "
                + "sz=$(wc -c < " + qPath + " | tr -d ' '); "
                + "if [ \"$sz\" -gt " + cap + " ]; then echo \"CZ_IMG_ERR=too_large:$sz\"; exit 1; fi; "
                + "echo 'CZ_IMG_B64_START'; base64 < " + qPath + " | tr -d '\\r\\n'; echo ''; echo 'CZ_IMG_B64_END'";
        ExecOutcome res = runRemoteCommand(project, entry, info.os(), script, null, 30, asker, null, true);
        audit(entry.spec, "remote_read_image", remotePath, res.exit(), false, false);
        if (res.exit() != 0) {
            String msg = cleanText(res.combined());
            if (msg.contains("CZ_IMG_ERR=not_found")) return new BinaryRead(entry.spec, null, "ERROR: remote image not found: " + remotePath);
            if (msg.contains("CZ_IMG_ERR=too_large:")) return new BinaryRead(entry.spec, null, "ERROR: remote image exceeds " + cap + " byte limit: " + remotePath);
            return new BinaryRead(entry.spec, null, "ERROR: failed to read remote image: " + msg);
        }
        try {
            String raw = res.combined();
            int s = raw.indexOf("CZ_IMG_B64_START");
            int e = raw.indexOf("CZ_IMG_B64_END");
            if (s >= 0 && e > s) {
                raw = raw.substring(s + "CZ_IMG_B64_START".length(), e);
            }
            String b64 = raw.replaceAll("\\s+", "");
            byte[] decoded = Base64.getDecoder().decode(b64);
            if (decoded.length == 0 || decoded.length > cap) {
                return new BinaryRead(entry.spec, null, "ERROR: remote image empty or exceeds size cap.");
            }
            return new BinaryRead(entry.spec, decoded, null);
        } catch (IllegalArgumentException e) {
            return new BinaryRead(entry.spec, null, "ERROR: invalid base64 payload returned for remote image.");
        }
    }

    private record ExecOutcome(int exit, String combined, boolean cutOff) { }

    private static ExecOutcome runRemoteCommand(Path project, HostEntry entry, RemoteTarget.Os os,
                                                String command, String cwd, int timeout,
                                                Asker asker, String sudoSecret) {
        return runRemoteCommand(project, entry, os, command, cwd, timeout, asker, sudoSecret, false);
    }

    private static ExecOutcome runRemoteCommand(Path project, HostEntry entry, RemoteTarget.Os os,
                                                String command, String cwd, int timeout,
                                                Asker asker, String sudoSecret, boolean silent) {
        String nonce = RemoteTarget.newNonce();
        Path mux = muxSocketFor(project, entry);
        List<String> argv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, RemoteTarget.isWindowsClient(), true));
        byte[] stdin;
        if (os == RemoteTarget.Os.WINDOWS_PWSH) {
            String ps = RemoteTarget.powershellScript(command, cwd, nonce);
            String enc = RemoteTarget.powershellEncodedCommand(ps);
            if (enc.length() <= RemoteTarget.POWERSHELL_ENCODED_LIMIT) {
                argv.add(RemoteTarget.powershellEncodedInvocation(ps));
                stdin = null;
            } else {
                argv.add(RemoteTarget.powershellStdinInvocation());
                stdin = (ps + "\n").getBytes(StandardCharsets.UTF_8);
            }
        } else if (os == RemoteTarget.Os.WINDOWS_CMD) {
            argv.add(RemoteTarget.cmdScript(command, cwd, nonce));
            stdin = null;
        } else {
            argv.add(RemoteTarget.posixShellInvocation());
            String script = sudoSecret != null
                    ? RemoteTarget.posixSudoScript(command, cwd, nonce, sudoSecret)
                    : RemoteTarget.posixScript(command, cwd, nonce);
            stdin = script.getBytes(StandardCharsets.UTF_8);
        }

        if (mux != null) entry.muxUsed = true;
        Consumer<String> live = silent ? null : chunk -> {
            if (chunk == null || chunk.contains(nonce)) return;
            String safe = cleanPreservingLayout(Redactor.scrub(scrubSecret(chunk, sudoSecret)));
            if (!safe.isEmpty()) {
                asker.liveOut(entry.spec, safe);
            }
        };
        RunResult r = activeRunner().run(argv, stdin, timeout, live);
        // Strip the exit sentinel BEFORE scrubbing the sudo password so a short password can never
        // corrupt the nonce token or exit code.
        RemoteTarget.ParsedExit pe = RemoteTarget.stripNonce(r.out(), nonce, r.exit());
        String outScrubbed = scrubSecret(pe.output(), sudoSecret);
        String errRaw = scrubSecret(r.err(), sudoSecret);

        String combined;
        if (errRaw == null || errRaw.isBlank()) {
            combined = outScrubbed;
        } else if (outScrubbed.isBlank()) {
            combined = errRaw;
        } else {
            combined = outScrubbed + (outScrubbed.endsWith("\n") ? "" : "\n") + "[stderr]\n" + errRaw;
        }
        return new ExecOutcome(pe.exit(), combined, r.cutOff());
    }

    // ── operation 2: remote_read ───────────────────────────────────────────────────────────────────

    /** Read a bounded, source-aware redacted line slice of a file on an attached remote host. */
    public static String read(Path project, String hostSpec, String remotePath, int startLine, int endLine) {
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "read", remotePath, -1, false, true);
            return resolved.error();
        }
        String pathErr = validateRemotePath(remotePath, false);
        if (pathErr != null) return "ERROR: " + pathErr;

        int start = startLine > 0 ? startLine : 1;
        int end = endLine > 0 ? endLine : start + DEFAULT_READ_LINES - 1;
        if (end < start) {
            return "ERROR: end_line " + end + " is before start_line " + start + ".";
        }

        HostEntry entry = resolved.entry();
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "read", remotePath, -1, false, true);
            return noAskerMessage(entry.spec);
        }
        // Non-sensitive reads share host-scoped `remote:<host>:read` so answering "always" covers normal
        // files on this host. Sensitive paths carry the path in the key so generic read approval never
        // auto-waives credentials and ChatConsent never caches YES_ALWAYS for them; mutating stays false
        // so PLAN mode still permits explicitly approved inspection reads.
        boolean sensitive = ChatConsent.isSensitivePath(remotePath);
        String key = sensitive ? "remote:" + entry.spec + ":read:" + remotePath : "remote:" + entry.spec + ":read";
        List<String> preview = new ArrayList<>();
        preview.add("[" + entry.spec + "] read " + cleanLine(remotePath) + " (lines " + start + ".." + end + ")");
        if (sensitive) {
            preview.add("  warning: sensitive credential/key/privilege path — requires explicit confirmation");
        }
        String refusal = asker.ask(
                entry.spec,
                key,
                (sensitive ? "read sensitive file " : "read ") + remotePath + " on " + entry.spec,
                preview,
                false);
        if (refusal != null) {
            audit(entry.spec, "read", remotePath, -1, false, true);
            return refusal;
        }

        RemoteTarget.Host info = probeIfNeeded(project, entry);
        FetchResult fetched = fetchRemoteFile(project, entry, info.os(), remotePath);
        audit(entry.spec, "read", remotePath, fetched.exit(), false, false);
        if (!fetched.ok()) {
            return "ERROR: " + fetched.error();
        }
        String normalized = TextEdit.normalizeCrLf(fetched.content());
        if (normalized.isEmpty()) {
            return "(" + entry.spec + ":" + remotePath + " is empty)";
        }

        // Redact the full file before slicing so line numbers stay aligned and multi-line secrets
        // spanning a slice edge cannot leak partially.
        Redactor.Result red = Redactor.redact(normalized, remotePath);
        List<String> lines = splitLinesPreserveAll(red.text());
        int total = lines.size();
        if (start > total) {
            return "ERROR: start_line " + start + " is past end of " + entry.spec + ":" + remotePath
                    + " (" + total + " lines).";
        }
        int last = Math.min(total, end);
        int cap = OutputStore.DEFAULT_MAX_CHARS;
        StringBuilder body = new StringBuilder();
        int lastShown = start - 1;
        boolean capped = false;
        for (int lineNo = start; lineNo <= last; lineNo++) {
            String numbered = lineNo + ": " + cleanLine(lines.get(lineNo - 1));
            if (body.length() > 0 && body.length() + 1 + numbered.length() > cap) {
                capped = true;
                break;
            }
            if (body.length() == 0 && numbered.length() > cap) {
                body.append(numbered, 0, cap);
                lastShown = lineNo;
                capped = true;
                break;
            }
            if (body.length() > 0) body.append('\n');
            body.append(numbered);
            lastShown = lineNo;
        }
        String header = "(" + entry.spec + ":" + remotePath + " lines " + start + "-" + lastShown + " of " + total + ")";
        String tail = "";
        if ((capped || last < total) && lastShown < total) {
            int nextStart = lastShown + 1;
            int nextEnd = Math.min(total, nextStart + DEFAULT_READ_LINES - 1);
            tail = "\n[more lines available: remote_read(host=\"" + entry.spec + "\", path=\"" + remotePath
                    + "\", start_line=" + nextStart + ", end_line=" + nextEnd + ")]";
        }
        return header + "\n" + fence(body.toString()) + tail + red.note();
    }

    // ── operation 3: remote_edit ───────────────────────────────────────────────────────────────────

    /** Fetch, apply {@link TextEdit}, preview unified diff, back up, and atomically write a remote edit. */
    public static String edit(Path project, String hostSpec, String remotePath, String oldText, String newText) {
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "edit", remotePath, -1, true, true);
            return resolved.error();
        }
        String pathErr = validateRemotePath(remotePath, false);
        if (pathErr != null) return "ERROR: " + pathErr;
        HostEntry entry = resolved.entry();
        if (isHalted()) {
            audit(entry.spec, "edit", remotePath, -1, true, true);
            return haltMessage();
        }
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "edit", remotePath, -1, true, true);
            return noAskerMessage(entry.spec);
        }

        RemoteTarget.Host info = probeIfNeeded(project, entry);
        if (info.os() == RemoteTarget.Os.WINDOWS_CMD) {
            return "ERROR: remote_edit on Windows requires PowerShell on the target host.";
        }

        FetchResult fetched = fetchRemoteFile(project, entry, info.os(), remotePath);
        if (!fetched.ok()) {
            audit(entry.spec, "edit", remotePath, fetched.exit(), true, false);
            return "ERROR: " + fetched.error();
        }

        String label = entry.spec + ":" + remotePath;
        TextEdit.Outcome outcome = TextEdit.apply(label, fetched.content(), oldText, newText);
        if (!outcome.ok()) {
            audit(entry.spec, "edit", remotePath, -1, true, false);
            // Never return TextEdit.nearMiss() lines from a remote file before read consent or
            // redaction — instruct the model to inspect via remote_read instead.
            return switch (outcome.match()) {
                case EMPTY_OLD -> "ERROR: old_string is empty.";
                case NOT_UNIQUE -> "ERROR: old_string is not unique in " + label + " — add more surrounding context.";
                case REFUSED_UNBALANCED -> "ERROR: fuzzy match in " + label
                        + " was refused because it would unbalance brackets — use remote_read to inspect the file first.";
                default -> "ERROR: old_string not found in " + entry.spec + ":" + remotePath
                        + " — use remote_read to inspect the file first.";
            };
        }

        String diff = TextEdit.unifiedDiff(label, fetched.content(), outcome.content(), DIFF_PREVIEW_LINES);
        List<String> preview = diff.lines().map(RemoteOutside::cleanLine).toList();
        String refusal = asker.ask(
                entry.spec,
                "remote:" + entry.spec + ":edit",
                "edit " + remotePath + " on " + entry.spec,
                preview,
                true);
        if (refusal != null) {
            audit(entry.spec, "edit", remotePath, -1, true, true);
            return refusal;
        }

        RemoteBackup backup = recordBackup(project, entry.spec, remotePath, true, fetched.content());
        RunResult wrote = writeRemoteAtomic(project, entry, info.os(), remotePath, outcome.content());
        audit(entry.spec, "edit", remotePath, wrote.exit(), true, false);
        if (wrote.exit() != 0) {
            removeBackup(project, backup);
            return "ERROR: remote edit write failed on " + label + " (exit " + wrote.exit() + "): "
                    + cleanText(wrote.err().isBlank() ? wrote.out() : wrote.err());
        }
        return "edited " + label + outcome.matchNote() + WriteFileTool.NO_READ_BACK;
    }

    // ── operation 4: remote_write ──────────────────────────────────────────────────────────────────

    /** Create or overwrite a remote file atomically after diff/preview confirmation and pre-image backup. */
    public static String write(Path project, String hostSpec, String remotePath, String content) {
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "write", remotePath, -1, true, true);
            return resolved.error();
        }
        String pathErr = validateRemotePath(remotePath, false);
        if (pathErr != null) return "ERROR: " + pathErr;
        if (content == null) return "ERROR: content is missing.";
        HostEntry entry = resolved.entry();
        if (isHalted()) {
            audit(entry.spec, "write", remotePath, -1, true, true);
            return haltMessage();
        }
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "write", remotePath, -1, true, true);
            return noAskerMessage(entry.spec);
        }

        RemoteTarget.Host info = probeIfNeeded(project, entry);
        if (info.os() == RemoteTarget.Os.WINDOWS_CMD) {
            return "ERROR: remote_write on Windows requires PowerShell on the target host.";
        }

        FetchResult existing = fetchRemoteFile(project, entry, info.os(), remotePath);
        if (existing.isDirectory()) {
            return "ERROR: is a directory on " + entry.spec + ": " + remotePath;
        }
        boolean existed = existing.ok();
        String before = existed ? existing.content() : null;

        String label = entry.spec + ":" + remotePath;
        String diff = TextEdit.unifiedDiff(label, before, content, DIFF_PREVIEW_LINES);
        List<String> preview = diff.lines().map(RemoteOutside::cleanLine).toList();
        String refusal = asker.ask(
                entry.spec,
                "remote:" + entry.spec + ":write",
                (existed ? "overwrite " : "create ") + remotePath + " on " + entry.spec,
                preview,
                true);
        if (refusal != null) {
            audit(entry.spec, "write", remotePath, -1, true, true);
            return refusal;
        }

        RemoteBackup backup = recordBackup(project, entry.spec, remotePath, existed, before);
        RunResult wrote = writeRemoteAtomic(project, entry, info.os(), remotePath, content);
        audit(entry.spec, "write", remotePath, wrote.exit(), true, false);
        if (wrote.exit() != 0) {
            removeBackup(project, backup);
            return "ERROR: remote write failed on " + label + " (exit " + wrote.exit() + "): "
                    + cleanText(wrote.err().isBlank() ? wrote.out() : wrote.err());
        }
        return "wrote " + content.length() + " chars to " + label + WriteFileTool.NO_READ_BACK;
    }

    // ── operation 5: remote_transfer ───────────────────────────────────────────────────────────────

    /**
     * Transfer files between a confined local path ({@link PathScope}) and an attached remote host
     * using {@code rsync --dry-run --itemize-changes} preview when both ends support {@code rsync},
     * falling back cleanly to {@code scp} otherwise.
     */
    public static String transfer(Path project, PathScope localScope, String hostSpec, String direction,
                                  String localPath, String remotePath, String method, boolean delete) {
        ResolvedHost resolved = resolveAttached(project, hostSpec);
        if (resolved.error() != null) {
            audit(hostSpec, "transfer", localPath + " <-> " + remotePath, -1, true, true);
            return resolved.error();
        }
        String dirNorm = direction == null ? "" : direction.strip().toLowerCase(Locale.ROOT);
        if (!dirNorm.equals("push") && !dirNorm.equals("pull")) {
            return "ERROR: direction must be 'push' or 'pull'.";
        }
        boolean push = dirNorm.equals("push");
        String pathErr = validateTransferRemotePath(remotePath);
        if (pathErr != null) return "ERROR: " + pathErr;
        if (localScope == null) return "ERROR: local path scope is unavailable.";

        HostEntry entry = resolved.entry();
        Path resolvedLocal;
        try {
            resolvedLocal = localScope.resolve(localPath);
        } catch (IllegalArgumentException e) {
            audit(entry.spec, "transfer:" + dirNorm, localPath + " <-> " + remotePath, -1, true, true);
            return "ERROR: " + e.getMessage();
        }
        if (push && !localScope.exists(resolvedLocal)) {
            return "ERROR: local path does not exist: " + localPath;
        }
        if (isHalted()) {
            audit(entry.spec, "transfer:" + dirNorm, resolvedLocal + " <-> " + remotePath, -1, true, true);
            return haltMessage();
        }

        String methodNorm = (method == null || method.isBlank()) ? "auto" : method.strip().toLowerCase(Locale.ROOT);
        if (!methodNorm.equals("auto") && !methodNorm.equals("rsync") && !methodNorm.equals("scp")) {
            return "ERROR: method must be 'auto', 'rsync', or 'scp'.";
        }

        String detail = resolvedLocal + (push ? " -> " : " <- ") + entry.spec + ":" + remotePath;
        Asker asker = askerOf(project);
        if (asker == null) {
            audit(entry.spec, "transfer:" + dirNorm, detail, -1, true, true);
            return noAskerMessage(entry.spec);
        }

        boolean winClient = RemoteTarget.isWindowsClient();
        if (winClient && methodNorm.equals("rsync")) {
            return "ERROR: rsync is disabled on Windows clients because drive paths conflict with "
                    + "rsync host syntax. Retry with method=\"scp\" or default method=\"auto\".";
        }

        RemoteTarget.Host info = probeIfNeeded(project, entry);
        boolean winTarget = info.os() == RemoteTarget.Os.WINDOWS_PWSH || info.os() == RemoteTarget.Os.WINDOWS_CMD;
        if (winTarget && methodNorm.equals("rsync")) {
            return "ERROR: rsync is disabled for Windows targets because Windows drive paths conflict with "
                    + "Cygwin/MSYS rsync path syntax. Retry with method=\"scp\" or default method=\"auto\".";
        }
        boolean clientRsync = !winClient && hasLocalRsync();
        boolean targetRsync = !winTarget && info.hasRsync();
        if (methodNorm.equals("rsync") && (!clientRsync || !targetRsync)) {
            String missing = !clientRsync && !targetRsync ? "neither this machine nor " + entry.spec
                    : !clientRsync ? "this machine" : entry.spec;
            return "ERROR: rsync requested, but rsync is unavailable on " + missing
                    + ". Retry with method=\"scp\" or default method=\"auto\".";
        }
        boolean useRsync = !methodNorm.equals("scp") && clientRsync && targetRsync;
        Path mux = muxSocketFor(project, entry);

        String localArg = resolvedLocal.toString();
        String normRemotePath = useRsync || !winTarget ? remotePath : remotePath.replace('\\', '/');
        String localBase = resolvedLocal.getFileName() == null ? "" : resolvedLocal.getFileName().toString();
        String strippedRemote = normRemotePath.endsWith("/") && normRemotePath.length() > 1
                ? normRemotePath.substring(0, normRemotePath.length() - 1)
                : normRemotePath;
        int slash = strippedRemote.lastIndexOf('/');
        String remoteBase = slash >= 0 ? strippedRemote.substring(slash + 1) : strippedRemote;
        if (useRsync && push && localScope.isDirectory(resolvedLocal) && !localArg.endsWith("/")) {
            // Avoid rsync's double-nesting trap (`push src -> /remote/src` creating `/remote/src/src`)
            // when the caller explicitly adds a trailing slash OR pushes a directory onto a same-named target.
            if (localPath.endsWith("/") || normRemotePath.endsWith("/") || (!localBase.isEmpty() && localBase.equals(remoteBase))) {
                localArg = localArg + "/";
            }
        } else if (useRsync && !push && localScope.isDirectory(resolvedLocal) && !normRemotePath.endsWith("/")
                && !localBase.isEmpty() && localBase.equals(remoteBase) && !remoteBase.contains(".")) {
            // Symmetric pull guard: `pull /remote/plots -> artifacts/plots` syncs contents into `artifacts/plots/`.
            normRemotePath = normRemotePath + "/";
        }
        String remoteArg = entry.parsed.target() + ":" + normRemotePath;

        List<String> execArgv;
        Path execWorkDir = null;
        List<String> preview = new ArrayList<>();
        if (useRsync) {
            // macOS ships BSD openrsync, which rejects GNU-only --protect-args (-s) and --no-links/--no-devices/--no-specials
            // (measured on macOS arm64: exit 12). Using -rz (never -a) already omits symlinks, devices, specials, and mode
            // preservation on both implementations, and validateTransferRemotePath blocks all whitespace/shell metachars.
            boolean openRsync = RemoteTarget.isMacClient() || info.os() == RemoteTarget.Os.MACOS;
            List<String> base = new ArrayList<>();
            base.add("rsync");
            base.add("-rz");
            if (!openRsync) {
                base.add("--protect-args");
            }
            if (!push) {
                // Never use -a on pull: refuse remote symlinks, device nodes, FIFOs, and setuid/mode bits.
                if (!openRsync) {
                    base.add("--no-links");
                    base.add("--no-devices");
                    base.add("--no-specials");
                }
                base.add("--chmod=Du=rwx,Fu=rw");
            }
            base.add("--itemize-changes");
            if (delete) base.add("--delete");
            base.add("-e");
            base.add(RemoteTarget.rsyncSshCommand(entry.parsed, mux, winClient));
            base.add("--");
            if (push) {
                base.add(localArg);
                base.add(remoteArg);
            } else {
                base.add(remoteArg);
                base.add(localArg);
            }
            List<String> dryArgv = new ArrayList<>(base);
            dryArgv.add(1, "--dry-run");
            if (mux != null) entry.muxUsed = true;
            RunResult dry = activeRunner().run(dryArgv, null, 60, null);
            if (dry.exit() != 0) {
                audit(entry.spec, "transfer:" + dirNorm, detail, dry.exit(), true, false);
                String errMsg = cleanText(dry.err().isBlank() ? dry.out() : dry.err());
                return "ERROR: rsync dry-run failed (exit " + dry.exit() + "): " + errMsg;
            }
            preview.add("[" + entry.spec + "] " + dirNorm + " " + detail
                    + (delete ? " (with --delete)" : "") + " [via rsync]");
            String dryOut = cleanText(dry.out());
            if (dryOut.isBlank()) {
                preview.add("  (no file changes)");
            } else {
                List<String> lines = dryOut.lines().filter(l -> !l.isBlank()).toList();
                int shown = Math.min(TRANSFER_PREVIEW_LINES, lines.size());
                for (int i = 0; i < shown; i++) {
                    preview.add("  " + lines.get(i));
                }
                if (lines.size() > shown) {
                    preview.add("  ... (" + (lines.size() - shown) + " more item(s))");
                }
            }
            execArgv = base;
        } else {
            boolean recursive = push ? localScope.isDirectory(resolvedLocal) : true;
            execArgv = new ArrayList<>(RemoteTarget.scpBaseArgs(entry.parsed, mux, winClient, recursive));
            String scpLocalArg = resolvedLocal.toString();
            if (winClient) {
                // On Windows, OpenSSH scp parses C:\... as remote host "C:"; run from the parent
                // directory with a bare relative filename instead.
                Path parent = resolvedLocal.getParent();
                Path fileName = resolvedLocal.getFileName();
                if (parent != null && fileName != null && localScope.isDirectory(parent)) {
                    execWorkDir = parent;
                    scpLocalArg = fileName.toString();
                }
            }
            if (push) {
                execArgv.add(scpLocalArg);
                execArgv.add(remoteArg);
            } else {
                execArgv.add(remoteArg);
                execArgv.add(scpLocalArg);
            }
            String tag = methodNorm.equals("scp") ? " [via scp]" : " [via scp — rsync unavailable]";
            preview.add("[" + entry.spec + "] " + dirNorm + " " + detail + tag);
            if (delete) {
                preview.add("  note: --delete is ignored when transferring via scp");
            }
        }

        String refusal = asker.ask(
                entry.spec,
                "remote:" + entry.spec + ":transfer:" + dirNorm,
                (push ? "push files to " : "pull files from ") + entry.spec,
                preview,
                true);
        if (refusal != null) {
            audit(entry.spec, "transfer:" + dirNorm, detail, -1, true, true);
            return refusal;
        }

        if (mux != null) entry.muxUsed = true;
        RunResult ran = runWithDir(execWorkDir, execArgv, null, 600, null);
        audit(entry.spec, "transfer:" + dirNorm, detail, ran.exit(), true, false);
        if (ran.exit() != 0) {
            String errMsg = cleanText(ran.err().isBlank() ? ran.out() : ran.err());
            return "ERROR: transfer failed (exit " + ran.exit() + "): " + errMsg;
        }
        if (!push) {
            localScope.recordWrite(resolvedLocal);
        }
        String summary = (push ? "pushed " : "pulled ") + detail
                + (useRsync ? " [via rsync]" : " [via scp]");
        String out = cleanText(ran.out());
        if (out.isBlank()) return summary;
        Redactor.Result red = Redactor.redact(out);
        String body = red.text().length() > OutputStore.DEFAULT_MAX_CHARS
                ? truncateInline(red.text(), OutputStore.DEFAULT_MAX_CHARS)
                : red.text();
        return summary + "\n" + fence(body) + red.note();
    }

    // ── remote undo ────────────────────────────────────────────────────────────────────────────────

    /** Restore the most recent remote file edit/write recorded in this session over SSH. */
    public static String undoLastRemoteEdit(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) {
            return "nothing to undo — no remote file edit has been recorded in this session.";
        }
        RemoteBackup top;
        synchronized (s) {
            top = s.undoStack.peek();
        }
        if (top == null) {
            return "nothing to undo — no remote file edit has been recorded in this session.";
        }
        if (isHalted()) {
            audit(top.host(), "undo", top.remotePath(), -1, true, true);
            return haltMessage();
        }

        HostEntry entry;
        synchronized (s) {
            entry = s.hosts.get(top.host());
        }
        if (entry == null) {
            // Refuse silently reconnecting to a detached host, which would also orphan a ControlMaster.
            audit(top.host(), "undo", top.remotePath(), -1, true, true);
            return "ERROR: host " + top.host() + " is no longer attached — re-attach with /remote add "
                    + top.host() + " before undoing.";
        }
        RemoteTarget.Host info = probeIfNeeded(project, entry);
        String label = top.host() + ":" + top.remotePath();

        Asker asker = askerOf(project);
        if (asker != null) {
            String what = (top.existed() ? "restore " : "remove created file ") + label;
            String refusal = asker.ask(
                    top.host(),
                    "remote:" + top.host() + ":undo",
                    what,
                    List.of("[" + top.host() + "] undo: " + what),
                    true);
            if (refusal != null) {
                audit(top.host(), "undo", top.remotePath(), -1, true, true);
                return refusal;
            }
        }

        RunResult res;
        if (top.existed()) {
            String prior = readBackupContent(top);
            if (prior == null) {
                return "ERROR: backup content for " + label + " could not be read.";
            }
            res = writeRemoteAtomic(project, entry, info.os(), top.remotePath(), prior);
        } else {
            res = removeRemoteFile(project, entry, info.os(), top.remotePath());
        }
        audit(top.host(), "undo", top.remotePath(), res.exit(), true, false);
        if (res.exit() != 0) {
            return "ERROR: could not undo " + label + " (exit " + res.exit() + "): "
                    + cleanText(res.err().isBlank() ? res.out() : res.err());
        }

        synchronized (s) {
            s.undoStack.removeFirstOccurrence(top);
        }
        deleteBackupFile(top.backupFile());
        return (top.existed() ? "restored " : "removed created file ") + label;
    }

    // ── remote file helpers (probe, fetch, atomic write, remove) ───────────────────────────────────

    private static RemoteTarget.Host probeIfNeeded(Path project, HostEntry entry) {
        RemoteTarget.Host cached = entry.probed;
        if (cached != null) return cached;
        Path mux = muxSocketFor(project, entry);
        boolean winClient = RemoteTarget.isWindowsClient();

        List<String> posixArgv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, winClient, true));
        posixArgv.add("uname -s 2>/dev/null; command -v rsync >/dev/null 2>&1 && echo CZ_HAS_RSYNC");
        if (mux != null) entry.muxUsed = true;
        RunResult r1 = activeRunner().run(posixArgv, null, 15, null);
        long now = System.currentTimeMillis();
        RemoteTarget.Host posix = RemoteTarget.classifyPosixProbe(entry.spec, r1.out(), now);
        if (posix != null) {
            entry.probed = posix;
            return posix;
        }
        if (r1.exit() == 255) {
            // Transient SSH transport failure: do not pin UNKNOWN so the next call retries probing.
            return new RemoteTarget.Host(entry.spec, RemoteTarget.Os.UNKNOWN, false, now);
        }

        List<String> winArgv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, winClient, true));
        winArgv.add("powershell -NoProfile -NonInteractive -Command "
                + "\"Write-Output CZ_WIN_PWSH; if (Get-Command rsync -ErrorAction SilentlyContinue) { Write-Output CZ_HAS_RSYNC }\"");
        RunResult r2 = activeRunner().run(winArgv, null, 15, null);
        RemoteTarget.Host win = RemoteTarget.classifyWindowsProbe(entry.spec, r2.out(), now);
        if (win != null) {
            entry.probed = win;
            return win;
        }

        List<String> cmdArgv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, winClient, true));
        cmdArgv.add("ver");
        RunResult r3 = activeRunner().run(cmdArgv, null, 15, null);
        RemoteTarget.Os os = (r3.exit() == 0 && r3.out() != null
                && (r3.out().contains("Windows") || r3.out().contains("Microsoft")))
                ? RemoteTarget.Os.WINDOWS_CMD
                : RemoteTarget.Os.UNKNOWN;
        RemoteTarget.Host fallback = new RemoteTarget.Host(entry.spec, os, false, now);
        entry.probed = fallback;
        return fallback;
    }

    private record FetchResult(boolean ok, boolean isDirectory, int exit, String content, String error) { }

    private static FetchResult fetchRemoteFile(Path project, HostEntry entry, RemoteTarget.Os os, String remotePath) {
        String nonce = RemoteTarget.newNonce();
        Path mux = muxSocketFor(project, entry);
        List<String> argv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, RemoteTarget.isWindowsClient(), true));
        byte[] stdin;
        if (os == RemoteTarget.Os.WINDOWS_PWSH) {
            String ps = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n"
                    + "$p = " + RemoteTarget.psq(remotePath) + "\n"
                    + "if (-not (Test-Path -LiteralPath $p)) { [Console]::Error.WriteLine('CZ_NO_SUCH_FILE'); exit 2 }\n"
                    + "if (Test-Path -LiteralPath $p -PathType Container) { [Console]::Error.WriteLine('CZ_IS_DIR'); exit 3 }\n"
                    + "$t = Get-Content -LiteralPath $p -Raw -Encoding UTF8\n"
                    + "if ($null -eq $t) { $t = '' }\n"
                    + "[Console]::Out.Write($t)\n"
                    + "[Console]::Out.Write(\"`n" + nonce + ":0`n\")\n";
            argv.add(RemoteTarget.powershellEncodedInvocation(ps));
            stdin = null;
        } else if (os == RemoteTarget.Os.WINDOWS_CMD) {
            try {
                RemoteTarget.validateWindowsCmdPath(remotePath, "remote path");
            } catch (IllegalArgumentException e) {
                return new FetchResult(false, false, -1, null, e.getMessage());
            }
            argv.add("type \"" + remotePath + "\" && (echo. & echo " + nonce + ":0) || (echo. & echo " + nonce + ":2)");
            stdin = null;
        } else {
            String p = RemoteTarget.shq(remotePath);
            String script = "p=" + p + "\n"
                    + "if [ ! -e \"$p\" ]; then echo CZ_NO_SUCH_FILE >&2; printf '\\n%s:2\\n' " + RemoteTarget.shq(nonce) + "; exit 2; fi\n"
                    + "if [ -d \"$p\" ]; then echo CZ_IS_DIR >&2; printf '\\n%s:3\\n' " + RemoteTarget.shq(nonce) + "; exit 3; fi\n"
                    + "cat -- \"$p\"\n"
                    + "ec=$?\n"
                    + "printf '\\n%s:%d\\n' " + RemoteTarget.shq(nonce) + " \"$ec\"\n"
                    + "exit \"$ec\"\n";
            // Non-login sh prevents /etc/profile or ~/.bash_profile output from corrupting file bytes.
            argv.addAll(RemoteTarget.posixNonLoginInvocation());
            stdin = script.getBytes(StandardCharsets.UTF_8);
        }

        if (mux != null) entry.muxUsed = true;
        RunResult r = activeRunner().run(argv, stdin, 60, null);
        RemoteTarget.ParsedExit pe = RemoteTarget.stripNonce(r.out(), nonce, r.exit());
        if (pe.exit() == 0) {
            return new FetchResult(true, false, 0, pe.output(), null);
        }
        String err = r.err() == null ? "" : r.err();
        if (err.contains("CZ_IS_DIR") || pe.exit() == 3) {
            return new FetchResult(false, true, pe.exit(), null, "is a directory on " + entry.spec + ": " + remotePath);
        }
        if (err.contains("CZ_NO_SUCH_FILE") || pe.exit() == 2) {
            return new FetchResult(false, false, pe.exit(), null, "no such file on " + entry.spec + ": " + remotePath);
        }
        String detail = cleanText(err.isBlank() ? pe.output() : err);
        return new FetchResult(false, false, pe.exit(), null,
                "could not read " + entry.spec + ":" + remotePath + " (exit " + pe.exit() + ")"
                        + (detail.isBlank() ? "" : ": " + detail));
    }

    /**
     * Atomically write {@code content} to {@code remotePath} by streaming raw UTF-8 bytes over SSH
     * stdin into a sibling temporary file, preserving POSIX file mode when overwriting, then moving
     * the temp file into place.
     */
    private static RunResult writeRemoteAtomic(Path project, HostEntry entry, RemoteTarget.Os os,
                                               String remotePath, String content) {
        Path mux = muxSocketFor(project, entry);
        List<String> argv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, RemoteTarget.isWindowsClient(), true));
        byte[] payload = content.getBytes(StandardCharsets.UTF_8);
        if (os == RemoteTarget.Os.WINDOWS_PWSH) {
            String ps = "$p = " + RemoteTarget.psq(remotePath) + "\n"
                    + "$dir = Split-Path -Parent $p\n"
                    + "if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }\n"
                    + "$tmp = $p + '.codezaiku.tmp.' + [Guid]::NewGuid().ToString('N')\n"
                    + "try {\n"
                    + "  $in = [Console]::OpenStandardInput()\n"
                    + "  $out = [System.IO.File]::Create($tmp)\n"
                    + "  try { $in.CopyTo($out) } finally { $out.Dispose() }\n"
                    + "  Move-Item -LiteralPath $tmp -Destination $p -Force\n"
                    + "} finally {\n"
                    + "  if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue }\n"
                    + "}\n";
            argv.add(RemoteTarget.powershellEncodedInvocation(ps));
        } else {
            String p = RemoteTarget.shq(remotePath);
            String body = "p=" + p + "; "
                    + "d=$(dirname -- \"$p\"); "
                    + "mkdir -p -- \"$d\" || exit $?; "
                    + "tmp=$(mktemp \"$d/.codezaiku.tmp.XXXXXX\") || exit $?; "
                    + "trap 'rm -f -- \"$tmp\"' EXIT; "
                    + "cat > \"$tmp\" || exit $?; "
                    + "if [ -e \"$p\" ]; then "
                    + "chmod --reference=\"$p\" -- \"$tmp\" 2>/dev/null || { "
                    + "m=$(stat -c '%a' -- \"$p\" 2>/dev/null || stat -f '%Lp' -- \"$p\" 2>/dev/null); "
                    + "[ -n \"$m\" ] && chmod \"$m\" -- \"$tmp\" 2>/dev/null; "
                    + "}; fi; "
                    + "mv -f -- \"$tmp\" \"$p\"";
            argv.add("sh -c " + RemoteTarget.shq(body));
        }
        if (mux != null) entry.muxUsed = true;
        return activeRunner().run(argv, payload, 60, null);
    }

    private static RunResult removeRemoteFile(Path project, HostEntry entry, RemoteTarget.Os os, String remotePath) {
        Path mux = muxSocketFor(project, entry);
        List<String> argv = new ArrayList<>(RemoteTarget.sshBaseArgs(entry.parsed, mux, RemoteTarget.isWindowsClient(), true));
        if (os == RemoteTarget.Os.WINDOWS_PWSH) {
            String ps = "Remove-Item -LiteralPath " + RemoteTarget.psq(remotePath) + " -Force";
            argv.add(RemoteTarget.powershellEncodedInvocation(ps));
        } else {
            argv.add("rm -f -- " + RemoteTarget.shq(remotePath));
        }
        if (mux != null) entry.muxUsed = true;
        return activeRunner().run(argv, null, 30, null);
    }

    // ── backup, mux socket, and formatting helpers ─────────────────────────────────────────────────

    private static RemoteBackup recordBackup(Path project, String host, String remotePath,
                                             boolean existed, String content) {
        Path backupFile = null;
        if (existed && content != null) {
            try {
                Path dir = ChatSession.storeDir(project).resolve("remote-undo");
                Files.createDirectories(dir);
                setPosixPermsBestEffort(dir, "rwx------");
                int seq = UNDO_SEQ.incrementAndGet();
                backupFile = dir.resolve("remote-" + seq + "-" + System.nanoTime() + ".pre");
                Files.write(backupFile, content.getBytes(StandardCharsets.UTF_8));
                setPosixPermsBestEffort(backupFile, "rw-------");
            } catch (IOException | RuntimeException e) {
                log.warn("remote backup write failed for {}:{}: {}", host, remotePath, e.getMessage());
                backupFile = null;
            }
        }
        RemoteBackup b = new RemoteBackup(host, remotePath, existed, backupFile, content);
        ProjectSession s = sessionOf(project);
        RemoteBackup evicted = null;
        synchronized (s) {
            s.undoStack.push(b);
            while (s.undoStack.size() > MAX_UNDO_DEPTH) {
                evicted = s.undoStack.removeLast();
            }
        }
        if (evicted != null) deleteBackupFile(evicted.backupFile());
        return b;
    }

    private static void removeBackup(Path project, RemoteBackup backup) {
        ProjectSession s = existingSession(project);
        if (s != null) {
            synchronized (s) { s.undoStack.removeFirstOccurrence(backup); }
        }
        deleteBackupFile(backup.backupFile());
    }

    private static String readBackupContent(RemoteBackup b) {
        if (b.backupFile() != null) {
            try {
                return new String(Files.readAllBytes(b.backupFile()), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // Fall back to the in-memory snapshot captured before the edit.
            }
        }
        return b.contentSnapshot();
    }

    private static void deleteBackupFile(Path f) {
        if (f == null) return;
        try {
            Files.deleteIfExists(f);
        } catch (IOException ignored) {
            // Leftover backup files are harmless disk noise.
        }
    }

    private static void setPosixPermsBestEffort(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem (e.g. Windows).
        }
    }

    /**
     * Allocate a short Unix domain socket path for SSH multiplexing on non-Windows clients. Keeps
     * the UTF-8 byte length at or below 80 bytes (well inside macOS's 104-byte {@code sun_path}
     * limit plus OpenSSH's temporary suffix) and rejects {@code %} characters (which OpenSSH expands
     * as ControlPath tokens). Verifies directory ownership, non-symlink status, and mode 0700
     * fail-closed so an attacker-precreated {@code /tmp} directory disables muxing instead of being
     * trusted.
     */
    private static Path muxSocketFor(Path project, HostEntry entry) {
        if (RemoteTarget.isWindowsClient()) return null;
        Path existing = entry.muxSocket;
        if (existing != null) return existing;
        String id = hash12(projectKey(project) + "\n" + entry.spec + "\n" + ProcessHandle.current().pid());
        Path homeMuxDir = Config.home().resolve("remote").resolve("m");
        Path candidate = homeMuxDir.resolve("s-" + id);
        Path dir = homeMuxDir;
        String user = System.getProperty("user.name", "u");
        if (muxPathUnsafe(candidate)) {
            String suffix = "ssh-cz-" + hash12(Config.home().toString() + "\n" + user);
            dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"), suffix);
            candidate = dir.resolve("s-" + id);
            if (muxPathUnsafe(candidate)) {
                dir = Path.of("/tmp", suffix);
                candidate = dir.resolve("s-" + id);
                if (muxPathUnsafe(candidate)) {
                    return null;
                }
            }
        }
        Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rwx------");
        try {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(ownerOnly));
            PosixFileAttributes attrs = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                return null;
            }
            String ownerName = attrs.owner() == null ? "" : attrs.owner().getName();
            if (user.isEmpty() || !user.equals(ownerName)) {
                return null;
            }
            if (!ownerOnly.equals(attrs.permissions())) {
                Files.setPosixFilePermissions(dir, ownerOnly);
            }
        } catch (UnsupportedOperationException | IOException e) {
            return null;
        }
        entry.muxSocket = candidate;
        return candidate;
    }

    private static boolean muxPathUnsafe(Path candidate) {
        String s = candidate.toString();
        return s.indexOf('%') >= 0 || s.getBytes(StandardCharsets.UTF_8).length > 80;
    }

    private static void closeMux(HostEntry entry) {
        Path mux = entry.muxSocket;
        if (mux == null) return;
        if (entry.muxUsed) {
            try {
                activeRunner().run(RemoteTarget.sshMuxExitArgs(entry.parsed, mux), null, 5, null);
            } catch (RuntimeException ignored) {
                // Best-effort control master teardown.
            }
        }
        try {
            Files.deleteIfExists(mux);
        } catch (IOException ignored) {
            // Socket already removed by ssh -O exit.
        }
        entry.muxSocket = null;
        entry.muxUsed = false;
    }

    private static Path neutralDir() {
        Path d = Config.home().resolve("remote").resolve("empty");
        try { Files.createDirectories(d); } catch (IOException ignored) { }
        return d;
    }

    private record ResolvedHost(HostEntry entry, String error) { }

    private static ResolvedHost resolveAttached(Path project, String hostSpec) {
        if (project == null) {
            return new ResolvedHost(null, "ERROR: no project session is active.");
        }
        ProjectSession s = existingSession(project);
        if (s == null) {
            return new ResolvedHost(null, "ERROR: no remote host is attached. Attach one with /remote add <host>.");
        }
        synchronized (s) {
            if (s.hosts.isEmpty()) {
                return new ResolvedHost(null, "ERROR: no remote host is attached. Attach one with /remote add <host>.");
            }
            String want = (hostSpec == null || hostSpec.isBlank()) ? s.active : hostSpec.strip();
            if (want == null || want.isBlank()) {
                return new ResolvedHost(null, "ERROR: no active remote host. Attached hosts: "
                        + String.join(", ", s.hosts.keySet()) + ".");
            }
            HostEntry entry = s.hosts.get(want);
            if (entry == null) {
                return new ResolvedHost(null, "ERROR: remote host '" + want
                        + "' is not attached to this session. Attached hosts: "
                        + String.join(", ", s.hosts.keySet())
                        + ". Only hosts explicitly attached with /remote add may be accessed.");
            }
            return new ResolvedHost(entry, null);
        }
    }

    private static Asker askerOf(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return null;
        synchronized (s) { return s.asker; }
    }

    private static SecretPrompter secretPrompterOf(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return null;
        synchronized (s) { return s.secretPrompter; }
    }

    private static OutputStore outputStoreOf(Path project) {
        ProjectSession s = existingSession(project);
        if (s == null) return null;
        synchronized (s) { return s.outputStore; }
    }

    private static String validateRemotePath(String remotePath, boolean rejectLeadingDash) {
        if (remotePath == null || remotePath.isBlank()) return "remote path is empty.";
        for (int i = 0; i < remotePath.length(); i++) {
            char c = remotePath.charAt(i);
            if (c < 0x20 || c == 0x7f) return "remote path must not contain control characters.";
        }
        if (rejectLeadingDash && remotePath.strip().startsWith("-")) {
            return "remote path must not start with '-'.";
        }
        return null;
    }

    /**
     * Strict validation for remote paths passed to {@code rsync} and {@code scp}, which invoke a
     * remote shell on older {@code rsync < 3.2.4} and legacy {@code scp}: reject control characters,
     * leading {@code -} or {@code :}, whitespace, and shell metacharacters.
     */
    static String validateTransferRemotePath(String remotePath) {
        String base = validateRemotePath(remotePath, true);
        if (base != null) return base;
        if (remotePath.startsWith(":")) {
            return "remote transfer path must not start with ':'.";
        }
        for (int i = 0; i < remotePath.length(); i++) {
            char c = remotePath.charAt(i);
            if (Character.isWhitespace(c)) {
                return "remote transfer path must not contain whitespace.";
            }
            if (";|&$`()<>'\"".indexOf(c) >= 0) {
                return "remote transfer path contains forbidden shell character '" + c + "'.";
            }
        }
        return null;
    }

    private static boolean isPosixOrUnknown(RemoteTarget.Os os) {
        return os == RemoteTarget.Os.LINUX || os == RemoteTarget.Os.MACOS || os == RemoteTarget.Os.UNKNOWN;
    }

    private static boolean needsSudoPassword(String output) {
        if (output == null || output.isEmpty()) return false;
        String lower = output.toLowerCase(Locale.ROOT);
        return lower.contains("sudo: a password is required")
                || lower.contains("sudo: a terminal is required to read the password");
    }

    private static String scrubSecret(String text, String secret) {
        if (text == null) return "";
        if (secret == null || secret.isEmpty()) return text;
        return text.replace(secret, Redactor.MASK);
    }

    private static String verbKeyFor(String command) {
        String s = command.strip()
                .replaceFirst("^\\(+\\s*", "")
                .replaceFirst("^(?:sudo|nice|ionice|nohup|exec|time)\\s+", "")
                .replaceFirst("^(?:env\\s+)?(?:\\S+=\\S*\\s+)+", "")
                .trim();
        int sp = -1;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) { sp = i; break; }
        }
        String v = (sp < 0 ? s : s.substring(0, sp)).trim();
        if (v.contains("/")) v = v.substring(v.lastIndexOf('/') + 1);
        if (v.contains("\\")) v = v.substring(v.lastIndexOf('\\') + 1);
        v = v.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
        return v.isEmpty() ? "cmd" : v;
    }

    /** Strip ANSI escape sequences and non-printable control characters while keeping tabs and newlines. */
    static String cleanText(String s) {
        if (s == null || s.isEmpty()) return "";
        String noAnsi = ANSI_ESCAPE.matcher(s).replaceAll("");
        return GitRemotes.clean(noAnsi, noAnsi.length());
    }

    private static String cleanPreservingLayout(String s) {
        if (s == null || s.isEmpty()) return "";
        String noAnsi = ANSI_ESCAPE.matcher(s).replaceAll("");
        StringBuilder b = new StringBuilder(noAnsi.length());
        for (int i = 0; i < noAnsi.length(); i++) {
            char c = noAnsi.charAt(i);
            if (c == '\r') continue;
            if ((c < 0x20 && c != '\n' && c != '\t') || c == 0x7f || (c >= 0x80 && c < 0xa0)) continue;
            b.append(c);
        }
        return b.toString();
    }

    private static String cleanLine(String line) {
        if (line == null || line.isEmpty()) return "";
        String noAnsi = ANSI_ESCAPE.matcher(line).replaceAll("");
        StringBuilder b = new StringBuilder(noAnsi.length());
        for (int i = 0; i < noAnsi.length(); i++) {
            char c = noAnsi.charAt(i);
            if (c == '\r') continue;
            if ((c < 0x20 && c != '\t') || c == 0x7f || (c >= 0x80 && c < 0xa0)) continue;
            b.append(c);
        }
        return b.toString();
    }

    private static List<String> splitLinesPreserveAll(String s) {
        String trimmed = s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
        String[] parts = trimmed.split("\n", -1);
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) out.add(p);
        return out;
    }

    private static String truncateInline(String s, int budget) {
        int head = budget / 2;
        int tail = budget - head;
        int omitted = s.length() - budget;
        return s.substring(0, head)
                + "\n...[omitted " + omitted + " chars]...\n"
                + s.substring(s.length() - tail);
    }

    /** Fence untrusted remote output so prompt-injection text cannot close or escape the fence. */
    static String fence(String text) {
        String body = (text == null ? "" : text)
                .replace(FENCE_OPEN, "<<< remote-output")
                .replace(FENCE_CLOSE, "remote-output >>>");
        return FENCE_OPEN + "\n" + body + "\n" + FENCE_CLOSE;
    }

    private static String findSensitiveCommandPath(String command) {
        if (command == null || command.isBlank()) return null;
        for (String rawTok : command.strip().split("\\s+")) {
            String tok = stripShellQuotes(rawTok);
            if (!tok.isEmpty() && ChatConsent.isSensitivePath(tok)) return tok;
            int eq = tok.indexOf('=');
            if (eq > 0 && eq + 1 < tok.length()) {
                String rhs = stripShellQuotes(tok.substring(eq + 1));
                if (!rhs.isEmpty() && ChatConsent.isSensitivePath(rhs)) return rhs;
            }
        }
        return null;
    }

    private static String stripShellQuotes(String s) {
        String t = s;
        while (t.length() >= 2 && ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            t = t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static String haltMessage() {
        return "BLOCKED: CODEZAIKU_OPS_HALT is active — all remote mutations are halted. "
                + "Read-only inspection remains available.";
    }

    private static String noAskerMessage(String host) {
        return "DENIED: remote operations on " + host
                + " require interactive confirmation, and no confirmation handler is active for this session.";
    }

    private static String hash12(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
