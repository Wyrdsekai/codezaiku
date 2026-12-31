package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every place in the main sources that starts a process, counted, beside {@link FileActsByPathTest}. A process builder made directly
 * ({@code new ProcessBuilder}, {@code Runtime.exec}, {@code startPipeline}) is allowed in two classes only: {@link Programs}, the one
 * finder of the programs this program starts outside the sandbox (found where no job writes, run by the full real path found, with
 * a PATH from which those folders are left out), and {@link Sandbox}, the sandbox's own launch. Every other start goes through the
 * finder ({@code Programs.builder}, {@code Programs.jobShell}, {@code GitRemotes.run}), and each class that does so is
 * in {@link #OUTSIDE} with how many such starts it has, what it runs and why that is safe. A command started in the sandbox
 * ({@code Sandbox.in(...)}) is not counted: it runs with the job's rules.
 */
class ProcessStartsTest {

    static final Pattern DIRECT = Pattern.compile(
            "\\bnew\\s+ProcessBuilder\\s*\\(|\\bRuntime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec\\s*\\(|\\.\\s*startPipeline\\s*\\(|\\bProcessBuilder\\s*::\\s*new\\b");
    static final Pattern THROUGH_THE_FINDER = Pattern.compile(
            "\\bPrograms\\s*\\.\\s*(builder|builderForThisProgram|jobShell)\\s*\\(|\\bGitRemotes\\s*\\.\\s*run\\s*\\(");

    /** The two classes that may make a process builder themselves, and why. */
    static final Map<String, String> DIRECTLY = Map.of(
            "org.codezaiku.exec.Programs", "the finder: the one process builder for a program outside the sandbox, by the full real path found where no job writes",
            "org.codezaiku.exec.Sandbox", "the sandbox's own launch: its launcher (python at a system path or found by Programs; /usr/bin/sandbox-exec) applies the job's rules before the command runs; on macOS, where a job has no group, perl found by Programs before it, which gives the launch a session of its own and its keeper (JobGroup.LEAD); with no sandbox, a job's command as the job gives it");

    record Outside(int starts, String runs) { }

    static final Map<String, Outside> OUTSIDE = new TreeMap<>();

    static void outside(String cls, int starts, String runs) { OUTSIDE.put(cls, new Outside(starts, runs)); }

    static {
        outside("org.codezaiku.FamiliarMain", 2,
                "`cargo build` for the mem-test verb in a folder the person names, and the person's editor for `config edit`: verbs the person runs, the programs found where no job writes");
        outside("org.codezaiku.ModelServer", 4,
                "the model verbs (docker, systemctl or launchctl, curl, the proxy's starter), no job running, each found where no job writes");
        outside("org.codezaiku.ResearchZoshoInstall", 6,
                "the install command: tar, powershell on Windows, and the installed researchzosho, found where no job writes (a researchzosho a job put on the PATH is not the installed one)");
        outside("org.codezaiku.ResearchZoshoUpdate", 1,
                "researchzosho's own update, the installed one found where no job writes");
        outside("org.codezaiku.AutoUpdate", 1,
                "the update process: this program's own Java on its own class path, through perl or setsid from a system folder; on Windows powershell, found where no job writes, which starts the install's own launcher");
        outside("org.codezaiku.SelfUpdate", 2,
                "tar for an update of this program, found where no job writes, and the new version's own launcher in the install folder, started once before the install names it");
        outside("org.codezaiku.Setup", 1,
                "registering CodeZaiku with another program the person has (claude, codex and the like) at setup, found where no job writes");
        outside("org.codezaiku.analyze.AnalyzeGit", 1,
                "read-only git metadata/log/blame/diff/status and safe remote clone into ~/.codezaiku/analysis/clones with core.hooksPath=/dev/null, core.symlinks=false, protocol.file.allow=never, and GIT_TERMINAL_PROMPT=0; git found where no job writes");
        outside("org.codezaiku.analyze.SpecBuildRunner", 1,
                "this program's own Java (its full path) launching isolated `codezaiku run --output-format json` subprocesses per milestone in `codezaiku analyze build`");
        outside("org.codezaiku.chat.ChatRepl", 2,
                "git config on the committer's file in ~/.codezaiku/sandbox and the person's global name and email: git found where no job writes, nothing of a project's read");
        outside("org.codezaiku.drive.aws.AwsCredentials", 1,
                "the AWS command line for the person's profile's credentials (CODEZAIKU_AWS_CLI or aws), found where no job writes");
        outside("org.codezaiku.exec.GitDirGuard", 6,
                "git config on its own copies of the git settings, and its helper: python -I -S (no PYTHON* variable, no folder of the script's or the working folder's, no site) from a system path or found where no job writes, the helper CodeZaiku's own in ~/.codezaiku/sandbox; the same helper's search for .git names at any depth, which opens nothing but folders; the same helper working out where the project's links and .git files lead (links read, never followed, a .git file read without following a link or blocking), and reading a git folder outside the project that one leads to");
        outside("org.codezaiku.exec.GitHubCli", 1,
                "gh, found for the job where no job writes, in CodeZaiku's own empty folder, its prompts, pager, browser and update notices off");
        outside("org.codezaiku.exec.GitOutside", 10,
                "git on the repository CodeZaiku keeps outside the project (~/.codezaiku/git), found where no job writes; the project's hooks and file monitor are not run");
        outside("org.codezaiku.exec.GitRemotes", 1,
                "its runner of git and gh: the program as git() and gh() found it where no job writes, the PATH cleaned the same way");
        outside("org.codezaiku.exec.JobGroup", 4,
                "the holder of a job's group: the sandbox's python (a system path, or found where no job writes) with CodeZaiku's own helper from ~/.codezaiku/sandbox, which makes the group's namespaces and runs nothing of the job's; and on macOS, where a job has no group, ps -E to find the processes that carry the job's tag, ps to see where the launches' keepers are, and perl with a program of its own text (getsid on the numbers ps gave) to see each process's session, each found where no job writes");
        outside("org.codezaiku.exec.NetProxy", 1,
                "the sandbox's python (a system path, or found where no job writes) keeping a closed network's proxy, with the helper from ~/.codezaiku/sandbox");
        outside("org.codezaiku.exec.RemoteOutside", 1,
                "ssh, rsync, and scp for remote hosts explicitly attached by the user, found where no job writes and launched from a neutral empty folder with stdin detached via setsid on Linux");
        outside("org.codezaiku.exec.UvPython", 1,
                "uv, found for the job where no job writes, run in a new empty folder of its own with the PATH cleaned (what it installs, and where, is row 21)");
        outside("org.codezaiku.gate.BehaviorDoorGate", 1,
                "fuser -k on the gate's own port, the gate verb, found where no job writes, no shell between");
        outside("org.codezaiku.mcp.McpClient", 1,
                "an MCP server the host configured, its program found where no job writes (one named by a path is taken only outside every such folder)");
        outside("org.codezaiku.mcp.McpJobs", 1,
                "this program's own Java (its full path) for a job of the MCP server, under setsid or perl found where no job writes");
        outside("org.codezaiku.ops.Procs", 1,
                "ops: a host's program (ssh, docker, systemctl and the like), found where no job writes; ops' own commands run outside the sandbox by design, behind its guards");
        outside("org.codezaiku.subagent.WorktreePool", 1,
                "git worktree/status/diff/merge/branch on isolated ~/.codezaiku/worktrees checkouts with GitFolders.SAFE (core.hooksPath=/dev/null, no fsmonitor, no prompts); git found where no job writes");
        outside("org.codezaiku.tools.ContainerExec", 1,
                "docker exec into the container the person configured (container mode), docker found where no job writes");
        outside("org.codezaiku.tools.ShellTool", 1,
                "docker exec into the container the person configured (container mode), docker found where no job writes");
        outside("org.codezaiku.ui.BrowserAudit", 1,
                "headless Chromium/Chrome/Edge over loopback DevTools Protocol with isolated temp profile and localhost-only host-resolver rules for agent calls; browser found where no job writes");
        outside("org.codezaiku.verify.BootCheck", 1,
                "ss to see who listens on the boot's port and fuser to free it, found where no job writes, no shell between");
    }

    record Counts(int direct, int finder) { }

    static Map<String, Counts> counted() throws IOException {
        Map<String, Counts> out = new TreeMap<>();
        Path main = Path.of("src/main/java");
        try (Stream<Path> w = Files.walk(main)) {
            for (Path f : w.filter(p -> p.toString().endsWith(".java")).toList()) {
                String c = FileActsByPathTest.code(Files.readString(f));
                int d = 0, t = 0;
                for (Matcher m = DIRECT.matcher(c); m.find(); ) d++;
                for (Matcher m = THROUGH_THE_FINDER.matcher(c); m.find(); ) t++;
                if (d + t > 0) out.put(main.relativize(f).toString().replace('\\', '/').replaceAll("\\.java$", "").replace('/', '.'), new Counts(d, t));
            }
        }
        return out;
    }

    @Test
    void everyProcessThisProgramStartsIsTheSandboxsOwnLaunchOrGoesThroughTheFinder() throws IOException {
        Map<String, Counts> now = counted();
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, Counts> e : now.entrySet()) {
            String c = e.getKey();
            if (e.getValue().direct() > 0 && !DIRECTLY.containsKey(c))
                wrong.add(c + " makes a process builder itself " + e.getValue().direct() + " time(s): start it through Programs, which finds the program where no job writes");
            if (DIRECTLY.containsKey(c)) continue;
            Outside o = OUTSIDE.get(c);
            int t = e.getValue().finder();
            if (t > 0 && o == null) wrong.add(c + " starts a program outside the sandbox " + t + " time(s) and is not listed with what it runs and why that is safe");
            else if (o != null && o.starts() != t) wrong.add(c + " starts a program outside the sandbox " + t + " time(s), the list says " + o.starts()
                    + ": read what changed, and say it in the list");
        }
        for (String c : OUTSIDE.keySet()) if (!now.containsKey(c)) wrong.add(c + " is listed and starts nothing outside the sandbox: take it off the list");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    void theScannerSeesWhatItLooksFor() {
        assertTrue(DIRECT.matcher(FileActsByPathTest.code("Process p = new ProcessBuilder(cmd).start();")).find());
        assertTrue(DIRECT.matcher(FileActsByPathTest.code("Runtime.getRuntime().exec(new String[]{\"git\"});")).find());
        assertTrue(DIRECT.matcher(FileActsByPathTest.code("ProcessBuilder.startPipeline(list);")).find());
        assertTrue(THROUGH_THE_FINDER.matcher(FileActsByPathTest.code("Programs.builder(null, \"git\", \"status\")")).find());
        assertTrue(!DIRECT.matcher(FileActsByPathTest.code("// new ProcessBuilder(cmd) in a comment")).find());
        assertTrue(!DIRECT.matcher(FileActsByPathTest.code("String s = \"new ProcessBuilder(x)\";")).find());
    }
}
