package org.codezaiku.acp;

import org.codezaiku.exec.Inside;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An ACP cancel ends its own session's command, with what it started, and nothing of another session's: two sessions, each with a
 * command running in the sandbox; one is cancelled; the other's command goes on and ends by itself, its group alive. Until 0.3.23 a cancel
 * sent every process the server had started a SIGTERM: the other session's command, and every job group's holder. On Linux it runs
 * inside a user and PID namespace of the test's own (Inside); on macOS, which has no namespaces, in a program of its own as it is.
 */
class AcpCancelTest {

    @TempDir Path tmp;

    @Test void aCancelEndsItsOwnSessionsCommandAndLeavesTheOtherSessionsRunning() throws Exception {
        Map<String, String> r = System.getProperty("os.name").toLowerCase().contains("mac") ? onMac("cancel") : Inside.run(tmp, AcpCancelInside.class, "cancel");
        String out = r.get("_out");
        assertEquals("true", r.get("bothRunning"), out);
        assertEquals("false", r.get("aFinished"), "the cancelled command did not run on to its end: " + out);
        assertTrue(Long.parseLong(r.get("aReturnedMillis")) < 5000, "the cancelled command returned at once: " + out);
        assertEquals("1", r.get("bRunningAfterCancel"), "the other session's command still running: " + out);
        assertEquals("true", r.get("bFinished"), "the other session's command ended by itself: " + out);
        assertEquals("0", r.get("aLeftRunning"), "nothing of the cancelled command left running, what it left in the background too: " + out);
        if (!System.getProperty("os.name").toLowerCase().contains("mac")) {
            assertEquals("true true", r.get("groupsBefore"), out);
            assertEquals("true", r.get("bGroupAliveAfterCancel"), "the other session's group alive: " + out);
        }
    }

    /** Round 12, B3: two sessions in one folder: the other session's command is ended too, and its result says why. */
    @Test void aCommandEndedByACancelInItsFolderSaysWhy() throws Exception {
        Map<String, String> r = System.getProperty("os.name").toLowerCase().contains("mac") ? onMac("sameFolder") : Inside.run(tmp, AcpCancelInside.class, "sameFolder");
        String out = r.get("_out");
        assertEquals("true", r.get("bEnded"), out);
        assertEquals("true", r.get("bSaysWhy"), out);
    }

    /**
     * A second session's end in the folder, after the first session's cancel ended what the first had left: the second's own process is
     * said as still running at the job's end, the first's as ended before it by a cancel. Until 0.3.24 both were said as "still running
     * at the job's end", the second session's end naming a process it never ran and that had ended earlier.
     */
    @Test void aLaterSessionsEndSaysWhatACancelHadEndedApartFromItsOwn() throws Exception {
        Map<String, String> r = System.getProperty("os.name").toLowerCase().contains("mac") ? onMac("laterSession") : Inside.run(tmp, AcpCancelInside.class, "laterSession");
        String out = r.get("_out");
        assertEquals("1", r.get("xLeftBeforeCancel"), out);
        assertEquals("0", r.get("xLeftAfterCancel"), "the cancel ended what the cancelled prompt had left: " + out);
        assertEquals("none", r.get("xEnd"), "the first prompt's end says nothing while another prompt of the folder runs: " + out);
        assertEquals("1 [sleep]", r.get("yEnd"), "the later prompt's end ended its own process, and counts only that: " + out);
        assertEquals("1 [sleep]", r.get("yByCancel"), "what the cancel had ended is kept apart: " + out);
        // the two sentences, each in its own words (macOS puts its note on what an end cannot find between them)
        assertTrue(r.get("yLine").startsWith("sandbox: 1 process still running at the job's end was ended with it: sleep."), out);
        assertTrue(r.get("yLine").endsWith(" 1 process was ended before the job's end, when a prompt working in this folder was cancelled: sleep."), out);
        assertEquals("0", r.get("left"), out);
    }

    /** macOS: the program as it is, in a process of its own (no namespaces there, so nothing to keep it from). */
    Map<String, String> onMac(String which) throws Exception {
        Path home = Files.createDirectories(tmp.resolve("home-" + which)), work = Files.createDirectories(tmp.resolve("work-" + which));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>(List.of(java, "-XX:-UsePerfData", "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"), AcpCancelInside.class.getName(),
                which, home.toString(), work.toString(), "none"));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(180, TimeUnit.SECONDS), out);
        Map<String, String> r = new LinkedHashMap<>();
        for (String l : out.split("\n")) if (l.startsWith("RESULT ") && l.contains("=")) r.put(l.substring(7, l.indexOf('=')), l.substring(l.indexOf('=') + 1));
        assumeTrue(!r.containsKey("skip"), r.get("skip"));
        r.put("_out", out);
        return r;
    }
}
