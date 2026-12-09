package org.codezaiku;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.chat.ChatRepl;
import org.codezaiku.exec.Inside;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.review.WorkingTreeChange;
import org.codezaiku.run.WorkspaceFiles;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.SearchCodeTool;
import org.codezaiku.tools.SyntaxCheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * A program of ProjectReadsTest's own: each case makes a repository whose .git/HEAD is a named pipe nothing ever opens for writing
 * (or another file a command reads, where the path differs), runs one of CodeZaiku's own reads of a project on it, its limit
 * shortened, and says how it came back: how long it took, the sentence a person or the model reads, and what of it is left running.
 * On Linux it runs inside a user and PID namespace of the test's own ({@code Inside}): at the limit what holds a program's output is
 * ended by the numbers /proc shows. Says what happened, one "RESULT name=value" line at a time, "DONE" last.
 */
public final class ReadsInside {
    static final ObjectMapper J = new ObjectMapper();

    public static void main(String[] a) throws Exception {
        if (!Config.home().toString().startsWith(a[1])) { System.out.println("not the scratch home: stop"); System.exit(3); }
        if (!a[3].equals("none")) Inside.mustBeInside(a[3]);   // on Linux never on the machine itself; macOS has no namespaces
        try {
            Sandbox.Found real = Sandbox.probe();
            if (!real.on()) { result("skip", "no sandbox here"); return; }
            Sandbox.forTests(real);
            Map<String, String> login = new LinkedHashMap<>();
            login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
            login.put("LANG", "C.UTF-8");
            Sandbox.loginForTests(login);
            RulePaths.forgetForTests();
            Path work = Path.of(a[2]);
            switch (a[0]) {
                case "review" -> review(work);
                case "ask" -> ask(work);
                case "run" -> run(work);
                case "chat" -> chat(work);
                case "search" -> search(work);
                case "syntax" -> syntax(work);
                default -> result("skip", "no case " + a[0]);
            }
        } finally {
            RulePaths.forgetForTests();
            System.out.println("DONE");
            System.out.flush();
        }
        System.exit(0);
    }

    static void result(String name, Object value) { System.out.println("RESULT " + name + "=" + String.valueOf(value).replace('\n', ' ')); System.out.flush(); }

    /** The processes, this program and its namespace's first aside, whose command line holds {@code word}. */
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

    static void fifo(Path at) throws Exception {
        Process m = new ProcessBuilder("mkfifo", at.toString()).start();
        if (!m.waitFor(10, TimeUnit.SECONDS) || m.exitValue() != 0) throw new IOException("mkfifo failed at " + at);
    }

    /** A repository with two commits and a change in its working tree. */
    static Path repository(Path at) throws Exception {
        Path r = Files.createDirectories(at).toRealPath();
        git(r, "init", "-q", ".");
        Files.writeString(r.resolve("a.txt"), "a\n");
        git(r, "add", "a.txt");
        git(r, "commit", "-qm", "first");
        Files.writeString(r.resolve("a.txt"), "a\nb\n");
        git(r, "commit", "-qam", "second");
        Files.writeString(r.resolve("a.txt"), "a\nb\nc\n");
        return r;
    }

    /** As {@link #repository}, then a named pipe at its .git/HEAD. */
    static Path piped(Path at) throws Exception {
        Path r = repository(at);
        Files.delete(r.resolve(".git/HEAD"));
        fifo(r.resolve(".git/HEAD"));
        return r;
    }

    static long since(long t0) { return (System.nanoTime() - t0) / 1_000_000; }

    /** review --uncommitted and a review of a range: each says the change could not be read, at its limit. */
    static void review(Path work) throws Exception {
        WorkingTreeChange.GIT_MILLIS = 3_000;
        Path r = piped(work.resolve("p"));
        long t0 = System.nanoTime();
        String said;
        try { WorkingTreeChange.collect(r, WorkingTreeChange.Limits.fromSettings()); said = "read"; }
        catch (WorkingTreeChange.NotRead e) { said = e.getMessage(); }
        result("uncommittedMillis", since(t0));
        result("uncommitted", said);
        t0 = System.nanoTime();
        try { FamiliarMain.gitDiff(r, "HEAD~1"); said = "read"; }
        catch (FamiliarMain.DiffUnreadable e) { said = e.getMessage(); }
        result("rangeMillis", since(t0));
        result("range", said);
        Thread.sleep(300);
        result("left", settled(() -> running("git")));
    }

    /** ask: which cited files git tracks, with a named pipe at .git/HEAD: git could not say, at its limit. */
    static void ask(Path work) throws Exception {
        FamiliarMain.TRACKED_MILLIS = 3_000;
        Path r = piped(work.resolve("p"));
        long t0 = System.nanoTime();
        Set<String> tracked = FamiliarMain.trackedFiles(r, List.of("a.txt"));
        result("tookMillis", since(t0));
        result("tracked", tracked == null ? "unknown" : tracked);
        Thread.sleep(300);
        result("left", settled(() -> running("git")));
    }

    /** A run's start and end: git that does not answer is said, at its limit, never taken for a folder with no repository. */
    static void run(Path work) throws Exception {
        WorkspaceFiles.GIT_TIMEOUT_SECONDS = 3;
        Path r = piped(work.resolve("p"));
        long t0 = System.nanoTime();
        WorkspaceFiles.Snapshot at = WorkspaceFiles.snapshot(r);
        result("startMillis", since(t0));
        result("startAvailable", at.available());
        result("startUnread", at.unread());
        Path q = repository(work.resolve("q"));
        WorkspaceFiles.Snapshot before = WorkspaceFiles.snapshot(q);
        Files.delete(q.resolve(".git/HEAD"));
        fifo(q.resolve(".git/HEAD"));
        t0 = System.nanoTime();
        List<String> changed = WorkspaceFiles.changedSinceOrNull(q, before);
        result("endMillis", since(t0));
        result("endChanged", changed == null ? "not read" : changed);
        result("endWhy", WorkspaceFiles.notRead());
        Thread.sleep(300);
        result("left", settled(() -> running("git")));
    }

    /** The chat's /diff: said as not read, never as a clean working tree. */
    static void chat(Path work) throws Exception {
        ChatRepl.GIT_MILLIS = 3_000;
        Path r = piped(work.resolve("p"));
        long t0 = System.nanoTime();
        List<String> lines = ChatRepl.diffLines(r);
        result("tookMillis", since(t0));
        result("lines", lines);
        Thread.sleep(300);
        result("left", settled(() -> running("git")));
    }

    /** The search tool asked to search a named pipe a job left: stopped at its limit, said. */
    static void search(Path work) throws Exception {
        SearchCodeTool.SEARCH_MILLIS = 3_000;
        Path r = repository(work.resolve("p"));
        fifo(r.resolve("notes.txt"));
        long t0 = System.nanoTime();
        String out = new SearchCodeTool(new PathScope(r)).execute(J.readTree("{\"pattern\":\"needle\",\"path\":\"notes.txt\"}"));
        result("tookMillis", since(t0));
        result("said", out);
        Thread.sleep(300);
        result("left", settled(() -> running("grep -rnE") + running("rg -n")));
    }

    /** The syntax check, the project's own Python waiting: stopped at its fifteen seconds, said. */
    static void syntax(Path work) throws Exception {
        Path r = repository(work.resolve("p"));
        Files.createDirectories(r.resolve(".venv/bin"));
        Path py = r.resolve(".venv/bin/python");
        Files.writeString(py, "#!/bin/sh\nexec sleep 6188\n");
        if (!py.toFile().setExecutable(true, true)) throw new IOException("not executable");
        Files.writeString(r.resolve("m.py"), "x = 1\n");
        long t0 = System.nanoTime();
        String said = SyntaxCheck.check(new PathScope(r), "m.py");
        result("tookMillis", since(t0));
        result("said", said);
        Thread.sleep(300);
        result("left", settled(() -> running("sleep 6188")));
    }
}
