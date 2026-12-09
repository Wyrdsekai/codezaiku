package org.codezaiku.exec;

import org.codezaiku.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * A program of ProgramOutputTest's and GitReadsTest's own: each case starts a program, or a read of CodeZaiku's own in a project, that
 * waits (a named pipe at .git/HEAD; a program that never ends), and says how it came back. On Linux it runs inside a user and PID
 * namespace of the test's own ({@link Inside}): at its limit {@link ProgramOutput} ends what holds a program's output by the numbers
 * /proc shows, which must not be done where the machine's other programs could be given them. Says what happened, one "RESULT
 * name=value" line at a time, "DONE" last.
 */
public final class GitReadsInside {

    public static void main(String[] a) throws Exception {
        if (!Config.home().toString().startsWith(a[1])) { System.out.println("not the scratch home: stop"); System.exit(3); }
        if (!a[3].equals("none")) Inside.mustBeInside(a[3]);   // on Linux never on the machine itself; macOS has no namespaces
        try {
            switch (a[0]) {
                case "interrupted" -> interrupted();
                case "linesCut" -> linesCut();
                case "childHolds" -> childHolds();
                default -> {
                    Sandbox.Found real = Sandbox.probe();
                    if (!real.on()) { result("skip", "no sandbox here"); break; }
                    Sandbox.forTests(real);
                    Map<String, String> login = new LinkedHashMap<>();
                    login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
                    login.put("LANG", "C.UTF-8");
                    Sandbox.loginForTests(login);
                    RulePaths.forgetForTests();
                    if (a[0].equals("tracking")) tracking(Path.of(a[2]));
                    else if (a[0].equals("into")) into(Path.of(a[2]));
                }
            }
        } finally {
            RulePaths.forgetForTests();
            System.out.println("DONE");
            System.out.flush();
        }
        System.exit(0);
    }

    static void result(String name, Object value) { System.out.println("RESULT " + name + "=" + value); System.out.flush(); }

    /** The processes, this program and its namespace's first aside, whose command line holds {@code word}: by /proc where there is one, else ps's. */
    static int running(String word) {
        long self = ProcessHandle.current().pid();
        // Linux: this program runs inside a namespace of its own, so every process it sees is its own. macOS has none: there only
        // what this program started and what has no parent left (as a process a cut read left would be) is counted, never a
        // process a test running beside this one started (in a whole suite another test's git is always running somewhere)
        boolean all = !System.getProperty("os.name").toLowerCase().contains("mac");
        return (int) ProcessHandle.allProcesses().filter(h -> h.pid() != self && h.pid() != 1 && (all || mine(h, self)) && h.info().commandLine().map(c -> {
            // "git": a program named git (macOS gives it by its path), never a command line that only holds the word
            if (word.equals("git")) return c.matches("(\\S*/)?git( .*)?");
            return c.contains(word);
        }).orElse(false)).count();
    }

    /**
     * What is still running of a case's, once it has had the time the bounded read gives itself to end what held a program's output
     * (two seconds after the program's end) and a loaded machine's margin: looked at until none is left, eight seconds at most. A
     * process the old, unbounded read left stays for good and is counted; one that is being ended as the call returns is not.
     */
    static int settled(IntSupplier count) {
        int n = count.getAsInt();
        for (long until = System.currentTimeMillis() + 8_000; n > 0 && System.currentTimeMillis() < until; n = count.getAsInt()) {
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return n; }
        }
        return n;
    }

    /** macOS: whether {@code h} is this program's own: one it started, directly or not, or one with no parent left. */
    static boolean mine(ProcessHandle h, long self) {
        Optional<ProcessHandle> p = h.parent();
        if (p.isEmpty() || p.get().pid() == 1) return true;
        for (; p.isPresent(); p = p.get().parent()) if (p.get().pid() == self) return true;
        return false;
    }

    static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "init.defaultBranch=main"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS)) throw new IOException("git " + String.join(" ", args) + " did not end");
    }

    /** A repository with one commit, and then a named pipe at its .git/HEAD, which nothing ever opens for writing. */
    static Path pipedRepository(Path at) throws Exception {
        Path r = Files.createDirectories(at).toRealPath();
        git(r, "init", "-q", ".");
        Files.writeString(r.resolve("a.txt"), "a\n");
        git(r, "add", "a.txt");
        git(r, "commit", "-qm", "first");
        Files.delete(r.resolve(".git/HEAD"));
        Process m = new ProcessBuilder("mkfifo", r.resolve(".git/HEAD").toString()).start();
        if (!m.waitFor(10, TimeUnit.SECONDS) || m.exitValue() != 0) throw new IOException("mkfifo failed");
        return r;
    }

    /** A caller interrupted while it waits: it comes back at once, cut off, its flag set again, and the program it waited for is ended. */
    static void interrupted() throws Exception {
        Process p = new ProcessBuilder("sleep", "6185").start();
        ProgramOutput.Read[] got = {null};
        boolean[] flag = {false};
        long[] took = {0};
        Thread caller = Thread.ofPlatform().start(() -> {
            long t0 = System.nanoTime();
            got[0] = ProgramOutput.within(p, 60_000);
            took[0] = (System.nanoTime() - t0) / 1_000_000;
            flag[0] = Thread.currentThread().isInterrupted();
        });
        Thread.sleep(300);
        caller.interrupt();
        caller.join(10_000);
        Thread.sleep(300);
        result("returned", got[0] != null);
        result("cutOff", got[0] != null && got[0].cutOff());
        result("exit", got[0] == null ? "none" : got[0].exit());
        result("flagSetAgain", flag[0]);
        result("tookMillis", took[0]);
        result("left", settled(() -> running("sleep 6185")));
    }

    /**
     * A line reader at its limit, its consumer slower than the program writes: the lines that came are handed on, none after it returns
     * (many more stood in the pipe then), and the program is ended with what it started.
     */
    static void linesCut() throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "seq 1 200000; sleep 6186").start();
        List<String> lines = new ArrayList<>();
        long t0 = System.nanoTime();
        ProgramOutput.Read r = ProgramOutput.lines(p, 1_500, l -> {
            synchronized (lines) { lines.add(l); }
            try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        long took = (System.nanoTime() - t0) / 1_000_000;
        int atReturn;
        synchronized (lines) { atReturn = lines.size(); }
        Thread.sleep(1_500);
        int later;
        synchronized (lines) { later = lines.size(); }
        result("cutOff", r.cutOff());
        result("firstTwo", lines.size() >= 2 && lines.get(0).equals("1") && lines.get(1).equals("2"));
        result("handedAtReturn", atReturn);
        result("noneAfterReturn", later == atReturn && atReturn < 200_000);
        result("tookMillis", took);
        result("left", settled(() -> running("sleep 6186") + running("seq 1 200000")));
    }

    /** A program that ends and leaves a child holding its output, read with the line reader: its own exit, cut off, the child ended. */
    static void childHolds() throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "echo hi; sleep 6187 & sleep 0.3; exit 7").start();
        List<String> lines = new ArrayList<>();
        long t0 = System.nanoTime();
        ProgramOutput.Read r = ProgramOutput.lines(p, 20_000, l -> { synchronized (lines) { lines.add(l); } });
        long took = (System.nanoTime() - t0) / 1_000_000;
        Thread.sleep(300);
        result("exit", r.exit());
        result("cutOff", r.cutOff());
        result("lines", lines);
        result("tookMillis", took);
        result("left", settled(() -> running("sleep 6187")));
    }

    /** The job's start's sandboxed read of the project's branches, with a named pipe at .git/HEAD: back at its limit, nothing recorded. */
    static void tracking(Path work) throws Exception {
        Path r = pipedRepository(work.resolve("p"));
        GitOutside.TRACKING_SECONDS = 3;
        long t0 = System.nanoTime();
        Map<String, String> got = GitOutside.trackingAtStart(r, r.resolve(".git"));
        result("tookMillis", (System.nanoTime() - t0) / 1_000_000);
        result("recorded", got.size());
        Thread.sleep(300);
        result("left", settled(() -> running("upload-pack") + running("ls-remote")));
    }

    /** The fetch into the project, with a named pipe at .git/HEAD: back at its limit, and the sentence the model reads says why. */
    static void into(Path work) throws Exception {
        Path src = Files.createDirectories(work.resolve("src")).toRealPath();
        git(src, "init", "-q", ".");
        Files.writeString(src.resolve("b.txt"), "b\n");
        git(src, "add", "b.txt");
        git(src, "commit", "-qm", "b");
        Path bare = work.resolve("bare.git");
        git(work, "clone", "-q", "--bare", src.toString(), bare.toString());
        Path r = pipedRepository(work.resolve("p"));
        GitOutside.INTO_MILLIS = 3_000;
        long t0 = System.nanoTime();
        String said = GitOutside.intoProject(r, new GitRemotes.Record(r, r.resolve(".git"), Map.of(), Map.of(), 0), bare.toRealPath(),
                List.of("+refs/heads/*:refs/remotes/origin/*"));
        result("tookMillis", (System.nanoTime() - t0) / 1_000_000);
        result("returned", said == null ? "null" : said);
        result("sentence", GitOutside.lastInside);
        Thread.sleep(300);
        result("left", settled(() -> running("git fetch") + running("upload-pack") + running("fetch-pack")));
    }
}
