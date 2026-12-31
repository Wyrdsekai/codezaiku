package org.codezaiku.tools;

import org.codezaiku.exec.Programs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.codezaiku.Config;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.GitOutside;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.exec.Without;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
/**
 * Run a shell command in the project root. Network is ON (RESET §3.4 — let build tools resolve
 * deps live; no offline mode). stderr is merged into stdout; the whole output is returned if it
 * fits, else head+tail are kept so the actual failure marker survives (never a blind tail).
 */
public final class ShellTool implements Tool {
    private static final int CAP = 20_000;
    private static final int STORE_INLINE_CAP = 12_000;
    private static final long TIMEOUT_SEC = Config.getInt("CODEZAIKU_SHELL_TIMEOUT_SEC", 300);
    // A genuinely-long ML step (training / full-dataset generation) legitimately needs minutes, not 300s
    // (CodeML/MLE-bench: 20min–hours). A 300s cap on a ~8min train+generate caused a retrain-every-edit death
    // spiral (fine-tune sv9: 29 timeouts/rewrites, never completed). Heavy commands get a generous cap so a real
    // run completes in one go; quick `python -c` checks keep the short default.
    private static final long HEAVY_TIMEOUT_SEC =
            Config.getInt("CODEZAIKU_SHELL_HEAVY_TIMEOUT_SEC", 1200);
    /** A `timeout N` the model wrote gets this much on top, so its own timeout fires first (exit 124, output kept), not ours. */
    private static final long GRACE_SEC = 10;
    private static final Pattern TIMEOUT_WRAPPER = Pattern.compile(
            "(?:^|[;&|(\\s])timeout\\s+(?:-k\\s+\\S+\\s+)?(?:-s\\s+\\S+\\s+)?(\\d+(?:\\.\\d+)?)([smhd]?)(?=\\s)");
    private final PathScope scope;

    // The model's FIXTURE builds need JDK21; the box default `java` is JDK25 (the CodeZaiku core harness is
    // itself compiled to class-file v69 and RUNS on 25, so we cannot lower system java). gradle 8 / Spring
    // Boot 3.x reject JDK25 ("Unsupported class file major version 69"), and the model's self-generated
    // ./gradlew wrapper picks up system java unless JAVA_HOME is set — so library-api/email-intel-java builds
    // failed every attempt and the run burned out (battery46). provision.sh's shim only covered BARE `gradle`,
    // never ./gradlew. Fix: scope JDK21 to the MODEL's shell here (set JAVA_HOME + prepend its bin for every
    // command the model runs) WITHOUT touching the harness JVM, which stays on 25. Discover the mise JDK21
    // install provision.sh creates; allow an explicit override; null → no change (current behavior).
    private static final String FIXTURE_JAVA_HOME = discoverFixtureJavaHome();

    private static String discoverFixtureJavaHome() {
        String override = Config.get("CODEZAIKU_FIXTURE_JAVA_HOME");
        if (override != null && !override.isBlank()
                && Files.isDirectory(Path.of(override))) {
            return override;
        }
        try {
            Path base = Path.of(
                    System.getProperty("user.home"), ".local/share/mise/installs/java");
            if (!Files.isDirectory(base)) return null;
            try (var s = Files.list(base)) {
                return s.filter(p -> p.getFileName().toString().startsWith("21"))
                        .filter(Files::isDirectory)
                        .map(Path::toString)
                        .sorted().reduce((a, b) -> b)   // highest 21.x
                        .orElse(null);
            }
        } catch (Exception e) {
            return null;
        }
    }

    // The mise shims dir — put it AHEAD of /usr/bin so the model uses the SELF-PROVISIONED toolchain, not
    // stale distro versions. battery59: the model's shell resolved `gradle` to /usr/bin/gradle 4.4.1 (2017,
    // rejects the Spring Boot plugin) instead of mise's gradle 8.14.4 → every Spring Boot Java app failed to
    // build. mise installs the right versions but they only win if its shims lead PATH. General — covers any
    // mise-managed tool (gradle/node/cargo/...) a system copy would otherwise shadow.
    private static final String MISE_SHIMS = discoverMiseShims();

    private static String discoverMiseShims() {
        String override = Config.get("CODEZAIKU_MISE_SHIMS");
        if (override != null && !override.isBlank()
                && Files.isDirectory(Path.of(override))) {
            return override;
        }
        Path shims = Path.of(
                System.getProperty("user.home"), ".local/share/mise/shims");
        return Files.isDirectory(shims) ? shims.toString() : null;
    }

    private final boolean readOnly;
    private volatile Consumer<String> liveOut;
    private volatile OutputStore outputStore;

    public ShellTool(PathScope scope) { this(scope, false); }

    /** Read-only mode (review / investigate): commands that would modify files are refused before running. */
    public ShellTool(PathScope scope, boolean readOnly) {
        this.scope = scope;
        this.readOnly = readOnly;
    }

    /** Stream command output chunks to {@code sink} as they arrive; null keeps output buffered only. */
    public ShellTool liveOutput(Consumer<String> sink) {
        this.liveOut = sink;
        return this;
    }

    /** Save oversized outputs to {@code store} so the model can search/slice via {@code read_output}. */
    public ShellTool outputStore(OutputStore store) {
        this.outputStore = store;
        return this;
    }

    /**
     * Commands that write git STATE, as opposed to reading it. Separate from {@link #RO_WRITE}, which
     * is about touching the working tree at all: a host may be perfectly happy for the agent to edit
     * files while reserving commits, branches and history for a human. Read-only git (`status`, `log`,
     * `diff`, `show`) is deliberately absent — the file ledger depends on those.
     */
    // A flag may carry a VALUE (`git -C /path commit`, `git -c user.name=x commit`), so the
    // pre-verb run allows flag+value pairs, not just bare flags. Without that, `git -C <path> commit`
    // read as ungated — a false negative, and the direction that actually matters here.
    private static final Pattern GIT_WRITE = Pattern.compile(
            "\\bgit\\b(?:\\s+-\\S+(?:\\s+[^-\\s]\\S*)?)*\\s+"
            + "(?:commit|add|rm|mv|checkout|switch|restore|reset|revert|merge|rebase|cherry-pick|"
            + "stash|push|pull|fetch|clean|tag|branch|apply|am|worktree|remote|config|init|clone)\\b",
            Pattern.CASE_INSENSITIVE);

    /** True if {@code cmd} would modify git state (history, index, refs or remotes). */
    public static boolean isGitWrite(String cmd) {
        return cmd != null && GIT_WRITE.matcher(cmd).find();
    }

    /**
     * True if {@code cmd} only READS — the same judgement read-only mode enforces at
     * {@link #execute}, exposed so a consent layer can decide whether to interrupt for it.
     *
     * <p>One pattern, two callers, on purpose. A separate list of "safe commands" in the chat layer
     * would drift from what the tool actually refuses, and the direction it drifts in is the
     * dangerous one: asking about something harmless is an annoyance, while staying silent about
     * something this tool would have blocked is a hole.
     *
     * <p>A blank or absent command is NOT read-only — an unknown shape is treated as mutating.
     */
    public static boolean isReadOnly(String cmd) {
        return cmd != null && !cmd.isBlank() && !RO_WRITE.matcher(cmd).find();
    }

    // Commands that MODIFY files — refused in read-only mode (a review/investigate must not touch
    // the code). Allows redirects to /dev/null, /tmp/, and fd-dups (2>&1); blocks writes to project files.
    private static final Pattern RO_WRITE = Pattern.compile(
            "(?:^|[;&|(]\\s*)(?:rm|mv|cp|tee|touch|mkdir|rmdir|chmod|chown|dd|truncate|ln|patch)\\b"
            + "|\\b(?:sed|perl)\\b[^|]*\\s-i\\b"
            + "|>>?\\s*(?!/dev/null|/tmp/|&)[\\w./~-]"
            + "|\\bgit\\s+(?:commit|checkout|reset|add|apply|stash|rm|mv|push|restore|clean)\\b"
            + "|\\b(?:pip|pip3|npm|yarn|pnpm|apt|apt-get|cargo|go)\\s+(?:install|add|get|build|update|upgrade|remove)\\b",
            Pattern.CASE_INSENSITIVE);

    @Override
    public String name() {
        return "shell";
    }

    @Override
    public String description() {
        return "Run a bash command in the project root and return its exit code + combined output. "
                + "Use for builds, tests, and inspection. A command may run " + TIMEOUT_SEC + "s; one that needs longer "
                + "(a full evaluation, a long test run) gets up to " + HEAVY_TIMEOUT_SEC + "s when you write it as "
                + "`timeout " + HEAVY_TIMEOUT_SEC + " <command>`.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        p.putObject("properties").putObject("command").put("type", "string");
        p.putArray("required").add("command");
        return p;
    }

    // Long-running foreground servers never return — running them here would wedge the loop on
    // the shell timeout. To check a long-running program, run it under a timeout (e.g. `timeout 3 ...`).
    private static final String[] SERVER_STARTS = {
            "bootrun", "spring-boot:run", "gradle run", "gradlew run", "quarkusdev", "quarkus:dev",
            "npm start", "npm run dev", "npm run start", "yarn dev", "yarn start", "pnpm dev",
            "next dev", "vite", "uvicorn", "gunicorn", "flask run", "http.server",
            "manage.py runserver", "rails server", "rails s", "php -s", "serve",
            "node src/server", "node server.js", "node src/app", "node app.js", "node src/index", "node index.js"
    };

    /** Returns the matched foreground server-start token if {@code cmd} starts an unbounded server, else null. */
    static String matchedServerStart(String cmd) {
        if (cmd == null || cmd.isBlank()) return null;
        String lc = cmd.toLowerCase();
        // Only refuse an UNBOUNDED server start. If the model already wrapped it in `timeout`, allow it.
        if (lc.contains("timeout ")) return null;
        // A package INSTALL names server packages as arguments (e.g. `pip install uvicorn`, `npm install vite`)
        // without running them.
        boolean isInstall = lc.contains("pip install") || lc.contains("pip3 install") || lc.contains("uv pip install")
                || lc.contains("uv add") || lc.contains("poetry add") || lc.contains("pipenv install")
                || lc.contains("conda install") || lc.contains("mamba install")
                || lc.contains("npm install") || lc.contains("npm i ") || lc.contains("npm ci")
                || lc.contains("yarn add") || lc.contains("pnpm add") || lc.contains("pnpm install")
                || lc.contains("bun add") || lc.contains("bun install");
        if (isInstall) return null;
        for (String s : SERVER_STARTS) {
            Pattern p = Pattern.compile("(?<![a-z0-9_./-])" + Pattern.quote(s) + "(?![a-z0-9_.-])");
            Matcher m = p.matcher(lc);
            while (m.find()) {
                if ("vite".equals(s)) {
                    String after = lc.substring(m.end()).stripLeading();
                    if (after.startsWith("build") || after.startsWith("optimize") || after.startsWith("--version") || after.startsWith("-v")) {
                        continue;
                    }
                }
                return s;
            }
        }
        return null;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String cmd = args.path("command").asText();
        if (cmd.isBlank()) return "ERROR: empty command";
        if (readOnly && RO_WRITE.matcher(cmd).find())
            return "REFUSED (read-only): this command would modify files. This is a read-only pass — inspect with "
                    + "git diff / grep / cat / read_file only, and report findings instead of editing.";
        String lc = cmd.toLowerCase();
        // SELF/COLLATERAL-KILL protection (environment safety, like the server-start refusal below): the
        // harness IS a java process on a shared box. A model "cleaning up stuck daemons" with a broad
        // process-kill killed the harness JVM mid-run (battery19: ps aux → killall → log ends mid-turn);
        // it could equally hit other users' processes. Refuse interpreter-wide kills; point at the safe
        // tool-specific alternative. Targeted kills (a PID it started, `gradle --stop`) remain allowed.
        Matcher killer = Pattern
                .compile("(?:^|[|;&]\\s*)(?:killall|pkill)\\b[^|;&]*\\b(java|gradle|node|python\\d?|cargo|godot)\\b")
                .matcher(lc.strip());
        if (killer.find()) {
            return "REFUSED: a broad process-kill ('" + killer.group() + "') can kill this coding session "
                    + "itself and unrelated processes on this shared machine. To stop gradle daemons use "
                    + "`gradle --stop`; to stop a process you started, kill its specific PID. Builds and "
                    + "tests here are already time-bounded — stuck processes clean themselves up.";
        }
        boolean timeBounded = lc.contains("timeout ");
        String matchedServer = matchedServerStart(cmd);
        if (matchedServer != null) {
            return "REFUSED: '" + matchedServer + "' starts a long-running server, which would block. "
                    + "Run it under a timeout instead to confirm it starts, e.g. `timeout 5 " + cmd.strip()
                    + "` (it will exit 124 on timeout, which means it started and stayed up). But to "
                    + "verify a WEB API's endpoints, prefer an in-process integration test, not curl.";
        }
        // CRASH-PREVENTION (2026-06-29): a DETACHED heavy step (nohup / trailing &) escapes this tool's timeout
        // AND its kill-on-cleanup → it runs uncapped. That exact pattern (`nohup python train.py &`) accumulated
        // and exhausted host RAM, livelocking the box. Refuse to detach a TRAINING/generation step — foreground
        // only, where the generous heavy timeout + kill-the-whole-tree-on-exit apply.
        String t = lc.strip();
        boolean detached = lc.contains("nohup ") || lc.contains("setsid ") || lc.contains("& disown")
                || (t.endsWith("&") && !t.endsWith("&&"));
        // Only refuse an UNBOUNDED detached run — that's the crash pattern (`nohup python train.py &` ran ~8h
        // uncapped). A TIMEOUT-WRAPPED detached step (`timeout 60 python main.py &`) is runtime-bounded, so it
        // can't run away — and backgrounding-under-timeout is exactly how you boot+test a long-running SERVICE
        // (a service main.py false-matches isHeavyStep; refusing its timeout-wrapped background wedged docs-rag).
        if (detached && isHeavyStep(lc) && !timeBounded) {
            return "REFUSED — run this training / full-dataset step in the FOREGROUND instead (drop the `nohup`/`&`), "
                    + "or wrap it in a `timeout` so it can't run away (`timeout 120 <cmd> &` is fine — it's bounded): "
                    + "heavy steps get a generous " + HEAVY_TIMEOUT_SEC + "s timeout and the harness kills the whole process "
                    + "tree when they end, so a foreground run is safe and bounded. A detached run escapes that timeout and "
                    + "cleanup, so it can grow uncapped and exhaust host memory (it crashed the box once). For fast feedback, "
                    + "validate on a SMALL subset first, and keep training (run once, save the model) separate from inference.";
        }
        // Pre-flight memory guard: if the host is already low on RAM (a prior run didn't free), refuse a NEW heavy
        // step rather than pile on and livelock the machine.
        if (isHeavyStep(lc)) {
            long availMb = hostAvailableMemMb();
            if (availMb >= 0 && availMb < 12000) {
                return "REFUSED — the host is low on memory (" + availMb + " MB available). Let the current run finish "
                        + "and free its memory (heavy runs are killed on timeout), then retry this step. Starting another "
                        + "training/generation run while RAM is this low risks exhausting it and crashing the machine.";
            }
        }
        // Container-exec mode (env-gated): route the command into a Docker container's workdir instead of
        // the host shell. Off by default — see ContainerExec. The drain/timeout logic below is unchanged.
        ProcessBuilder pb;
        if (ContainerExec.active()) {
            pb = Programs.builder(scope.root(), "docker", "exec", "-w", ContainerExec.workdir(),
                    ContainerExec.cid(), "bash", "-lc", cmd).redirectErrorStream(true);
            commandEnv(pb.environment());
        } else {
            // Through the sandbox: the command reads and writes the project and the run's own folders, and the rest of the file
            // system is closed to it. The environment is set before the rules are made, so what it puts on PATH can be read.
            try {
                Sandbox.Launch launch = Sandbox.in(scope.root());
                for (Path extra : scope.allowedDirs()) {
                    launch.read(extra);
                    if (!readOnly) launch.write(extra);
                }
                pb = launch.env(env -> { commandEnv(env); Without.onPath(scope.root(), env); }).named(cmd)
                        .shell(commandLine(scope.root(), cmd))   // installs go to the project's own environment, not the user's
                        .redirectErrorStream(true);
            } catch (Sandbox.NotLaunched e) {
                return e.getMessage();   // the sandbox's own folder stands replaced: the command is refused in a sentence, not run
            }
        }
        // The shell is unscoped, so a `sed -i` or `mv` here writes files the ledger never sees. Rather
        // than flag EVERY shell call (most only read, which would make the incompleteness signal noise),
        // reuse the same pattern the read-only pass uses to recognise a file-mutating command. A match
        // means the run's file list is a LOWER BOUND and the caller should reconcile against git.
        if (!readOnly && RO_WRITE.matcher(cmd).find()) scope.noteShellRan();

        if (!ContainerExec.active()) Sandbox.firstCommand(scope.root());   // a closed network's first command: the Gradle fetch, once
        long startedAt = System.currentTimeMillis();
        if (!ContainerExec.active()) GitDirGuard.commandStarted(scope.root());
        Process proc = pb.start();
        RUNNING.put(proc, scope.root());
        try {
            return waitFor(proc, cmd, lc, scope, startedAt);
        } finally {
            RUNNING.remove(proc);
            CANCELLED.remove(proc);
        }
    }

    /**
     * The line a command of the model runs as: the project environment's prelude, then the stand-ins of the programs the job is without
     * ({@link Without#prefix}) first on PATH, then the command. The stand-ins come after the prelude, which puts the project's own bins
     * first, and inside the line, so that a login shell's profile, which runs before the line, cannot put the programs back in front.
     */
    static String commandLine(Path root, String cmd) {
        return ProjectEnv.jobLine(root, cmd, true);
    }

    /** The commands running now, each with its project, which {@link #stopRunning} ends when a person stops the turn or the program is ended. */
    private static final Map<Process, Path> RUNNING = new ConcurrentHashMap<>();

    /**
     * Ends every command the shell tool is running, with everything each started, at once: a stopped turn leaves nothing running.
     * Until 0.3.21 an interrupt let the command run on to its own end or to the tool's time limit (minutes), and a program that was
     * ended left it running.
     */
    public static void stopRunning() {
        for (Process p : List.copyOf(RUNNING.keySet())) end(p);
    }

    /**
     * Ends the commands the shell tool is running in {@code project}, each with what it started and is still its descendant, and no
     * other: an ACP cancel stops its own session's command, and leaves another session's running. A job's group's holder is never a
     * command's descendant (this program starts it), so none is ended here; what a command left in the group ends with the group.
     */
    public static void stopRunning(Path project) {
        Path root = new PathScope(project).root();   // as a command's scope has it: its real path
        for (Map.Entry<Process, Path> e : List.copyOf(RUNNING.entrySet())) {
            if (!e.getValue().equals(root)) continue;
            // its result says why it ended (another session's prompt in the folder may be the one cancelled); one that has ended by
            // itself already, with its result not yet written, was not ended by the cancel and is not marked
            if (e.getKey().isAlive()) CANCELLED.add(e.getKey());
            end(e.getKey());
        }
    }

    /** The commands {@link #stopRunning(Path)} ended for a cancel: their result says so. */
    private static final Set<Process> CANCELLED = ConcurrentHashMap.newKeySet();

    /** What a command ended by a cancel says, for the model and the person. */
    static final String CANCELLED_NOTE = "\n[note: this command was ended because a prompt working in this folder was cancelled, this one or another "
            + "session's; run it again if it is still needed.]";

    /**
     * The cancel's note for a command's result: only for one the cancel marked while it still ran, and never beside exit 0, which no
     * command that was ended shows (one that ended by itself in the moment between the mark and its end can).
     */
    static String cancelledNote(boolean marked, int exit) {
        return marked && exit != 0 ? CANCELLED_NOTE : "";
    }

    private static void end(Process p) {
        try { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); } catch (RuntimeException ignored) { }
    }

    private String waitFor(Process proc, String cmd, String lc, PathScope scope, long startedAt) throws Exception {
        // Drain stdout in a daemon thread — do NOT readAllBytes() on the main thread, or a process that
        // never exits and never closes stdout (e.g. `godot --headless`, a stray server) blocks the read
        // forever and the timeout below never even applies. (This actually happened: a headless godot ran
        // 4h and wedged the whole loop.) With async drain, the timeout is real.
        Consumer<String> live = this.liveOut;
        OutputStore store = this.outputStore;
        // Keep more buffered output when a scratch store is attached so long build/test logs survive whole for read_output.
        int drainCap = store != null ? 2_000_000 : 200_000;
        StringBuilder sink = new StringBuilder();
        Thread drain = new Thread(() -> {
            // Decode UTF-8 through InputStreamReader so multibyte characters split across pipe reads are not corrupted.
            try (var reader = new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8)) {
                char[] buf = new char[4096];
                int n;
                while ((n = reader.read(buf)) >= 0) {
                    if (n == 0) continue;
                    String chunk = new String(buf, 0, n);
                    synchronized (sink) {
                        sink.append(chunk);
                        if (sink.length() > drainCap) sink.delete(0, sink.length() - drainCap);
                    }
                    if (live != null) {
                        try { live.accept(chunk); } catch (RuntimeException ignored) { /* sink failure must never abort drain */ }
                    }
                }
            } catch (Exception ignored) {
                // process ended / stream closed
            }
        }, "shell-drain");
        drain.setDaemon(true);
        drain.start();

        long timeoutSec = limitFor(lc);
        boolean done = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!done) {
            proc.descendants().forEach(ProcessHandle::destroyForcibly); // kill children too (the godot case)
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
            drain.join(2000);
            synchronized (sink) {
                return "ERROR: command timed out after " + timeoutSec + "s and was killed. "
                        + (isHeavyStep(lc)
                            ? "This training / generation step legitimately takes time and already gets a generous "
                              + "timeout — run it in the FOREGROUND, attached (heavy steps keep the short-timeout cap off "
                              + "and are cleaned up automatically; `nohup`/`&` is refused for them). "
                              + "To make it FIT the budget: validate first on a SMALL subset (a few rows, 1 epoch), "
                              + "SEPARATE training (run ONCE, save the model/adapter to disk) from inference (load the "
                              + "saved adapter — do not retrain every run), and BATCH the generation over all inputs."
                            // NEVER advise `timeout N` here. This text is what a model acts on, and the
                            // old wording ("run it under `timeout N ...`") was followed literally: a host
                            // watched a command killed at the 300s cap come back as `timeout 120 <cmd>`
                            // the very next turn — the harness talked it into guaranteeing failure faster,
                            // then it wandered for the rest of the budget. Say what happened instead.
                            : "The command was still running when the harness's per-command cap of "
                              + timeoutSec + "s expired — this is OUR limit, not a failure of your command, "
                              + "and it may simply need longer. A command that needs more time gets it when you say "
                              + "so: run it as `timeout " + HEAVY_TIMEOUT_SEC + " <the same command>` and the harness waits "
                              + "the full " + HEAVY_TIMEOUT_SEC + "s (the most it allows) instead of " + timeoutSec + "s.")
                        + "\n" + formatOutput(cmd, sink.toString(), store)
                        + (ContainerExec.active() ? "" : GitDirGuard.afterCommand(scope.root()));
            }
        }
        drain.join(2000);
        synchronized (sink) {
            // cwd state echo on every result (SWE-agent/OpenHands/little-coder consensus): the model
            // cannot reliably TRACK that each command starts back at the root — a `cd X && ...` works
            // within its one command and silently "unhappens", which is how nested duplicate trees and
            // materialized absolute paths are born (battery22: three split-brain runs). Say it each time.
            String out = formatOutput(cmd, sink.toString(), store);
            String cwdNote = ContainerExec.active()
                    ? "  [ran in " + ContainerExec.workdir() + " inside the container — every command starts there; cd does not persist]\n"
                    : "  [ran in project root " + scope.root() + " — every command starts there; cd does not persist]\n";
            return "exit=" + proc.exitValue() + cwdNote
                    + out + cancelledNote(CANCELLED.contains(proc), proc.exitValue()) + wrapperFallbackHint(cmd, proc.exitValue(), out)
                    + sandboxNote(!ContainerExec.active() && Sandbox.found().on() && !Sandbox.isFullAccess(scope.root()), proc.exitValue(), out)
                    + (ContainerExec.active() ? "" : Sandbox.refusedNote(scope.root(), startedAt))
                    + (ContainerExec.active() ? "" : RulePaths.noteFor(scope.root(), out))   // a path refused under a link: once, with what opens it
                    + (ContainerExec.active() ? "" : GitOutside.shellNote(scope.root(), cmd))
                    + (ContainerExec.active() ? "" : GitDirGuard.afterCommand(scope.root()));
        }
    }

    /**
     * Point-of-error grounding: a from-scratch tree (this harness's deps-free fixtures, and real fresh
     * checkouts that .gitignore the wrapper jar) often has NO committed `gradlew`/`mvnw` script, so invoking
     * it fails not-found — and a model can FIXATE on it instead of the system tool (battery58 library-api:
     * `./gradlew` 7×, bare `gradle` 0× → task_blocked, while the email-intel-java run that used bare `gradle`
     * built a jar fine). The system `gradle`/`mvn` IS on PATH and JDK21-pinned (env above). Nudge once, at the
     * point of failure — general to any wrapper-less JVM build, not fixture-specific.
     */
    private static String wrapperFallbackHint(String cmd, int exit, String out) {
        if (exit == 0 || cmd == null) return "";
        boolean notFound = exit == 127 || out.contains("No such file")
                || out.contains("command not found") || out.contains("Permission denied");
        if (!notFound) return "";
        if (cmd.contains("./gradlew"))
            return "\n[note: no `gradlew` wrapper exists in this project — run the system `gradle` directly "
                    + "(it is on PATH and pinned to JDK21), e.g. `gradle build`, instead of `./gradlew`.]";
        if (cmd.contains("./mvnw"))
            return "\n[note: no `mvnw` wrapper exists in this project — run the system `mvn` directly "
                    + "(on PATH), instead of `./mvnw`.]";
        return "";
    }

    /** Heavy ML step (training / full-dataset generation) that legitimately needs minutes → the generous timeout.
     *  Matches training commands and running a PIPELINE ENTRY script (python main/train/run/pipeline/generate.py);
     *  quick `python -c "..."` checks do NOT match, so they keep the short default. */
    /**
     * How long this command may run: the time the model asked for in its own `timeout N` (plus a little, so its timeout fires
     * first), up to the heavy cap; else the heavy cap for a training or generation step; else the default.
     *
     * <p>The model's `timeout` used to be ignored: a run wrote `timeout 900 python3 evaluate.py` for a check over forty video clips,
     * the harness killed it at 300 s and told it to "run a smaller slice … and move on" — and it measured one clip at a time for the
     * remaining sixty turns, as did every run after it (2026-09-30). The number the model wrote is its statement of what the
     * command needs.
     *
     * <p>A `timeout N` only ever raises the limit. It bounds the one command it stands in front of, not the line: a loop over
     * forty files with `timeout 20` around each step was stopped at 30 seconds in all, twice in one run (2026-10-02), because the
     * first version of this rule took the 20 as the whole command's time.
     */
    static long limitFor(String lc) {
        long ordinary = isHeavyStep(lc) ? HEAVY_TIMEOUT_SEC : TIMEOUT_SEC;
        long asked = requestedTimeoutSec(lc);
        if (asked <= 0) return ordinary;
        return Math.max(ordinary, Math.min(asked + GRACE_SEC, Math.max(HEAVY_TIMEOUT_SEC, TIMEOUT_SEC)));
    }

    /** The longest `timeout N` in the command, in seconds; 0 when there is none. */
    static long requestedTimeoutSec(String cmd) {
        long most = 0;
        Matcher m = TIMEOUT_WRAPPER.matcher(cmd);
        while (m.find()) {
            double n = Double.parseDouble(m.group(1));
            switch (m.group(2)) {
                case "m" -> n *= 60;
                case "h" -> n *= 3600;
                case "d" -> n *= 86400;
                default -> { }
            }
            most = Math.max(most, (long) Math.ceil(n));
        }
        return most;
    }

    private static boolean isHeavyStep(String lc) {
        if (lc.contains("finetune") || lc.contains("fine_tune") || lc.contains("fine-tune") || lc.contains("sft")
                || lc.contains("peft") || lc.contains("lora") || lc.contains("trainer.train") || lc.contains(".fit(")
                || lc.contains("epoch") || lc.contains("accelerate launch") || lc.contains("torchrun")
                || lc.contains(".generate(") || lc.contains("trainer")) return true;
        return lc.matches(".*python3?\\s+[^\\n]*?(main|train|run|pipeline|generate|infer)\\w*\\.py\\b.*");
    }

    /** Host available RAM in MB (from /proc/meminfo MemAvailable), or -1 if unreadable. Used to refuse a new heavy
     *  step when the box is already memory-starved (prevents the pile-on that livelocked the host). */
    private static long hostAvailableMemMb() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
                if (line.startsWith("MemAvailable:")) {
                    String[] p = line.trim().split("\\s+"); // "MemAvailable:  12345678 kB"
                    return Long.parseLong(p[1]) / 1024;
                }
            }
        } catch (Exception ignore) { /* /proc not available → skip the guard */ }
        return -1;
    }

    private static String formatOutput(String cmd, String raw, OutputStore store) {
        if (store != null && raw.length() > STORE_INLINE_CAP) {
            return store.save(cmd, raw, STORE_INLINE_CAP).preview();
        }
        return clamp(raw);
    }

    private static String clamp(String s) {
        if (s.length() <= CAP) return s;
        int half = CAP / 2;
        return s.substring(0, half) + "\n...[trimmed " + (s.length() - CAP) + " chars]...\n"
                + s.substring(s.length() - half);
    }

    /**
     * What every command the model runs gets on top of the environment it starts from: nothing waits for a person, the
     * toolchains this harness provisioned come first on PATH, and its Java is the one the fixtures build with.
     */
    static void commandEnv(Map<String, String> env) {
        // NON-INTERACTIVE env (field consensus / hang-class prevention): a 9B's command must never block
        // on a TTY prompt — apt/pip "[Y/n]" confirmations, a pager (git log/diff piping to less), git asking
        // for credentials or an editor. In a headless shell those wait forever until our timeout kills them,
        // burning a turn and feeding the repeated-timeout/hang loop. Force every tool non-interactive.
        nonInteractive(env);
        // Self-provisioned mise toolchain ahead of /usr/bin (e.g. gradle 8.14.4, not /usr/bin/gradle 4.4.1).
        // Prepend this FIRST so the JDK21 bin below lands ahead of it — `java`/`javac` → JDK21, while `gradle`
        // (absent from the JDK bin) falls through to the mise shim. `bash -l` re-sources the profile but does
        // not put the shims first reliably in a non-interactive shell, so we set it explicitly.
        if (MISE_SHIMS != null) {
            String path = env.get("PATH");
            if (path == null) path = System.getenv("PATH");
            env.put("PATH", MISE_SHIMS + ":" + (path == null ? "" : path));
        }
        // Pin the model's Java toolchain to JDK21 (see FIXTURE_JAVA_HOME) so ./gradlew + bare java/javac
        // resolve to 21, not the box's JDK25. `bash -l` re-sources the profile but does not touch JAVA_HOME
        // (it's unset there), so this survives; the bin-prepend keeps 21 ahead of /usr/bin for bare `java`.
        if (FIXTURE_JAVA_HOME != null) {
            env.put("JAVA_HOME", FIXTURE_JAVA_HOME);
            String path = env.get("PATH");
            if (path == null) path = System.getenv("PATH");
            env.put("PATH", FIXTURE_JAVA_HOME + "/bin:" + (path == null ? "" : path));
        }
    }

    /**
     * Said after a command that failed on a refusal, where commands are sandboxed: that the refusal is the sandbox's and
     * stays, so the model works inside the project and does not try other ways around it for the rest of its turns.
     */
    static String sandboxNote(boolean sandboxed, int exit, String out) {
        if (!sandboxed || exit == 0 || out == null) return "";
        if (!(out.contains("ermission denied") || out.contains("peration not permitted") || out.contains("EACCES") || out.contains("EPERM")
                || out.contains("mount -t proc"))) return "";
        return "\n[note: commands here run in a sandbox. A command reads and writes the project folder and its own home and temp folders, and "
                + "reads the system's and the toolchains' folders. Other folders, the list of this machine's processes and UNIX-domain "
                + "sockets answer \"permission denied\", and will each time: work inside the project folder. If the task itself needs "
                + "one of them, say so in your summary; the person can open a folder with the sandbox.read setting and sockets with "
                + "sandbox.sockets.]";
    }

    /**
     * The environment of every command the model runs: nothing may wait for a person, and git looks at the workspace.
     *
     * <p>An editor is the prompt the first list missed. {@code git commit} with no {@code -m}, {@code git rebase
     * --continue}, {@code git merge} and {@code crontab -e} open {@code $EDITOR} and wait until the timeout kills them.
     * With {@code true} as the editor the message is left as it is: a merge or a rebase step goes through with its
     * default message, and a bare commit fails at once with "empty commit message", which tells the model to pass
     * {@code -m}. An askpass helper of {@code true} answers a password prompt with nothing, so the command fails
     * instead of waiting, and ssh is told never to ask.
     *
     * <p>{@code GIT_DIR} and its relatives are removed. When CodeZaiku is started from a git hook or a host's wrapper
     * they are set for THAT repository, and every git command the model ran would have acted on it, not on the
     * workspace.
     */
    static void nonInteractive(Map<String, String> env) {
        env.put("CI", "true");
        env.put("DEBIAN_FRONTEND", "noninteractive");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        env.put("PAGER", "cat");
        env.put("PIP_NO_INPUT", "1");
        env.put("GIT_EDITOR", "true");
        env.put("GIT_SEQUENCE_EDITOR", "true");
        env.put("EDITOR", "true");
        env.put("VISUAL", "true");
        env.put("GIT_ASKPASS", "true");
        env.put("SSH_ASKPASS", "true");
        env.put("SSH_ASKPASS_REQUIRE", "never");
        for (String k : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_PREFIX")) env.remove(k);
    }
}
