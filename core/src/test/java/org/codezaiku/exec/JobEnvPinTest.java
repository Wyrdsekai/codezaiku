package org.codezaiku.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.Config;
import org.codezaiku.verify.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 6d, 2: a job's own sandboxed commands get the PATH and the environment they got at a281aebb, byte for byte, for an activated
 * virtual environment of the project, a PATH with the project's own {@code bin}, and a plain PATH. The pins ({@code
 * /pins/job-env-a281aebb.json}) were captured on a281aebb's build with the same stand-in login shell (a profile that puts a folder
 * before the PATH, one after it, and {@code /usr/local/bin} first only where it is missing), the launch's environment read without
 * running it, the run's own paths written as words. The login shell now runs where no job writes and finds nothing in a folder a job
 * writes (its PATH holds names of folders that are not there in their place): what the job's commands get is still the person's.
 */
class JobEnvPinTest {

    @TempDir Path tmp;
    String realHome;
    Path project, person, shell;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/env")), "skipped: no /bin/bash or /usr/bin/env");
        Sandbox.forTests(real);
        Sandbox.loginForTests(null);
        project = Files.createDirectories(tmp.resolve("proj"));
        Files.createDirectories(project.resolve(".venv/bin"));
        Files.createDirectories(project.resolve("bin"));
        person = Files.createDirectories(tmp.resolve("person"));
        shell = tmp.resolve("fakesh");
        try (InputStream in = getClass().getResourceAsStream("/pins/job-env/fakesh")) { Files.write(shell, in.readAllBytes()); }
        Files.setPosixFilePermissions(shell, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @AfterEach void after() {
        Sandbox.loginShellForTests(null);
        Programs.envForTests(null);
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        Programs.forgetRecordForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** The environment a job's command is started with, for the person's environment {@code env}, its paths as words. */
    Map<String, String> jobEnv(Map<String, String> env) throws Exception {
        Programs.envForTests(env);
        RulePaths.forgetForTests();
        Sandbox.loginShellForTests(shell.toString());   // read again, by the stand-in
        RulePaths.of(project);                           // the job's folders settled, before its first command
        Map<String, String> launch = new TreeMap<>(Sandbox.in(project).shell("true").environment());
        // round 7: where this machine gives the job no group, its commands carry the job's tag (JobGroup); the pin is the rest
        String tag = launch.remove(JobGroup.TAG);
        if (tag != null) {
            assertTrue(tag.matches("[0-9a-f]{16}"), "the job's tag: " + tag);
            assertNotNull(JobGroup.noGroup(project), "a tag only where the job has no group");
        }
        return normalized(launch, env.get("HOME"));
    }

    /** As the capture on a281aebb wrote them (JobEnvCapture): the run's own paths as words. */
    Map<String, String> normalized(Map<String, String> env, String home) throws IOException {
        String cz = Config.home().toRealPath().toString(), cwd = Path.of(System.getProperty("user.dir")).toRealPath().toString();
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, String> e : env.entrySet()) {
            String v = e.getValue().replaceAll("/[^:\\s]*/cz-[0-9a-f]{12}", "<tmp>");
            v = v.replace(cz, "<codezaiku>").replace(project.toString(), "<project>").replaceAll("<codezaiku>/envs/[^/:\\s]+", "<env>");
            if (home != null && !home.isEmpty()) v = v.replace(home, "<home>");
            v = v.replace(shell.toString(), "<shell>");
            v = v.replace(cwd, "<cwd>");
            out.put(e.getKey(), v);
        }
        return out;
    }

    static Map<String, String> pin(String name) throws Exception {
        JsonNode all;
        try (InputStream in = JobEnvPinTest.class.getResourceAsStream("/pins/job-env-a281aebb.json")) { all = new ObjectMapper().readTree(in); }
        Map<String, String> out = new TreeMap<>();
        all.path(name).fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
        // the stand-in login shell's own level: bash 5 (Linux) execs the last command of a -c and does not count itself, the bash 3.2 a
        // Mac has as /bin/bash does; 0.3.21 on a Mac gave SHLVL=1 too, and every other variable as here (captured on the Mac, round 8)
        if (Sandbox.isMac()) out.put("SHLVL", "1");
        // round 8b: where the machine has no timeout of its own (every stock Mac), CodeZaiku's comes first on the job's PATH
        if (!Timeout.machineHasOne() && out.containsKey("PATH")) out.put("PATH", "<codezaiku>/job-bin:" + out.get("PATH"));
        return out;
    }

    Map<String, String> person(String path, boolean venv) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", person.toString());
        env.put("PATH", path);
        env.put("CODEZAIKU_SHELL", shell.toString());
        if (venv) env.put("VIRTUAL_ENV", project.resolve(".venv").toString());
        return env;
    }

    @Test void anActivatedVirtualEnvironmentStaysOnTheJobsPath() throws Exception {
        Map<String, String> now = jobEnv(person(project.resolve(".venv/bin") + ":/usr/local/bin:/usr/bin:/bin", true));
        assertEquals(pin("venv"), now);
        assertTrue(now.get("PATH").contains("<project>/.venv/bin"), now.get("PATH"));
        // what runs outside the sandbox does not get it: the same PATH, cleaned
        assertFalse(Programs.cleanPath(project, project.resolve(".venv/bin") + ":/usr/bin").contains(".venv"));
    }

    @Test void theProjectsOwnBinStaysOnTheJobsPathInThePersonsOrder() throws Exception {
        assertEquals(pin("projbin"), jobEnv(person(project.resolve("bin") + ":/usr/bin:/bin", false)));
    }

    @Test void aPlainPathIsAsItWas() throws Exception {
        assertEquals(pin("plain"), jobEnv(person("/usr/local/bin:/usr/bin:/bin", false)));
    }

    /** The profile ran where no job writes: it was given a name of a folder that is not there in place of the venv's bin. */
    @Test void theLoginShellIsGivenNoFolderAJobWrites() throws Exception {
        Path seen = tmp.resolve("seen-path");
        Path spy = tmp.resolve("spysh");
        Files.writeString(spy, "#!/bin/bash\nif [ \"$1\" = \"-lc\" ]; then printf '%s' \"$PATH\" > '" + seen + "'; shift; exec /bin/bash -c \"$1\"; fi\nexec /bin/bash \"$@\"\n");
        Files.setPosixFilePermissions(spy, PosixFilePermissions.fromString("rwxr-xr-x"));
        Programs.envForTests(person(project.resolve(".venv/bin") + ":/usr/bin:/bin", true));
        RulePaths.forgetForTests();
        Sandbox.loginShellForTests(spy.toString());
        RulePaths.of(project);
        Map<String, String> login = Sandbox.loginEnv();
        String given = Files.readString(seen);
        assertFalse(given.contains(".venv"), "the profile's own lookups never reach the project: " + given);
        assertTrue(given.startsWith(Config.home().resolve("git").resolve("empty").resolve("not-a-folder-0").toString()), given);
        assertFalse(Files.exists(Path.of(given.split(":")[0])), "a folder that is not there");
        assertEquals(project.resolve(".venv/bin") + ":/usr/bin:/bin", login.get("PATH"), "and the person's PATH again, in their order");
        assertEquals(SandboxRules.real(Path.of(System.getProperty("user.dir"))).toString(), login.get("PWD"), "the working folder of this program, as before");
    }

    /** A profile that keeps only the folders that are there drops the stand-ins: the person's folder goes back after the one before it. */
    @Test void aStandInTheProfileDroppedIsPutBackInItsPlace() {
        Map<String, Integer> slots = new LinkedHashMap<>();
        slots.put("/no/0", 0);
        slots.put("/no/2", 2);
        Programs.Slotted s = new Programs.Slotted("x", slots, List.of("/p/.venv/bin", "/usr/bin", "rel", "/bin"));
        assertEquals("/p/.venv/bin:/usr/bin:rel:/bin", s.restored("/usr/bin:/bin"));
        assertEquals("/first:/p/.venv/bin:/usr/bin:rel:/bin", s.restored("/first:/no/0:/usr/bin:/no/2:/bin"));
    }

    /**
     * Round 7: a variable of the person's that names the project is not given to the login shell (a program outside the sandbox,
     * Programs.environment), and a job's commands still get it, inside the sandbox, as at a281aebb.
     */
    @Test void aVariableThatNamesTheProjectStillReachesTheJobsCommands() throws Exception {
        Path seen = tmp.resolve("seen-env");
        Path spy = tmp.resolve("spysh2");
        Files.writeString(spy, "#!/bin/bash\nif [ \"$1\" = \"-lc\" ]; then /usr/bin/env > '" + seen + "'; shift; exec /bin/bash -c \"$1\"; fi\nexec /bin/bash \"$@\"\n");
        Files.setPosixFilePermissions(spy, PosixFilePermissions.fromString("rwxr-xr-x"));
        Map<String, String> env = person("/usr/local/bin:/usr/bin:/bin", false);
        env.put("PYTHONPYCACHEPREFIX", project.resolve(".pycache").toString());
        Programs.envForTests(env);
        RulePaths.forgetForTests();
        Sandbox.loginShellForTests(spy.toString());
        RulePaths.of(project);
        Map<String, String> launch = Sandbox.in(project).shell("true").environment();
        assertFalse(Files.readString(seen).contains("PYTHONPYCACHEPREFIX="), "the login shell, outside the sandbox, was not given it");
        assertEquals(project.resolve(".pycache").toString(), launch.get("PYTHONPYCACHEPREFIX"), "the job's commands get it, as before");
    }
}
