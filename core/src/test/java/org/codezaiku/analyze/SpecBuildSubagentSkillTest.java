package org.codezaiku.analyze;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpecBuildSubagentSkillTest {

    @Test
    void groupsIndependentDagBranchesIntoParallelWaves() {
        List<SpecBuildRunner.MilestoneItem> items = List.of(
                new SpecBuildRunner.MilestoneItem("M01", "M01", "Core", List.of(), Path.of("M01.md"), 100),
                new SpecBuildRunner.MilestoneItem("M02", "M02", "Backend API", List.of("M01"), Path.of("M02.md"), 100),
                new SpecBuildRunner.MilestoneItem("M03", "M03", "React Admin UI", List.of("M01"), Path.of("M03.md"), 100),
                new SpecBuildRunner.MilestoneItem("M04", "M04", "Packaging", List.of("M02", "M03"), Path.of("M04.md"), 100)
        );
        List<List<SpecBuildRunner.MilestoneItem>> waves = SpecBuildRunner.groupReadyWaves(items);
        assertEquals(3, waves.size());
        assertEquals(List.of("M01"), waves.get(0).stream().map(SpecBuildRunner.MilestoneItem::id).toList());
        assertEquals(List.of("M02", "M03"), waves.get(1).stream().map(SpecBuildRunner.MilestoneItem::id).toList());
        assertEquals(List.of("M04"), waves.get(2).stream().map(SpecBuildRunner.MilestoneItem::id).toList());
    }

    @Test
    void autoAttachesUiDesignerSkillToFrontendMilestonesOnly(@TempDir Path tmp) throws Exception {
        Path specDir = Files.createDirectories(tmp.resolve("spec"));
        Path ws = Files.createDirectories(tmp.resolve("workspace"));
        Files.writeString(specDir.resolve("M01-database.md"), "# M01: Database & Queueing\nBuild MySQL migrations and Redis queue.\n", StandardCharsets.UTF_8);
        Files.writeString(specDir.resolve("M02-admin-ui.md"), "# M02: React Admin Workspace\nBuild App.tsx and index.html dashboard.\n", StandardCharsets.UTF_8);

        List<SpecBuildRunner.ExecutionRequest> captured = new ArrayList<>();
        SpecBuildRunner.Options opts = new SpecBuildRunner.Options(
                specDir, ws, "kimi-floor", null, "npm test", 60, null, 10.0, null, 20,
                null, null, List.of(), false, false, true, false, false, false,
                null, true, 1, false);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        SpecBuildRunner.RunOutcome outcome = SpecBuildRunner.run(opts, new PrintStream(out), new PrintStream(err),
                (req, e) -> {
                    captured.add(req);
                    return new SpecBuildRunner.ExecutionResult(0, "success", 0.1, 0.1, 3, 5, 0, 0, false, false, 2, "ok", null, null);
                },
                (w, item, res) -> "abc1234");

        assertEquals(0, outcome.exitCode());
        assertEquals(2, captured.size());
        assertNull(captured.get(0).skill());
        assertEquals("ui-designer", captured.get(1).skill());
        assertTrue(SpecBuildRunner.buildRunArgv(captured.get(1)).contains("--skill"));
        assertTrue(SpecBuildRunner.buildRunArgv(captured.get(1)).contains("ui-designer"));
    }
}
