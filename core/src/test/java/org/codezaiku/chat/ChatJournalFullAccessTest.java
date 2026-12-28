package org.codezaiku.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full-access journaling behavior in {@link ChatJournal}: outside-root pre-images and undo when
 * {@code fullAccess} is enabled, strict confinement when disabled, and honest {@code PARTIAL}
 * reporting for unsandboxed shell commands.
 */
class ChatJournalFullAccessTest {

    @Test
    void confinementStillHoldsWhenFullAccessIsOff(@TempDir Path root, @TempDir Path outside, @TempDir Path store)
            throws Exception {
        Path ext = outside.resolve("external.txt");
        Files.writeString(ext, "original\n");

        var j = new ChatJournal(root, store);
        assertFalse(j.isFullAccess());
        j.beginStep("edit external.txt");
        j.preWrite(ext.toString());
        Files.writeString(ext, "modified\n");

        String res = j.undo(1);
        assertThat(res).startsWith("rewound 1 step").contains("0 file(s) restored");
        assertThat(Files.readString(ext)).isEqualTo("modified\n");
    }

    @Test
    void fullAccessCapturesAndRestoresOutsideProjectEdit(@TempDir Path root, @TempDir Path outside, @TempDir Path store)
            throws Exception {
        Path ext = outside.resolve("notes.txt");
        Files.writeString(ext, "before\n");

        var j = new ChatJournal(root, store);
        j.fullAccess(true);
        assertTrue(j.isFullAccess());

        j.beginStep("edit " + ext);
        j.preWrite(ext.toString());
        Files.writeString(ext, "after\n");

        // Even if full-access is toggled off before /undo, the already-captured step still rewinds cleanly.
        j.fullAccess(false);
        String res = j.undo(1);
        assertThat(res).startsWith("rewound 1 step").contains("1 file(s) restored").doesNotContain("PARTIAL");
        assertThat(Files.readString(ext)).isEqualTo("before\n");
    }

    @Test
    void fullAccessRemovesNewlyCreatedOutsideFileOnUndo(@TempDir Path root, @TempDir Path outside, @TempDir Path store)
            throws Exception {
        Path created = outside.resolve("created.txt");
        assertFalse(Files.exists(created));

        var j = new ChatJournal(root, store);
        j.fullAccess(true);
        j.beginStep("write " + created);
        j.preWrite(created.toString());
        Files.writeString(created, "brand new\n");

        String res = j.undo(1);
        assertThat(res).startsWith("rewound 1 step").contains("1 removed").doesNotContain("PARTIAL");
        assertFalse(Files.exists(created));
    }

    @Test
    void fullAccessSurgicalUndoSeparatesInProjectAndOutsideSteps(
            @TempDir Path root, @TempDir Path outside, @TempDir Path store) throws Exception {
        Path inside = root.resolve("in.txt");
        Path ext = outside.resolve("out.txt");
        Files.writeString(inside, "in-v1\n");
        Files.writeString(ext, "out-v1\n");

        var j = new ChatJournal(root, store);
        j.fullAccess(true);

        j.beginStep("edit in.txt");
        j.preWrite("in.txt");
        Files.writeString(inside, "in-v2\n");

        j.beginStep("edit out.txt");
        j.preWrite(ext.toString());
        Files.writeString(ext, "out-v2\n");

        j.undo(1);
        assertThat(Files.readString(ext)).isEqualTo("out-v1\n");
        assertThat(Files.readString(inside)).isEqualTo("in-v2\n");

        j.undo(1);
        assertThat(Files.readString(inside)).isEqualTo("in-v1\n");
    }

    @Test
    void preShellUnderFullAccessSkipsTreeSnapshotAndMarksPartialHonestly(
            @TempDir Path root, @TempDir Path outside, @TempDir Path store) throws Exception {
        Path inside = root.resolve("kept.txt");
        Path ext = outside.resolve("ext.txt");
        Files.writeString(inside, "v1\n");
        Files.writeString(ext, "ext-v1\n");

        var j = new ChatJournal(root, store);
        j.fullAccess(true);
        j.beginStep("run `touch`");
        j.preShell();
        Files.writeString(inside, "shell-touched\n");
        Files.writeString(ext, "shell-touched-outside\n");

        String res = j.undo(1);
        assertThat(res).contains("PARTIAL").contains("full-access");
        // No tree snapshot was taken under full-access, so shell changes remain and undo says so honestly.
        assertThat(Files.readString(inside)).isEqualTo("shell-touched\n");
        assertThat(Files.readString(ext)).isEqualTo("shell-touched-outside\n");
    }

    @Test
    void fullAccessInProjectSymlinkToOutsideTargetBacksUpAndRestoresRealTargetWithoutDeletingSymlink(
            @TempDir Path root, @TempDir Path outside, @TempDir Path store) throws Exception {
        Path realTarget = outside.resolve("hosts.conf");
        Files.writeString(realTarget, "127.0.0.1 localhost\n");
        Path link = root.resolve("hosts-link");
        Files.createSymbolicLink(link, realTarget);

        var j = new ChatJournal(root, store);
        j.fullAccess(true);
        j.beginStep("edit hosts-link");
        j.preWrite("hosts-link");

        // Verify outside backup copy and step directory received owner-only POSIX permissions.
        Path undoRoot = store.resolve("undo");
        try (var stream = Files.walk(undoRoot)) {
            List<Path> backups = stream.filter(p -> p.toString().endsWith(".pre")).toList();
            assertThat(backups).hasSize(1);
            try {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(backups.get(0))))
                        .isEqualTo("rw-------");
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(backups.get(0).getParent())))
                        .isEqualTo("rwx------");
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem (Windows).
            }
        }

        // Modify target through the symlink, then undo.
        Files.writeString(link, "127.0.0.1 tampered\n");
        String res = j.undo(1);

        assertThat(res).startsWith("rewound 1 step").contains("1 file(s) restored").doesNotContain("PARTIAL");
        assertTrue(Files.isSymbolicLink(link), "in-project symlink must stay intact on undo");
        assertThat(Files.readString(realTarget)).isEqualTo("127.0.0.1 localhost\n");
    }

    @Test
    void preShellSkipsWholeTreeCopyOnHomeDirectoryImmediately(@TempDir Path store) throws Exception {
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        var j = new ChatJournal(home, store);
        j.beginStep("run `timeout 10 ssh`");
        j.preShell();
        String r = j.undo(1);
        assertThat(r).contains("PARTIAL").contains("without a tree snapshot");
    }
}
