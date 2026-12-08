package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 10, on the path a host drives, under this machine's sandbox with a stand-in model: a run whose command sets core.fsmonitor
 * and whose end's look cannot be made (the look's helper is a stand-in that reads as the real one until the command has left a mark
 * in the project, and from then on answers as one that met a name swapped under it). The settings are put back without reading, and
 * the run's document says so in gitGuardEnd, after every field before it but web.
 */
class RunGuardEndTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void before() throws Exception {
        tmp = tmp.toRealPath();
        Sandbox.Found machine = Sandbox.probe();
        assumeTrue(machine.on(), "skipped: no sandbox on this machine (" + machine.why() + ")");
        realHome = RunPins.homeAt(tmp.resolve("home"));
        Sandbox.forTests(machine);
        RulePaths.forgetForTests();
    }

    @AfterEach void after() {
        GitDirGuard.lookForTests(null);
        GitDirGuard.forgetForTests();
        RulePaths.forgetForTests();
        Sandbox.forTests(null);
        if (realHome != null) RunPins.homeBack(realHome);
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=Test Person", "-c", "user.email=test@example.invalid", "-C", dir.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
        pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        return out;
    }

    @Timeout(180)
    @Test void aRunWhoseEndCannotLookPutsBackAndSaysSoInItsDocument() throws Exception {
        String python = null;
        for (String p : List.of("/usr/bin/python3", "/usr/local/bin/python3", "/opt/homebrew/bin/python3")) if (python == null && Files.isExecutable(Path.of(p))) python = p;
        assumeTrue(python != null, "no python3 for the stand-in");
        Path proj = RunPins.project(tmp);
        git(proj, "init", "-q", ".");
        git(proj, "add", "calc.py");
        git(proj, "commit", "-qm", "first");
        Path look = Files.writeString(tmp.resolve("look-until-the-mark"), "#!/bin/sh\nroot=$5\n"
                + "if [ -e \"$root/.cz-mark\" ]; then printf '{\"changed\": \".git/config\"}'; exit 3; fi\nexec " + python + " \"$@\"\n");
        assertTrue(look.toFile().setExecutable(true));
        GitDirGuard.lookForTests(look.toString());
        String command = "git config core.fsmonitor \"$PWD/fsm.sh\" && touch .cz-mark && echo set";
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"Done.\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", command)))) {
            RunPins.Ran r = RunPins.run(proj, RunPins.TASK, "--drive", m.url(), "--model", "stand-in");
            JsonNode end = r.doc().path("gitGuardEnd");
            assertEquals("whole", end.path("putBack").asText(), r.doc().toString());
            assertTrue(end.path("why").asText().startsWith(".git/config was no longer the file it had looked at"), end.toString());
            assertEquals("[\".git/config\"]", end.path("changed").toString(), end.toString());
            List<String> k = RunPins.keysBeforeWeb(r.doc());
            assertEquals("gitGuardEnd", k.get(k.size() - 1), "after every field before it, web last of all: " + k);
        }
        assertEquals("", git(proj, "config", "core.fsmonitor").strip(), "put back");
    }
}
