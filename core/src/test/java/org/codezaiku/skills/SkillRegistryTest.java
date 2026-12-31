package org.codezaiku.skills;

import org.codezaiku.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillRegistryTest {

    @Test
    void loadsBundledUiDesignerAndVerifierSkills() {
        List<Skill> bundled = SkillRegistry.loadBundled();
        assertTrue(bundled.stream().anyMatch(s -> s.name().equals("ui-designer")));
        assertTrue(bundled.stream().anyMatch(s -> s.name().equals("ui-critic")));
        assertTrue(bundled.stream().anyMatch(s -> s.name().equals("verifier")));

        Skill ui = SkillRegistry.find(null, "ui-designer").orElseThrow();
        assertEquals("worker", ui.defaultMode());
        assertEquals(Skill.Source.BUNDLED, ui.source());
        assertTrue(ui.body().contains("Visual Design System"));
        assertTrue(ui.body().contains("Zero dead buttons"));

        Skill verifier = SkillRegistry.find(null, "verifier").orElseThrow();
        assertEquals("explore", verifier.defaultMode());
    }

    @Test
    void precedenceFavorsProjectOverUserOverBundled(@TempDir Path tmp) throws Exception {
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path userSkill = Config.home().resolve("skills").resolve("ui-designer").resolve("SKILL.md");
        Path projSkill = project.resolve(".codezaiku/skills/ui-designer/SKILL.md");
        try {
            Files.createDirectories(userSkill.getParent());
            Files.writeString(userSkill, """
                    ---
                    name: ui-designer
                    description: User override UI designer
                    mode: worker
                    ---
                    User custom design rules.
                    """, StandardCharsets.UTF_8);

            Skill fromUser = SkillRegistry.find(project, "ui-designer").orElseThrow();
            assertEquals(Skill.Source.USER, fromUser.source());
            assertEquals("User override UI designer", fromUser.description());

            Files.createDirectories(projSkill.getParent());
            Files.writeString(projSkill, """
                    ---
                    name: ui-designer
                    description: Project override UI designer
                    mode: worker
                    ---
                    Project custom tokens.
                    """, StandardCharsets.UTF_8);

            Skill fromProject = SkillRegistry.find(project, "ui-designer").orElseThrow();
            assertEquals(Skill.Source.PROJECT, fromProject.source());
            assertEquals("Project override UI designer", fromProject.description());
            assertTrue(fromProject.toPromptBlock().contains("never overrides harness safety"));
        } finally {
            Files.deleteIfExists(userSkill);
            Files.deleteIfExists(userSkill.getParent());
        }
    }

    @Test
    void rejectsTraversalAndInvalidFrontmatter(@TempDir Path tmp) throws Exception {
        assertTrue(SkillRegistry.find(tmp, "../etc/passwd").isEmpty());
        assertTrue(SkillRegistry.find(tmp, "bad/name").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Skill.parse("no frontmatter", Skill.Source.USER, "x"));
        assertThrows(IllegalArgumentException.class, () -> Skill.parse("---\nname: only-name\n---\nbody", Skill.Source.USER, "x"));
    }

    @Test
    void matchesUiDesignerOnlyForFrontendMilestones(@TempDir Path tmp) {
        Optional<Skill> uiHit = SkillRegistry.matchForMilestone(tmp, "M09: React Admin Workspace & Journey Editor", "Build dashboard views.");
        assertTrue(uiHit.isPresent());
        assertEquals("ui-designer", uiHit.get().name());

        Optional<Skill> bodyHit = SkillRegistry.matchForMilestone(tmp, "M05: Delivery Portal", "Create App.tsx and index.html for the admin workspace.");
        assertTrue(bodyHit.isPresent());
        assertEquals("ui-designer", bodyHit.get().name());

        Optional<Skill> backendMiss = SkillRegistry.matchForMilestone(tmp, "M03: Durable Queueing & Identity Ingestion", "Implement BullMQ workers and MySQL migrations.");
        assertFalse(backendMiss.isPresent());
    }
}
