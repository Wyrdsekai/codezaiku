package org.codezaiku.acp;

import org.codezaiku.Config;
import org.codezaiku.exec.Inside;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ShellTool;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A program of AcpCancelTest's own: an ACP server with two sessions, each with a command running in the sandbox; one is cancelled.
 * On Linux it runs inside a user and PID namespace of the test's own ({@link Inside}): until 0.3.23 a cancel sent every process the
 * server had started a SIGTERM, every group's holder among them, whose namespace's number the system could then give to another program's
 * processes. Says what happened, one "RESULT name=value" line at a time, "DONE" last.
 */
public final class AcpCancelInside {
    static final ObjectMapper J = new ObjectMapper();

    public static void main(String[] a) throws Exception {
        if (!Config.home().toString().startsWith(a[1])) { System.out.println("not the scratch home: stop"); System.exit(3); }
        if (!a[3].equals("none")) Inside.mustBeInside(a[3]);   // on Linux never on the machine itself; macOS has no namespaces
        Sandbox.Found real = Sandbox.probe();
        if (!real.on()) { System.out.println("RESULT skip=no sandbox here"); System.out.println("DONE"); return; }
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        RulePaths.forgetForTests();
        try {
            if (a[0].equals("sameFolder")) sameFolder(Path.of(a[2]));
            else if (a[0].equals("laterSession")) laterSession(Path.of(a[2]));
            else run(Path.of(a[2]));
        } finally {
            RulePaths.forgetForTests();
            System.out.println("DONE");
            System.out.flush();
        }
        System.exit(0);
    }

    static void result(String name, Object value) { System.out.println("RESULT " + name + "=" + value); System.out.flush(); }

    /** The processes whose command line is exactly {@code line}, as this program sees them: by /proc on Linux (inside its namespace), else ps's. */
    static int running(String line) {
        if (Files.isDirectory(Path.of("/proc/self"))) {
            int n = 0;
            try (var s = Files.newDirectoryStream(Path.of("/proc"))) {
                for (Path p : s) {
                    if (!p.getFileName().toString().chars().allMatch(Character::isDigit)) continue;
                    try { if (new String(Files.readAllBytes(p.resolve("cmdline"))).replace('\0', ' ').strip().equals(line)) n++; } catch (IOException ignored) { }
                }
            } catch (IOException ignored) { }
            return n;
        }
        // macOS gives a program by its path: "/bin/sleep 171"
        return (int) ProcessHandle.allProcesses().filter(h -> h.info().commandLine().map(c -> c.strip().equals(line) || c.strip().endsWith("/" + line))
                .orElse(false)).count();
    }

    static void run(Path tmp) throws Exception {
        Path pa = Files.createDirectories(tmp.resolve("a")).toRealPath(), pb = Files.createDirectories(tmp.resolve("b")).toRealPath();
        AcpServer.MODELS = base -> List.of("local-model");
        AcpServer server = AcpServer.forTest(new PrintStream(OutputStream.nullOutputStream()));
        String sa = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(pa.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        String sb = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(pb.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        server.beginForTest(sa);
        server.beginForTest(sb);
        // a's command leaves a process of its own running in the background and runs on; b's runs four seconds and ends by itself
        CompletableFuture<String> ca = CompletableFuture.supplyAsync(() -> shell(pa,
                "(sleep 171 </dev/null >/dev/null 2>&1 &); echo a > started; sleep 172; echo a-finished"));
        CompletableFuture<String> cb = CompletableFuture.supplyAsync(() -> shell(pb, "echo b > started; sleep 4; echo b-finished"));
        long until = System.currentTimeMillis() + 30_000;
        while (!(Files.exists(pa.resolve("started")) && Files.exists(pb.resolve("started"))) && System.currentTimeMillis() < until) Thread.sleep(50);
        Thread.sleep(300);
        result("bothRunning", running("sleep 171") == 1 && running("sleep 172") == 1 && running("sleep 4") == 1);
        result("groupsBefore", JobGroup.liveGroup(pa) + " " + JobGroup.liveGroup(pb));
        long t0 = System.currentTimeMillis();
        server.cancelForTest(sa);
        String saidA = ca.get(20, TimeUnit.SECONDS);
        result("aReturnedMillis", System.currentTimeMillis() - t0);
        result("aFinished", saidA.contains("a-finished"));
        result("bGroupAliveAfterCancel", JobGroup.liveGroup(pb));
        result("bRunningAfterCancel", running("sleep 4"));
        String saidB = cb.get(30, TimeUnit.SECONDS);
        result("bFinished", saidB.contains("b-finished"));
        Thread.sleep(500);
        result("aLeftRunning", running("sleep 171") + running("sleep 172"));
        server.finishForTest(sa);
        server.finishForTest(sb);
    }

    /**
     * Round 12, B3: two sessions in one folder, each with a command running; one is cancelled. Both commands end (the shell tool knows
     * a command by its folder, not its session), and the other session's command says why, in its result.
     */
    static void sameFolder(Path tmp) throws Exception {
        Path pa = Files.createDirectories(tmp.resolve("one")).toRealPath();
        AcpServer.MODELS = base -> List.of("local-model");
        AcpServer server = AcpServer.forTest(new PrintStream(OutputStream.nullOutputStream()));
        String sa = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(pa.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        String sb = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(pa.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        server.beginForTest(sa);
        server.beginForTest(sb);
        CompletableFuture<String> ca = CompletableFuture.supplyAsync(() -> shell(pa, "echo a > started-a; sleep 181; echo a-finished"));
        CompletableFuture<String> cb = CompletableFuture.supplyAsync(() -> shell(pa, "echo b > started-b; sleep 182; echo b-finished"));
        long until = System.currentTimeMillis() + 30_000;
        while (!(Files.exists(pa.resolve("started-a")) && Files.exists(pa.resolve("started-b"))) && System.currentTimeMillis() < until) Thread.sleep(50);
        Thread.sleep(300);
        server.cancelForTest(sa);
        String saidB = cb.get(20, TimeUnit.SECONDS);
        ca.get(20, TimeUnit.SECONDS);
        result("bEnded", saidB.startsWith("exit=137"));
        result("bSaysWhy", saidB.contains("[note: this command was ended because a prompt working in this folder was cancelled, this one or another "
                + "session's; run it again if it is still needed.]"));
        server.finishForTest(sa);
        server.finishForTest(sb);
    }

    /**
     * Two sessions in one folder, one after the other with an overlap: the first leaves a process in the background and is cancelled,
     * which ends it; the second begins before the first's prompt has ended, leaves a process of its own, and ends last. The second's
     * end says its own process as still running at the job's end, and the first's as ended before, by a cancel: never as its own.
     */
    static void laterSession(Path tmp) throws Exception {
        Path f = Files.createDirectories(tmp.resolve("f")).toRealPath();
        AcpServer.MODELS = base -> List.of("local-model");
        AcpServer server = AcpServer.forTest(new PrintStream(OutputStream.nullOutputStream()));
        String x = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(f.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        String y = server.newSessionForTest(J.readTree("{\"cwd\":" + J.writeValueAsString(f.toString()) + ",\"mcpServers\":[]}")).get("sessionId").asText();
        server.beginForTest(x);
        shell(f, "(sleep 211 </dev/null >/dev/null 2>&1 &); echo left");
        result("xLeftBeforeCancel", running("sleep 211"));
        server.cancelForTest(x);
        Thread.sleep(300);
        result("xLeftAfterCancel", running("sleep 211"));
        server.beginForTest(y);
        JobGroup.Ended xEnd = JobGroup.jobEnding(f);   // the first prompt's end, as its loop reads it: another prompt of the folder runs
        result("xEnd", xEnd == null ? "none" : xEnd.count() + " " + xEnd.names());
        server.finishForTest(x);
        shell(f, "(sleep 212 </dev/null >/dev/null 2>&1 &); echo left");
        JobGroup.Ended yEnd = JobGroup.jobEnding(f);
        result("yEnd", yEnd == null ? "none" : yEnd.count() + " " + yEnd.names());
        result("yByCancel", yEnd == null || yEnd.byCancel() == null ? "none" : yEnd.byCancel().count() + " " + yEnd.byCancel().names());
        result("yLine", JobGroup.line(yEnd));
        server.finishForTest(y);
        Thread.sleep(300);
        result("left", running("sleep 211") + running("sleep 212"));
    }

    static String shell(Path project, String command) {
        try {
            return new ShellTool(new PathScope(project)).execute(J.createObjectNode().put("command", command));
        } catch (Exception e) {
            return "failed: " + e;
        }
    }
}
