package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.Programs;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 9: a perl built without perl's syscall, first on the person's PATH, as on a Mac whose PATH puts a package manager's perl before
 * /usr/bin (the hosted Mac of 0.3.22's CI: there every command of a job failed with "The syscall function is unimplemented at -e line 5.",
 * the lead of each launch dying of its setsid). Here that perl is a stand-in: the system's own perl with one small module that makes
 * syscall die with those words. A job's ordinary commands (a file tool that makes a folder, a search, a shell command, a commit in the
 * sandbox) answer as they do with the system's perl, and a command left running is ended at the job's end. Where the lead itself runs on
 * such a perl (a Mac without /usr/bin/perl; the test's hook here), the launch takes a process group of its own, what is left in it is
 * ended all the same, and the job's last line says what such a launch cannot find. On Linux no launch of a job is led: the job runs with
 * the stand-in first on its PATH all the same.
 */
class RunLeadPerlTest {

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    static final String UNIMPLEMENTED = "The syscall function is unimplemented";

    @TempDir Path tmp;
    String realHome;
    Path perl;

    @BeforeEach void before() throws Exception {
        tmp = tmp.toRealPath();
        Sandbox.Found machine = Sandbox.probe();
        assumeTrue(machine.on(), "skipped: no sandbox on this machine (" + machine.why() + ")");
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/perl")), "skipped: no /usr/bin/perl for the stand-in to wrap");
        realHome = RunPins.homeAt(tmp.resolve("home"));
        Sandbox.forTests(machine);
        RulePaths.forgetForTests();
        perl = standIn(tmp.resolve("perl-first"));
        Map<String, String> person = new LinkedHashMap<>(System.getenv());
        person.put("PATH", perl.getParent() + ":" + System.getenv("PATH"));
        // the person's own perl's variables: a module built for another perl, loaded by PERL5OPT, which dies as it loads; no perl of
        // CodeZaiku's own (the lead, the reading of a launch's session) may read them
        Path other = Files.createDirectories(tmp.resolve("other-perl-lib"));
        Files.writeString(other.resolve("DiesOnLoad.pm"), "die \"a module of another perl\\n\";\n");
        person.put("PERL5LIB", other.toString());
        person.put("PERL5OPT", "-MDiesOnLoad");
        Programs.envForTests(person);
    }

    @AfterEach void after() {
        JobGroup.leadPerlForTests(null);
        Programs.envForTests(null);
        RulePaths.forgetForTests();   // every group ended
        Sandbox.forTests(null);
        if (realHome != null) RunPins.homeBack(realHome);
        List<Long> left = RunJobGroupTest.inFolder(tmp);
        for (Long pid : left) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        assertEquals(List.of(), left, "nothing of the test's still running in its folder");
    }

    /** A perl whose syscall dies as one built without it does: the system's perl, given a module that makes the call die with its words. */
    static Path standIn(Path dir) throws Exception {
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Files.writeString(lib.resolve("NoSyscall.pm"), "package NoSyscall;\n"
                + "BEGIN { *CORE::GLOBAL::syscall = sub { my (undef, $file, $line) = caller; die \"" + UNIMPLEMENTED + " at $file line $line.\\n\" } }\n1;\n");
        Path p = dir.resolve("perl");
        Files.writeString(p, "#!/bin/sh\nexec /usr/bin/perl -I'" + lib + "' -MNoSyscall \"$@\"\n");
        assertTrue(p.toFile().setExecutable(true));
        return p;
    }

    /** The model's calls, one a turn, then done: a folder made by a write, a search, a shell command, a commit, a sleep left running. */
    static RecordingModel ordinaryCommands() throws Exception {
        List<ObjectNode> calls = List.of(
                RecordingModel.calls("write_file", RecordingModel.J.createObjectNode().put("path", "new/sub/made.txt").put("content", "made\n")),
                RecordingModel.calls("search_code", RecordingModel.J.createObjectNode().put("pattern", "def sub")),
                RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "echo shell-ran")),
                RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command",
                        "git add -A && git -c user.name=t -c user.email=t@example.test -c gc.auto=0 -c maintenance.auto=false commit -qm by-the-model "
                                + "&& echo committed")),
                RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "sleep 300 >/dev/null 2>&1 &")));
        return new RecordingModel(req -> {
            int made = 0;
            for (JsonNode m : req.path("messages")) if ("assistant".equals(m.path("role").asText())) made += m.path("tool_calls").size();
            return made < calls.size() ? calls.get(made) : RecordingModel.calls("task_done", "{\"summary\":\"Done.\"}");
        });
    }

    /** The answers the model was given, in order. */
    static List<String> answers(RecordingModel m) {
        List<JsonNode> rs = m.requests();
        List<String> out = new ArrayList<>();
        for (JsonNode msg : rs.get(rs.size() - 1).path("messages")) if ("tool".equals(msg.path("role").asText())) out.add(msg.path("content").asText());
        return out;
    }

    /** The job's ordinary commands, answered as with the system's perl; the sleep it left is ended with it. */
    static JsonNode ranAsUsual(Path proj, RecordingModel m) throws Exception {
        RunPins.Ran r = RunPins.run(proj, "Make a folder, look for sub, run a command, commit.", "--drive", m.url(), "--model", "stand-in", "--no-commit");
        List<String> all = answers(m);
        assertTrue(all.size() >= 5, "an answer to each of the five calls: " + all);
        List<String> a = all.subList(0, 5);   // then task_done's own
        for (String x : a) assertFalse(x.contains(UNIMPLEMENTED), "an answer of perl's syscall: " + x);
        assertTrue(a.get(0).startsWith("wrote"), "the write made its folder: " + a.get(0));
        assertEquals("made\n", Files.readString(proj.resolve("new/sub/made.txt")));
        assertTrue(a.get(1).contains("calc.py:1:"), "the search: " + a.get(1));
        assertTrue(a.get(2).contains("shell-ran"), "the shell command: " + a.get(2));
        assertTrue(a.get(3).contains("committed"), "the commit in the sandbox: " + a.get(3));
        // the commit was made (--no-commit puts the branch back at the job's end; the reflog keeps what the command did)
        Process log = new ProcessBuilder("git", "reflog", "--format=%gs").directory(proj.toFile()).redirectErrorStream(true).start();
        String reflog = ChildOutput.all(log, 30_000);
        assertTrue(reflog.contains("commit: by-the-model"), reflog);
        JsonNode left = r.doc().path("leftRunning");
        assertTrue(left.path("names").toString().contains("\"sleep\""), "the sleep, ended with the job: " + r.doc());
        return left;
    }

    /** The stand-in is what a person's PATH gives first, and its syscall dies with the words the hosted Mac printed. */
    static void standInFirst(Path perl) throws Exception {
        assertEquals(perl, Programs.find(null, "perl").path(), "the stand-in is the perl the PATH gives first");
        Process p = new ProcessBuilder(perl.toString(), "-e", "syscall(147)").redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 30_000);
        assertTrue(out.contains(UNIMPLEMENTED + " at -e line 1."), "the stand-in's syscall dies as such a perl's does: " + out);
    }

    @Test void aPerlWithoutSyscallFirstOnThePathChangesNothingOfAJobsCommands() throws Exception {
        standInFirst(perl);
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = ordinaryCommands()) {
            JsonNode left = ranAsUsual(proj, m);
            // on macOS the lead runs on the system's perl, which the PATH does not decide: a launch has its session, as before
            if (MAC) assertEquals("On macOS a process that put itself in a session of its own, or that a program outside the sandbox started, may "
                    + "still be running.", left.path("note").asText(), left.toString());
        }
    }

    @Test void onALeadPerlWithoutSyscallALaunchTakesAProcessGroupOfItsOwn() throws Exception {
        assumeTrue(MAC, "skipped: only macOS leads a job's launches");
        standInFirst(perl);
        JobGroup.leadPerlForTests(perl);
        Path proj = RunPins.project(tmp);
        RunPins.gitInit(proj);
        try (RecordingModel m = ordinaryCommands()) {
            JsonNode left = ranAsUsual(proj, m);
            assertFalse(left.path("grouped").asBoolean(true), left.toString());
            assertEquals("On macOS a process that put itself in a process group or a session of its own, or that a program outside the sandbox "
                    + "started, may still be running.", left.path("note").asText(), left.toString());
        }
    }
}
