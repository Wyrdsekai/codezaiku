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
 * The classes that act on a file by its path, counted in the main sources: a read, a write, a listing, a walk, a copy, a move, a removal,
 * a making, a look at what stands at a name ({@code exists}, {@code isRegularFile}, {@code size}, its attributes), a link's text, a real
 * path, a {@code File} or a stream or channel opened on one. Every class that does is in {@link #MAY}, with how many such calls it has
 * and why it may: everything else acts through {@link Descent}, {@code PathScope}'s acts, or a command run in the sandbox.
 *
 * <p>A call added to a class, or a class that begins to act by path, fails this test until the list says why: what a job's commands
 * write (the project, its git folders, the job's own folders under {@code ~/.codezaiku/envs}, the shared memory folder, the folders the
 * person's {@code sandbox.write} lists) is not to be acted on by its path by this program, which no sandbox confines. A look that only
 * counts ("stats only") is a reason only where nothing of its answer reaches the model, the run's document or a decision a job could
 * want to steer.
 */
class FileActsByPathTest {

    static final Pattern ACT = Pattern.compile(
            "\\bFiles\\s*\\.\\s*(read\\w*|write\\w*|newBuffered\\w*|newInputStream|newOutputStream|newByteChannel|newDirectoryStream|lines|list|walk\\w*"
            + "|find|copy|move|delete\\w*|create\\w*|size|exists|notExists|isRegularFile|isDirectory|isSymbolicLink|isExecutable|isReadable"
            + "|isWritable|isHidden|isSameFile|mismatch|readAttributes|getAttribute|setAttribute|getLastModifiedTime|setLastModifiedTime"
            + "|getPosixFilePermissions|setPosixFilePermissions|getOwner|setOwner|getFileStore|probeContentType|getFileAttributeView)\\b"
            + "|\\bFiles\\s*::\\s*\\w+"
            + "|::\\s*toFile\\b|::\\s*toRealPath\\b"
            + "|\\.toRealPath\\s*\\("
            + "|\\.toFile\\s*\\(\\s*\\)"
            + "|\\bnew\\s+(FileInputStream|FileOutputStream|FileReader|FileWriter|RandomAccessFile|File|ZipFile|JarFile)\\s*\\("
            + "|\\b(FileChannel|AsynchronousFileChannel)\\s*\\.\\s*open\\s*\\("
            + "|\\bBodyHandlers\\s*\\.\\s*ofFile\\w*\\s*\\("
            + "|\\bRedirect\\s*\\.\\s*(to|from|appendTo)\\s*\\(");

    /** A class that may act by path: how many such calls it has, and why. */
    record May(int calls, String why) { }

    static final Map<String, May> MAY = new TreeMap<>();

    static void may(String cls, int calls, String why) { MAY.put(cls, new May(calls, why)); }

    static {
        may("org.codezaiku.Config", 17,
                "the settings files and CodeZaiku's home folder: ~/.codezaiku, ~/.codeplane, the person's config file, /etc/codezaiku");
        may("org.codezaiku.FamiliarMain", 34,
                "verbs' own files: the settings, files the person names (a goal, a value, ops out and audit, a patch outside the project), ~/.codezaiku/web, the ~/.cargo registry, knowledge packs, a review base's spelling, a SARIF file outside the folders jobs write (a link at its name refused), the project root's own names for reverse, the working folder of a build verb; four snapshot helpers no one calls");
        may("org.codezaiku.Gpu", 9,
                "/sys and /dev: what cards the machine has, and for an AMD device whether the kernel names the maker of its memory (a card) or not (graphics in the processor)");
        may("org.codezaiku.Install", 2,
                "looks for the install's own card folders, and for the program's own source tree when it runs from one (its settings.gradle.kts), never the working folder");
        may("org.codezaiku.ModelServer", 122,
                "the model verbs and user-approved chat local-model management: ~/.codezaiku/model (including multi-model run-cz-*.sh scripts, shut-in checks, rollback, and config.yaml), ~/models (.gguf discovery and downloads), the service unit, ~/.researchzosho/config, its own temporary files, and a .gguf file the person names");
        may("org.codezaiku.Models", 1,
                "the key file the person names on the command line");
        may("org.codezaiku.ResearchZoshoInstall", 31,
                "the install command, no job running: ~/.codezaiku, ~/.local (or RESEARCHZOSHO_PREFIX) and a temporary folder of its own");
        may("org.codezaiku.AutoUpdate", 29,
                "the automatic update, beside a job or not: ~/.codezaiku's own update files and logs (a job writes only under ~/.codezaiku/envs), the in-use mark in the folder of the version that runs, the null device, and the system folders perl and setsid are looked for in; the lines still to be told read without being taken, and taken out of the news once told (Notice)");
        may("org.codezaiku.Notice", 15,
                "the one line for the person and the project's message: ~/.codezaiku/notice (the message as fetched, kept only when it passed every check), notice-read and notice-told (what was read, and said where on which day), each read and written by this program only, never by a job, and never with anything of a project in it");
        may("org.codezaiku.SelfUpdate", 98,
                "the update, by command or by itself: the install folder with the versions it keeps and its own launchers, ~/.codezaiku's update files (the day's check: its state file release-check and its lock), a temporary folder of its own for the new version's first start, and looks at the web app's accounts file, dpkg's list and the container marks at the root");
        may("org.codezaiku.InstallCount", 11,
                "the install count: ~/.codezaiku/install-id and install-count (the random id, and when the notice was shown, what the site took, when an id was tried, DO_NOT_TRACK seen), written whole and moved over, owner-only, by this program only; nothing of a project");
        may("org.codezaiku.Setup", 1,
                "the program's own launcher, at setup");
        may("org.codezaiku.acp.AcpServer", 2,
                "the folder an ACP client names, looked at when its session begins, before any job; the console's own stream, which is no path");
        may("org.codezaiku.analyze.AnalysisStore", 25,
                "~/.codezaiku/analysis (owner-only 0700/0600 atomic snapshots, lenses, exports, checkpoints, latest-run resume lookup, cross-repo topology registry.json, mtime-checked LRU cache, and workspace/commit lookup); user-requested --out / --export-context files with symlinks refused; and checking whether a user-named target folder exists");
        may("org.codezaiku.analyze.AnalyzeGit", 2,
                "~/.codezaiku/analysis/clones/<slug> for safely cloning remote git URLs with hooks, symlinks, and file:// protocol disabled");
        may("org.codezaiku.analyze.SpecBuildRunner", 27,
                "reads user-named rebuild-spec.json / milestone markdown files (including skill-matching prompt reads), manages owner-only 0700/0600 build ledgers and materialized prompts under ~/.codezaiku/analysis/builds, and ensures the user-named target workspace folder exists before launching sandboxed milestone jobs");
        may("org.codezaiku.chat.ChatConsent", 8,
                "the consent lists in ~/.codezaiku/chat; canonicalizing paths (exists, toRealPath, readSymbolicLink) so escaping symlinks cannot bypass outside-root or sensitive-path prompts; and whether a file a command names exists, which only chooses whether the person is asked");
        may("org.codezaiku.chat.ChatJournal", 19,
                "the undo copies in the chat store (~/.codezaiku/chat/<project id>), which no job writes, with POSIX 0700/0600 permissions and canonical pre-image capture/restore for outside-root files and escaping symlinks during session full-access mode; in-project files go by descent");
        may("org.codezaiku.chat.ChatLogs", 1,
                "the chat's log in ~/.codezaiku/chat/<project id>/logs");
        may("org.codezaiku.chat.ChatMemory", 9,
                "the chat's memory in ~/.codezaiku/chat/<project id>");
        may("org.codezaiku.chat.ChatRepl", 12,
                "~/.codezaiku's own files (the web projects, the committer's git settings, the research jobs read), the folder the person names to /switch or /add-dir (--add-dir, canonicalized to refuse roots, home, system and sensitive dirs), and a .git folder above the project, where no job writes");
        may("org.codezaiku.chat.ChatSession", 22,
                "the sessions in ~/.codezaiku/chat/<project id> (.md, .log.jsonl, and atomic temp-to-final .messages.jsonl): the id is read by descent, taken only as a plain name, once per process, so no job moves the store");
        may("org.codezaiku.chat.ChatTasks", 6,
                "the background tasks' logs in the chat store, a folder no task may write but its own log: each made new by this program, what stood at its name removed as itself, its end read with no link followed");
        may("org.codezaiku.chat.SessionArchive", 10,
                "the chat store (a link in it left out) and the archive the person names, a link at its name refused");
        may("org.codezaiku.chat.SessionMedia", 3,
                "reads a user-named local image file exclusively for the explicit CLI /image slash command (bounded to 4 MiB and magic-byte validated; never invoked by model tools)");
        may("org.codezaiku.chat.WebAccounts", 10,
                "~/.codezaiku/web (or CODEZAIKU_WEB_DIR): the accounts and their secret");
        may("org.codezaiku.chat.WebChat", 12,
                "~/.codezaiku/web, the chat store's transcripts, and a folder the person names");
        may("org.codezaiku.drive.JobLine", 10,
                "~/.codezaiku/line: the queue of a shared model server, its own records looked at with no link followed");
        may("org.codezaiku.drive.OpenRouterProviders", 4,
                "~/.codezaiku/openrouter-providers.json");
        may("org.codezaiku.drive.Spend", 4,
                "~/.codezaiku/spend.jsonl");
        may("org.codezaiku.drive.anthropic.Claude", 2,
                "a dump folder the person names in CODEZAIKU_CLAUDE_DUMP, for debugging");
        may("org.codezaiku.drive.aws.Bedrock", 2,
                "a dump folder the person names in CODEZAIKU_BEDROCK_DUMP, for debugging");
        may("org.codezaiku.exec.Descent", 38,
                "it is Descent itself: a settled folder held, a link's text read, a copy's file in CodeZaiku's own folder written or read as a stream (and its identity, to tell a copy onto the same file), and the same acts on the path where acts do not go by descent (no sandbox, or Windows: a copy onto the same file told by the path, a rename by the path)");
        may("org.codezaiku.exec.GitDirGuard", 48,
                "its copies and helpers in ~/.codezaiku, and its records in ~/.codezaiku/git-guard (what it left in each project, and the mark of settings it could not check, with the places its search could not reach), each written beside its name and moved into place; on the project's git places only looks with no link followed at the name, whose answer only decides whether its own link-refusing look runs again, whether git's lock beside the settings still stands while it waits for it to be let go, and, for a git folder in the project that a link leads to, whether its folder was there when the job began (its inode), which decides whether the end's look reads it as one made during the job; and, on the way along a path a person's git setting names, whether each step is a link, which decides only whether the line names the link (what is read is read by the helper, with no link followed)");
        may("org.codezaiku.exec.ProgramOutput", 4,
                "/proc only, as links: which pipes a program it waits for holds at its output, and, once that program has ended with its output still held, which processes hold them, to end them");
        may("org.codezaiku.exec.GitFolders", 15,
                "the project's .git and the git folders it names, looked at with no link followed as the job's folders are settled; their small files read by descent from their own folder held open");
        may("org.codezaiku.exec.GitOutside", 25,
                "~/.codezaiku/git (the repository kept outside, its template, hooks and records) and the person's own hooks folder");
        may("org.codezaiku.exec.GitRemotes", 7,
                "a copy, in ~/.codezaiku/git, of the project's git settings made from a read by descent, for git to read; CodeZaiku's own empty folder");
        may("org.codezaiku.exec.HostFleet", 7,
                "~/.codezaiku/hosts.json: named compute-fleet profiles, GPU thermal caps, and explicit user-approved safe command-prefix allowlists, written atomically owner-only (0600)");
        may("org.codezaiku.exec.GradleDistribution", 24,
                "its staging folder in ~/.codezaiku/sandbox/staging, removed whatever happens, from which a sandboxed command places Gradle; in the job's cache only a look whether Gradle is in place, which only decides a fetch");
        may("org.codezaiku.exec.NetProxy", 12,
                "~/.codezaiku/sandbox (the proxy's socket and its record), or a temporary socket folder of its own, checked to be its own");
        may("org.codezaiku.exec.JobGroup", 17,
                "reads /proc only, never a project's file, every file of it as bytes (procText): which processes are in a job's PID namespace (their ns/pid link, or its device and inode compared with the namespace this program holds, their stat for their name, parent and start time); the group's PID namespace held open from its first process's /proc entry (ns/pid), that entry's link and identity read before and after the open; the first process's ns/pid link read before and after a look where the namespace could not be held, and, where a job has no group, which carry its tag (their stat, then their environ); a process's start time again before it is signalled, and whether it is a zombie (its stat); and whether this system has /proc. On macOS the record of a job's launches in ~/.codezaiku/sandbox/groups, which no job writes: its folder made, read at the job's end, removed; and whether macOS's own perl, /usr/bin/perl, a system folder no job writes, is there to lead a launch");
        may("org.codezaiku.exec.Programs", 18,
                "the finder: looks at the programs on the person's PATH and their real paths, every folder a job writes left out before the look (so no job steers which one runs), and the entries of a PATH folder to see a link that leads into such a folder; the record of the projects jobs have run in, ~/.codezaiku/jobs-ran-in, which no job writes (made, written by rename, read); the names of the folders in ~/.codezaiku/envs, once, to start that record");
        may("org.codezaiku.exec.RemoteOutside", 17,
                "its own harness folders only: remote-undo backups in the chat store (0700/0600), SSH ControlMaster sockets in ~/.codezaiku/remote/m (or /tmp fallback verified non-symlink, owner-only 0700 via NOFOLLOW_LINKS), the neutral empty cwd, remote-audit.jsonl, CODEZAIKU_OPS_HALT_FILE, /usr/bin/setsid, and /dev/null");
        may("org.codezaiku.exec.RemoteTarget", 2,
                "reads ~/.ssh/config for local slash-command tab completion of SSH host aliases only, never exposed to the model");
        may("org.codezaiku.exec.RulePaths", 11,
                "the walk that refuses a link inside a folder jobs write (no link followed), writeOwnFile (a new name renamed into place), and looks at /dev/shm and the person's sandbox.write folders");
        may("org.codezaiku.exec.Sandbox", 52,
                "the job's own folders under ~/.codezaiku/envs and its temporary folder: looked at with no link followed, made, removed as themselves or written by rename; system programs, /proc, the jar, ~/.codezaiku/sandbox; a sandboxed command's working folder; whether the login shell's working folder was CodeZaiku's own empty one, and where on the PATH the profile made a shell finds the program that printed it (its name as the shell gives it; nothing is run or read there); whether the store of the Pythons uv installed for jobs, ~/.codezaiku/uv-python, is there, to give it for reading");
        may("org.codezaiku.exec.SandboxEnv", 7,
                "the person's toolchain homes looked at; the run's Maven link read as text; settings.xml only where acts do not go by descent, behind RulePaths.noLinkOnTheWay and writeOwnFile, and read only when it is a plain file (a named pipe a command left there is not opened)");
        may("org.codezaiku.exec.SandboxRules", 16,
                "looks for the rules only: every path a rule names passes RulePaths.walk, which refuses a link inside a folder jobs write; the real paths of the roots");
        may("org.codezaiku.exec.Shell", 1,
                "the places of Git Bash on Windows");
        may("org.codezaiku.exec.UvPython", 9,
                "the person's uv on their PATH and a temporary folder of its own; the run's uv Python folder, made after RulePaths.noLinkOnTheWay (uv writing there unsandboxed is row 21, the next round)");
        may("org.codezaiku.exec.Without", 6,
                "the stand-ins, made in a new folder of a random name in the job's temporary folder before a command of the job can know it; their record is read by descent");
        may("org.codezaiku.gate.GateLoader", 1,
                "the gate verb's file, named by the person, no job running");
        may("org.codezaiku.library.Acquirer", 2,
                "~/.codezaiku/library-cache");
        may("org.codezaiku.library.CrateIndexer", 5,
                "the crate-index verb: the person's ~/.cargo registry and ~/.codezaiku/ocean");
        may("org.codezaiku.library.KnowledgePackIndexer", 7,
                "the kp-index verb: the knowledge packs and ~/.codezaiku/ocean");
        may("org.codezaiku.library.Library", 3,
                "its cache in ~/.codezaiku/library-cache; the project's manifests go by descent");
        may("org.codezaiku.library.ProjectConventions", 4,
                "~/.codezaiku/conventions");
        may("org.codezaiku.loop.FamiliarLoop", 20,
                "the checkpoints beside the project (<project>.cp-checkpoints), the fixture's hidden answers and scripts the person names outside the project, a research pass's new temporary folder, the project as a sandboxed command's working folder; the project's files go by descent");
        may("org.codezaiku.loop.FamiliarMemory", 4,
                "~/.codezaiku/familiar-memory");
        may("org.codezaiku.mcp.McpClient", 7,
                "CodeZaiku's own place for MCP servers, ~/.codezaiku/mcp/servers (no job writes it): a new folder made for each server and given as its working folder, removed with what is in it (no link followed) when the server ends, and one a program that is gone left removed at the next start; and whether a file a server's line names is a plain file, for the line that says a job can change it");
        may("org.codezaiku.mcp.McpJobs", 41,
                "~/.codezaiku/mcp-jobs (each job's folder looked at with no link followed), /proc, a program looked up on PATH");
        may("org.codezaiku.mcp.McpServer", 4,
                "the project folder the client names, and the real path of a patch it names checked to lie in it before the review reads it by descent");
        may("org.codezaiku.mcp.TaskAnswers", 1,
                "~/.codezaiku/mcp-jobs/<job>/cancelled");
        may("org.codezaiku.ops.LocalExec", 5,
                "the ops local target, whose commands run unsandboxed by design: an act on the path grants nothing more");
        may("org.codezaiku.ops.OpsAuthority", 2,
                "the halt and audit files the person names in the settings");
        may("org.codezaiku.ops.OpsKnowledge", 2,
                "the ops cards, from the install or the folders the person names");
        may("org.codezaiku.ops.OpsLearn", 3,
                "the learned cards, in the folder the person names in CODEZAIKU_OPS_LEARN");
        may("org.codezaiku.ops.OpsPromote", 5,
                "an ops card in the knowledge or learned folders");
        may("org.codezaiku.research.LibraryRegistry", 6,
                "~/.codezaiku/libraries.json: optional named ResearchZosho instances configured by the user");
        may("org.codezaiku.research.ResearchMemory", 4,
                "~/.codezaiku/research, or the pool file the person names");
        may("org.codezaiku.review.WorkingTreeChange", 7,
                "after the job: a link's text, a file's attributes and executable bit, each after the look that refuses a link on the way; its reads go by descent, on the path only where acts do not");
        may("org.codezaiku.run.JobRefs", 17,
                "~/.codezaiku/no-commit (the index's copy, its records); the git folder's names looked at with no link followed before the job; after it, on the path only where acts do not go by descent, behind RulePaths.walk");
        may("org.codezaiku.run.KeptJobs", 12,
                "~/.codezaiku/jobs: the records of the jobs it keeps");
        may("org.codezaiku.run.RunVerb", 2,
                "the file the person names with @ for --text, --brief or --rules, read as the command line is parsed; the console's stream");
        may("org.codezaiku.run.StatusFile", 11,
                "the --status-file, refused inside any folder a job writes, written as a new file of its own and renamed into place");
        may("org.codezaiku.run.WorkspaceFiles", 3,
                "the workspace's own real path, and /dev/null for git's input");
        may("org.codezaiku.run.WorktreeBranch", 11,
                "~/.codezaiku/worktree-branch; the worktree's own real path as a key");
        may("org.codezaiku.skills.SkillRegistry", 6,
                "user-owned skills under ~/.codezaiku/skills/<name>/SKILL.md (no link followed, size-capped); project skills go by Descent");
        may("org.codezaiku.subagent.WorktreePool", 3,
                "~/.codezaiku/worktrees/<project-hash> (owner-only 0700 dir for isolated git worktrees) and git's working directory");
        may("org.codezaiku.tools.EditTelemetry", 2,
                "the telemetry file the person names");
        may("org.codezaiku.tools.OutputStore", 5,
                "the session's scratch folder for oversized command outputs (~/.codezaiku/chat/<project>/outputs, 0700/0600): written redacted and read back only by validated sequential id (out-N)");
        may("org.codezaiku.tools.PathScope", 14,
                "the path's check (real paths and extra allowed directories); and the acts where they do not go by descent (no sandbox, explicitly allowed extra directories, or full-access mode), a copy onto the same file told by the path there");
        may("org.codezaiku.tools.ProjectEnv", 10,
                "~/.codezaiku/envs and this project's folder in it; whether another's project still exists; whether a venv's python stands (a link to the system's), which only sets VIRTUAL_ENV for sandboxed commands");
        may("org.codezaiku.tools.ReadDepSourceTool", 17,
                "finds a dependency's folder by looks, one outside the run's folders refused (RulePaths.staysInside); walks and reads by descent, on the path only the person's ~/.cargo registry");
        may("org.codezaiku.tools.SearchTally", 6,
                "~/.codezaiku/search-tally.json");
        may("org.codezaiku.tools.ShellTool", 7,
                "the person's mise installs and /proc/meminfo");
        may("org.codezaiku.tools.SyntaxCheck", 1,
                "whether the project's .venv has a python (a link to the system's, followed as the shell would): it only picks the interpreter of a check run in the sandbox");
        may("org.codezaiku.ui.BrowserAudit", 10,
                "headless browser discovery (Playwright cache and system Chrome/Chromium paths), isolated temporary CDP profile directory creation/cleanup, and explicit CLI --out directory writes; project files go strictly via Descent");
        may("org.codezaiku.verify.ProjectTests", 1,
                "the working folder of the sandboxed test command, a folder of the project chosen by descent");
        may("org.codezaiku.verify.Timeout", 10,
                "the person's PATH folders, for timeout or perl; and, on a machine with no timeout of its own, CodeZaiku's in ~/.codezaiku/job-bin, which no job writes: looked at with no link followed and read to compare, written to a new file in that folder and moved into place, the folder named by its real path");
    }

    /** The source without its comments and the text of its string and character literals. */
    static String code(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') { while (i < n && src.charAt(i) != '\n') i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') { int e = src.indexOf("*/", i + 2); int j = e < 0 ? n : e + 2; out.append(' ').append(newlines(src, i, j)); i = j; continue; }
            if (c == '"' && src.startsWith("\"\"\"", i)) { int e = src.indexOf("\"\"\"", i + 3); int j = e < 0 ? n : e + 3; out.append("\"\"").append(newlines(src, i, j)); i = j; continue; }
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && src.charAt(j) != c) { if (src.charAt(j) == '\\') j++; j++; }
                out.append(c).append(c);
                i = j + 1;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** The line breaks of {@code src} from {@code from} to {@code to}: a comment taken out keeps the lines after it where they were. */
    static String newlines(String src, int from, int to) {
        StringBuilder b = new StringBuilder();
        for (int i = from; i < to; i++) if (src.charAt(i) == '\n') b.append('\n');
        return b.toString();
    }

    static Map<String, Integer> counted() throws IOException {
        Map<String, Integer> out = new TreeMap<>();
        Path main = Path.of("src/main/java");
        try (Stream<Path> w = Files.walk(main)) {
            for (Path f : w.filter(p -> p.toString().endsWith(".java")).toList()) {
                Matcher m = ACT.matcher(code(Files.readString(f)));
                int k = 0;
                while (m.find()) k++;
                if (k > 0) out.put(main.relativize(f).toString().replace('\\', '/').replaceAll("\\.java$", "").replace('/', '.'), k);
            }
        }
        return out;
    }

    @Test
    void everyClassThatActsOnAFileByItsPathIsListedWithWhy() throws IOException {
        Map<String, Integer> now = counted();
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, Integer> e : now.entrySet()) {
            May m = MAY.get(e.getKey());
            if (m == null) wrong.add(e.getKey() + " acts on a file by its path " + e.getValue() + " time(s) and is not listed");
            else if (m.calls() != e.getValue()) wrong.add(e.getKey() + " acts on a file by its path " + e.getValue() + " time(s), the list says " + m.calls()
                    + ": read what changed, and say it in the list");
        }
        for (String c : MAY.keySet()) if (!now.containsKey(c)) wrong.add(c + " is listed and acts on no file by its path: take it off the list");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    void everyReasonIsOneLineOfWhy() {
        for (Map.Entry<String, May> e : MAY.entrySet()) {
            assertTrue(e.getValue().why().length() > 20 && !e.getValue().why().contains("\n"), e.getKey());
        }
    }

    @Test
    void theScannerSeesWhatItLooksFor() {
        assertTrue(ACT.matcher(code("x = Files.readString(p);")).find());
        assertTrue(ACT.matcher(code("w.filter(Files::isRegularFile)")).find());
        assertTrue(ACT.matcher(code("pb.directory(root.toFile());")).find());
        assertTrue(ACT.matcher(code("try (var r = new RandomAccessFile(f, \"r\")) { }")).find());
        assertTrue(ACT.matcher(code("var v = Files.getFileAttributeView(p, PosixFileAttributeView.class);")).find());
        assertTrue(ACT.matcher(code("paths.stream().map(Path::toFile)")).find());
        assertTrue(!ACT.matcher(code("// Files.readString(p) in a comment")).find());
        assertTrue(!ACT.matcher(code("/* Files.walk(p) */ String s = \"Files.lines(p)\";")).find());
    }
}
