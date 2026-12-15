package org.codezaiku.verify;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.codezaiku.shape.ProjectFacts;
import org.codezaiku.exec.Descent;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.tools.ProjectEnv;

/**
 * The drive gate's cheap, model-blind "are the project's own tests GREEN right now?" check: resolve the
 * real (split-brain-safe) work dir + the stack's test command from {@link org.codezaiku.shape.ProjectFacts}
 * and run it. No test runner (e.g. godot) or any harness trouble → returns true so a plan item is never
 * blocked on something we can't measure. (Extracted from the deleted mutation gate, which is gone — the
 * 9B cannot satisfy an in-loop mutation gate and the held-out grader is the measurement of record.)
 */
public final class ProjectTests {

    private static final int RUN_BUDGET_MS = 180_000;

    private ProjectTests() {}

    /**
     * True if the project's own tests pass right now (or there's no runner / we can't measure).
     *
     * <p>Note the permissive default: unmeasurable reads as green. That is correct for the in-loop use
     * — never block a plan item on something we cannot measure — and WRONG as a report to a caller,
     * because "no tests exist" would become "tests passed". Anything reporting outward wants
     * {@link #verdict}, which keeps those two apart.
     */
    public static boolean testsGreen(Path projectRoot) {
        Verdict v = verdict(projectRoot);
        return !v.ran() || v.passed();
    }

    /**
     * What the project's test suite actually did, for a caller that reports it.
     *
     * <p>Distinguishes the three outcomes {@link #testsGreen} deliberately collapses: a suite that ran
     * and passed, one that ran and failed, and no measurement at all. A host deciding an outcome from
     * test results needs "we did not look" to be distinct from "nothing failed".
     *
     * @param ran     a real runner executed. False when the stack has no test command, or the attempt
     *                itself failed — never "there were no tests to run".
     * @param passed  meaningful only when {@code ran}.
     * @param passedCount / {@code failedCount} null when the runner's output could not be parsed. Null
     *                is NOT zero: reporting zero for an unparsed count would understate a green suite,
     *                which is exactly the failure this method exists to fix.
     */
    public record Verdict(boolean ran, boolean passed, Integer passedCount, Integer failedCount) {
        public static Verdict notRun() {
            return new Verdict(false, false, null, null);
        }

        /** True when we know how many tests ran, as opposed to only whether the suite was green. */
        public boolean counted() {
            return passedCount != null || failedCount != null;
        }
    }

    /** One run of the project's tests: the verdict, the command that ran, and what it printed. */
    public record Run(Verdict verdict, String command, String output) {
        /** The end of what the tests printed: where a runner names the tests that fail and why. */
        public String outputTail() {
            String o = output == null ? "" : output.strip();
            String[] lines = o.split("\\R");
            String tail = String.join("\n", List.of(lines).subList(Math.max(0, lines.length - 40), lines.length));
            return tail.length() > 3000 ? "…" + tail.substring(tail.length() - 3000) : tail;
        }
    }

    /** Run the project's tests and report what happened, counts included where the runner says so. */
    public static Verdict verdict(Path projectRoot) { return run(projectRoot).verdict(); }

    /**
     * Run the project's tests inside the project's own environment, the one the model's commands run in. They used to run in
     * the person's base environment: a run that had installed its packages into the project's environment and passed its tests
     * there was told its tests fail (a control run on 2026-10-02 was sent back four times over tests that pass).
     */
    public static Run run(Path projectRoot) {
        String command = "", output = "";
        try {
            Path work = findWorkDir(projectRoot);
            String testCmd = ProjectFacts.testCommand(work);
            if (testCmd == null) return new Run(Verdict.notRun(), command, output);
            command = testCmd;
            // OS-level timeout on the command itself — NOT just the Java waitFor below. A model test can
            // hang forever (e.g. `client = TestClient(app)` at module level when the app's startup blocks;
            // an accidental `while True`; a real socket op), and sh()'s readAllBytes() blocks on the open
            // stdout pipe BEFORE waitFor() is ever reached, so the Java-side timeout can never fire. `timeout`
            // guarantees the subtree dies (124 on expiry → not green), so a hung test can't stall the run
            // indefinitely (battery37 py-n2: a module-level TestClient hung the post-task_done verify ~40min).
            //
            // Output is CAPTURED rather than discarded, because the counts are in it.
            // Not a bare `timeout`: macOS ships neither it nor gtimeout, so the wrapper failed with
            // 127 and the caller read that as the SUITE failing — every project on macOS reporting
            // red whether or not it passed. Timeout picks a mechanism that exists on this host.
            int secs = RUN_BUDGET_MS / 1000;
            Sh r = sh(projectRoot, work.toString(), ProjectEnv.jobLine(projectRoot, "", true), Timeout.wrap(secs, testCmd + " 2>&1"));
            output = r.out;
            if (r.exit == -1) return new Run(Verdict.notRun(), command, output);          // we never got to run it
            // A suite that collected NOTHING did not fail — it did not run. pytest exits 5 for "no
            // tests collected", which a plain non-zero check reads as a failing suite, so a project
            // with a manifest and no tests reported `failed` and a host deciding outcomes from test
            // results would mark the task failed for having no tests. Measured, not theorised.
            if (noTestsCollected(r.exit, r.out)) return new Run(Verdict.notRun(), command, output);
            // Nor is an ABSENT RUNNER a failing suite. A stock macOS box has no pytest, so without
            // this every python project there reported red — and the same holds for any Linux box
            // where the runner was never installed. Measured on macOS 26.5.
            if (runnerMissing(r.exit, r.out)) return new Run(Verdict.notRun(), command, output);
            boolean green = r.exit == 0;
            int[] counts = TestCounts.parse(r.out);
            if (counts == null) counts = TestCounts.fromJUnitXml(work);
            Integer passed = counts == null ? null : counts[0];
            Integer failed = counts == null ? null : counts[1];
            return new Run(new Verdict(true, green, passed, failed), command, output);
        } catch (Exception e) {
            return new Run(Verdict.notRun(), command, output);
        }
    }

    /**
     * One run of a check whoever gave the task named ({@code run --check}): the command as written, from the workspace's root, in the
     * project's environment and the sandbox, killed at {@code timeoutSec}. Its verdict is its exit code: 0 passed, any other failed
     * (one the harness could not start, too), with the counts where the output prints them. A run that ran out of time is that, never a
     * failing suite: it gives no verdict ({@link Verdict#notRun}) and {@code timedOut} says so.
     */
    public record Ran(String command, int exit, long seconds, boolean timedOut, Verdict verdict, String output) { }

    public static Ran runCommand(Path projectRoot, String command, int timeoutSec) {
        long start = System.currentTimeMillis();
        int secs = Math.max(1, timeoutSec);
        Sh r;
        try {
            r = sh(projectRoot, projectRoot.toString(), ProjectEnv.jobLine(projectRoot, "", true), Timeout.wrap(secs, command + " 2>&1"), (secs + 20) * 1000L);
        } catch (RuntimeException e) {
            r = new Sh(-1, "");
        }
        long took = (System.currentTimeMillis() - start) / 1000;
        boolean timedOut = r.exit != 0 && (r.exit == 124 || r.exit == 137 || r.exit == 142 ? took >= secs - 1 : took >= secs);
        // judged by its exit code and nothing else: 0 passed, anything else failed, out of time no verdict (the job is failed for it:
        // ResultDocument.statusForCheck, round 13). The excuses read in the
        // output of the command the harness detects (no runner installed, no tests collected) are not the caller's to be given.
        Verdict v;
        if (timedOut) v = Verdict.notRun();
        else {
            int[] counts = TestCounts.parse(r.out);
            v = new Verdict(true, r.exit == 0, counts == null ? null : counts[0], counts == null ? null : counts[1]);
        }
        return new Ran(command, r.exit, took, timedOut, v, r.out);
    }

    /**
     * True when the runner found no tests to run, as opposed to running some and failing.
     *
     * <p>{@code 5} is pytest's "no tests collected". The text checks cover the same condition for
     * runners that exit non-zero without a dedicated code, and are matched case-insensitively because
     * they appear in a summary line whose casing varies by version.
     */
    static boolean noTestsCollected(int exit, String out) {
        if (exit == 5) return true;
        // Same reasoning as runnerMissing: a zero exit means a runner ran this suite to completion,
        // so a phrase from an earlier failed fallback must not turn it into "nothing was measured".
        if (exit == 0) return false;
        if (out == null) return false;
        String o = out.toLowerCase(Locale.ROOT);
        return o.contains("no tests ran")
                || o.contains("collected 0 items")
                || o.contains("no tests found")
                || o.contains("no tests were found");
    }

    /**
     * True when the test RUNNER itself could not be found, as opposed to tests failing.
     *
     * <p>Deliberately narrow. Broad markers like "no such file or directory" also appear in the output
     * of tests that genuinely fail while opening a missing fixture, and swallowing those would turn a
     * real red suite into "untested" — the direction that hides a defect rather than merely
     * under-reporting one.
     */
    static boolean runnerMissing(int exit, String out) {
        // A suite that EXITED ZERO ran, whatever the noise above it says. The test command tries
        // several interpreters in a `||` chain, so the ones that do not exist print "command not
        // found" on the way to the one that works — on Windows `python3` always does, right before
        // `python` succeeds. Scanning the whole output without this check classified a GREEN suite
        // as "no runner installed" and reported it as no measurement at all.
        if (exit == 0) return false;
        if (exit == 127) return true;                       // the shell could not find the command
        if (out == null) return false;
        String o = out.toLowerCase(Locale.ROOT);
        return o.contains("no module named pytest")
                || o.contains("no module named unittest")
                || o.contains("command not found")
                || o.contains("is not recognized as an internal or external command");
    }

    private static final List<String> MANIFESTS = List.of(
            "build.gradle", "build.gradle.kts", "pom.xml", "package.json", "Cargo.toml",
            "requirements.txt", "pyproject.toml", "setup.py");

    /** Deepest dir holding a recognized build manifest (so we run in the REAL project, not a split-brain stub). */
    private static Path findWorkDir(Path root) {
        Path best = root;
        int bestDepth = -1;
        // walked by descent on open folders, no link followed (Descent): the folder chosen is one of the project's own
        for (Path p : Descent.filesIn(root, root, d -> !notVendor(d.getFileName()), 8, Integer.MAX_VALUE)) {
            if (!notVendor(p)) continue;
            if (!MANIFESTS.contains(p.getFileName().toString())) continue;
            int d = p.getNameCount();
            if (d > bestDepth) { bestDepth = d; best = p.getParent(); }
        }
        return best;   // nothing found → the root
    }

    private static boolean notVendor(Path p) {
        for (Path seg : p) {
            String s = seg.toString();
            if (s.equals(".venv") || s.equals("venv") || s.equals("node_modules") || s.equals(".git")
                    || s.equals("build") || s.equals("dist") || s.equals("target") || s.equals("__pycache__")) return false;
        }
        return true;
    }

    private record Sh(int exit, String out) {}

    private static Sh sh(String cwd, String command) { return sh(cwd, "", command); }

    /** {@code prelude}: the shell text that switches the project's environment on, or nothing. */
    private static Sh sh(String cwd, String prelude, String command) { return sh(Path.of(cwd), cwd, prelude, command); }

    /** {@code project}: the folder the command is sandboxed to; {@code cwd}: the folder in it that the tests start in. */
    private static Sh sh(Path project, String cwd, String prelude, String command) { return sh(project, cwd, prelude, command, RUN_BUDGET_MS + 20_000L); }

    private static Sh sh(Path project, String cwd, String prelude, String command, long waitMs) {
        try {
            // The working directory is set on the PROCESS, never with a `cd` inside the command string.
            // On Windows `bash` resolves to C:\Windows\System32\bash.exe — the WSL launcher — whenever
            // WSL is installed, and a Windows-style path does not exist inside WSL. `cd 'C:\Users\...'`
            // then failed with exit 1 and "No such file or directory", which is neither 127 nor "command
            // not found", so runnerMissing() did not fire: the oracle reported ran=true with NO counts,
            // turning a passing suite into testsPassed=0 / status=failed. ProcessBuilder's directory is
            // translated by the launcher, which is why the model's own ShellTool never hit this.
            Sandbox.firstCommand(project);               // a closed network's first command: the Gradle fetch, once
            Process p = Sandbox.in(project).shell(prelude + "( " + command + " )")
                    .directory(new File(cwd))
                    .redirectErrorStream(true).start();
            // the limit from its start, its output read on a thread, what holds its output ended past it (ProgramOutput): a test that left
            // a process holding the output (a server, a watcher) after `timeout` ended the command no longer holds the run
            ProgramOutput.Read r = ProgramOutput.within(p, waitMs);
            if (r.cutOff() && r.exit() < 0) return new Sh(124, r.text());
            return new Sh(r.exit(), r.text());
        } catch (Exception e) {
            return new Sh(-1, "");
        }
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
