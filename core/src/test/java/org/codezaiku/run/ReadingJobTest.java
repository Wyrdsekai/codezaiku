package org.codezaiku.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.ChildOutput;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.exec.SandboxRules;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.lsp.LspClient;
import org.codezaiku.testsupport.RecordingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2b, item 7: a job that writes nothing (a review, a plan) says the rule that was in force, holds the project's environment folder and
 * the caches read-only as well as the project, tells the model it reads, and starts no language server that writes into the project.
 */
class ReadingJobTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception { realHome = RunPins.homeAt(tmp.resolve("home")); }
    @AfterEach void back() { Sandbox.forTests(null); RunPins.homeBack(realHome); }

    /** This machine's sandbox, Landlock's or macOS's (round 8: these ran on Linux alone before; the rules are the same on a Mac). */
    static Sandbox.Found machine() {
        Sandbox.Found f = Sandbox.probe();
        Assumptions.assumeTrue(f.on(), "a sandbox on this machine");
        return f;
    }

    /** The sandbox as the job's sentences name it. */
    static String by() { return Sandbox.probe().kind() == Sandbox.Kind.SEATBELT ? "macOS's sandbox" : "the Landlock sandbox"; }

    static final String ALL_READ_ONLY = "the project, its repository, the project's environment folder and the caches were read-only to the "
            + "job's commands, which could write their temporary folder alone (" + by() + ")";

    @Test void aReadingJobsCommandsWriteTheirTemporaryFolderAlone() throws Exception {
        Sandbox.forTests(machine());
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Sandbox.Folders at = Sandbox.folders(proj);
        try {
            assertEquals(ALL_READ_ONLY, Sandbox.readOnly(proj));
            SandboxRules rules = Sandbox.in(proj).rules();
            for (Path p : List.of(proj, proj.resolve(".git"), at.dir(), at.home(), at.cache())) {
                assertFalse(rules.writes(p), p + " is writable to a reading job");
                assertTrue(rules.reads(p), p + " is readable");
            }
            assertTrue(rules.writes(at.tmp()), "the temporary folder is the job's");
        } finally {
            Sandbox.writable(proj);
        }
        SandboxRules after = Sandbox.in(proj).rules();
        for (Path p : List.of(proj, at.dir(), at.home(), at.cache())) assertTrue(after.writes(p), p + ": a later job writes as before");
    }

    @Test void whereThePersonsWriteSettingOpensTheProjectTheSentenceSaysSo() throws Exception {
        Sandbox.forTests(machine());
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Config.set(Sandbox.WRITE, tmp.toString());
        try {
            String said = Sandbox.readOnly(proj);
            assertTrue(said.startsWith("the job's commands were sandboxed (" + by() + "), and the sandbox's write setting (sandbox.write) "
                    + "left writable the project (sandbox.write lists " + tmp + ")"), said);
            assertTrue(Sandbox.in(proj).rules().writes(proj), "the sentence says what the rules do");
        } finally {
            Sandbox.writable(proj);
        }
    }

    /**
     * A review job, as a host runs it, under the machine's sandbox: its command writes the commands' home, the cache folder and its
     * temporary folder; the first two are refused, the last is the job's. The model was told at the start that the job reads.
     */
    @Test void aReviewJobIsToldItReadsAndItsCommandsWriteNothingThatLasts() throws Exception {
        machine();
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        String tries = "for f in \"$HOME/from-review\" \"$(dirname \"$XDG_CACHE_HOME\")/from-review\" \"$TMPDIR/from-review\"; do "
                + "if (echo x > \"$f\") 2>/dev/null; then echo \"wrote $f\"; else echo \"refused $f\"; fi; done";
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", tries)))) {
            ReviewNoOptionPinTest.Reviewed r = ReviewNoOptionPinTest.reviewSandboxed(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in");
            JsonNode d = ReviewJobTest.only(r.stdout());
            assertEquals(ALL_READ_ONLY, d.path("readOnly").asText(), d.toString());
            String seen = m.requests().get(m.requests().size() - 1).toString();
            assertTrue(seen.matches("(?s).*refused [^\"]*/home/from-review.*"), "the commands' home: " + seen);
            assertTrue(seen.matches("(?s).*refused [^\"]*/cache/from-review.*"), "the cache folder: " + seen);
            assertTrue(seen.matches("(?s).*wrote [^\"]*/from-review.*"), "the temporary folder: " + seen);
            try (Stream<Path> w = Files.walk(home.resolve(".codezaiku"))) {
                List<Path> left = w.filter(p -> p.getFileName().toString().equals("from-review")).toList();
                assertTrue(left.isEmpty(), "nothing the review wrote is left in CodeZaiku's folders: " + left);
            }
            StringBuilder asked = new StringBuilder();
            for (JsonNode q : m.requests()) asked.append(RecordingModel.systemText(q)).append(RecordingModel.userText(q));
            assertTrue(asked.toString().contains(FamiliarLoop.READS), "the kickoff says the job reads");
            assertTrue(asked.toString().contains(FamiliarLoop.FINDS_CODE), "and where it is told how to report: a finding quotes code of the change");
        }
    }

    /** Where the person's write setting opens the project, the review's document says that, not that the project was read-only. */
    @Test void theDocumentSaysTheRuleThatWasInForce() throws Exception {
        machine();
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Files.createDirectories(home.resolve(".codezaiku"));
        Files.writeString(home.resolve(".codezaiku/config"), Sandbox.WRITE + "=" + tmp + "\n");
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.reviewSandboxed(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in").stdout());
            assertTrue(d.path("readOnly").asText().contains("left writable the project (sandbox.write lists " + tmp + ")"), d.path("readOnly").asText());
        }
    }

    /** The servers that write into the project, or need the caches a reading job holds read-only, are not started for one. */
    @Test void aLanguageServerThatWritesIntoTheProjectIsNotStartedForAReadingJob() throws Exception {
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        for (String language : List.of("rust", "java", "cpp", "c", "kotlin", "go"))
            assertNull(LspClient.forReadingJob(proj, language), language);
    }

    /**
     * A review job of a Rust project, on a machine with rust-analyzer: the server is not started, so the symbol tool it would power is
     * not offered. (The plain review starts it, as it did.)
     */
    @Test void aReviewJobOfARustProjectStartsNoRustAnalyzer() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        Files.writeString(proj.resolve("Cargo.toml"), "[package]\nname = \"calc\"\nversion = \"0.1.0\"\nedition = \"2021\"\n");
        Files.createDirectories(proj.resolve("src"));
        Files.writeString(proj.resolve("src/main.rs"), "fn main() {}\n");
        RunPins.gitInit(proj);
        Files.writeString(proj.resolve("src/main.rs"), "fn main() { println!(\"{}\", 2 * 2); }\n");
        Assumptions.assumeTrue(LspClient.forProject(proj, "rust") != null, "rust-analyzer on this machine");
        try (RecordingModel m = new RecordingModel(req -> RecordingModel.calls("task_done", "{\"summary\":\"done\"}"))) {
            ReviewJobTest.only(ReviewNoOptionPinTest.review(home, proj, proj.toString(), "HEAD", "--output-format", "json", "-q",
                    "--drive", m.url(), "--model", "stand-in").stdout());
            for (JsonNode q : m.requests()) assertFalse(RecordingModel.toolNames(q).contains("find_symbol"), "find_symbol offered: " + RecordingModel.toolNames(q));
            assertFalse(Files.exists(proj.resolve("target")), "nothing built in the project");
        }
    }

    /**
     * A job that writes nothing makes no project environment: a review whose model runs a command leaves no virtual environment
     * behind, where a run's first command makes one. (The test task switches the project environment off; these jobs have it on.)
     */
    @Test void aReadingJobMakesNoProjectEnvironment() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("review-home"));
        Path proj = ReviewNoOptionPinTest.changedProject(tmp);
        Map<String, String> envOn = Map.of("CODEZAIKU_PROJECT_ENV", "");
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "echo looked")))) {
            JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.finish(ReviewNoOptionPinTest.start(home, proj, false, envOn, proj.toString(), "HEAD",
                    "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in")).stdout());
            assertEquals("reviewed", d.path("status").asText(), d.toString());
            assertTrue(m.requests().get(m.requests().size() - 1).toString().contains("looked"), "the command ran");
            assertEquals(List.of(), venvs(home), "no environment made by the review");
            assertEquals(List.of(), envs(home), "nothing at all in the environment folder: no folder, no project.txt");
        }
        // under the machine's sandbox too, where its folders are made before a command (the commands' home, the caches)
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux") && Sandbox.probe().on()) {
            Path sandboxedHome = Files.createDirectories(tmp.resolve("review-home-sandboxed"));
            try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                    ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                    : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "echo looked; echo x > \"$TMPDIR/t\" && echo tmp-ok")))) {
                JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.finish(ReviewNoOptionPinTest.start(sandboxedHome, proj, true, envOn, proj.toString(), "HEAD",
                        "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in")).stdout());
                assertEquals("reviewed", d.path("status").asText(), d.toString());
                assertTrue(m.requests().get(m.requests().size() - 1).toString().contains("tmp-ok"), "the command ran, and wrote its temporary folder");
                assertEquals(List.of(), envs(sandboxedHome), "nothing in the environment folder under the sandbox: " + tree(sandboxedHome.resolve(".codezaiku/envs")));
            }
        }
        Path runHome = Files.createDirectories(tmp.resolve("run-home"));
        Path other = RunPins.project(tmp.resolve("run"));
        RunPins.gitInit(other);
        try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "echo looked")))) {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.home=" + runHome, "-Dcodezaiku.sys=" + System.getProperty("codezaiku.sys"), "-Dcodezaiku.dev=" + System.getProperty("codezaiku.dev"),
                    "-Dcodezaiku.openrouter.lists=off", "-Dcodezaiku.github.api=http://127.0.0.1:9", "-cp", System.getProperty("java.class.path"),
                    "org.codezaiku.FamiliarMain", "run", "--text", RunPins.TASK, "--output-format", "json", "--no-session", "-q", "--drive", m.url(), "--model", "stand-in"));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(other.toFile()).redirectErrorStream(false)
                    .redirectError(tmp.resolve("run-stderr.txt").toFile());
            pb.environment().put("CODEZAIKU_UPDATE", "off");
            pb.environment().remove("CODEZAIKU_PROJECT_ENV");
            Process p = pb.start();
            ChildOutput.all(p, 120_000);
            assertTrue(p.waitFor(120, TimeUnit.SECONDS));
            Assumptions.assumeFalse(venvs(runHome).isEmpty(), "python3 -m venv works on this machine (the contrast: a run makes one)");
        }
    }

    /** Every path under a folder, for a message. */
    static List<String> tree(Path dir) throws Exception {
        if (!Files.exists(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) { return s.map(p -> dir.relativize(p).toString()).toList(); }
    }

    /** Every project environment under a home. */
    static List<Path> envs(Path home) throws Exception {
        Path envs = home.resolve(".codezaiku/envs");
        if (!Files.isDirectory(envs)) return List.of();
        try (Stream<Path> s = Files.list(envs)) { return s.toList(); }
    }

    /**
     * 2c, 4: a review job's --without stand-ins record their calls (their record lies in the job's temporary folder, which a reading job
     * may write), with the sandbox and without: the document says the program was called once.
     */
    @Test void aReviewJobsWithoutCountsItsCalls() throws Exception {
        boolean sandbox = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux") && Sandbox.probe().on();
        for (boolean sandboxed : sandbox ? new boolean[]{false, true} : new boolean[]{false}) {
            Path home = Files.createDirectories(tmp.resolve("review-home-" + sandboxed));
            Path proj = ReviewNoOptionPinTest.changedProject(tmp.resolve("p-" + sandboxed));
            try (RecordingModel m = new RecordingModel(req -> RunPins.called(req, "shell")
                    ? RecordingModel.calls("task_done", "{\"summary\":\"done\"}")
                    : RecordingModel.calls("shell", RecordingModel.J.createObjectNode().put("command", "netfunnel status; echo rc=$?")))) {
                JsonNode d = ReviewJobTest.only(ReviewNoOptionPinTest.finish(ReviewNoOptionPinTest.start(home, proj, sandboxed, proj.toString(), "HEAD",
                        "--without", "netfunnel", "--output-format", "json", "-q", "--drive", m.url(), "--model", "stand-in")).stdout());
                assertTrue(m.requests().get(m.requests().size() - 1).toString().contains("netfunnel: not available in this job"), "the stand-in answered");
                assertEquals("{\"netfunnel\":1}", d.path("rules").path("without").path("called").toString(), "sandboxed " + sandboxed + ": " + d.path("rules"));
            }
        }
    }

    /** The virtual environments under a home's project environments. */
    static List<Path> venvs(Path home) throws Exception {
        Path envs = home.resolve(".codezaiku/envs");
        if (!Files.isDirectory(envs)) return List.of();
        try (Stream<Path> s = Files.list(envs)) { return s.map(e -> e.resolve("py")).filter(Files::isDirectory).toList(); }
    }
}
