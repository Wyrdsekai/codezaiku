package org.codezaiku.shape;

import org.codezaiku.exec.Descent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * One resilient project-tree walk for the whole shape layer. PRUNES ignored dirs (never descends into
 * {@code target/}, {@code .git/}, {@code node_modules/}, …) and TOLERATES files vanishing mid-walk — a
 * live language server's background {@code cargo check} constantly creates and deletes temp files under
 * {@code target/}, which crashed naive {@code Files.walk} with {@code NoSuchFileException} (seen twice:
 * ProjectShape, then ProjectFacts). Every project-root walk in the harness goes through here.
 *
 * <p>The walk goes by descent on open folders from the project's real path, no link followed ({@link Descent}): a link a job put in
 * the project (to a folder of the person's, or one swapped in for a folder while the walk runs) is an entry of its own, never a way in.
 */
public final class TreeWalk {
    private TreeWalk() {
    }

    /**
     * A cap on what one walk collects. A project has thousands of entries; a HOME directory has millions
     * (`codezaiku chat` started in a home with a 210 GB .cache walked it all to guess the project language and
     * sat on the banner for minutes, 2026-09-18). Past the cap the walk stops and returns what it has: for the
     * shape and the language vote that is plenty, and for anything else a tree that big is not a project.
     */
    public static final int MAX_ENTRIES = 50_000;

    /** Hidden directories (.cache, .local, .mozilla, .git…) and snap hold no source of the project's; never descended. */
    static boolean skip(Path dir, Path base, Set<String> ignoreDirs) {
        if (dir.equals(base)) return false;
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        return ignoreDirs.contains(name) || name.startsWith(".") || name.equals("snap");
    }

    /** All entries under {@code base} (dirs and files, excluding {@code base}), ignored subtrees pruned, at most {@link #MAX_ENTRIES}. */
    public static List<Path> entries(Path base, Set<String> ignoreDirs) { return entries(base, ignoreDirs, MAX_ENTRIES); }

    /** As above, stopping after {@code max} entries. */
    public static List<Path> entries(Path base, Set<String> ignoreDirs, int max) {
        List<Path> out = new ArrayList<>();
        for (Descent.Entry e : walk(base, base, ignoreDirs, max)) out.add(e.path());
        return out;
    }

    /**
     * What a walk of {@code base} saw, beneath the project {@code project} (the project itself, or a folder of it): by descent on open
     * folders from the project's real path, no link followed ({@link Descent#walkIn}; on the path where acts do not go by descent), each
     * entry with what it is, so that a reader never asks the path again.
     */
    public static List<Descent.Entry> walk(Path project, Path base, Set<String> ignoreDirs, int max) {
        Path p = project.toAbsolutePath().normalize(), b = base.toAbsolutePath().normalize();
        return Descent.walkIn(p, b, dir -> skip(dir, b, ignoreDirs), max);
    }

    /** Regular files under {@code base}, ignored subtrees pruned (a link is none: it is not followed). */
    public static List<Path> files(Path base, Set<String> ignoreDirs) {
        return files(base, base, ignoreDirs, MAX_ENTRIES);
    }

    /** Regular files under {@code base}, stopping once the walk has seen {@code max} entries. */
    public static List<Path> files(Path base, Set<String> ignoreDirs, int max) {
        return files(base, base, ignoreDirs, max);
    }

    /** Regular files under {@code base}, a folder of the project {@code project}, as {@link #walk} sees them. */
    public static List<Path> files(Path project, Path base, Set<String> ignoreDirs, int max) {
        List<Path> out = new ArrayList<>();
        for (Descent.Entry e : walk(project, base, ignoreDirs, max)) if (e.file()) out.add(e.path());
        return out;
    }
}
