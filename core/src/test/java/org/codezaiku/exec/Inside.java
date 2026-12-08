package org.codezaiku.exec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A program of a test's own run inside a user and PID namespace of the test's own with its own /proc (unshare --user --map-current-user
 * --pid --fork --mount-proc), under a first process of the test's own that reaps what is left to it: the cases that free a job group's
 * namespace number run there, so that the only processes a look by that number can see, or end, are the test's. This machine runs the
 * person's own containers and services under the same account; nothing of theirs is in that namespace.
 */
public final class Inside {
    private Inside() { }

    /**
     * The first process of the namespace: it starts the program it is given and reaps every process left to it, as the system's own
     * first process does (a Java program reaps only what it started, and a group's first process left unreaped would hold its namespace,
     * which is not how a machine runs); it ends when that program ends, and with it everything still inside.
     */
    static final String REAPER = String.join("\n",
            "import os, sys",
            "pid = os.fork()",
            "if pid == 0:",
            "    os.execv(sys.argv[1], sys.argv[1:])",
            "code = 1",
            "while True:",
            "    try:",
            "        p, st = os.waitpid(-1, 0)",
            "    except ChildProcessError:",
            "        break",
            "    if p == pid:",
            "        code = os.waitstatus_to_exitcode(st)",
            "        break",
            "os._exit(code if code >= 0 else 1)");

    /** Whether such a namespace can be made here. */
    public static boolean canBeMade() {
        if (!Files.isExecutable(Path.of("/usr/bin/unshare")) || !Files.isExecutable(Path.of("/usr/bin/python3"))) return false;
        try {
            Process p = new ProcessBuilder("/usr/bin/unshare", "--user", "--map-current-user", "--pid", "--fork", "--mount-proc", "true")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * {@code main}'s case {@code which}, run inside: its "RESULT name=value" lines by name, and its whole output as "_out". The program
     * is given the case, a home of its own, a folder of its own, and the test's own PID namespace, which it checks it is not in.
     */
    public static Map<String, String> run(Path tmp, Class<?> main, String which) throws Exception {
        assumeTrue(canBeMade(), "skipped: no user and PID namespace of the test's own can be made here (unshare --user --pid), and this case frees a "
                + "namespace's number, which must not be done where the machine's other programs could be given it");
        Path home = Files.createDirectories(tmp.resolve("home-" + which)), work = Files.createDirectories(tmp.resolve("work-" + which));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String outer = Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
        List<String> cmd = new ArrayList<>(List.of("/usr/bin/unshare", "--user", "--map-current-user", "--pid", "--fork", "--mount-proc",
                "/usr/bin/python3", "-I", "-S", "-c", REAPER, java, "-XX:-UsePerfData", "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"),
                main.getName(), which, home.toString(), work.toString(), outer));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("CODEZAIKU_SANDBOX", "on");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(180, TimeUnit.SECONDS), out);
        Map<String, String> r = new LinkedHashMap<>();
        for (String l : out.split("\n")) if (l.startsWith("RESULT ") && l.contains("=")) r.put(l.substring(7, l.indexOf('=')), l.substring(l.indexOf('=') + 1));
        assertTrue(out.contains("\nDONE") || out.startsWith("DONE"), "the inside program did not finish: " + out);
        assumeTrue(!r.containsKey("skip"), r.get("skip"));
        r.put("_out", out);
        return r;
    }

    /**
     * For an inside program: stop at once unless it runs inside a PID namespace other than the test's ({@code outer}), with its own /proc
     * (it sees a handful of processes), as the second process there, under the test's reaper. Never on the machine itself.
     */
    public static void mustBeInside(String outer) throws Exception {
        long seen = 0;
        try (var ps = Files.newDirectoryStream(Path.of("/proc"), q -> q.getFileName().toString().chars().allMatch(Character::isDigit))) {
            for (Path ignored : ps) seen++;
        }
        if (Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString().equals(outer) || ProcessHandle.current().pid() > 2 || seen > 20) {
            System.out.println("not inside a PID namespace of the test's own: stop");
            System.exit(3);
        }
    }
}
