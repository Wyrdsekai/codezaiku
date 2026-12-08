package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import org.codezaiku.Config;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fields, set-up and helpers of {@link RunKillTest} and {@link RunKillPartTwoTest}: one class of tests split in two by time,
 * so that a run with forks can put the halves side by side. No test is here.
 */
abstract class RunKillTestBase {

    @TempDir Path tmp;

    /** What a kill may take past the kill budget (run.kill_budget, 8 s): the JVM's own end after the shutdown hook. */
    static final long MARGIN_MS = 1_000;

    /** The program as a host starts it, in {@code dir}, with this home, PATH first {@code pathFirst} (or none), and {@code args}. */
    Process child(Path home, Path dir, Path pathFirst, String... args) throws Exception { return child(Map.of(), home, dir, pathFirst, args); }

    /** The same, with {@code env} added to the program's environment (a setting a test makes shorter, such as the kill budget). */
    Process child(Map<String, String> env, Path home, Path dir, Path pathFirst, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "run", "--output-format", "json", "--no-session", "-q"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectError(tmp.resolve("stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        pb.environment().putAll(env);
        if (pathFirst != null) pb.environment().put("PATH", pathFirst + ":" + System.getenv("PATH"));
        return pb.start();
    }

    static List<JsonNode> documents(Process p) throws Exception {
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        List<JsonNode> docs = new ArrayList<>();
        try (MappingIterator<JsonNode> it = RecordingModel.J.readerFor(JsonNode.class).readValues(out)) { while (it.hasNext()) docs.add(it.next()); }
        return docs;
    }

    /**
     * A stand-in git that, once {@code armed} exists, stalls on calls whose arguments hold {@code stallOn}: it records its own pid and its
     * sleep's, so a test can tell no git of ours outlives the document; every other call is the real git.
     */
    Path stallingGit(String name, String stallOn, Path armed, Path mark, Path pids) throws Exception {
        Process which = new ProcessBuilder("sh", "-c", "command -v git").start();
        String realGit = new String(which.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        Path bin = Files.createDirectories(tmp.resolve(name));
        Path wrapper = Files.writeString(bin.resolve("git"), "#!/bin/sh\ncase \" $* \" in *\"" + stallOn + "\"*) if [ -f '" + armed + "' ]; then echo $$ >> '" + pids
                + "'; sleep 600 & echo $! >> '" + pids + "'; touch '" + mark + "'; wait; exit 1; fi;; esac\nexec '" + realGit + "' \"$@\"\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        return bin;
    }

    /** No pid the stand-in recorded is alive: no git of ours outlived the document. */
    static void noneAlive(Path pids) throws Exception {
        Thread.sleep(300);
        if (!Files.exists(pids)) return;
        for (String pid : Files.readAllLines(pids)) assertFalse(ProcessHandle.of(Long.parseLong(pid.strip())).map(ProcessHandle::isAlive).orElse(false),
                "no git process of ours, nor what it started, outlives the document: " + pid);
    }

    static void killStalled(Path pids) throws Exception {
        if (Files.exists(pids)) for (String pid : Files.readAllLines(pids)) ProcessHandle.of(Long.parseLong(pid.strip())).ifPresent(ProcessHandle::destroyForcibly);
    }
}
