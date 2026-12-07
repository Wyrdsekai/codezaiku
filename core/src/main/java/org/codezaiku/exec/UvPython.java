package org.codezaiku.exec;

import org.codezaiku.Config;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Python a uv project asks for, installed by the person's own uv outside the sandbox, before the job's first command, into the
 * folder where uv inside the sandbox looks for Pythons. With the network closed uv cannot download one: it fetches Pythons from
 * GitHub (seen 2026-11-24: {@code https://github.com/astral-sh/python-build-standalone/releases/download/...}), which is not let in.
 *
 * <p>Nothing of the project runs: the version is read from the project's files when the job begins ({@code .python-version}, else the
 * lower bound of {@code requires-python} in {@code pyproject.toml}, else in {@code uv.lock}) and only a plain version reaches uv's
 * command line, digits and dots with an optional implementation that uv documents ({@code cpython@}, {@code pypy@}); uv runs in an
 * empty folder of CodeZaiku's with {@code --no-config}, so no file of the project is read, and {@code --no-bin}, so nothing is put in
 * the person's bin folder; with the environment every program started outside the sandbox gets (Programs.environment), its home
 * and its cache folders of CodeZaiku's own ({@code ~/.codezaiku/uv-home}, {@code ~/.codezaiku/uv-cache}). Where the project names no version, uv is not
 * on the machine, or the run's folder already holds a matching Python, nothing is done. A Python of the person's own on PATH does not
 * count: the sandbox may see it and not run it. uv inside prefers the Pythons it manages (its default), so it takes this one.
 *
 * <p>Where: CodeZaiku's own store for them, {@link #store} ({@code ~/.codezaiku/uv-python}), one for every project (an interpreter is
 * the same for each), which no job's commands write and every job's commands may read and run from (the sandbox's rules give it for
 * reading). uv writes its install tree there for minutes, outside the sandbox: never in a folder a job's commands write, where a
 * command left running could change what it writes. A job whose network is closed is told the store by {@code UV_PYTHON_INSTALL_DIR}
 * (uv's storage reference: that variable names where uv keeps the Pythons it manages), so uv inside finds the Python there, and a
 * project's virtual environment, which its commands write, is made by them in the project as before, its interpreter the store's.
 * Where the person set {@code UV_PYTHON_INSTALL_DIR} themselves, that is kept, as before. A job whose network is open installs what it
 * needs itself, inside the sandbox, into its run's own folder ({@code <run home>/.local/share/uv/python}), as before.
 */
public final class UvPython {

    private UvPython() { }

    static final Pattern PLAIN = Pattern.compile("^(?:(?:cpython|pypy)@)?\\d+(?:\\.\\d+){0,2}$");
    private static final Pattern REQUIRES = Pattern.compile("(?m)^\\s*requires-python\\s*=\\s*[\"']([^\"'\\n]{1,200})[\"']");
    private static final Pattern LOWER = Pattern.compile("^\\s*(?:>=|~=|===?)\\s*(\\d+(?:\\.\\d+){0,2})(?:\\.\\*)?\\s*$");

    /** Runs a program: for tests, a stand-in. */
    interface Runner { Result run(List<String> argv, Map<String, String> env, Path cwd, long seconds) throws IOException; }

    record Result(int exit, String out) { }

    static final Runner REAL = (argv, env, cwd, seconds) -> {
        ProcessBuilder pb = Programs.builder(null, argv).directory(cwd.toFile()).redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        pb.environment().clear();
        pb.environment().putAll(env);
        Process p = pb.start();
        String out;
        try (InputStream in = p.getInputStream()) { out = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
        try {
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); return new Result(-1, out + "\n(timed out)"); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new Result(-1, "interrupted");
        }
        return new Result(p.exitValue(), out);
    };

    /** What the project asks for and from which file, read now (when the job begins); null when it names no plain version. */
    record Wanted(String version, String from) { }

    static Wanted wanted(Path project) {
        String pin = firstLine(project, project.resolve(".python-version"));
        if (pin != null) return PLAIN.matcher(pin).matches() ? new Wanted(pin, ".python-version") : null;   // uv's own pin: nothing else is read
        for (String file : List.of("pyproject.toml", "uv.lock")) {
            String text = small(project, project.resolve(file));
            if (text == null) continue;
            Matcher m = REQUIRES.matcher(text);
            if (!m.find()) continue;
            String v = lowerBound(m.group(1));
            return v == null ? null : new Wanted(v, "requires-python in " + file);
        }
        return null;
    }

    /** The version a specifier starts from ({@code >=3.12}, {@code ~=3.11}, {@code ==3.12.*}): plain, or null when it names none. */
    static String lowerBound(String spec) {
        for (String clause : spec.split(",")) {
            Matcher m = LOWER.matcher(clause);
            if (m.matches()) return m.group(1);
        }
        return null;
    }

    private static String firstLine(Path project, Path f) {
        String text = small(project, f);
        if (text == null) return null;
        for (String line : text.split("\n")) {
            String t = line.strip();
            if (!t.isEmpty() && !t.startsWith("#")) return t;
        }
        return null;
    }

    /** A small file of the project's (a folder jobs write): by descent, no link followed out of it, never past 1 MB (Descent). */
    private static String small(Path project, Path f) {
        byte[] b = Descent.readIn(project, f, 1_000_001);
        if (b == null || b.length > 1_000_000) return null;
        try { return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString(); }
        catch (CharacterCodingException e) { return null; }
    }

    /** The person's uv: the first {@code uv} on the PATH of their login environment, or null. */
    static Path uv(Map<String, String> env) {
        for (String dir : env.getOrDefault("PATH", "").split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            try {
                Path p = Path.of(dir, "uv");
                if (Files.isRegularFile(p) && Files.isExecutable(p)) return p;
            } catch (RuntimeException e) {
                // not a folder
            }
        }
        return null;
    }

    /**
     * Installs the wanted Python where uv in a sandboxed command of these folders will look. {@code env}: the environment a sandboxed
     * command gets (its home, caches and PATH); {@code mayWrite}: the folders the run owns. Returns one line, or null when nothing was
     * needed. Never throws.
     */
    static String prepare(Wanted w, Map<String, String> env, List<Path> mayWrite, Runner runner) { return prepare(w, env, mayWrite, p -> true, runner); }

    /** As above, installing only where {@code noLink} lets it (no link a command left on the way: {@link RulePaths#noLinkOnTheWay}). */
    static String prepare(Wanted w, Map<String, String> env, List<Path> mayWrite, Predicate<Path> noLink, Runner runner) {
        if (w == null) return null;
        Path uv = uv(env);
        if (uv == null) return null;
        return prepare(w, env, mayWrite, noLink, runner, uv);
    }

    /**
     * As above, with the person's uv found where no job writes ({@link Programs#find}, for the job): the one a job could put in a folder
     * of the PATH is never run. Not found there: the sentence of why, and nothing is installed.
     */
    static String prepare(Wanted w, Map<String, String> env, List<Path> mayWrite, Predicate<Path> noLink, Runner runner, Programs.Found found) {
        if (w == null) return null;
        if (!found.found()) return found.sentence().endsWith("is not on your PATH") ? null : "uv: " + found.sentence() + ".";
        return prepare(w, env, mayWrite, noLink, runner, found.path());
    }

    /** CodeZaiku's own store of the Pythons uv installs for jobs: no job's commands write it, every job's may read and run from it. */
    public static Path store() { return Config.home().resolve("uv-python"); }

    /** A command whose network is closed: told where the Pythons CodeZaiku installed for it are, unless the person named a place. */
    static void forAClosedNetwork(Map<String, String> env) { if (!persons(env)) env.put("UV_PYTHON_INSTALL_DIR", store().toString()); }

    /** Whether the person set where uv keeps its Pythons themselves: then that is where, as before. */
    static boolean persons(Map<String, String> env) { return env.get("UV_PYTHON_INSTALL_DIR") != null && !env.get("UV_PYTHON_INSTALL_DIR").isBlank(); }

    private static String prepare(Wanted w, Map<String, String> env, List<Path> mayWrite, Predicate<Path> noLink, Runner runner, Path uv) {
        Path dir;
        if (persons(env)) {
            dir = Path.of(env.get("UV_PYTHON_INSTALL_DIR"));
            if (mayWrite.stream().noneMatch(dir.toAbsolutePath().normalize()::startsWith))
                return "uv: the sandbox's uv keeps its Pythons outside the run's own folders here, so Python " + w.version() + " was not installed for it.";
            if (!noLink.test(dir))
                return "uv: the folder for its Pythons is reached through a link a command left in the run's own folders, so Python " + w.version()
                        + " was not installed for it.";
        } else {
            dir = store();
            Path real = SandboxRules.real(dir);
            if (mayWrite.stream().anyMatch(m -> real.startsWith(SandboxRules.real(m))))
                return "uv: CodeZaiku's folder for the Pythons it installs, " + dir + ", is one this job's commands may write (your sandbox.write setting, "
                        + "or a project that holds it), so Python " + w.version() + " was not installed there.";
        }
        Map<String, String> run = new LinkedHashMap<>(env);
        run.put("UV_PYTHON_INSTALL_DIR", dir.toString());
        run.remove("UV_PYTHON_BIN_DIR");
        if (!persons(env)) {
            // a home and a cache of CodeZaiku's own: neither the person's uv state nor a job's folders (round 7)
            run.put("HOME", Config.home().resolve("uv-home").toString());
            run.put("UV_CACHE_DIR", Config.home().resolve("uv-cache").toString());
            run.remove("XDG_CACHE_HOME");
            run.remove("XDG_DATA_HOME");
            run.remove("XDG_CONFIG_HOME");
        }
        Path cwd = null;
        try {
            Files.createDirectories(dir);
            cwd = Files.createTempDirectory("cz-uv-");                            // empty: no file of the project's is near uv
            // only the Pythons uv manages in the run's own folder count: one under the person's home (a link in ~/.local/bin to their own
            // uv's Pythons, seen 2026-11-24) is found from outside and refused inside, "Failed to spawn: `python` ... Permission denied"
            Result found = runner.run(List.of(uv.toString(), "python", "find", "--no-config", "--managed-python", w.version()), run, cwd, 60);
            if (found.exit() == 0) return null;                                     // already in the run's folder
            Result done = runner.run(List.of(uv.toString(), "python", "install", "--no-config", "--no-bin", w.version()), run, cwd, 900);
            if (done.exit() != 0)
                return "uv: Python " + w.version() + " could not be installed (" + lastLine(done.out()) + "); on a closed network uv's own download will be refused.";
            return "uv: installed Python " + w.version() + " (" + w.from() + ") with your uv, outside the sandbox, into "
                    + (persons(env) ? "the run's own folder" : "CodeZaiku's own folder for Pythons, " + dir + ", which the job's commands read")
                    + ": the sandbox's closed network does not reach GitHub, where uv downloads Pythons from.";
        } catch (IOException | RuntimeException e) {
            return "uv: Python " + w.version() + " could not be installed (" + e.getMessage() + "); on a closed network uv's own download will be refused.";
        } finally {
            if (cwd != null) deleteTree(cwd);
        }
    }

    private static String lastLine(String s) {
        List<String> lines = new ArrayList<>();
        for (String l : (s == null ? "" : s).split("\n")) if (!l.isBlank()) lines.add(l.strip());
        String l = lines.isEmpty() ? "no reason given" : lines.get(lines.size() - 1);
        return l.length() > 200 ? l.substring(0, 200) + "…" : l;
    }

    private static void deleteTree(Path p) {
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path q : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(q);
        } catch (IOException e) {
            // an empty folder left in the temp folder
        }
    }
}
