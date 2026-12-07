package org.codezaiku.loop;

import org.codezaiku.drive.DriveClient;
import org.codezaiku.library.Library;
import org.codezaiku.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The snapshot of a project and its restore follow no symbolic link, in either direction. They are made by this program, which no
 * sandbox confines: a link in the project to a file outside it was copied by content into the snapshot, and a restore after a
 * regression wrote that content into the project as a plain file its commands could read. A link is left out of the snapshot; a
 * restore never follows a link planted in the snapshot, never writes through one in the project, and leaves a link as it is.
 */
class CheckpointLinkTest {

    @TempDir Path tmp;
    static final String SECRET = "the-secret-" + System.nanoTime();

    static Object newLoop(Path project) throws Exception {
        Constructor<?> c = FamiliarLoop.class.getConstructor(DriveClient.class, ToolRegistry.class, Path.class, String.class, int.class, Library.class);
        return c.newInstance(new DriveClient("http://127.0.0.1:1", "test-model"), null, project, "goal", 1, null);
    }

    static String snapshot(Object loop, int round) throws Exception {
        Method m = FamiliarLoop.class.getDeclaredMethod("snapshotCheckpoint", int.class);
        m.setAccessible(true);
        return (String) m.invoke(loop, round);
    }

    static boolean restore(Object loop, String cp) throws Exception {
        Method m = FamiliarLoop.class.getDeclaredMethod("restoreCheckpoint", String.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(loop, cp);
    }

    /** Whether any file beneath {@code dir} holds the secret, read without following a link. */
    static boolean holdsTheSecret(Path dir) throws Exception {
        try (Stream<Path> w = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) w::iterator) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.readString(p, StandardCharsets.UTF_8).contains(SECRET)) return true;
            }
        }
        return false;
    }

    @Test void aLinkToAFileOutsideIsInNeitherTheSnapshotNorTheProjectAfterARestore() throws Exception {
        Path outside = Files.writeString(Files.createDirectories(tmp.resolve("outside")).resolve("credentials"), SECRET + "\n");
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(project.resolve("app.py"), "VERSION = 1\n");
        Files.createSymbolicLink(project.resolve("x.py"), outside);
        Files.createDirectories(project.resolve("pkg"));
        Files.createSymbolicLink(project.resolve("pkg/creds.py"), outside);

        Object loop = newLoop(project);
        String cp = snapshot(loop, 9001);
        assertNotNull(cp);
        assertTrue(Files.isRegularFile(Path.of(cp).resolve("app.py")), "the project's own file is in the snapshot");
        assertFalse(holdsTheSecret(Path.of(cp)), "no file outside the project reaches the snapshot through a link");

        // the regression: the project's file goes bad, and the run puts the snapshot back
        Files.writeString(project.resolve("app.py"), "VERSION = broken\n");
        assertTrue(restore(loop, cp));
        assertEquals("VERSION = 1\n", Files.readString(project.resolve("app.py")));
        assertTrue(Files.isSymbolicLink(project.resolve("x.py")), "the link is left as it is");
        Files.delete(project.resolve("x.py"));
        Files.delete(project.resolve("pkg/creds.py"));
        assertFalse(holdsTheSecret(project), "and no file of the project holds what lies outside it");
    }

    @Test void aLinkPlantedInTheSnapshotOrInTheProjectsFoldersChangesNothing() throws Exception {
        Path outsideDir = Files.createDirectories(tmp.resolve("outside"));
        Path outside = Files.writeString(outsideDir.resolve("credentials"), SECRET + "\n");
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(project.resolve("app.py"), "VERSION = 1\n");
        Object loop = newLoop(project);
        String cp = snapshot(loop, 9002);
        Path snap = Path.of(cp);

        Files.createSymbolicLink(snap.resolve("planted.py"), outside);              // a link planted in the snapshot
        Files.createDirectories(project.resolve("lib"));
        Files.writeString(snap.resolve("lib.py"), "x\n");
        Files.createDirectories(snap.resolve("lib"));
        Files.writeString(snap.resolve("lib/inner.py"), "INNER\n");
        Files.delete(project.resolve("lib"));
        Files.createSymbolicLink(project.resolve("lib"), outsideDir);              // a folder of the project that is a link out of it

        assertTrue(restore(loop, cp));
        assertFalse(Files.exists(project.resolve("planted.py"), LinkOption.NOFOLLOW_LINKS), "the planted link is not followed into the project");
        assertFalse(Files.exists(outsideDir.resolve("inner.py")), "nothing is written through a link out of the project");
        assertEquals(SECRET + "\n", Files.readString(outside), "the file outside is untouched");
        Files.delete(project.resolve("lib"));
        assertFalse(holdsTheSecret(project));

        // a snapshot folder that is itself a link is not ours: nothing is restored from it
        Path fake = tmp.resolve("fake-round");
        Files.createSymbolicLink(fake, outsideDir);
        assertFalse(restore(loop, fake.toString()));
        assertFalse(Files.exists(project.resolve("credentials")));
    }

    /**
     * The artifact's restore, the reviewer's case: the job made a folder on the way to the artifact's destination a link out of the
     * project ({@code out -> outside}), and the person's own files lie under the link's target where the artifact would go. Nothing
     * there is deleted or written. Then the destination itself a link: it is left as it is.
     */
    @Test void theArtifactsCopyWritesNothingThroughALinkOnTheWayToItsDestination() throws Exception {
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Path theirs = Files.createDirectories(outside.resolve("adapter"));
        Path kept = Files.writeString(theirs.resolve("keep.txt"), "the person's own\n");
        Path project = Files.createDirectories(tmp.resolve("proj"));
        Path snap = Files.createDirectories(project.resolve(".cp-best-artifact"));
        Files.writeString(snap.resolve("adapter.bin"), "best\n");
        Files.createSymbolicLink(project.resolve("out"), outside);               // the job made a folder of the path a link
        newLoop(project);
        // the restore of the keep-best artifact (round 6d: ArtifactCopies, whole or not at all), bestArtifactRel = out/adapter
        String said = ArtifactCopies.restore(project, snap, project.resolve("out/adapter"));
        assertTrue(said != null && said.endsWith("so nothing was put back and out/adapter is as it was"), said);
        assertTrue(Files.exists(kept), "nothing under the link's target is deleted");
        assertFalse(Files.exists(theirs.resolve("adapter.bin")), "nor written there");
        assertTrue(Files.isSymbolicLink(project.resolve("out")));

        ArtifactCopies.restore(project, snap, project.resolve("out"));          // the destination itself a link
        assertTrue(Files.isSymbolicLink(project.resolve("out")), "a destination that is a link is left as it is");
        assertTrue(Files.exists(kept));
        assertFalse(Files.exists(outside.resolve("adapter.bin")));
    }
}
