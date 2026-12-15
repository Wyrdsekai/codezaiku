package org.codezaiku.exec;

import org.codezaiku.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A project's git folders, as the sandbox's rules and this program's own git use them: read once, before the job's first command, and
 * kept for the job ({@link RulePaths#of}). No command's launch reads the project's {@code .git} or a worktree's {@code commondir} again:
 * both are files a job's commands can write, and the rules were made from them at every launch, so one command could write
 * {@code gitdir: <any folder>} and the next command was given that folder to write (0.3.20 and 0.3.21).
 *
 * <p>And what is read is believed only as far as git's own structure shows the folder is this project's (a project can arrive with a
 * {@code .git} file already in it: an unpacked archive). A folder outside the project is the project's git folder when:
 * <ul>
 *   <li>a linked worktree: the folder the {@code .git} file names holds a {@code gitdir} file that names this project's {@code .git}
 *       back, it lies at {@code <shared>/worktrees/<name>}, the shared folder holds {@code objects} and {@code refs}, and its
 *       {@code commondir} file says that same shared folder (its text is followed nowhere else);</li>
 *   <li>a submodule or a separate git folder: the folder holds {@code HEAD}, {@code objects} and {@code refs}, and its {@code config}
 *       names this project as its {@code core.worktree}. (git's {@code init --separate-git-dir} writes no {@code core.worktree}: such a
 *       repository passes once it has one, {@code git config core.worktree <the project>}.)</li>
 * </ul>
 * Every path those files name is followed by {@link RulePaths#walk}: a link on the way that lies inside a folder a job's commands can
 * write refuses the reading (a command could have put another repository's worktree path, or the project's {@code .git} itself, there).
 * Anything else a {@code .git} file names (a home, another repository's {@code .git}, a plain folder) is refused: nothing outside the
 * project is made writable or readable by it, and the job is told so once. A {@code .git} folder inside the project needs no rule.
 */
public final class GitFolders {
    private GitFolders() { }

    /** What a project's {@code .git} gives. */
    public enum Kind { NONE, INSIDE, WORKTREE, SEPARATE, REFUSED }

    /**
     * The reading: its kind; the git folder ({@code own}: the project's {@code .git} folder, a worktree's own folder, a separate git
     * folder; null for none); the shared folder of a linked worktree (null otherwise); the sentence of a refusal (null otherwise); Git
     * LFS's store in a linked worktree's shared folder ({@code <shared>/lfs}) when it was there at the reading, a folder and no link (null
     * otherwise): a store by content, which a job whose refs are closed may write as it writes the objects.
     */
    public record Reading(Kind kind, Path own, Path shared, String refused, Path lfs) {
        /** The git folders outside the project the sandbox opens: a worktree's own and shared folders, a separate git folder. */
        public List<Path> outside() {
            return switch (kind) {
                case WORKTREE -> List.of(own, shared);
                case SEPARATE -> List.of(own);
                default -> List.of();
            };
        }

        /** The folder git keeps the shared part in: a worktree's shared folder, else the git folder itself. */
        public Path common() { return shared != null ? shared : own; }
    }

    static final Reading NONE = new Reading(Kind.NONE, null, null, null, null);

    /** The kept reading of {@code project}: read at the first ask of a job, which comes before any command of the job is launched. */
    public static Reading of(Path project) {
        if (project == null) return NONE;
        return RulePaths.of(project).git();
    }

    /**
     * The variables that name the kept git folders to git, for this program's own git in {@code project} (its readings, its put-back,
     * the end of a job in a worktree): never found again through the tree, whatever a job's command wrote into {@code .git} or
     * {@code commondir}. A refused {@code .git} names nothing: git then says the project is no repository. Nothing for a project with
     * no {@code .git} of its own (a folder inside a repository, or in none): git finds it as before, inside the sandbox.
     */
    public static Map<String, String> env(Path project) {
        Reading r = of(project);
        Map<String, String> e = new LinkedHashMap<>();
        String top = SandboxRules.real(project).toString();
        switch (r.kind()) {
            case INSIDE, SEPARATE -> { e.put("GIT_DIR", r.own().toString()); e.put("GIT_WORK_TREE", top); }
            case WORKTREE -> { e.put("GIT_DIR", r.own().toString()); e.put("GIT_COMMON_DIR", r.shared().toString()); e.put("GIT_WORK_TREE", top); }
            case REFUSED -> e.put("GIT_DIR", notAGitFolder().toString());   // a path no command of a job can make
            default -> { }
        }
        return e;
    }

    /**
     * The settings this program's own git runs with in a project, ahead of the command: no hook of the project's (the
     * {@code reference-transaction} hook included) and no file monitor. An alias does not apply to the commands this program runs.
     */
    public static final List<String> SAFE = List.of("-c", "core.hooksPath=" + (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "NUL" : "/dev/null"),
            "-c", "core.fsmonitor=false");

    /**
     * A git command of this program's own in {@code project}, launched by {@code launch} (in the sandbox where there is one), made safe:
     * {@link #SAFE} ahead of its arguments, the git variables of the environment taken away and the kept folders named ({@link #env}).
     * {@code cmd} starts with "git".
     */
    public static ProcessBuilder pinned(Sandbox.Launch launch, Path project, List<String> cmd) throws IOException {
        List<String> c = new ArrayList<>(cmd);
        if (!c.isEmpty() && c.get(0).equals("git")) c.addAll(1, SAFE);
        Map<String, String> named = env(project);
        return launch.env(e -> {
            for (String k : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_PREFIX")) e.remove(k);
            e.putAll(named);
        }).command(c);
    }

    /**
     * The sentence the job is told when its project's {@code .git} names a folder that is not the project's own, and commands run in a
     * sandbox (which then leaves that folder closed); null otherwise. Printed once by code, loop and a chat at the start, and the run
     * document's {@code gitFolder}.
     */
    public static String said(Path project) {
        if (project == null || !Sandbox.found().on()) return null;
        return of(project).refused();
    }

    /**
     * As {@link #said}, from what is already settled for the job and never settling it (which may make the job's folders, or take away what
     * stands where one belongs): for the job's document while it runs, its status file, which does nothing of the job's. Null before the
     * job's first command settled it.
     */
    public static String saidSoFar(Path project) {
        if (project == null || !Sandbox.found().on()) return null;
        RulePaths.Settled s = RulePaths.kept(project);
        return s == null ? null : s.git().refused();
    }

    /** Where this program's own git is pointed for a refused {@code .git}: inside CodeZaiku's home, which no command of a job can write. */
    static Path notAGitFolder() { return Config.home().resolve("sandbox").resolve("not-a-git-folder"); }

    /** For tests: every kept reading forgotten. */
    public static void forgetForTests() { RulePaths.forgetForTests(); }

    /** The sentence a refused {@code .git} is told with. */
    static String refusedSentence(Path named) {
        return "the project's .git names a folder that is not its own (" + named + "), so that folder was left closed to the job's commands";
    }

    /** The reading, checked, with only the project as a folder a job can write; nothing is kept here. For tests. */
    static Reading read(Path project) { return read(project, List.of(SandboxRules.real(project))); }

    /**
     * The reading, checked; nothing is kept here. Every path the files name is followed by {@link RulePaths#walk} against
     * {@code writable} (the folders a job's commands can write, but the git folders): a link a command could have put on the way refuses
     * the reading, as anything the structure does not show to be this project's does.
     */
    static Reading read(Path project, Collection<Path> writable) {
        Path proj = SandboxRules.real(project);
        Path dotGit = proj.resolve(".git");
        try {
            if (!Files.exists(dotGit, LinkOption.NOFOLLOW_LINKS)) return NONE;
            if (Files.isSymbolicLink(dotGit)) return refused(dotGit);   // a link in the project: a command can make one
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) return new Reading(Kind.INSIDE, dotGit, null, null, null);
            if (!Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) return refused(dotGit);
            String text = small(dotGit, 4096);
            if (text == null) return refused(dotGit);
            text = text.strip();
            if (!text.startsWith("gitdir:")) return refused(dotGit);
            Path written = proj.resolve(text.substring("gitdir:".length()).strip());
            RulePaths.Walked w = RulePaths.walk(written, writable);
            if (w.refused()) return refused(written);
            Path named = w.real();
            if (named.startsWith(proj)) return Files.isDirectory(named, LinkOption.NOFOLLOW_LINKS) ? new Reading(Kind.INSIDE, named, null, null, null) : NONE;   // inside: no rule
            if (!Files.isDirectory(named, LinkOption.NOFOLLOW_LINKS)) return refused(named);
            Reading r = worktree(dotGit, named, writable);
            if (r != null) return r;
            if (separate(proj, named, writable)) return new Reading(Kind.SEPARATE, named, null, null, null);
            return refused(named);
        } catch (IOException | RuntimeException e) {
            return refused(dotGit);
        }
    }

    private static Reading refused(Path named) { return new Reading(Kind.REFUSED, null, null, refusedSentence(named), null); }

    /**
     * A small git file's text: opened by its name in its folder held open, no link at its name followed out of that folder, never past
     * {@code max} bytes nor its size when looked at, within the bounds in time of {@link Descent}; null otherwise (a named pipe or a
     * link put there since the look, a file that grew).
     */
    private static String small(Path file, int max) {
        byte[] b = Descent.readIn(file.getParent(), file, max + 1L);
        return b == null || b.length > max ? null : new String(b, StandardCharsets.UTF_8);
    }

    /** A path a git file names, followed by {@link RulePaths#walk}: its real form, or null when a link on the way refuses it. */
    private static Path named(Path from, String text, Collection<Path> writable) {
        RulePaths.Walked w = RulePaths.walk(from.resolve(text.strip()), writable);
        return w.refused() ? null : w.real();
    }

    /** A linked worktree's own folder, shown so by git's structure; null when it is not one. */
    private static Reading worktree(Path dotGit, Path own, Collection<Path> writable) throws IOException {
        Path back = own.resolve("gitdir");
        String backText = Files.isRegularFile(back, LinkOption.NOFOLLOW_LINKS) ? small(back, 4096) : null;
        if (backText == null) return null;
        Path named = named(own, backText, writable);
        if (named == null || !named.equals(dotGit)) return null;   // it names this project's .git, by no link a command could have made
        Path parent = own.getParent();
        if (parent == null || parent.getFileName() == null || !parent.getFileName().toString().equals("worktrees") || parent.getParent() == null) return null;
        Path shared = parent.getParent();
        if (!Files.isDirectory(shared.resolve("objects"), LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(shared.resolve("refs"), LinkOption.NOFOLLOW_LINKS)) return null;
        Path common = own.resolve("commondir");
        String commonText = Files.isRegularFile(common, LinkOption.NOFOLLOW_LINKS) ? small(common, 4096) : null;
        if (commonText == null) return null;
        Path says = named(own, commonText, writable);
        if (says == null || !says.equals(shared)) return null;
        Path lfs = shared.resolve("lfs");
        return new Reading(Kind.WORKTREE, own, shared, null, Files.isDirectory(lfs, LinkOption.NOFOLLOW_LINKS) ? lfs : null);
    }

    /** A submodule's or a separate git folder: a repository whose settings name this project as its work tree. */
    private static boolean separate(Path proj, Path g, Collection<Path> writable) throws IOException {
        if (!Files.isRegularFile(g.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(g.resolve("objects"), LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(g.resolve("refs"), LinkOption.NOFOLLOW_LINKS)) return false;
        Path config = g.resolve("config");
        String configText = Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS) ? small(config, 1_000_000) : null;
        if (configText == null) return false;
        String worktree = coreWorktree(configText);
        if (worktree == null || worktree.isBlank()) return false;
        Path named = named(g, worktree, writable);
        return named != null && named.equals(proj);
    }

    /** {@code core.worktree} in a git config file's text, as git reads the plain form; null when it is not set. */
    static String coreWorktree(String config) {
        String section = "", found = null;
        for (String raw : config.split("\n")) {
            String l = raw.strip();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue;
            if (l.startsWith("[")) {
                int end = l.indexOf(']');
                section = (end > 0 ? l.substring(1, end) : l.substring(1)).strip().toLowerCase(Locale.ROOT);
                continue;
            }
            if (!section.equals("core")) continue;
            int eq = l.indexOf('=');
            String k = (eq < 0 ? l : l.substring(0, eq)).strip().toLowerCase(Locale.ROOT);
            if (!k.equals("worktree") || eq < 0) continue;
            String v = l.substring(eq + 1).strip();
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            found = v;   // the last one wins, as git takes it
        }
        return found;
    }
}
