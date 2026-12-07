package org.codezaiku;

import org.codezaiku.exec.RulePaths;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Where CodeZaiku finds the data it ships with.
 *
 * The knowledge library (framework cards, validated ops fix cards) lives in directories beside the
 * code, not inside the jar — they are edited, linted and contributed to as content. That means an
 * INSTALLED copy has to find them without the user knowing they exist. Before this, the ops fix cards
 * were simply off unless `CODEZAIKU_OPS_KNOWLEDGE` happened to be set, so an install shipped 76
 * validated cards that nothing ever loaded.
 *
 * Resolution order, first hit wins:
 *   1. the explicit environment variable (always wins — an operator override is never second-guessed)
 *   2. $CODEZAIKU_HOME/<dir>
 *   3. beside the installed distribution (../<dir> relative to the jar's lib/ directory)
 *   4. ./<dir> in the working directory (the repo checkout case)
 */
public final class Install {

    /** Directory of ops fix cards, or null when none is present. */
    public static String opsKnowledgeDir() {
        return resolve("CODEZAIKU_OPS_KNOWLEDGE", "ops-knowledge");
    }

    /** Directory of evergreen knowledge packs, or null when none is present. */
    public static String knowledgePacksDir() {
        return resolve("CODEZAIKU_KNOWLEDGE_PACKS", "knowledge-packs");
    }

    static String resolve(String envVar, String dirName) {
        String explicit = System.getenv(envVar);
        if (explicit != null && !explicit.isBlank()) return explicit;
        for (Path c : candidates(dirName)) {
            if (Files.isDirectory(c)) return c.toString();
        }
        return null;
    }

    private static List<Path> candidates(String dirName) {
        List<Path> out = new ArrayList<>();
        String home = Config.get("CODEZAIKU_HOME");
        if (home != null && !home.isBlank()) out.add(Paths.get(home, dirName));
        Path installRoot = installRoot();
        if (installRoot != null) {
            out.add(installRoot.resolve(dirName));
            out.add(installRoot.resolve("share").resolve(dirName));
        }
        Path tree = sourceTree();
        if (tree != null) out.add(tree.resolve(dirName));
        return out;
    }

    /**
     * The program's own source tree, when it runs from it: its classes are a folder, not a jar, under {@code <tree>/core/build/}, and
     * {@code <tree>} holds {@code settings.gradle.kts}; null otherwise, and when that tree is a folder a job in this process writes (a
     * project's own files are never where the program's own cards come from). Ops cards and knowledge packs are taken from it in place
     * of an install's; never from the working folder, which may be a project.
     */
    static Path sourceTree() {
        try {
            Path self = Paths.get(Install.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
            if (self.toString().endsWith(".jar")) return null;
            for (Path p = self; p != null; p = p.getParent()) {
                if (p.getFileName() != null && p.getFileName().toString().equals("build") && p.getParent() != null
                        && p.getParent().getFileName() != null && p.getParent().getFileName().toString().equals("core")) {
                    Path tree = p.getParent().getParent();
                    if (tree == null || !Files.isRegularFile(tree.resolve("settings.gradle.kts"))) return null;
                    for (Path w : RulePaths.settledFolders()) if (tree.startsWith(w) || w.startsWith(tree)) return null;
                    return tree;
                }
            }
            return null;
        } catch (URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    /** The distribution root — the parent of the lib/ directory holding our jar. Null when running
     *  from classes rather than a packaged install (dev via gradle), where the source tree covers us. */
    private static Path installRoot() {
        try {
            Path self = Paths.get(Install.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
            if (!self.toString().endsWith(".jar")) return null;
            Path lib = self.getParent();                       // <root>/lib
            return lib == null ? null : lib.getParent();       // <root>
        } catch (URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    private Install() { }
}
