package org.codezaiku.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Extra allowed directories ({@link PathScope#allowDir}) and full-access host mode
 * ({@link PathScope#fullAccess}): confinement stays tight outside granted directories, symlinks
 * escaping an extra directory are still blocked, tilde expansion works in full-access mode, and
 * {@link PathScope#inProjectRoot} distinguishes project files from external ones.
 */
class PathScopeExtraTest {

    @Test
    void allowDirPermitsExtraDirAndRejectsOutsideAndEscapingSymlinks(@TempDir Path tmp) throws IOException {
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path extra = Files.createDirectories(tmp.resolve("shared-lib"));
        Path outside = Files.createDirectories(tmp.resolve("private"));
        Path extraFile = Files.writeString(extra.resolve("api.txt"), "extra-content\nline2\n");
        Path outsideFile = Files.writeString(outside.resolve("secret.txt"), "top-secret");
        Path escapeLink = Files.createSymbolicLink(extra.resolve("escape.txt"), outsideFile);
        Path regularNotDir = Files.writeString(tmp.resolve("plain.txt"), "x");

        PathScope scope = new PathScope(project);
        assertTrue(scope.allowedDirs().isEmpty());

        // Before allowDir, paths in extra are rejected.
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(extraFile.toString()));

        // Non-directory is ignored; valid directory is canonicalized and added once.
        scope.allowDir(regularNotDir);
        assertTrue(scope.allowedDirs().isEmpty());

        scope.allowDir(extra).allowDir(extra);
        assertEquals(List.of(extra.toRealPath()), scope.allowedDirs());

        // Absolute and relative paths landing in extra are resolved and readable/writable.
        Path resolvedAbs = scope.resolve(extraFile.toString());
        assertEquals(extraFile.toRealPath(), resolvedAbs);
        assertEquals(extraFile.toRealPath(), scope.resolve("../shared-lib/api.txt"));
        assertEquals("extra-content\nline2\n", scope.readString(resolvedAbs));
        assertEquals(List.of("extra-content", "line2"), scope.readAllLines(resolvedAbs));
        assertTrue(scope.exists(resolvedAbs));
        assertTrue(scope.isRegularFile(resolvedAbs));

        Path newExtraFile = scope.resolve(extra.resolve("sub/written.txt").toString());
        scope.writeString(newExtraFile, "written-via-scope");
        assertEquals("written-via-scope", scope.readString(newExtraFile));

        // Paths outside both project and extra, or symlinks leaving extra, are still refused.
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(outsideFile.toString()));
        assertThrows(IllegalArgumentException.class, () -> scope.resolve("../private/secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(escapeLink.toString()));

        // inProjectRoot distinguishes project root from allowed extra dirs.
        Path projFile = scope.resolve("src/Main.java");
        assertTrue(scope.inProjectRoot(projFile));
        assertFalse(scope.inProjectRoot(resolvedAbs));
        assertFalse(scope.inProjectRoot(outsideFile));

        // Removing the allowed directory restores refusal.
        assertTrue(scope.removeAllowedDir(extra));
        assertFalse(scope.removeAllowedDir(extra));
        assertTrue(scope.allowedDirs().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(extraFile.toString()));
    }

    @Test
    void fullAccessPermitsOutsidePathsExpandsTildeAndPreservesInProjectRootAccuracy(@TempDir Path tmp) throws IOException {
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path outside = Files.createDirectories(tmp.resolve("elsewhere"));
        Path outsideFile = Files.writeString(outside.resolve("notes.txt"), "host-file");
        Path projLinkToOutside = Files.createSymbolicLink(project.resolve("outlink.txt"), outsideFile);

        PathScope scope = new PathScope(project);
        assertFalse(scope.isFullAccess());
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(outsideFile.toString()));

        scope.fullAccess(true);
        assertTrue(scope.isFullAccess());

        // Arbitrary absolute and relative outside paths resolve and read/write cleanly.
        Path resolvedAbs = scope.resolve(outsideFile.toString());
        assertEquals(outsideFile.toRealPath(), resolvedAbs);
        assertEquals(outsideFile.toRealPath(), scope.resolve("../elsewhere/notes.txt"));
        assertEquals("host-file", scope.readString(resolvedAbs));

        Path writtenOutside = scope.resolve(outside.resolve("created.txt").toString());
        scope.writeString(writtenOutside, "created-outside");
        assertEquals("created-outside", scope.readString(writtenOutside));

        // Tilde expands to user.home in full-access mode.
        Path homeReal = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize().toRealPath();
        assertEquals(homeReal, scope.resolve("~"));
        assertEquals(homeReal.resolve("subdir/example.txt"), scope.resolve("~/subdir/example.txt"));

        // inProjectRoot stays accurate even under fullAccess, including for symlinks leaving project root.
        assertTrue(scope.inProjectRoot(scope.resolve("local.txt")));
        assertFalse(scope.inProjectRoot(resolvedAbs));
        assertFalse(scope.inProjectRoot(projLinkToOutside));
        assertFalse(scope.inProjectRoot(null));

        // Disabling fullAccess restores normal confinement.
        scope.fullAccess(false);
        assertFalse(scope.isFullAccess());
        assertThrows(IllegalArgumentException.class, () -> scope.resolve(outsideFile.toString()));
    }
}
