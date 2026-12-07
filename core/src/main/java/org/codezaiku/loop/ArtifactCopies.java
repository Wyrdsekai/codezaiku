package org.codezaiku.loop;

import org.codezaiku.exec.Descent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The keep-best artifact's copies within the project ({@link FamiliarLoop}): its snapshot, kept only when whole, and its restore, done
 * whole or not at all. Every file goes as a stream by descent with no link followed on either side ({@link Descent#copyIn}).
 */
final class ArtifactCopies {
    private ArtifactCopies() { }

    /**
     * The artifact's snapshot: every file of {@code src} copied into a folder of its own beside {@code snap} ({@code .new}), as a stream
     * by descent with no link followed on either side (Descent.copyIn; a link is left out, as in the snapshot of the project); only
     * when every file is there whole does it take the place of the snapshot before it. Null when it did; else why not, and the snapshot
     * before it is as it was.
     */
    static String snapshot(Path projectRoot, Path src, Path snap) {
        Path stage = snap.resolveSibling(snap.getFileName() + ".new");
        Descent.deleteTreeIn(projectRoot, stage);   // a stage a snapshot that was not whole left
        List<String> failed = new ArrayList<>();
        for (Path p : Descent.filesIn(projectRoot, src, d -> false, Integer.MAX_VALUE, Integer.MAX_VALUE)) {
            try { Descent.copyIn(projectRoot, p, stage.resolve(src.relativize(p).toString()), true); }
            catch (Exception e) { failed.add(src.relativize(p) + " (" + e.getMessage() + ")"); }
        }
        if (!failed.isEmpty()) {
            Descent.deleteTreeIn(projectRoot, stage);
            return failed.size() + " file(s) could not be copied (" + listed(failed) + ")";
        }
        try {
            Descent.deleteTreeIn(projectRoot, snap);
            Descent.renameIn(projectRoot, stage, snap);
            return null;
        } catch (Exception e) {
            Descent.deleteTreeIn(projectRoot, stage);
            return "it could not take the place of the snapshot before it (" + e.getMessage() + ")";
        }
    }

    /**
     * The snapshot put back as the artifact, whole or not at all: each file of {@code snap} is first copied beside its place in
     * {@code dest} under a name of its own, and only when every one is there whole is each given its name by one rename (a file at that
     * name replaced at once, never cut); then the files of {@code dest} the snapshot does not hold are taken away. Where a copy failed the
     * copies made are taken away and {@code dest} is as it was. Null when it was put back; else what happened.
     */
    static String restore(Path projectRoot, Path snap, Path dest) {
        String mark = ".cz-restore-" + ProcessHandle.current().pid() + "-" + System.nanoTime();
        Map<Path, Path> made = new LinkedHashMap<>();   // the copy beside its place → its place
        List<String> failed = new ArrayList<>();
        Set<String> held = new LinkedHashSet<>();
        for (Path p : Descent.filesIn(projectRoot, snap, d -> false, Integer.MAX_VALUE, Integer.MAX_VALUE)) {
            String rel = snap.relativize(p).toString();
            held.add(rel);
            Path place = dest.resolve(rel), beside = place.resolveSibling(place.getFileName() + mark);
            try { Descent.copyIn(projectRoot, p, beside, true); made.put(beside, place); }
            catch (Exception e) { failed.add(rel + " (" + e.getMessage() + ")"); }
        }
        if (!failed.isEmpty()) {
            for (Path b : made.keySet()) Descent.deleteIn(projectRoot, b);
            return failed.size() + " file(s) of its snapshot could not be copied (" + listed(failed) + "), so nothing was put back and "
                    + projectRoot.relativize(dest) + " is as it was";
        }
        List<String> notRenamed = new ArrayList<>();
        for (Map.Entry<Path, Path> e : made.entrySet()) {
            try { Descent.renameIn(projectRoot, e.getKey(), e.getValue()); }
            catch (Exception x) { notRenamed.add(projectRoot.relativize(e.getValue()) + " (" + x.getMessage() + ")"); Descent.deleteIn(projectRoot, e.getKey()); }
        }
        if (!notRenamed.isEmpty())
            return "it was put back in part: " + notRenamed.size() + " file(s) kept the artifact's own version, whole (" + listed(notRenamed)
                    + "), and no file of " + projectRoot.relativize(dest) + " was taken away";
        for (Path old : Descent.filesIn(projectRoot, dest, d -> false, Integer.MAX_VALUE, Integer.MAX_VALUE))
            if (!held.contains(dest.relativize(old).toString())) Descent.deleteIn(projectRoot, old);
        return null;
    }

    private static String listed(List<String> items) {
        return String.join("; ", items.size() > 5 ? items.subList(0, 5) : items) + (items.size() > 5 ? "; …" : "");
    }
}
