package org.codezaiku.exec;

import org.codezaiku.Config;
import org.codezaiku.tools.ProjectEnv;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The programs CodeZaiku starts outside the sandbox (git, gh, uv, python for its helpers, a shell, setsid or perl, tar, curl, a
 * command the person configured, anything else), found where no job can put one.
 *
 * <p>Such a program runs with the person's full rights. Found by its name on the person's PATH as the system would find it, a folder
 * of that PATH a job's commands can write (an active virtual environment's {@code bin}, a direnv {@code PATH_add bin}, any folder of
 * the project) would let a job's command put its own {@code git} there and have it run outside the sandbox. So a program is found
 * here, on the person's PATH, with every folder left out that a job's commands can write or that is reached through a link inside
 * such a folder, and is run by the full real path found:
 * <ul>
 *   <li>the folders left out: CodeZaiku's own home folder (the jobs' environments are in it), the jobs' temporary folders in the
 *       system's temporary folder ({@code cz-<hash>}), the shared memory folder, the folders the person's {@code sandbox.write} opens and the cache it
 *       names, every folder settled for a job in this process (its project, its environment, its git folders), and every project a
 *       job of CodeZaiku's has run in, as CodeZaiku wrote it down where no job writes ({@link #record}); a PATH folder that is not an
 *       absolute path is left out;
 *   <li>what is found is a plain file that may be run, and its real path and the real path of its folder lie outside all of those:
 *       a job's commands may write only beneath them (the sandbox's rules), so neither the program's bytes nor the names of its folder
 *       can be changed by one;
 *   <li>for a job, each program is found once, when the job's folders are settled before its first command, and that path is used
 *       for the whole job ({@link RulePaths#of}); outside a job, at each use;
 *   <li>it runs with the person's own environment (the one this program was started with, which no job can set), its PATH with the
 *       same folders left out, and every folder too that holds a link leading into one ({@link #cleanPath}), so that what it starts by
 *       name (git's helpers, ssh, a pager, a credential helper) is not found in one either.
 * </ul>
 * Found in no such folder, the program is not run outside the sandbox: {@link Found#sentence} says which folders of the PATH held
 * one and why each was left out, and the place that needed it says so.
 */
public final class Programs {
    private Programs() { }

    private static final Logger log = LoggerFactory.getLogger(Programs.class);

    /** A program found: its real path; or null, and the sentence that says why none may be run. */
    public record Found(String name, Path path, String sentence) {
        public boolean found() { return path != null; }
    }

    /** A program that may not be run outside the sandbox, in its sentence. */
    public static final class NotFound extends IOException {
        public NotFound(String sentence) { super(sentence); }
    }

    /** The programs a job may need, found when its folders are settled ({@link RulePaths#of}), before its first command. */
    static final List<String> FOR_A_JOB = List.of("git", "gh", "uv", "python3", "bash", "sh", "setsid", "perl", "timeout");

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static volatile Map<String, String> envForTests;

    /** For tests: the person's environment (its PATH above all) in place of this program's own; null returns to it. */
    public static void envForTests(Map<String, String> env) { envForTests = env; }

    private static final Set<Path> STAND_INS = ConcurrentHashMap.newKeySet();

    /** For tests: a stand-in program of the test's own, taken as it is wherever it lies; null forgets them all. */
    public static void standInForTests(Path p) { if (p == null) STAND_INS.clear(); else STAND_INS.add(p.toAbsolutePath().normalize()); }

    /** The person's environment: the one this program was started with. */
    static Map<String, String> person() {
        Map<String, String> t = envForTests;
        return t != null ? t : System.getenv();
    }

    // ── finding ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * {@code name} for a job in {@code project}: the one found when its folders were settled, or found now and kept for the job. With
     * no project, found now with the folders jobs of this process write. A name with a folder in it (a program the person named by its
     * path) is taken as it is when it lies outside every such folder.
     */
    public static Found find(Path project, String name) {
        if (project == null) return find(name, List.of());
        RulePaths.Settled s = RulePaths.of(project);
        return s.programs().computeIfAbsent(name, n -> find(n, s.writable()));
    }

    /** The full real path of {@code name}, as {@link #find} finds it; its sentence as the exception's when none may be run. */
    public static String path(Path project, String name) throws NotFound {
        Found f = find(project, name);
        if (!f.found()) throw new NotFound(f.sentence());
        return f.path().toString();
    }

    /** {@code cmd} with its program (its first word) by the full real path {@link #find} gives. */
    public static List<String> command(Path project, List<String> cmd) throws NotFound {
        List<String> out = new ArrayList<>(cmd);
        out.set(0, path(project, cmd.get(0)));
        return out;
    }

    /**
     * A process builder for {@code cmd}, outside the sandbox: its program by the full real path found ({@link #find}), the person's own
     * environment with the PATH {@link #cleanPath} cleans.
     */
    public static ProcessBuilder builder(Path project, List<String> cmd) throws NotFound {
        ProcessBuilder pb = new ProcessBuilder(command(project, cmd));
        Map<String, String> env = pb.environment();
        env.clear();
        env.putAll(environment(project, person(), Path.of(cmd.get(0)).getFileName().toString()));
        return pb;
    }

    /**
     * As {@link #builder}, for this program's own Java (a job of the MCP server, started as a process of its own): the person's
     * environment whole but its PATH cleaned, since that process is CodeZaiku itself, which gives what it starts outside the sandbox
     * the environment {@link #environment} makes, and its job's commands the person's as before.
     */
    public static ProcessBuilder builderForThisProgram(Path project, List<String> cmd) throws NotFound {
        ProcessBuilder pb = new ProcessBuilder(command(project, cmd));
        Map<String, String> env = pb.environment();
        env.clear();
        env.putAll(person());
        String key = pathKey(env);
        env.put(key, cleanPath(project, env.getOrDefault(key, "")));
        return pb;
    }

    /** As {@link #builder}, the program's words given one by one. */
    public static ProcessBuilder builder(Path project, String... cmd) throws NotFound { return builder(project, List.of(cmd)); }

    /**
     * A job's own command where no sandbox holds it (a machine with none, a local model): the person's shell ({@link Shell#command})
     * found where no job writes, as a login shell, with the person's environment as it is, PATH and all: such a command may do anything
     * the person may, so a program a job put on that PATH does nothing it could not do itself. As before, but the shell found.
     */
    public static ProcessBuilder jobShell(Path project, String script) throws NotFound {
        ProcessBuilder pb = new ProcessBuilder(path(project, Shell.command()), "-lc", script);
        pb.environment().clear();
        pb.environment().putAll(person());
        return pb;
    }

    /** {@code base} as a program started outside the sandbox runs with it ({@link #environment(Path, Map, String)}). */
    public static Map<String, String> environment(Path project, Map<String, String> base) { return environment(project, base, "a program"); }

    /**
     * {@code base} as {@code program}, started outside the sandbox, runs with it: its PATH cleaned ({@link #cleanPath}); PWD, OLDPWD
     * and npm's INIT_CWD taken away (they say where this program started, which in a chat is the project); and a variable of the
     * person's environment, of any name, whose value names a path in a folder a job's commands write ({@link #pathIn}: the project, a
     * project jobs have run in, a job's own folders) not passed: such a variable can choose what code the program loads
     * ({@code PYTHONPYCACHEPREFIX}, {@code npm_config_cache}, a tool's own). Said once for each variable, in the log. Variables the
     * caller sets itself (git's own folders for the project, say) are not the person's and stay.
     */
    public static Map<String, String> environment(Path project, Map<String, String> base, String program) {
        Map<String, String> env = new LinkedHashMap<>(base);
        String key = pathKey(env);
        env.put(key, cleanPath(project, base.getOrDefault(key, "")));
        env.remove("PWD");
        env.remove("OLDPWD");
        env.remove("INIT_CWD");
        Map<String, String> persons = person();
        Map<String, Named> notPassed = notPassed(persons);
        for (Map.Entry<String, Named> n : notPassed.entrySet()) {
            String v = env.get(n.getKey());
            if (v == null || !v.equals(persons.get(n.getKey()))) continue;   // set by the caller, not taken from the person
            env.remove(n.getKey());
            sayOnce(n.getKey(), n.getValue(), program);
        }
        return env;
    }

    private static volatile Object[] notPassedKept;   // the person's environment, the folders left out, the record's state, and what was found

    /** The person's variables (but PATH) whose value names a path in a folder a job's commands write: name, and the path and where it lies. */
    static Map<String, Named> notPassed(Map<String, String> persons) {
        Excluded out = excluded(List.of());
        String stamp = String.join("\n", out.folders.keySet().stream().map(Path::toString).toList()) + "\n" + recordStamp();
        Object[] k = notPassedKept;
        if (k != null && k[0] == persons && k[1].equals(stamp)) {
            @SuppressWarnings("unchecked") Map<String, Named> m = (Map<String, Named>) k[2];
            return m;
        }
        Map<String, Named> found = new LinkedHashMap<>();
        String key = pathKey(persons);
        for (Map.Entry<String, String> e : persons.entrySet()) {
            if (e.getKey().equals(key) || e.getKey().equals("PWD") || e.getKey().equals("OLDPWD") || e.getKey().equals("INIT_CWD") || e.getValue() == null) continue;
            Named named = pathIn(e.getValue(), out);
            if (named != null) found.put(e.getKey(), named);
        }
        notPassedKept = new Object[]{persons, stamp, found};
        return found;
    }

    private static final Set<String> SAID_VARIABLES = ConcurrentHashMap.newKeySet();
    private static final List<String> SAID = new CopyOnWriteArrayList<>();

    /**
     * The line, once for each variable in this program, that says it was not passed (in the log; an MCP server's in its notice too): which
     * variable and to what; the path it names and why a job could write there; what to do about a project on the record, last.
     */
    static void sayOnce(String name, Named named, String program) {
        if (!SAID_VARIABLES.add(name)) return;
        String line = name + " of your environment is not passed to the programs CodeZaiku starts outside the sandbox (" + program + " the first). "
                + "It names " + named.said() + "; a job's commands could put there what such a program would load." + named.toDo();
        log.warn(line);
        SAID.add(line);
    }

    /**
     * A path a variable names that lies where a job's commands write: the path, where it lies (in words), and the project of the record
     * it lies in when that is why (null otherwise).
     */
    public record Named(String path, String where, Path recorded) {
        /** "{@code <path>}, in {@code <where>}". */
        public String said() { return path + ", in " + where; }

        /** The command that takes a recorded project off the record, as it must be typed; null when the record is not why. */
        public String rm() { return recorded == null ? null : "rm " + RulePaths.shellWord(recordOf(recorded).toString()); }

        /** What to do, as a sentence that ends with the command alone: empty when there is nothing to do. */
        String toDo() {
            return recorded == null ? "" : " If no job of CodeZaiku's will run in " + recorded + " again, this takes it off the record of projects "
                    + "its jobs ran in: " + rm();
        }
    }

    /** For tests: the lines said, and forgotten. */
    static List<String> saidForTests() { return List.copyOf(SAID); }
    static void forgetSaidForTests() { SAID.clear(); SAID_VARIABLES.clear(); notPassedKept = null; }

    /**
     * {@code path} without the folders {@link #find} leaves out, nor one that is not an absolute path, nor one that holds a link (a
     * program of the person's own, say, linked into {@code ~/.local/bin}) whose way leads into such a folder: a program started outside
     * the sandbox that starts another by name finds none there. Each folder's links are looked at once while the folders left out stay
     * the same ({@link #linkInto}).
     */
    public static String cleanPath(Path project, String path) {
        Excluded out = project == null ? excluded(List.of()) : excluded(RulePaths.of(project).writable());
        List<String> kept = new ArrayList<>();
        for (String dir : path.split(File.pathSeparator, -1)) if (leftOut(dir, out) == null && linkInto(dir, out) == null) kept.add(dir);
        return String.join(File.pathSeparator, kept);
    }

    /** Every program of {@link #FOR_A_JOB}, found with the folders of a job being settled ({@code writable}): for {@link RulePaths}. */
    static Map<String, Found> forAJob(Collection<Path> writable) {
        Map<String, Found> out = new ConcurrentHashMap<>();
        for (String n : FOR_A_JOB) out.put(n, find(n, writable));
        return out;
    }

    /** {@code name} found on the person's PATH, every folder left out that {@link #excluded} names or a link inside one leads through. */
    static Found find(String name, Collection<Path> writable) {
        return find(name, writable, person().getOrDefault(pathKey(person()), ""));
    }

    /**
     * A command line the person configured (a chat's MCP server in {@code CODEZAIKU_MCP_SERVERS}), as it is started outside the sandbox:
     * its program found where no job writes on the PATH the login profile makes, cleaned ({@link #cleanPath}), and started by its full
     * path with the login environment and that PATH; nothing of it is looked up by name on a PATH a profile made and nobody cleaned. A
     * line of plain words (quoted as a shell quotes them) is started as those words; one that needs a shell to be read (a pipe, a
     * variable, an assignment before the program) is read by the person's shell, found where no job writes, not as a login shell, the
     * names in it looked up on the cleaned PATH.
     */
    public record Line(List<String> command, Map<String, String> env) { }

    public static Line line(String line) throws NotFound {
        Map<String, String> login = new LinkedHashMap<>(Sandbox.loginEnv());
        String key = pathKey(login);
        String made = login.getOrDefault(key, "");
        login.put(key, cleanPath(null, made));
        List<String> w = words(line);
        if (w != null && !w.isEmpty()) {
            Found f = find(w.get(0), List.of(), made);   // every folder a job writes left out of the look, and said where one held it
            if (!f.found()) throw new NotFound(f.sentence());
            List<String> cmd = new ArrayList<>(w);
            cmd.set(0, f.path().toString());
            return new Line(cmd, login);
        }
        return new Line(List.of(path(null, Shell.command()), "-c", line), login);
    }

    /**
     * The variables that tell a program where to load code from, or what to load first, each read by what it is: a path in one of them
     * that lies in a folder a job's commands write (the project, a project jobs have run in, CodeZaiku's own folder of the jobs'
     * environments) would load code a job wrote.
     * <ul>
     *   <li>{@link #PATH_LISTS}: a list of paths, split on the list's own separator alone, each entry compared whole; the entry goes;</li>
     *   <li>{@link #ONE_PATH}: one path, compared whole; the variable goes ({@code UV_PYTHON} only when it names a path, not a version);</li>
     *   <li>{@link #OPTIONS}: options or addresses a program reads in a form of its own ({@code NODE_OPTIONS}, {@code JAVA_TOOL_OPTIONS},
     *       an index's {@code file://} address): not read for certain here, so every way a path could stand in it is tried (from each
     *       {@code /}, to each place a path could end, the address's {@code %20} and the like read too), and where one lies in such a
     *       folder the whole variable goes.</li>
     * </ul>
     */
    static final Set<String> PATH_LISTS = Set.of("PYTHONPATH", "NODE_PATH", "RUBYLIB", "GEM_PATH", "PERL5LIB", "PERLLIB", "CLASSPATH",
            "LD_LIBRARY_PATH", "LD_AUDIT", "DYLD_LIBRARY_PATH", "DYLD_FRAMEWORK_PATH", "DYLD_INSERT_LIBRARIES", "GOPATH");

    static final Set<String> ONE_PATH = Set.of("PYTHONHOME", "PYTHONSTARTUP", "PYTHONUSERBASE", "VIRTUAL_ENV", "CONDA_PREFIX",
            "UV_PROJECT_ENVIRONMENT", "UV_PYTHON", "UV_PYTHON_INSTALL_DIR", "UV_TOOL_DIR", "UV_CACHE_DIR", "NPM_CONFIG_PREFIX",
            "NPM_CONFIG_USERCONFIG", "NPM_CONFIG_GLOBALCONFIG", "GEM_HOME", "BUNDLE_GEMFILE", "DENO_DIR", "BUN_INSTALL", "JAVA_HOME", "BASH_ENV");

    static final Set<String> OPTIONS = Set.of("NODE_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "RUBYOPT", "PERL5OPT",
            "GOFLAGS", "LD_PRELOAD", "UV_FIND_LINKS", "PIP_FIND_LINKS", "UV_INDEX_URL", "UV_EXTRA_INDEX_URL", "UV_INDEX", "UV_DEFAULT_INDEX",
            "PIP_INDEX_URL", "PIP_EXTRA_INDEX_URL");

    /** Where a path written in an option string or an address could end: before one of these, or at the end. */
    private static final String PATH_ENDS = " \t\n\"',:;=)]}>";

    /**
     * The environment an MCP server is started with, in {@code folder} (CodeZaiku's own, where it runs): its PATH cleaned
     * ({@link #cleanPath}); PWD that folder, OLDPWD and npm's INIT_CWD taken away (a program that asks them where it started would be
     * told the project); and each variable that chooses what code runs read by what it is ({@link #PATH_LISTS}, {@link #ONE_PATH},
     * {@link #OPTIONS}, named in any case), a path in it that lies in a folder a job's commands write taken out. A relative path there is
     * the empty folder's now.
     */
    public static Map<String, String> forAServer(Map<String, String> env, Path folder) { return forAServer(env, folder, new LinkedHashMap<>()); }

    /**
     * As above, and then any other variable, of any name and from wherever it came (the person, the editor, the line), whose value
     * names a path in a folder a job's commands write ({@link #pathIn}) is not passed: a list of names can never be complete.
     * {@code leftOut} gets each variable left out with the path it names and why, for the server's notice.
     */
    public static Map<String, String> forAServer(Map<String, String> env, Path folder, Map<String, Named> leftOut) {
        Excluded out = excluded(List.of());
        Map<String, String> e = new LinkedHashMap<>(env);
        String key = pathKey(e);
        e.put(key, cleanPath(null, e.getOrDefault(key, "")));
        e.put("PWD", folder.toString());
        e.remove("OLDPWD");
        e.remove("INIT_CWD");
        for (String name : new ArrayList<>(e.keySet())) {
            String n = name.toUpperCase(Locale.ROOT), v = e.get(name);
            if (v == null) continue;
            if (PATH_LISTS.contains(n)) {
                List<String> kept = new ArrayList<>();
                for (String entry : v.split(File.pathSeparator, -1)) if (!entry.isEmpty() && !wholePathInAJobsFolder(entry, out)) kept.add(entry);
                if (kept.isEmpty()) e.remove(name); else if (kept.size() < v.split(File.pathSeparator, -1).length) e.put(name, String.join(File.pathSeparator, kept));
            } else if (ONE_PATH.contains(n)) {
                if (n.equals("UV_PYTHON") && !v.contains("/") && !v.contains(File.separator)) continue;   // a version asked for, not a path
                if (wholePathInAJobsFolder(v, out)) e.remove(name);
            } else if (OPTIONS.contains(n)) {
                if (anyPathInAJobsFolder(v, out) || anyPathInAJobsFolder(percentDecoded(v), out)) e.remove(name);
            } else if (!name.equals(key) && !name.equals("PWD")) {
                Named named = pathIn(v, out);
                if (named != null) { e.remove(name); leftOut.put(name, named); }
            }
        }
        return e;
    }

    /**
     * The first path {@code value} names that lies in a folder a job's commands write, read every way a path could stand in it (the whole
     * value; from each {@code /} to each place a path could end; with an address's {@code %20} and the like read): "{@code <path>},
     * which lies in {@code <why>}". Null when none does.
     */
    static Named pathIn(String value, Excluded out) {
        for (String v : value.indexOf('%') >= 0 ? List.of(value, percentDecoded(value)) : List.of(value)) {
            if (wholePathInAJobsFolder(v, out)) return describe(v, out);
            for (int i = v.indexOf('/'); i >= 0; i = v.indexOf('/', i + 1)) {
                for (int end = i + 1; end <= v.length(); end++) {
                    if (end < v.length() && PATH_ENDS.indexOf(v.charAt(end)) < 0) continue;
                    String p = v.substring(i, end);
                    if (wholePathInAJobsFolder(p, out)) return describe(p, out);
                }
            }
        }
        return null;
    }

    private static Named describe(String path, Excluded out) {
        Path real = SandboxRules.real(Path.of(path));
        String where = out.where(real);
        return new Named(path, where != null ? where : "a folder a job's commands write (a link inside one is on the way to it)", out.recorded(real));
    }

    /** Why the file or folder {@code p} lies where a job's commands write (or could have written); null when it does not. */
    public static String jobsWrite(Path p) {
        Excluded out = excluded(List.of());
        String why = out.why(SandboxRules.real(p));
        if (why != null) return why;
        RulePaths.Walked w = RulePaths.walk(p, out::inside);
        return w.refused() ? "the way to it passes a link inside a folder a job's commands can write, " + w.link() : null;
    }

    /** Whether {@code value}, taken whole as one path, lies in a folder a job's commands write or is reached through a link inside one. */
    static boolean wholePathInAJobsFolder(String value, Excluded out) {
        Path p;
        try { p = Path.of(value); } catch (RuntimeException x) { return false; }
        if (!p.isAbsolute()) return false;   // relative: the server's own empty folder's
        return out.why(SandboxRules.real(p)) != null || RulePaths.walk(p, out::inside).refused();
    }

    /** Whether any path that could stand in {@code value} (from each {@code /}, to each place a path could end) lies in such a folder. */
    static boolean anyPathInAJobsFolder(String value, Excluded out) {
        for (int i = value.indexOf('/'); i >= 0; i = value.indexOf('/', i + 1)) {
            for (int end = i + 1; end <= value.length(); end++) {
                if (end < value.length() && PATH_ENDS.indexOf(value.charAt(end)) < 0) continue;
                if (wholePathInAJobsFolder(value.substring(i, end), out)) return true;
            }
        }
        return false;
    }

    /** {@code value} with its {@code %XX} escapes read, as an address's path is. */
    private static String percentDecoded(String value) {
        if (value.indexOf('%') < 0) return value;
        try { return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8); } catch (RuntimeException x) { return value; }
    }

    /** {@code line} as the words a shell reads it as, quotes taken away; null where a shell would do more than split it (a pipe, a variable). */
    static List<String> words(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder w = new StringBuilder();
        boolean in = false;
        char q = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q == '\'') { if (c == '\'') q = 0; else w.append(c); continue; }
            if (q == '"') {
                if (c == '"') q = 0;
                else if (c == '$' || c == '`') return null;
                else if (c == '\\' && i + 1 < line.length() && "\"\\$`".indexOf(line.charAt(i + 1)) >= 0) w.append(line.charAt(++i));
                else w.append(c);
                continue;
            }
            if (c == '\'' || c == '"') { q = c; in = true; continue; }
            if (c == '\\' && i + 1 < line.length()) { w.append(line.charAt(++i)); in = true; continue; }
            if (Character.isWhitespace(c)) { if (in) { out.add(w.toString()); w.setLength(0); in = false; } continue; }
            if (c == '~' && !in && (i + 1 == line.length() || line.charAt(i + 1) == '/' || Character.isWhitespace(line.charAt(i + 1)))) {
                w.append(System.getProperty("user.home")); in = true; continue;
            }
            if ("|&;<>()$`*?[]{}!#~".indexOf(c) >= 0) return null;
            if (c == '=' && out.isEmpty()) return null;   // an assignment before the program
            w.append(c);
            in = true;
        }
        if (q != 0) return null;
        if (in) out.add(w.toString());
        return out;
    }

    private static Found find(String name, Collection<Path> writable, String pathValue) {
        Excluded out = excluded(writable);
        if (name.contains("/") || (WINDOWS && name.contains("\\"))) {
            Path p = Path.of(name).toAbsolutePath().normalize();
            if (STAND_INS.contains(p)) return new Found(name, p, null);
            String why = refusedFile(p, out);
            return why == null ? new Found(name, SandboxRules.real(p), null)
                    : new Found(name, null, name + " was not run outside the sandbox: " + why);
        }
        Map<String, String> held = new LinkedHashMap<>();   // a folder of the PATH that holds one, left out: why
        for (String dir : pathValue.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            String dirWhy = null;
            boolean looked = false;
            for (String ext : WINDOWS ? new String[]{".exe", ".cmd", ".bat", ""} : new String[]{""}) {
                Path p;
                try { p = Path.of(dir, name + ext); } catch (RuntimeException e) { continue; }
                if (!Files.isRegularFile(p) || !Files.isExecutable(p)) continue;
                if (!looked) { dirWhy = leftOut(dir, out); looked = true; }
                String why = dirWhy;
                if (why == null) why = refusedFile(p, out);
                if (why == null) return new Found(name, SandboxRules.real(p), null);
                held.putIfAbsent(dir, why);
            }
        }
        if (held.isEmpty()) return new Found(name, null, name + " is not on your PATH");
        List<String> each = new ArrayList<>();
        for (Map.Entry<String, String> e : held.entrySet()) each.add(e.getKey() + " (" + e.getValue() + ")");
        return new Found(name, null, name + " was not run outside the sandbox: the " + name + " on your PATH lies in " + String.join(", and in ", each)
                + ", where a job's commands could put a program of their own. Put " + name + " in a folder of your own on your PATH that no job writes");
    }

    private static String pathKey(Map<String, String> env) {
        if (env.containsKey("PATH")) return "PATH";
        return env.keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst().orElse("PATH");
    }

    /** Why the PATH folder {@code dir} is left out; null when it is not. */
    static String leftOut(String dir, Excluded excluded) {
        if (dir == null || dir.isBlank()) return "an empty entry";
        Path d;
        try { d = Path.of(dir); } catch (RuntimeException e) { return "not a path"; }
        if (!d.isAbsolute()) return "not an absolute path: it names a folder of whatever folder a program starts in";
        String why = excluded.why(SandboxRules.real(d));
        if (why != null) return why;
        RulePaths.Walked w = RulePaths.walk(d, excluded::inside);
        if (w.refused()) return "the way to it passes a link inside a folder a job's commands can write, " + w.link();
        return null;
    }

    /** Why the program {@code p} may not be run: its real path, or its folder's, lies in a folder a job's commands can write; null when it may. */
    static String refusedFile(Path p, Excluded excluded) {
        Path real;
        try { real = p.toRealPath(); } catch (IOException e) { return "it is not there"; }
        if (!Files.isRegularFile(real) || !Files.isExecutable(real)) return "it is not a program";
        String why = excluded.why(real);
        return why == null ? null : "it leads to " + real + ", in " + why;
    }

    private static final String JOBS_TEMP = "a job's temporary folder in the system's temporary folder (cz-...)";

    /** Whether {@code real} lies in a job's own temporary folder, {@code <tmpdir>/cz-<hash>}, of this program or another. */
    static boolean jobsTemp(Path real) {
        Path t = SandboxRules.real(Path.of(System.getProperty("java.io.tmpdir", "/tmp")));
        return real.startsWith(t) && real.getNameCount() > t.getNameCount() && real.getName(t.getNameCount()).toString().startsWith("cz-");
    }

    /** As above, each folder of {@code excluded} said as a folder a job's commands can write (for tests). */
    static String refusedFile(Path p, List<Path> excluded) {
        Map<Path, String> m = new LinkedHashMap<>();
        for (Path e : excluded) m.put(e, "a folder a job's commands can write, " + e);
        return refusedFile(p, new Excluded(m));
    }

    /**
     * The folders a job's commands can write, or may have written: real paths, each with why; and, asked of a path, the projects jobs
     * have run in, as the record has them ({@link #ranIn}).
     */
    static final class Excluded {
        final Map<Path, String> folders;

        Excluded(Map<Path, String> folders) { this.folders = folders; }

        /** Why {@code real} lies where a job's commands can write or could have written; null when it does not. */
        String why(Path real) {
            String where = where(real);
            Path p = where == null ? null : recorded(real);
            return p == null ? where : ranInWhy(p);
        }

        /** Where {@code real} lies that a job's commands can write or could have written, in words (no command); null when it does not. */
        String where(Path real) {
            for (Map.Entry<Path, String> e : folders.entrySet()) if (real.startsWith(e.getKey())) return e.getValue();
            if (jobsTemp(real)) return JOBS_TEMP;
            Path p = ranIn(real);
            return p == null ? null : ranInPlace(p);
        }

        /** The project of the record {@code real} lies in, when the record alone is why it is left out; null otherwise. */
        Path recorded(Path real) {
            for (Path f : folders.keySet()) if (real.startsWith(f)) return null;
            return jobsTemp(real) ? null : ranIn(real);
        }

        /** Whether the folder {@code real} lies there (for {@link RulePaths#walk}). */
        boolean inside(Path real) { return why(real) != null; }
    }

    /**
     * The folders a job's commands can write, or may have written, real paths: {@code writable} (a job being settled), CodeZaiku's own
     * home, the jobs' temporary folders (cz-...), the shared memory folder, the person's {@code sandbox.write} folders and cache, every folder
     * settled for a job in this process; and every project a job of CodeZaiku's has run in, by the record ({@link Excluded#why}).
     */
    static Excluded excluded(Collection<Path> writable) {
        Map<Path, String> out = new LinkedHashMap<>();
        List<Path> homes = homes();
        // a home folder, or one that holds it, is not left out on its own account (homeProject): its job has the whole account open
        for (Path w : writable) if (!holdsAHome(w, homes)) add(out, w, "a folder this job's commands can write, " + w);
        add(out, Config.home(), "CodeZaiku's own folder, where the jobs' environments are");
        // the jobs' own temporary folders (<tmpdir>/cz-<hash>) are left out by their name's form (jobsTemp), the rest of the system's
        // temporary folder is no job's
        if (!Sandbox.isMac() && !WINDOWS) add(out, Path.of("/dev/shm"), "the shared memory folder, which every job's commands may write");
        for (Path w : Sandbox.listedWrite()) add(out, w, "a folder your sandbox.write setting opens to jobs, " + w);
        String cache = Config.get(Sandbox.CACHE);
        if (cache != null && !cache.isBlank()) add(out, Path.of(Sandbox.expand(cache.strip())), "the cache your sandbox.cache setting names for jobs");
        for (Path w : RulePaths.settledFolders()) if (!holdsAHome(w, homes)) add(out, w, "a folder of a job in this program, " + w);
        return new Excluded(out);
    }

    /**
     * Whether {@code project} is a home folder or holds one: the person's ({@code user.home}, {@code HOME}) or CodeZaiku's own. A job
     * there has the whole account open, the shell's start files and {@code ~/.gitconfig} among it, and the sandbox's line says so.
     * Leaving such a folder out of what a program started outside the sandbox finds on the PATH or may be told by its environment
     * protects nothing that job could not already change, and takes HOME and the person's own programs away from git, gh, uv and the
     * model server, during the job and after it. So it is never written to the record of projects jobs ran in, an entry for it there
     * decides nothing, and it is not among the folders left out on its own account; the other folders stay as they are.
     */
    public static boolean homeProject(Path project) {
        return project != null && holdsAHome(project, homes());
    }

    private static boolean holdsAHome(Path folder, List<Path> homes) {
        Path real = SandboxRules.real(folder.toAbsolutePath().normalize());
        for (Path h : homes) if (h.startsWith(real)) return true;
        return false;
    }

    /** The homes {@link #homeProject} looks at: user.home, the person's HOME, CodeZaiku's own; real paths. */
    private static List<Path> homes() {
        List<Path> out = new ArrayList<>();
        out.add(SandboxRules.real(Path.of(System.getProperty("user.home", "/")).toAbsolutePath().normalize()));
        String h = person().get("HOME");
        try {
            if (h != null && !h.isBlank() && Path.of(h).isAbsolute()) out.add(SandboxRules.real(Path.of(h).normalize()));
        } catch (RuntimeException e) {
            // not a path
        }
        out.add(SandboxRules.real(Config.home().toAbsolutePath().normalize()));
        return out;
    }

    private static void add(Map<Path, String> out, Path p, String why) {
        out.putIfAbsent(SandboxRules.real(p.toAbsolutePath().normalize()), why);
    }

    // ── the record of the projects jobs have run in ─────────────────────────────────────────────────────────────────

    /**
     * Where CodeZaiku writes down the projects its jobs have run in: a folder of its own home that no job's commands can write (a job
     * writes its project's environment folder alone, never the folder above it). One file per project, named as the project's
     * environment folder is ({@link ProjectEnv#nameFor}, its name and a hash of its real path), holding the path.
     */
    public static Path recordFolder() { return Config.home().resolve("jobs-ran-in"); }

    /** The record's file for the project whose real path is {@code real}. */
    public static Path recordOf(Path real) { return recordFolder().resolve(ProjectEnv.nameFor(real)); }

    private static final Set<String> RECORDED = ConcurrentHashMap.newKeySet();

    /**
     * {@code project} written down as a project a job has run in, when the folders are settled for a job that may write there
     * ({@link RulePaths#of}, {@link Sandbox#folders}): before the job's first command, by CodeZaiku, where no job writes. The first time
     * the record is made, the projects of the environments already there are written down too, each by its environment folder's name
     * alone (which CodeZaiku made and no job can change), so a project run in before this record existed is in it.
     */
    static void record(Path project) {
        Path real = SandboxRules.real(project);
        if (homeProject(real)) return;   // a home folder decides nothing (homeProject)
        Path home = Config.home();
        if (!RECORDED.add(home + "\n" + real)) return;
        try {
            Path dir = recordFolder();
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(dir);
                fromEnvironments(home, dir);
            }
            Path f = recordOf(real);
            if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) RulePaths.writeOwnFile(f, real + "\n", false);
            recordChanged();
        } catch (IOException | RuntimeException e) {
            RECORDED.remove(home + "\n" + real);
            log.warn("the project {} could not be written down as one a job has run in ({}): a later program finds programs on the PATH with it "
                    + "left out only while a job of its own runs there", real, e.toString());
        }
    }

    /** The record's first making: every environment folder's name, with the project its file names where that file's path gives that name. */
    private static void fromEnvironments(Path home, Path dir) throws IOException {
        Path envs = home.resolve("envs");
        if (!Files.isDirectory(envs, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(envs)) {
            for (Path env : s) {
                if (!Files.isDirectory(env, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = env.getFileName().toString();
                Path f = dir.resolve(name);
                if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) continue;
                // the path, for the person to read: taken only where it gives the folder's own name (a job may have rewritten the file)
                String said = Descent.textIn(envs, env.resolve(ProjectEnv.PROJECT_FILE), 4096);
                String path = "";
                try { if (said != null && ProjectEnv.nameFor(Path.of(said.strip())).equals(name)) path = said.strip(); } catch (RuntimeException e) { /* none */ }
                RulePaths.writeOwnFile(f, path.isEmpty() ? "(a project run in before this record was kept; its environment is " + env + ")\n" : path + "\n", false);
            }
        }
    }

    private static final Map<Path, Optional<Path>> RAN_IN = new ConcurrentHashMap<>();
    private static volatile long ranInAt;
    private static volatile Path ranInHome;

    /** The record changed in this program: what was looked up is looked up again. */
    private static void recordChanged() { RAN_IN.clear(); }

    /**
     * The project jobs have run in that holds {@code real} (itself, or a folder above it), by the record alone: a file of the record
     * named for that folder. Null when none. What was looked up is kept for 10 seconds (a find runs at every use outside a job: git
     * after each command); the record is written in this program before a job's first command, and that clears it.
     */
    static Path ranIn(Path real) {
        Path home = Config.home();
        if (!home.equals(ranInHome) || System.currentTimeMillis() - ranInAt > 10_000) {
            RAN_IN.clear();
            ranInHome = home;
            ranInAt = System.currentTimeMillis();
        }
        List<Path> homes = null;
        for (Path a = real; a != null; a = a.getParent()) {
            Path at = a;
            Optional<Path> r = RAN_IN.computeIfAbsent(at, k -> Files.isRegularFile(recordOf(k), LinkOption.NOFOLLOW_LINKS) ? Optional.of(k) : Optional.empty());
            if (r.isEmpty()) continue;
            if (homes == null) homes = homes();
            // an entry a build since 6c wrote for a home folder, or one above it, stays in the file and decides nothing (homeProject)
            if (holdsAHome(r.get(), homes)) continue;
            return r.get();
        }
        return null;
    }

    /** Why a folder in {@code project}, a project jobs have run in, is left out: with the command that takes it off the record. */
    static String ranInWhy(Path project) {
        return ranInPlace(project) + "; if no job of CodeZaiku's will run there again, this takes it off "
                + "that record: rm " + RulePaths.shellWord(recordOf(project).toString());
    }

    /** Where a folder in {@code project}, a project jobs have run in, lies, in words. */
    static String ranInPlace(Path project) {
        return "the project " + project + ", where CodeZaiku's jobs have run";
    }

    // ── what a found program finds by name ─────────────────────────────────────────────────────────────────────────

    private static final Map<String, Map<String, String>> LINK_SCANS = new ConcurrentHashMap<>();

    /**
     * Why the PATH folder {@code dir} is left out of a cleaned PATH though it lies outside every folder a job writes: an entry of it is
     * a link whose way leads into such a folder (or passes a link inside one), so a program started by name could be one a job wrote.
     * Null when none is. Each folder is looked at once while the folders left out and the record stay the same, which is once a job.
     */
    static String linkInto(String dir, Excluded excluded) {
        if (dir == null || dir.isBlank()) return null;
        String key = String.join("\n", excluded.folders.keySet().stream().map(Path::toString).toList()) + "\n" + recordStamp();
        // kept to 64 sets of folders by clearing them all, outside the map's own update: a clear() inside computeIfAbsent's function
        // waits on the entry that very call holds, and the 65th set hung the program for good (round 8b, a test JVM on a Mac)
        Map<String, String> scans = LINK_SCANS.get(key);
        if (scans == null) {
            if (LINK_SCANS.size() >= 64) LINK_SCANS.clear();
            scans = LINK_SCANS.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
        }
        String why = scans.computeIfAbsent(dir, d -> {
            String w = scanLinks(d, excluded);
            return w == null ? "" : w;
        });
        return why.isEmpty() ? null : why;
    }

    private static String scanLinks(String dir, Excluded excluded) {
        Path d;
        try { d = Path.of(dir); } catch (RuntimeException e) { return null; }
        if (!d.isAbsolute() || !Files.isDirectory(d)) return null;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(d)) {
            for (Path e : s) {
                if (!Files.isSymbolicLink(e)) continue;
                RulePaths.Walked w = RulePaths.walk(e, excluded::inside);
                if (w.refused()) return e + " is a link whose way passes " + w.link() + ", inside a folder a job's commands can write";
                String why = excluded.why(w.real());
                if (why != null) return e + " is a link to " + w.real() + ", in " + why;
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    private static String recordStamp() {
        try { return Files.getLastModifiedTime(recordFolder()).toString(); } catch (IOException e) { return "-"; }
    }

    // ── the login shell's PATH ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * The person's PATH as the login shell that reads the login environment is given it ({@link Sandbox}): every folder {@link #cleanPath}
     * leaves out has in its place the name of a folder that is not there, in CodeZaiku's own empty folder, so that what the profile
     * runs by name is not found in a folder a job writes, and the place of each is kept. {@link #restored} puts each back where the
     * profile left its stand-in: the job's commands get the PATH the person had, in the person's order, with what the profile adds.
     */
    public record Slotted(String path, Map<String, Integer> slots, List<String> entries) {
        /** {@code read}, the PATH the profile made, with each stand-in name the person's own folder again (its place in {@code entries}). */
        public String restored(String read) {
            if (slots.isEmpty() || read == null) return read;
            List<String> given = List.of(read.split(File.pathSeparator, -1));
            List<String> out = new ArrayList<>();
            for (String e : given) out.add(slots.containsKey(e) ? entries.get(slots.get(e)) : e);
            // a profile that dropped a stand-in (one that keeps only folders that are there): the person's folder after the one before it
            for (Map.Entry<String, Integer> slot : slots.entrySet()) {
                if (given.contains(slot.getKey())) continue;
                int i = slot.getValue(), at = -1;
                for (int j = i - 1; j >= 0 && at < 0; j--) { int k = out.indexOf(entries.get(j)); if (k >= 0) at = k + 1; }
                for (int j = i + 1; j < entries.size() && at < 0; j++) { int k = out.indexOf(entries.get(j)); if (k >= 0) at = k; }
                if (at < 0) at = out.size();
                out.add(at, entries.get(i));
            }
            return String.join(File.pathSeparator, out);
        }
    }

    /** The person's {@code path} with a stand-in name for every folder {@link #cleanPath} leaves out ({@link Slotted}); none on Windows. */
    public static Slotted slotted(String path) {
        List<String> entries = List.of(path.split(File.pathSeparator, -1));
        Map<String, Integer> slots = new LinkedHashMap<>();
        if (WINDOWS) return new Slotted(cleanPath(null, path), slots, entries);
        Excluded out = excluded(List.of());
        Path empty = Config.home().resolve("git").resolve("empty");
        List<String> given = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            String dir = entries.get(i);
            if (leftOut(dir, out) == null && linkInto(dir, out) == null) { given.add(dir); continue; }
            String slot = empty.resolve("not-a-folder-" + i).toString();
            slots.put(slot, i);
            given.add(slot);
        }
        return new Slotted(String.join(File.pathSeparator, given), slots, entries);
    }

    /** For tests: what was written down and looked up in this program forgotten. */
    static void forgetRecordForTests() { RECORDED.clear(); RAN_IN.clear(); LINK_SCANS.clear(); }

    /** The text a record's file holds (for tests and the scene): the project's path. */
    static String recordText(Path real) throws IOException { return Files.readString(recordOf(real), StandardCharsets.UTF_8); }
}
