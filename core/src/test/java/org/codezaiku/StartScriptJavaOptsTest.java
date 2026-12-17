package org.codezaiku;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The start scripts an install ships take the program's Java options from CODEZAIKU_JAVA_OPTS, as the source tree's bin/codezaiku does,
 * and still from JAVA_OPTS and CODEZAIKU_OPTS, which come after it. Gradle's own scripts read only the last two: an installed program
 * given CODEZAIKU_JAVA_OPTS=-Duser.home=… ran in the real home. The script for Linux and macOS is run here with a stand-in for java
 * that prints what it was given.
 */
class StartScriptJavaOptsTest {

    static Path scripts() {
        String dir = System.getProperty("codezaiku.startScripts");
        Assumptions.assumeTrue(dir != null, "the build passes where its start scripts are");
        return Path.of(dir);
    }

    @Test void theInstalledLauncherPassesCodezaikuJavaOptsBeforeJavaOptsAndCodezaikuOpts(@TempDir Path tmp) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "the script for Linux and macOS");
        Path script = scripts().resolve("codezaiku");
        assertTrue(Files.isRegularFile(script), script.toString());
        Path java = Files.createDirectories(tmp.resolve("jdk/bin")).resolve("java");
        Files.writeString(java, "#!/bin/sh\nfor a in \"$@\"; do printf '%s\\n' \"$a\"; done\n");
        assertTrue(java.toFile().setExecutable(true));
        ProcessBuilder pb = new ProcessBuilder("sh", script.toString(), "--version").redirectErrorStream(true);
        pb.environment().put("JAVA_HOME", tmp.resolve("jdk").toString());
        pb.environment().put("CODEZAIKU_JAVA_OPTS", "-Duser.home=/home/user/a-home");
        pb.environment().put("JAVA_OPTS", "-Dset.by=java_opts");
        pb.environment().put("CODEZAIKU_OPTS", "-Dset.by=codezaiku_opts");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        List<String> args = out.lines().toList();
        int defaults = args.indexOf("--enable-native-access=ALL-UNNAMED"), home = args.indexOf("-Duser.home=/home/user/a-home"),
                javaOpts = args.indexOf("-Dset.by=java_opts"), czOpts = args.indexOf("-Dset.by=codezaiku_opts"), main = args.indexOf("org.codezaiku.FamiliarMain");
        assertTrue(defaults >= 0 && home > defaults && javaOpts > home && czOpts > javaOpts && main > czOpts, out);
        assertEquals("--version", args.get(args.size() - 1));

        pb.environment().remove("CODEZAIKU_JAVA_OPTS");
        Process q = pb.start();
        String plain = new String(q.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(q.waitFor(30, TimeUnit.SECONDS));
        assertTrue(plain.lines().noneMatch(String::isEmpty), "an unset CODEZAIKU_JAVA_OPTS adds no empty argument: " + plain);
    }

    @Test void theWindowsLauncherReadsItInTheSamePlace() throws Exception {
        String bat = Files.readString(scripts().resolve("codezaiku.bat"));
        assertTrue(bat.contains("%DEFAULT_JVM_OPTS% %CODEZAIKU_JAVA_OPTS% %JAVA_OPTS% %CODEZAIKU_OPTS%"), bat);
    }

    /** CodeZaiku is started in a project, which could hold a java.exe: cmd takes a bare name from there first, so Java is looked up on the PATH alone. */
    @Test void theWindowsLauncherTakesNoJavaFromTheFolderItIsStartedIn() throws Exception {
        String bat = Files.readString(scripts().resolve("codezaiku.bat"));
        assertTrue(bat.contains("for %%i in (java.exe) do set JAVA_EXE=%%~$PATH:i"), bat);
        assertFalse(bat.contains("set JAVA_EXE=java.exe"), bat);
    }
}
