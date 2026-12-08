package org.codezaiku.exec;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A job group's PID namespace is held by this program from the group's making to its end, and let go after: two hundred jobs, each
 * with its command and its end, and this program's open descriptors counted before and after. Every group here ends as a job's end
 * ends it (alive, looked at by the namespace held), so nothing is freed while a look could take it.
 */
class GroupHeldTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on() && real.kind() == Sandbox.Kind.LANDLOCK, "skipped: job groups are made only under Linux's Landlock sandbox");
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
    }

    @AfterEach void after() {
        RulePaths.forgetForTests();
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** This program's open descriptors, and how many of them are open on the PID namespace {@code pidIno}. */
    static int[] fds(long pidIno) throws IOException {
        int all = 0, on = 0;
        try (var s = Files.newDirectoryStream(Path.of("/proc/self/fd"))) {
            for (Path p : s) {
                all++;
                try { if (Files.readSymbolicLink(p).toString().equals("pid:[" + pidIno + "]")) on++; } catch (IOException ignored) { /* closed */ }
            }
        }
        return new int[]{all, on};
    }

    @Test void theGroupsNamespaceIsHeldFromItsMakingToItsEndAndLetGoAfterTwoHundredJobs() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("p"));
        RulePaths.jobBegins(p);
        Process warm = Sandbox.in(p).shell("true").start();   // the first of each kind of launch opens what stays open (a log, a class)
        ChildOutput.all(warm, 60_000);
        warm.waitFor(60, TimeUnit.SECONDS);
        RulePaths.jobEnds(p);
        int before = fds(0)[0];
        for (int i = 0; i < 200; i++) {
            RulePaths.jobBegins(p);
            Process c = Sandbox.in(p).shell("true").start();
            ChildOutput.all(c, 60_000);
            assertTrue(c.waitFor(60, TimeUnit.SECONDS));
            JobGroup.Group g = JobGroup.of(p, Sandbox.found());
            assertNotNull(g.held(), "held from the group's making");
            assertEquals(1, fds(g.pidIno())[1], "one descriptor of this program open on the group's namespace while the job runs");
            assertEquals(g.held().ino(), g.pidIno());
            RulePaths.jobEnds(p);
            assertEquals(0, fds(g.pidIno())[1], "let go at the job's end");
        }
        int after = fds(0)[0];
        System.out.println("this program's open descriptors: " + before + " before, " + after + " after two hundred jobs");
        assertTrue(after - before <= 3, "this program's open descriptors before " + before + ", after two hundred jobs " + after);
    }

    /**
     * The reader's direct call (round 12, A2): a hold takes the namespace of the first process it names, read before and after the open,
     * and only while the group's holder lives; never a namespace some other descriptor of this program happens to be open on.
     */
    @Test void aHoldTakesOnlyTheNamespaceOfTheFirstProcessItNamesWhileItsHolderLives() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("p"));
        RulePaths.jobBegins(p);
        Process c = Sandbox.in(p).shell("true").start();
        ChildOutput.all(c, 60_000);
        c.waitFor(60, TimeUnit.SECONDS);
        JobGroup.Group g = JobGroup.of(p, Sandbox.found());
        assertNotNull(g.held(), "the group's own hold");
        long me = ProcessHandle.current().pid();
        assertEquals(null, JobGroup.hold(me, JobGroup.startOf(me), g.pidIno(), g.holder()),
                "this program's own first process is not in the group's namespace, whatever else this program holds open on it");
        Process gone = new ProcessBuilder("true").start();
        gone.waitFor(10, TimeUnit.SECONDS);
        assertEquals(null, JobGroup.hold(g.init(), g.initStart(), g.pidIno(), gone), "a holder that is gone pinned nothing");
        JobGroup.Held again = JobGroup.hold(g.init(), g.initStart(), g.pidIno(), g.holder());
        assertNotNull(again, "the group's first process, with its holder alive: held");
        assertEquals(g.pidIno(), again.ino());
        assertEquals(2, fds(g.pidIno())[1]);
        again.channel().close();
        assertEquals(1, fds(g.pidIno())[1]);
        RulePaths.jobEnds(p);
        assertEquals(0, fds(g.pidIno())[1]);
    }

    /**
     * Round 12, A3: an answer of the sandbox's helper that cannot be read opens nothing: a stand-in for the helper says a group of its
     * own first process with a user namespace number that is not a number, and stays alive; no descriptor is left open on any namespace.
     */
    @Test void aHelperAnswerThatCannotBeReadOpensNothing() throws Exception {
        Path p = Files.createDirectories(tmp.resolve("q"));
        Path standIn = Files.createDirectories(tmp.resolve("bin")).resolve("stand-in");
        Files.writeString(standIn, "#!/bin/sh\necho \"group $$ notanumber $(stat -L -c %i /proc/$$/ns/pid)\"\nexec sleep 30\n");
        assertTrue(standIn.toFile().setExecutable(true, true));
        Programs.standInForTests(standIn);
        Sandbox.Found real = Sandbox.found();
        Sandbox.Found f = new Sandbox.Found(real.kind(), real.why(), real.level(), real.socketFilter(), standIn.toString(), real.netns());
        String own = Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
        long ino = Long.parseLong(own.substring(5, own.length() - 1));
        try {
            int before = fds(ino)[1];
            assertEquals(null, JobGroup.of(p, f), "no group from an answer that cannot be read");
            assertEquals(before, fds(ino)[1], "nothing left open");
            assertEquals("the sandbox's helper made none", JobGroup.noGroup(p));
        } finally {
            Programs.standInForTests(null);
        }
    }
}
