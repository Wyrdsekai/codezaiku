package org.codezaiku.skills;

import org.codezaiku.Config;
import org.codezaiku.exec.Descent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Discovers and loads reusable specialist skills from three sources in precedence order:
 * <ol>
 *   <li>Project skills: {@code <projectRoot>/.codezaiku/skills/<name>/SKILL.md} (read via {@link Descent}
 *       so an untrusted repository cannot steer the JVM through symlinks or FIFOs)</li>
 *   <li>User skills: {@code ~/.codezaiku/skills/<name>/SKILL.md}</li>
 *   <li>Bundled built-in skills on the classpath ({@code ui-designer}, {@code verifier})</li>
 * </ol>
 */
public final class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    /** Maximum size of a single skill markdown file (32 KB) to prevent prompt bloat. */
    public static final int MAX_SKILL_BYTES = 32 * 1024;

    private static final List<String> BUNDLED_NAMES = List.of(
            "ui-designer", "ui-critic", "verifier", "rz-researcher",
            "ml-engineer", "data-scientist", "reviewer", "sre");
    private static final String BUNDLED_PREFIX = "/org/codezaiku/skills/";

    private static final Pattern UI_TITLE_SIGNALS = Pattern.compile(
            "(?i)\\b(ui|frontend|front-end|web\\s+app|web\\s+ui|react|vue|svelte|angular|next\\.?js|spa|"
                    + "dashboard|admin\\s+workspace|admin\\s+ui|portal|design\\s+system|visual\\s+editor|"
                    + "journey\\s+editor|screens?|components?\\s+library)\\b");

    private static final Pattern UI_BODY_SIGNALS = Pattern.compile(
            "(?i)(\\.tsx\\b|\\.jsx\\b|\\.vue\\b|\\.svelte\\b|\\breact-dom\\b|\\btailwind\\b|"
                    + "\\bfrontend\\s+workspace\\b|\\badmin\\s+workspace\\b|\\bui\\s+bundle\\b|\\bindex\\.html\\b)");

    private SkillRegistry() { }

    /** Lists all available skills (bundled, user, and project overrides), ordered by name. */
    public static List<Skill> list(Path projectRoot) {
        Map<String, Skill> merged = new LinkedHashMap<>();
        for (Skill s : loadBundled()) merged.put(s.name(), s);
        for (Skill s : loadUserSkills()) merged.put(s.name(), s);
        if (projectRoot != null) {
            for (Skill s : loadProjectSkills(projectRoot)) merged.put(s.name(), s);
        }
        List<Skill> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> a.name().compareTo(b.name()));
        return List.copyOf(out);
    }

    /** Finds a single skill by name (case-insensitive slug), honoring PROJECT > USER > BUNDLED. */
    public static Optional<Skill> find(Path projectRoot, String rawName) {
        String name = Skill.normalizeName(rawName);
        if (!Skill.validName(name)) return Optional.empty();
        if (projectRoot != null) {
            Optional<Skill> project = loadProjectSkill(projectRoot, name);
            if (project.isPresent()) return project;
        }
        Optional<Skill> user = loadUserSkill(name);
        if (user.isPresent()) return user;
        return loadBundledSkill(name);
    }

    /** Compact catalog summary (~100-150 tokens) suitable for system-prompt awareness and CLI output. */
    public static String catalogSummary(Path projectRoot) {
        List<Skill> all = list(projectRoot);
        if (all.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Skill s : all) {
            sb.append("  - ").append(s.summaryLine()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Generic specialist matcher for multi-milestone builds (e.g., {@code codezaiku analyze build}):
     * attaches the {@code ui-designer} skill when a milestone clearly builds frontend/UI surfaces,
     * leaving pure backend/infra/CLI milestones untouched.
     */
    public static Optional<Skill> matchForMilestone(Path projectRoot, String title, String promptBody) {
        String t = title == null ? "" : title;
        String b = promptBody == null ? "" : promptBody;
        boolean uiTitle = UI_TITLE_SIGNALS.matcher(t).find();
        int bodyHits = 0;
        if (!uiTitle && !b.isEmpty()) {
            var m = UI_BODY_SIGNALS.matcher(b);
            while (m.find() && bodyHits < 3) bodyHits++;
        }
        if (uiTitle || bodyHits >= 2) {
            return find(projectRoot, "ui-designer");
        }
        return Optional.empty();
    }

    /** Bundled classpath skills only. */
    public static List<Skill> loadBundled() {
        List<Skill> out = new ArrayList<>();
        for (String name : BUNDLED_NAMES) {
            loadBundledSkill(name).ifPresent(out::add);
        }
        return out;
    }

    private static Optional<Skill> loadBundledSkill(String name) {
        if (!BUNDLED_NAMES.contains(name)) return Optional.empty();
        String resource = BUNDLED_PREFIX + name + "/SKILL.md";
        try (InputStream in = SkillRegistry.class.getResourceAsStream(resource)) {
            if (in == null) return Optional.empty();
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return Optional.of(Skill.parse(text, Skill.Source.BUNDLED, "classpath:" + resource));
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Failed to load bundled skill {}: {}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /** User skills under {@code ~/.codezaiku/skills/<name>/SKILL.md} (owner-owned home dir). */
    private static List<Skill> loadUserSkills() {
        Path base = Config.home().resolve("skills");
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Skill> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(base)) {
            for (Path dir : dirs.toList()) {
                String slug = dir.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!Skill.validName(slug)) continue;
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                loadUserSkill(slug).ifPresent(out::add);
            }
        } catch (IOException e) {
            log.debug("Could not list user skills under {}: {}", base, e.getMessage());
        }
        return out;
    }

    private static Optional<Skill> loadUserSkill(String name) {
        Path skillFile = Config.home().resolve("skills").resolve(name).resolve("SKILL.md");
        if (!Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        try {
            long size = Files.size(skillFile);
            if (size <= 0 || size > MAX_SKILL_BYTES) {
                log.warn("Skipping user skill {} ({} bytes; max {})", skillFile, size, MAX_SKILL_BYTES);
                return Optional.empty();
            }
            String text = Files.readString(skillFile, StandardCharsets.UTF_8);
            Skill parsed = Skill.parse(text, Skill.Source.USER, skillFile.toString());
            if (!parsed.name().equals(name)) {
                log.warn("Skipping user skill {} — frontmatter name '{}' does not match folder '{}'",
                        skillFile, parsed.name(), name);
                return Optional.empty();
            }
            return Optional.of(parsed);
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Failed to load user skill {}: {}", skillFile, e.getMessage());
            return Optional.empty();
        }
    }

    /** Project skills under {@code <projectRoot>/.codezaiku/skills/<name>/SKILL.md}, read via Descent. */
    private static List<Skill> loadProjectSkills(Path projectRoot) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path skillsDir = root.resolve(".codezaiku").resolve("skills");
        List<Skill> out = new ArrayList<>();
        for (Path file : Descent.filesIn(root, skillsDir, p -> false, 2, 128)) {
            if (!"SKILL.md".equals(file.getFileName().toString())) continue;
            Path rel = skillsDir.relativize(file);
            if (rel.getNameCount() != 2) continue; // <name>/SKILL.md
            String slug = rel.getName(0).toString().toLowerCase(Locale.ROOT);
            if (!Skill.validName(slug)) continue;
            loadProjectSkill(root, slug).ifPresent(out::add);
        }
        return out;
    }

    private static Optional<Skill> loadProjectSkill(Path projectRoot, String name) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path target = root.resolve(".codezaiku").resolve("skills").resolve(name).resolve("SKILL.md");
        try {
            byte[] bytes = Descent.readIn(root, target, MAX_SKILL_BYTES + 1L);
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_SKILL_BYTES) {
                return Optional.empty();
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            Skill parsed = Skill.parse(text, Skill.Source.PROJECT, ".codezaiku/skills/" + name + "/SKILL.md");
            if (!parsed.name().equals(name)) {
                log.warn("Skipping project skill {} — frontmatter name '{}' does not match folder '{}'",
                        parsed.location(), parsed.name(), name);
                return Optional.empty();
            }
            return Optional.of(parsed);
        } catch (IllegalArgumentException e) {
            log.debug("Skipping project skill {} in {}: {}", name, root, e.getMessage());
            return Optional.empty();
        }
    }
}
