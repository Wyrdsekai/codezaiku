package org.codezaiku.run;

import java.nio.file.Path;

/** For tests in other packages: {@link WorkspaceFiles}'s fingerprint, which is the package's own. */
public final class WorkspaceFilesProbe {
    private WorkspaceFilesProbe() { }

    public static String fingerprint(Path ws, Path file) { return WorkspaceFiles.fingerprint(ws, file); }
}
