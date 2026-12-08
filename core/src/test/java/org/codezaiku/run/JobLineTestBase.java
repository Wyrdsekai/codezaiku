package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.Config;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.JobLine;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fields, set-up and helpers of {@link JobLineTest} and {@link JobLinePartTwoTest}: one class of tests split in two by time,
 * so that a run with forks can put the halves side by side. No test is here.
 */
abstract class JobLineTestBase {

    @TempDir Path tmp;
    String realHome;
    long lookWas;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); lookWas = JobLine.LOOK_MS; JobLine.LOOK_MS = 100; }
    @AfterEach void back() throws Exception {
        JobLine.LOOK_MS = lookWas;
        DriveClient.WINDOW_SETTING_IGNORED_FOR_TESTS = false;
        Config.unset(JobLine.SETTING);
        RunPins.homeBack(realHome);
    }

    static JobLine.Want want(String address, String model, Integer number) { return new JobLine.Want(new JobLine.Limit(address, model, number), "m", null); }

    // ── the same as programs of their own, on a stand-in model that pauses ──────────────────────────────────────────────────────

    Process start(Path home, Path proj, Map<String, String> settings, String... args) throws Exception {
        return start(home, proj, settings, List.of(), args);
    }

    /** As {@link #start(Path, Path, Map, String...)}, with {@code jvm} options of the job's own first. */
    Process start(Path home, Path proj, Map<String, String> settings, List<String> jvm, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(jvm);
        cmd.addAll(List.of(
                "-Duser.home=" + home, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-Dcodezaiku.line.lookMs=200",
                "-cp", System.getProperty("java.class.path"), "org.codezaiku.FamiliarMain", "run"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(proj.toFile()).redirectError(tmp.resolve("stderr-" + System.nanoTime() + ".txt").toFile());
        pb.environment().put("CODEZAIKU_UPDATE", "off");
        pb.environment().remove("CODEZAIKU_CTX");   // the window is asked of the server, as on a person's machine
        pb.environment().putAll(settings);
        return pb.start();
    }

    static JsonNode finish(Process p) throws Exception {
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        assertTrue(p.waitFor(120, TimeUnit.SECONDS));
        return RecordingModel.J.readTree(out);
    }

    static String state(Path status) throws Exception {
        try { return RecordingModel.J.readTree(Files.readString(status)).path("state").asText(); }
        catch (NoSuchFileException e) { return ""; }
    }

    static void until(BooleanSupplier ok, String what) throws Exception { until(ok, what, () -> ""); }

    static void until(BooleanSupplier ok, String what, Supplier<String> seen) throws Exception {
        long end = System.currentTimeMillis() + 60_000;
        while (!ok.getAsBoolean()) { if (System.currentTimeMillis() >= end) assertTrue(false, "waited a minute for " + what + ": " + seen.get()); Thread.sleep(50); }
    }

    /** What a status file and the program's stderr files say, for a failure's message. */
    String said(Path status) {
        StringBuilder sb = new StringBuilder();
        try { sb.append(Files.readString(status)); } catch (Exception e) { sb.append(e); }
        try (Stream<Path> l = Files.list(tmp)) {
            for (Path f : l.filter(f -> f.getFileName().toString().startsWith("stderr-")).sorted().toList()) sb.append("\n--- ").append(f.getFileName()).append('\n').append(Files.readString(f));
        } catch (Exception e) { sb.append(e); }
        return sb.toString();
    }

    static BooleanSupplier stateIs(Path status, String want) { return () -> { try { return state(status).equals(want); } catch (Exception e) { return false; } }; }

    /** Whether a request is of the job whose task ends with {@code mark}: the task is in the system message (the goal), not a user one. */
    static boolean ofJob(JsonNode req, String mark) { return (RecordingModel.systemText(req) + RecordingModel.userText(req)).contains(mark); }

    /** The model of these jobs: it writes calc.py and finishes, each answer after a pause; the job named holding is held instead. */
    static RecordingModel pausing(String... holding) throws Exception {
        return new RecordingModel(req -> {
            for (String h : holding) if (h != null && ofJob(req, h)) return null;
            try { Thread.sleep(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        });
    }

    /** As {@link #pausing(String...)}, but the jobs named are held only until {@code gate} opens, and are then answered as the others are. */
    static RecordingModel pausing(CountDownLatch gate, String... untilGate) throws Exception {
        return new RecordingModel(req -> {
            for (String h : untilGate) {
                if (!ofJob(req, h)) continue;
                try { gate.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            try { Thread.sleep(800); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!RunPins.called(req, "write_file")) return RunPins.writesCalc();
            return RecordingModel.calls("task_done", "{\"summary\":\"Added add.\"}");
        });
    }

    String[] job(RecordingModel m, String name, String model, String... more) {
        List<String> a = new ArrayList<>(List.of("--text", RunPins.TASK + " (job " + name + ")", "--output-format", "json", "-q", "--drive", m.url(), "--model", model));
        a.addAll(List.of(more));
        return a.toArray(new String[0]);
    }

    Path proj(String name) throws Exception {
        Path p = RunPins.project(tmp.resolve("w-" + name));
        RunPins.gitInit(p);
        return p;
    }

    // ── 3c: a server that says its number only once a model is loaded: the server's count, through its door ─────────────────────

    /** The count of an on-demand server, as placesFor makes it, for a job of {@code model}. */
    static JobLine.Want atDoor(String address, String model) { return new JobLine.Want(new JobLine.Limit(address, null, null), model, null); }

    String known() throws Exception {
        try (Stream<Path> l = Files.walk(tmp.resolve("home/.codezaiku/line"))) {
            Path k = l.filter(p -> p.getFileName().toString().equals("known.txt")).findFirst().orElseThrow();
            return Files.readString(k);
        }
    }
}
