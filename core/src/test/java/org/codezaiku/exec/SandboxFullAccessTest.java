package org.codezaiku.exec;

import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Session-scoped full-access mode in {@link Sandbox}: per-project isolation, unlocking commands on
 * hosted models or hosts without an OS sandbox, opening the network, warning lines, and clean reset.
 */
class SandboxFullAccessTest {

    private static final Sandbox.Found NONE =
            new Sandbox.Found(Sandbox.Kind.NONE, "no OS sandbox here", 0, false, null);
    private static final Sandbox.Found LANDLOCK_NETNS =
            new Sandbox.Found(Sandbox.Kind.LANDLOCK, null, 8, true, "/usr/bin/python3", true);
    private static final Sandbox.Found SEATBELT =
            new Sandbox.Found(Sandbox.Kind.SEATBELT, null, 0, true, "/usr/bin/sandbox-exec", false);

    @TempDir Path home;
    @TempDir Path projectA;
    @TempDir Path projectB;
    private String realHome;

    @BeforeEach
    void before() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
    }

    @AfterEach
    void after() {
        Sandbox.clearFullAccess(projectA);
        Sandbox.clearFullAccess(projectB);
        Sandbox.clearHostedForTests(projectA);
        Sandbox.clearHostedForTests(projectB);
        Sandbox.forTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    @Test
    void fullAccessIsIsolatedPerProjectAndClearsCleanly() {
        assertFalse(Sandbox.isFullAccess(projectA));
        assertFalse(Sandbox.isFullAccess(projectB));
        assertFalse(Sandbox.isFullAccess(null));

        Sandbox.fullAccess(projectA, true);
        assertTrue(Sandbox.isFullAccess(projectA));
        assertFalse(Sandbox.isFullAccess(projectB), "enabling full-access for one project must not affect another");

        Sandbox.clearFullAccess(projectA);
        assertFalse(Sandbox.isFullAccess(projectA));
        assertFalse(Sandbox.isFullAccess(projectB));

        Sandbox.fullAccess(projectA, true);
        Sandbox.fullAccess(projectA, false);
        assertFalse(Sandbox.isFullAccess(projectA));
    }

    @Test
    void commandsRunUnlocksHostedModelWithoutSandboxOnlyForFullAccessProject() {
        Sandbox.forTests(NONE);
        Sandbox.hostedForTests(projectA, true);
        Sandbox.hostedForTests(projectB, true);

        assertFalse(Sandbox.commandsRun(projectA), "hosted model without sandbox normally refuses commands");
        assertFalse(Sandbox.commandsRun(projectB));

        Sandbox.fullAccess(projectA, true);
        assertTrue(Sandbox.commandsRun(projectA), "full-access unlocks commands even on hosted model without sandbox");
        assertFalse(Sandbox.commandsRun(projectB), "other hosted projects stay locked");

        Sandbox.clearFullAccess(projectA);
        assertFalse(Sandbox.commandsRun(projectA), "clearing full-access restores refusal");
    }

    @Test
    void netReturnsOpenUnderFullAccessEvenWhenClosedByModelOrConfig() throws IOException {
        Sandbox.forTests(LANDLOCK_NETNS);
        Sandbox.hostedForTests(projectA, true);
        Sandbox.hostedForTests(projectB, true);

        assertEquals(Sandbox.Net.NAMESPACE, Sandbox.net(projectA));
        assertEquals(Sandbox.Net.NAMESPACE, Sandbox.net(projectB));

        Sandbox.fullAccess(projectA, true);
        assertEquals(Sandbox.Net.OPEN, Sandbox.net(projectA));
        assertEquals(Sandbox.Net.NAMESPACE, Sandbox.net(projectB));

        // Even an explicit sandbox.network=closed config is bypassed while session full-access is active.
        Config.set("sandbox.network", "closed");
        assertEquals(Sandbox.Net.OPEN, Sandbox.net(projectA));
        assertEquals(Sandbox.Net.NAMESPACE, Sandbox.net(projectB));

        // macOS Seatbelt loopback restriction is also bypassed under full-access.
        Sandbox.forTests(SEATBELT);
        assertEquals(Sandbox.Net.OPEN, Sandbox.net(projectA));
        assertEquals(Sandbox.Net.LOOPBACK, Sandbox.net(projectB));

        Sandbox.clearFullAccess(projectA);
        assertEquals(Sandbox.Net.LOOPBACK, Sandbox.net(projectA));
    }

    @Test
    void linesShowUnmistakableOffNoticeAndHostedWarning() {
        Sandbox.forTests(LANDLOCK_NETNS);
        Sandbox.fullAccess(projectA, true);

        List<String> localLines = Sandbox.lines(projectA, false);
        assertEquals(1, localLines.size(), localLines.toString());
        assertEquals(
                "sandbox: OFF (full-access mode for this session — commands run directly on this host with your environment and network)",
                localLines.get(0));

        List<String> hostedLines = Sandbox.lines(projectA, true);
        assertEquals(2, hostedLines.size(), hostedLines.toString());
        assertEquals(localLines.get(0), hostedLines.get(0));
        assertEquals(
                "  warning: hosted model active — whatever a command prints (even after redaction) may be sent to the model host.",
                hostedLines.get(1));

        // Turning full-access off restores ordinary sandbox reporting.
        Sandbox.clearFullAccess(projectA);
        Sandbox.forTests(NONE);
        List<String> normalLines = Sandbox.lines(projectA, true);
        assertTrue(normalLines.get(0).startsWith("sandbox: none ("), normalLines.toString());
    }

    @Test
    void refusedNoteIsEmptyUnderFullAccess() {
        Sandbox.fullAccess(projectA, true);
        assertEquals("", Sandbox.refusedNote(projectA, 0L));
    }
}
