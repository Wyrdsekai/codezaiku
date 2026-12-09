package org.codezaiku.tools;

import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Fast, dependency-free syntax check run right after a write/edit, fed back IN the tool result
 * (the opencode LSP-in-edit pattern) so the loop self-corrects on the next turn instead of
 * discovering the error later at the gate. Honest feedback, not an interceptor — the write still
 * happened; we just report what's wrong.
 *
 * <p>Python (its own {@code compile}, in memory) and JS ({@code node --check}) only: these need no project deps.
 * Java/Rust/etc. need the build to compile, which the behavior-door gate already runs.
 */
public final class SyntaxCheck {
    private SyntaxCheck() {
    }

    /** Python's compile of one file, writing nothing: the error as py_compile prints it, exit 1. */
    static final String COMPILE_ONLY = "import sys, traceback\n"
            + "try:\n"
            + "    compile(open(sys.argv[1], 'rb').read(), sys.argv[1], 'exec')\n"
            + "except (SyntaxError, ValueError) as e:\n"
            + "    sys.stderr.write(''.join(traceback.format_exception_only(type(e), e)))\n"
            + "    sys.exit(1)\n";

    /** Returns "" if clean/unsupported/unavailable, else a cause-first error block to append. */
    public static String check(PathScope scope, String relPath) {
        if (ContainerExec.active()) return "";   // container-exec mode: host-side compile check is meaningless
        String lc = relPath.toLowerCase();
        Path root = scope.root();
        Path file;
        try {
            file = scope.resolve(relPath);
        } catch (RuntimeException e) {
            return "";
        }
        try { if (!scope.isRegularFile(file)) return ""; }   // by descent (PathScope): the check runs in the sandbox on what stands there
        catch (RuntimeException e) { return ""; }

        List<String> cmd;
        if (lc.endsWith(".py")) {
            Path venvPy = root.resolve(".venv/bin/python");
            String py = Files.isExecutable(venvPy) ? venvPy.toString() : "python3";
            // compiled in memory, as py_compile does it, with its message on a syntax error: py_compile writes the compiled file into
            // __pycache__/ beside the source, which put a folder into the project that nobody asked for (it showed in git status)
            cmd = List.of(py, "-c", COMPILE_ONLY, file.toString());
        } else if (lc.endsWith(".js") || lc.endsWith(".cjs") || lc.endsWith(".mjs")) {
            cmd = List.of("node", "--check", file.toString());
        } else {
            return ""; // the gate's real build covers Java/Rust/etc.
        }

        try {
            Process p = Sandbox.in(root).command(cmd).redirectErrorStream(true).start();
            // fifteen seconds from its start, what holds its output ended past it (ProgramOutput): a checker that waits (on a file swapped
            // for a named pipe after it was looked at, or a project's interpreter that hangs) is said, and the edit stands
            ProgramOutput.Read r = ProgramOutput.within(p, 15_000);
            if (r.cutOff()) return "\n(the syntax check of this file did not end within 15 seconds and was stopped, so it was not checked)";
            if (r.exit() == 0) return "";
            String err = r.text().strip();
            if (err.length() > 1500) err = err.substring(err.length() - 1500);
            return "\n⚠ SYNTAX ERROR — fix this before continuing:\n" + err;
        } catch (Exception e) {
            return ""; // checker not installed → silently skip; the gate still catches it
        }
    }
}
