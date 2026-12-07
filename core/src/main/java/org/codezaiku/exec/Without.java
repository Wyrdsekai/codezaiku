package org.codezaiku.exec;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Programs a job's commands do not have ({@code codezaiku run --without tailscale,docker}). Each is found first on the PATH of every
 * command the model runs in the job, as a stand-in that prints one line, "&lt;name&gt;: not available in this job", and exits 127, as a
 * shell does for a program it cannot find. This is the job's environment, not a rule on what the model may write: the shell runs the
 * command as written, and the program it finds by that name is the stand-in. A command that names a program by its full path
 * ({@code /usr/bin/docker}) is not covered.
 *
 * <p>The stand-ins live in the job's temporary folder ({@link Sandbox#folders}), never in the project, so nothing appears in
 * {@code git status}; that folder is one every job's commands may write, a review's and a plan's too (their project's environment
 * folder is read-only to them), so each stand-in writes a line to its record when it is called, which is how the job's document can
 * say which were called and how often.
 */
public final class Without {

    private Without() { }

    /** A program name: letters, digits, dot, dash, underscore; no path. */
    public static boolean nameOk(String name) { return name != null && name.matches("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}"); }

    /** The list as a caller writes it: names split at commas and spaces, each once, in order. */
    public static List<String> parse(String written) {
        List<String> out = new ArrayList<>();
        if (written == null) return out;
        for (String s : written.split("[,\\s]+")) if (!s.isBlank() && !out.contains(s.strip())) out.add(s.strip());
        return out;
    }

    private record Job(Path bin, Path record, List<String> names) { }

    private static final Map<String, Job> JOBS = new ConcurrentHashMap<>();

    private static String key(Path project) { return SandboxRules.real(project).toString(); }

    /**
     * Sets the stand-ins up for a job in {@code project}: one per name, a fresh record of calls. Every command the shell tool runs there
     * from now on finds them first on its PATH ({@link #onPath}), until {@link #end}.
     */
    public static void begin(Path project, List<String> names) throws IOException {
        if (project == null || names == null || names.isEmpty()) return;
        for (String n : names) if (!nameOk(n)) throw new IllegalArgumentException("--without " + n + ": a program's name, with no path");
        // a folder of this job's own, made new in the job's temporary folder: nothing a command of an earlier job left there (a link in
        // place of the folder) is written through or emptied
        Path dir = Files.createTempDirectory(Sandbox.folders(project).tmp(), "without-");
        Path bin = dir.resolve("bin"), record = dir.resolve("calls.log");
        Files.createDirectory(bin);
        Files.writeString(record, "", StandardCharsets.UTF_8);
        for (String n : names) {
            Path f = bin.resolve(n);
            Files.writeString(f, "#!/bin/sh\n"
                    + "printf '%s\\n' " + shq(n) + " >> " + shq(record.toString()) + " 2>/dev/null\n"
                    + "echo " + shq(n + ": not available in this job") + " >&2\n"
                    + "exit 127\n", StandardCharsets.UTF_8);
            try { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x")); }
            catch (UnsupportedOperationException e) { f.toFile().setExecutable(true); }
        }
        JOBS.put(key(project), new Job(bin, record, List.copyOf(names)));
    }

    /** The job's stand-ins first on a command's PATH; nothing for a project whose job is without nothing. */
    public static void onPath(Path project, Map<String, String> env) {
        Job j = project == null ? null : JOBS.get(key(project));
        if (j == null) return;
        String path = env.get("PATH");
        if (path == null) path = System.getenv("PATH");
        env.put("PATH", j.bin() + (path == null || path.isEmpty() ? "" : File.pathSeparator + path));
    }

    /** Shell text that puts the job's stand-ins first on PATH, for the front of a command's line; empty for a job without none. */
    public static String prefix(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        return j == null ? "" : "export PATH=" + shq(bashPath(j.bin().toString(), WINDOWS)) + ":\"$PATH\"; ";
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /**
     * A folder as the job's bash takes it on PATH. Git Bash splits PATH at ':', so {@code C:\Users\a\x\bin} would be two entries:
     * there a drive letter and its colon become {@code /c} and the backslashes slashes ({@code /c/Users/a/x/bin}), the form Git Bash's
     * own paths take. Anywhere else the folder as it is.
     */
    static String bashPath(String folder, boolean windows) {
        if (!windows) return folder;
        String f = folder.replace('\\', '/');
        if (f.length() >= 2 && Character.isLetter(f.charAt(0)) && f.charAt(1) == ':') f = "/" + Character.toLowerCase(f.charAt(0)) + f.substring(2);
        return f;
    }

    /** The programs the job in {@code project} is without, in the order given; empty when none. */
    public static List<String> names(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        return j == null ? List.of() : j.names();
    }

    /** How often each stand-in was called in the job, the ones never called left out, in the order given. */
    public static Map<String, Integer> calls(Path project) {
        Job j = project == null ? null : JOBS.get(key(project));
        Map<String, Integer> out = new LinkedHashMap<>();
        if (j == null) return out;
        // the record lies in the job's temporary folder, which its commands write: read as a stream by descent from the folder settled
        // for the job that holds it, no link followed, never past the size it had when looked at, only the names counted (Descent)
        Path root = Descent.rootOf(j.record());
        Map<String, Integer> seen = Descent.streamIn(root != null ? root : j.record().getParent(), j.record(), in -> {
            Map<String, Integer> m = new LinkedHashMap<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8.newDecoder()))) {
                for (String l; (l = r.readLine()) != null; ) { String n = l.strip(); if (j.names().contains(n)) m.merge(n, 1, Integer::sum); }
            }
            return m;
        });
        if (seen == null) return out;   // no record: none were called
        for (String n : j.names()) if (seen.containsKey(n)) out.put(n, seen.get(n));
        return out;
    }

    /** The job's end: its commands find the programs again. The record stays until the next job sets them up. */
    public static void end(Path project) {
        if (project != null) JOBS.remove(key(project));
    }

    private static String shq(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
}
