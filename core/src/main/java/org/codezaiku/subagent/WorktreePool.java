package org.codezaiku.subagent;

import org.codezaiku.Config;
import org.codezaiku.exec.GitFolders;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Programs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Manages isolated {@code git worktree} checkouts for parallel {@link SubagentMode#WORKER} subagents
 * and parallel {@code codezaiku analyze build} branches.
 *
 * <p>Worktrees live under {@code ~/.codezaiku/worktrees/<project-hash>/<agent-id>} (outside the
 * project tree so the parent checkout's {@code git status} stays clean) on branches named
 * {@code cz/subagent-<agent-id>}. Every git invocation goes through {@link Programs#builder} with
 * {@link GitFolders#SAFE} ({@code core.hooksPath=/dev/null}, no fsmonitor, no prompts).
 */
public final class WorktreePool {

    private static final long GIT_TIMEOUT_MS = 45_000L;
    private static final Pattern SAFE_ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$");

    private WorktreePool() { }

    /** An active isolated git worktree checked out for a subagent or milestone worker. */
    public record Handle(String id, String branch, Path worktreePath, String baseSha) { }

    /** Outcome of merging a worker branch back into the parent repository. */
    public record MergeResult(boolean ok, boolean fastForward, String message) { }

    private record GitResult(boolean finished, int exit, String out) { }

    /** Whether {@code workspace} is inside a git repository that has at least one commit ({@code HEAD}). */
    public static boolean isGitRepoWithHead(Path workspace) {
        if (workspace == null) return false;
        GitResult top = runGit(workspace, "rev-parse", "--is-inside-work-tree");
        if (!top.finished() || top.exit() != 0 || !"true".equals(top.out().strip())) return false;
        GitResult head = runGit(workspace, "rev-parse", "--verify", "HEAD");
        return head.finished() && head.exit() == 0 && !head.out().strip().isEmpty();
    }

    /** Creates an isolated linked worktree branched from the repository's current {@code HEAD}. */
    public static Handle create(Path projectRoot, String rawId) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        String id = sanitizeId(rawId);
        GitResult headRes = runGit(root, "rev-parse", "--verify", "HEAD");
        if (!headRes.finished() || headRes.exit() != 0) {
            throw new IOException("Cannot create isolated worktree: git HEAD could not be resolved in " + root);
        }
        String baseSha = headRes.out().strip();
        String branch = "cz/subagent-" + id;
        Path parentDir = Config.home().resolve("worktrees").resolve(projectHash(root));
        Files.createDirectories(parentDir);
        ownerOnly(parentDir);
        Path worktreePath = parentDir.resolve(id);
        GitResult add = runGit(root, "worktree", "add", "-b", branch, worktreePath.toString(), baseSha);
        if (!add.finished() || add.exit() != 0) {
            throw new IOException("git worktree add failed for " + branch + ": " + add.out().strip());
        }
        return new Handle(id, branch, worktreePath, baseSha);
    }

    /**
     * Commits any uncommitted changes inside the isolated worktree onto its branch so diffs and merges
     * capture the worker's entire output cleanly. Returns {@code true} if a new commit was created.
     */
    public static boolean commitWorktreeChanges(Handle handle, String message) {
        GitResult status = runGit(handle.worktreePath(), "status", "--porcelain", "--untracked-files=all");
        if (!status.finished() || status.exit() != 0 || status.out().isBlank()) return false;
        GitResult add = runGit(handle.worktreePath(), "add", "-A");
        if (!add.finished() || add.exit() != 0) return false;
        String commitMsg = (message == null || message.isBlank()) ? "subagent: " + handle.id() : message.strip();
        GitResult commit = runGit(handle.worktreePath(),
                "-c", "user.name=CodeZaiku", "-c", "user.email=codezaiku@local",
                "commit", "-m", commitMsg, "--no-verify");
        return commit.finished() && commit.exit() == 0;
    }

    /** Files changed on the worker branch relative to its base commit. */
    public static List<String> changedFiles(Handle handle) {
        GitResult res = runGit(handle.worktreePath(), "diff", "--name-only", handle.baseSha() + "..HEAD");
        if (!res.finished() || res.exit() != 0 || res.out().isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String line : res.out().split("\n")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return List.copyOf(out);
    }

    /** Short {@code git diff --stat} summary of changes on the worker branch relative to its base commit. */
    public static String diffStat(Handle handle) {
        GitResult res = runGit(handle.worktreePath(), "diff", "--stat", handle.baseSha() + "..HEAD");
        return (res.finished() && res.exit() == 0) ? res.out().strip() : "";
    }

    /**
     * Merges {@code branch} into the current branch of {@code projectRoot}. If a merge conflict occurs,
     * aborts immediately ({@code git merge --abort}) so the parent checkout is never left dirty.
     */
    public static MergeResult mergeInto(Path projectRoot, String branch) {
        Path root = projectRoot.toAbsolutePath().normalize();
        if (branch == null || !branch.startsWith("cz/subagent-")) {
            return new MergeResult(false, false, "Refusing to merge non-subagent branch: " + branch);
        }
        GitResult before = runGit(root, "rev-parse", "--verify", "HEAD");
        String headBefore = before.finished() && before.exit() == 0 ? before.out().strip() : "";
        GitResult ffCheck = runGit(root, "merge-base", "--is-ancestor", headBefore, branch);
        boolean canFf = ffCheck.finished() && ffCheck.exit() == 0;

        GitResult merge = runGit(root,
                "-c", "user.name=CodeZaiku", "-c", "user.email=codezaiku@local",
                "merge", "--no-edit", branch);
        if (merge.finished() && merge.exit() == 0) {
            return new MergeResult(true, canFf, merge.out().strip());
        }
        runGit(root, "merge", "--abort");
        return new MergeResult(false, false,
                "Merge conflict merging " + branch + " (aborted cleanly; branch preserved for manual inspection): "
                        + merge.out().strip());
    }

    /** Removes the linked worktree checkout and optionally deletes its branch. */
    public static void remove(Path projectRoot, Handle handle, boolean deleteBranch) {
        if (projectRoot == null || handle == null) return;
        Path root = projectRoot.toAbsolutePath().normalize();
        runGit(root, "worktree", "remove", "--force", handle.worktreePath().toString());
        runGit(root, "worktree", "prune");
        if (deleteBranch && handle.branch() != null && handle.branch().startsWith("cz/subagent-")) {
            runGit(root, "branch", "-D", handle.branch());
        }
    }

    private static GitResult runGit(Path workingDir, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(GitFolders.SAFE);
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = Programs.builder(null, cmd.toArray(String[]::new));
            pb.directory(workingDir.toAbsolutePath().normalize().toFile());
            pb.redirectErrorStream(true);
            var env = pb.environment();
            for (String k : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY",
                    "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_PREFIX")) {
                env.remove(k);
            }
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("LC_ALL", "C");
            Process p = pb.start();
            p.getOutputStream().close();
            ProgramOutput.Read read = ProgramOutput.within(p, GIT_TIMEOUT_MS);
            if (read.cutOff()) return new GitResult(false, -1, "git timed out");
            return new GitResult(true, read.exit(), read.text() == null ? "" : read.text());
        } catch (IOException e) {
            return new GitResult(false, -1, e.getMessage() == null ? "git failed" : e.getMessage());
        }
    }

    static String sanitizeId(String raw) {
        String s = raw == null ? "" : raw.strip().replaceAll("[^a-zA-Z0-9._-]+", "-");
        s = s.replaceAll("^-+|-+$", "");
        if (s.isEmpty() || !SAFE_ID.matcher(s).matches()) {
            s = "a-" + Long.toHexString(System.nanoTime());
        }
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private static String projectHash(Path root) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(root.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(root.toString().hashCode()).toLowerCase(Locale.ROOT);
        }
    }

    private static void ownerOnly(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) { }
    }
}
