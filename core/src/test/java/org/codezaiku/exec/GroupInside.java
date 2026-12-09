package org.codezaiku.exec;

import org.codezaiku.ChildOutput;
import org.codezaiku.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A program of StaleGroupTest's own, run ONLY inside a user and PID namespace of the test's own with its own /proc (unshare --user
 * --map-current-user --pid --fork --mount-proc), so that every process it can see, and so every process a look by a namespace's number
 * could end, is one of the test's: this machine runs the person's own containers and services under the same account. Each case
 * frees a job group's PID namespace number the way it happens in use (the group's holder ended from outside), lets another namespace
 * be made, and says what then happened, one "RESULT name=value" line at a time, "DONE" last. Its home is the one -Duser.home names.
 */
public final class GroupInside {
    static final List<Process> STARTED = new ArrayList<>();

    public static void main(String[] a) throws Exception {
        if (!Config.home().toString().startsWith(a[1])) { System.out.println("not the scratch home: stop"); System.exit(3); }
        Inside.mustBeInside(a[3]);   // never on the machine itself
        Sandbox.Found real = Sandbox.probe();
        if (!real.on() || real.kind() != Sandbox.Kind.LANDLOCK) { System.out.println("RESULT skip=no Landlock sandbox here"); System.out.println("DONE"); return; }
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        RulePaths.forgetForTests();
        Path tmp = Path.of(a[2]);
        try {
            switch (a[0]) {
                case "another" -> another(tmp);
                case "outside" -> outside(tmp);
                case "fallback" -> fallback(tmp);
                case "killed", "termed" -> killed(tmp, a[0].equals("killed"));
                case "stopLast" -> stopLast(tmp);
                default -> System.out.println("RESULT unknown=" + a[0]);
            }
        } finally {
            for (Process p : STARTED) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
            System.out.println("DONE");
            System.out.flush();
        }
        System.exit(0);
    }

    static void result(String name, Object value) { System.out.println("RESULT " + name + "=" + value); System.out.flush(); }

    static String run(Path proj, String script) throws Exception {
        Process p = Sandbox.in(proj).shell(script).redirectErrorStream(true).start();
        String out = ChildOutput.all(p, 60_000);
        p.waitFor(60, TimeUnit.SECONDS);
        return out;
    }

    static String nsOf(long pid) {
        try { return Files.readSymbolicLink(Path.of("/proc/" + pid + "/ns/pid")).toString(); } catch (IOException e) { return "gone"; }
    }

    /** The processes in the PID namespace numbered {@code pidIno}, as this namespace's /proc shows them: only the test's own. */
    static int count(long pidIno) {
        int n = 0;
        try (var s = Files.newDirectoryStream(Path.of("/proc"))) {
            for (Path p : s) {
                if (!p.getFileName().toString().chars().allMatch(Character::isDigit)) continue;
                try { if (Files.readSymbolicLink(p.resolve("ns/pid")).toString().equals("pid:[" + pidIno + "]")) n++; } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        return n;
    }

    static boolean alive(long pid) { return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); }

    /**
     * Job A's group, made, then its holder ended from outside, as an ACP cancel did until 0.3.23 (SIGTERM to every descendant of this
     * program: here only the test's own) and as a person's pkill or the system's out-of-memory killer does; waited for until nothing
     * of it is left in its namespace.
     */
    static JobGroup.Group holderEnded(Path a, boolean outright) throws Exception {
        run(a, "true");
        JobGroup.Group g = JobGroup.of(a, Sandbox.found());
        result("held", g.held() != null);
        if (outright) g.holder().destroyForcibly(); else ProcessHandle.current().descendants().toList().forEach(ProcessHandle::destroy);
        g.holder().waitFor(10, TimeUnit.SECONDS);
        long until = System.currentTimeMillis() + 10_000;
        while (count(g.pidIno()) > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
        result("holderGone", !g.holder().isAlive());
        result("inItsNamespaceAfter", count(g.pidIno()));
        result("firstProcess", nsOf(g.init()));
        return g;
    }

    /** An outside program of the same account in a PID namespace of its own, holding two sleeps: started, and its namespace's number. */
    record Outsider(Process process, long sleep, String ns) { }

    static Outsider outsider() throws Exception {
        Process o = new ProcessBuilder("unshare", "--user", "--map-current-user", "--pid", "--fork", "sh", "-c", "sleep 300 & sleep 300; wait")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        STARTED.add(o);
        long until = System.currentTimeMillis() + 5000;
        long s = 0;
        while (s == 0 && System.currentTimeMillis() < until) {
            Thread.sleep(50);
            s = o.descendants().filter(h -> h.info().command().orElse("").endsWith("sleep")).map(ProcessHandle::pid).findFirst().orElse(0L);
        }
        return new Outsider(o, s, s == 0 ? "none" : nsOf(s));
    }

    static void endOutsider(Outsider o) throws Exception {
        o.process().descendants().forEach(ProcessHandle::destroyForcibly);
        o.process().destroyForcibly();
        o.process().waitFor(5, TimeUnit.SECONDS);
    }

    /** The reader's case 1: two jobs of one program; A's holder ended, B's group made after, then A's next command and A's end. */
    static void another(Path tmp) throws Exception {
        Path a = Files.createDirectories(tmp.resolve("a")), b = Files.createDirectories(tmp.resolve("b"));
        JobGroup.Group ga = holderEnded(a, false);
        run(b, "(setsid sleep 300 </dev/null >/dev/null 2>&1 &); (sleep 300 </dev/null >/dev/null 2>&1 &)");
        JobGroup.Group gb = JobGroup.of(b, Sandbox.found());
        result("sameNumber", gb.pidIno() == ga.pidIno());
        result("bBefore", count(gb.pidIno()));
        long t0 = System.currentTimeMillis();
        String out = run(a, "echo a-again");
        result("aNextSaid", out.strip());
        result("aNextMillis", System.currentTimeMillis() - t0);
        result("bInitAlive", JobGroup.same(gb.init(), gb.initStart()));
        result("bGroupAlive", gb.alive());
        result("bAfter", count(gb.pidIno()));
        t0 = System.currentTimeMillis();
        JobGroup.Ended ea = JobGroup.end(a);
        result("aEndMillis", System.currentTimeMillis() - t0);
        result("aEndedCount", ea.count());
        result("aEndedNames", ea.names());
        result("bAfterAEnd", count(gb.pidIno()));
        result("bGroupAliveAfterAEnd", gb.alive());
        JobGroup.Ended eb = JobGroup.end(b);
        result("bEndedCount", eb.count());
    }

    /**
     * The reader's case 2: A's holder ended, then programs outside CodeZaiku, each in a PID namespace of its own, made one after another
     * (each ended before the next) while A's group is not yet ended: how many got A's number; the last is kept running; then A's end.
     */
    static void outside(Path tmp) throws Exception {
        Path a = Files.createDirectories(tmp.resolve("a"));
        JobGroup.Group ga = holderEnded(a, false);
        int got = 0;
        Outsider kept = null;
        for (int i = 0; i < 10; i++) {
            Outsider o = outsider();
            if (o.ns().equals("pid:[" + ga.pidIno() + "]")) got++;
            if (i == 9) { kept = o; break; }
            endOutsider(o);
            Thread.sleep(100);
        }
        result("gotNumber", got);
        result("keptHasNumber", kept.ns().equals("pid:[" + ga.pidIno() + "]"));
        long t0 = System.currentTimeMillis();
        JobGroup.Ended ea = JobGroup.end(a);
        Thread.sleep(300);
        result("aEndMillis", System.currentTimeMillis() - t0);
        result("aEndedCount", ea.count());
        result("aEndedNames", ea.names());
        result("aEndedLine", JobGroup.line(ea));
        result("outsiderSleepAlive", alive(kept.sleep()));
        result("outsiderAlive", kept.process().isAlive());
    }

    /**
     * Where the namespace cannot be held (holdForTests off): A's holder ended; an outside program made until one gets A's number (forty
     * tries); then a look for A's group and A's end: the look counts only between two readings that find A's first process there.
     */
    static void fallback(Path tmp) throws Exception {
        JobGroup.holdForTests = false;
        Path a = Files.createDirectories(tmp.resolve("a"));
        JobGroup.Group ga = holderEnded(a, false);
        Outsider got = null;
        for (int i = 0; i < 40 && got == null; i++) {
            Outsider o = outsider();
            if (o.ns().equals("pid:[" + ga.pidIno() + "]")) got = o;
            else { endOutsider(o); Thread.sleep(100); }
        }
        result("gotNumber", got != null);
        if (got == null) return;
        result("outsiderInIt", count(ga.pidIno()));
        result("lookFound", JobGroup.members(ga).size());
        JobGroup.Ended ea = JobGroup.end(a);
        Thread.sleep(300);
        result("aEndedCount", ea.count());
        result("outsiderSleepAlive", alive(got.sleep()));
        result("outsiderAlive", got.process().isAlive());
    }

    /**
     * The holder ended from outside in the middle of a job (SIGKILL, or SIGTERM: a person's pkill, the out-of-memory killer), while
     * a bystander program of the same account runs in a namespace of its own: the job's next command runs in a new group, no look is
     * taken by the old one's number, the bystander lives, and the job's end says what happened.
     */
    static void killed(Path tmp, boolean outright) throws Exception {
        Path a = Files.createDirectories(tmp.resolve("a"));
        run(a, "(sleep 300 </dev/null >/dev/null 2>&1 &)");
        JobGroup.Group ga = JobGroup.of(a, Sandbox.found());
        if (outright) ga.holder().destroyForcibly(); else ga.holder().destroy();
        ga.holder().waitFor(10, TimeUnit.SECONDS);
        long until = System.currentTimeMillis() + 10_000;
        while (count(ga.pidIno()) > 0 && System.currentTimeMillis() < until) Thread.sleep(20);
        result("oldGroupEmpty", count(ga.pidIno()) == 0);
        Outsider bystander = outsider();
        int looks = JobGroup.LOOKS.get();
        String out = run(a, "echo again");
        result("nextSaid", out.strip());
        result("looksByTheOldNumber", JobGroup.LOOKS.get() - looks);
        JobGroup.Group g2 = JobGroup.of(a, Sandbox.found());
        result("newGroup", g2 != null && !g2.spec().equals(ga.spec()) && g2.alive());
        result("bystanderAlive", alive(bystander.sleep()));
        JobGroup.Ended ea = JobGroup.end(a);
        result("line", JobGroup.line(ea));
        result("note", JobGroup.note(ea));
        result("grouped", ea.grouped());
        result("bystanderAliveAfterEnd", alive(bystander.sleep()));
    }

    /**
     * Round 12, B5 and D3: three prompts of one folder, each a job of its own, as ACP runs them. The first leaves two processes for its
     * end; the second leaves one and is cancelled (JobGroup.stop, as the cancel calls it); the third runs nothing. Each prompt's end
     * (jobEnding, as the loop reads it) says what its own end ended and, apart from that, what its own cancel had ended, never an
     * earlier prompt's.
     */
    static void stopLast(Path tmp) throws Exception {
        Path a = Files.createDirectories(tmp.resolve("a"));
        RulePaths.jobBegins(a);
        run(a, "(sleep 301 </dev/null >/dev/null 2>&1 &); (sleep 302 </dev/null >/dev/null 2>&1 &)");
        JobGroup.Ended first = JobGroup.jobEnding(a);
        RulePaths.jobEnds(a);
        result("first", first.count() + " " + first.names());
        RulePaths.jobBegins(a);
        run(a, "(sleep 303 </dev/null >/dev/null 2>&1 &)");
        JobGroup.Ended cancel = JobGroup.stop(a);
        result("cancel", cancel == null ? "none" : cancel.count() + " " + cancel.names());
        JobGroup.Ended second = JobGroup.jobEnding(a);
        RulePaths.jobEnds(a);
        result("second", second == null ? "none" : second.count() + " " + second.names());
        result("secondByCancel", second == null || second.byCancel() == null ? "none" : second.byCancel().count() + " " + second.byCancel().names());
        result("secondLine", JobGroup.line(second));
        RulePaths.jobBegins(a);
        JobGroup.Ended third = JobGroup.jobEnding(a);
        RulePaths.jobEnds(a);
        result("third", third == null ? "none" : third.count() + " " + third.names());
        // and a cancel, then a command after it in the same prompt: its end says both
        RulePaths.jobBegins(a);
        run(a, "(sleep 304 </dev/null >/dev/null 2>&1 &)");
        JobGroup.stop(a);
        run(a, "(sleep 305 </dev/null >/dev/null 2>&1 &)");
        JobGroup.Ended fourth = JobGroup.jobEnding(a);
        RulePaths.jobEnds(a);
        result("fourth", fourth == null ? "none" : fourth.count() + " " + fourth.names());
        result("fourthByCancel", fourth == null || fourth.byCancel() == null ? "none" : fourth.byCancel().count() + " " + fourth.byCancel().names());
        result("fourthLine", JobGroup.line(fourth));
    }
}
