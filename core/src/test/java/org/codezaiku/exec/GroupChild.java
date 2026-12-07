package org.codezaiku.exec;

import org.codezaiku.Config;
import org.codezaiku.FamiliarMain;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A program of the group tests' own (JobGroupTest), started as a process of its own: under this machine's sandbox, it runs one command
 * of a job in {@code <project>} that leaves processes running, says "ready <init pid> <pid namespace inode>", and waits to be ended.
 * With "hook" it ends as this program does on a signal (FamiliarMain.endWhatThisProgramStarted). Its home is the one -Duser.home names.
 */
public final class GroupChild {
    public static void main(String[] a) throws Exception {
        if (!Config.home().toString().startsWith(a[0])) { System.out.println("not the scratch home: stop"); System.exit(3); }
        Sandbox.forTests(Sandbox.probe());
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        Sandbox.loginForTests(login);
        Path project = Path.of(a[1]);
        if (a.length > 3 && a[3].equals("hook"))
            Runtime.getRuntime().addShutdownHook(new Thread(() -> FamiliarMain.endWhatThisProgramStarted(false)));
        Process p = Sandbox.in(project).shell(a[2]).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
        JobGroup.Group g = JobGroup.of(project, Sandbox.found());
        System.out.println("ready " + g.init() + " " + g.pidIno());
        System.out.flush();
        Thread.sleep(600_000);
    }
}
