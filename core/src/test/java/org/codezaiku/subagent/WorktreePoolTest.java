package org.codezaiku.subagent;

import org.codezaiku.exec.Programs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorktreePoolTest {

    private static void git(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 1];
        full[0] = "git";
        System.arraycopy(args, 0, full, 1, args.length);
        ProcessBuilder pb = Programs.builder(null, full);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git " + String.join(" ", args) + " failed: " + out);
    }

    @Test
    void createsIsolatedWorktreeCommitsAndMergesCleanly(@TempDir Path repo) throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "Test User");
        git(repo, "config", "user.email", "test@example.com");
        Files.writeString(repo.resolve("README.md"), "base\n", StandardCharsets.UTF_8);
        git(repo, "add", ".");
        git(repo, "commit", "-m", "initial");

        assertTrue(WorktreePool.isGitRepoWithHead(repo));

        SubagentRunner runner = new SubagentRunner(ctx -> {
            assertFalse(ctx.workspace().equals(repo.toAbsolutePath().normalize()),
                    "worker must execute inside an isolated worktree, not the main checkout");
            Files.writeString(ctx.workspace().resolve("feature.txt"), "built in isolation\n", StandardCharsets.UTF_8);
            return new SubagentRunner.LoopOutcome(true, 2, "Created feature.txt", 0.0);
        });

        SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                repo, "Add feature.txt", SubagentMode.WORKER, null, "feat",
                null, 5, "http://127.0.0.1:8212", "qwen3.8-27b", null, false));

        assertTrue(res.ok(), "worker failed: " + res.error());
        assertNotNull(res.branch());
        assertTrue(res.branch().startsWith("cz/subagent-"));
        assertEquals(List.of("feature.txt"), res.changedFiles());
        assertFalse(Files.exists(repo.resolve("feature.txt")), "main checkout must remain untouched before merge");

        WorktreePool.MergeResult merged = runner.mergeAgent(repo, res.id());
        assertTrue(merged.ok(), merged.message());
        assertTrue(Files.exists(repo.resolve("feature.txt")));
        assertEquals("built in isolation\n", Files.readString(repo.resolve("feature.txt")));
        assertEquals("merged", runner.findRecord(res.id()).orElseThrow().status());
    }
}
