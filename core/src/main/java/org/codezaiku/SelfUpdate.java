package org.codezaiku;

import org.codezaiku.exec.Programs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updating the installed program to the latest release: the same download the installers make, checked against the
 * release's own SHA256SUMS. A release installs into {@code <root>/versions/<version>/} beside the one that runs, and a
 * pointer says which one the next start runs: {@code current}, a link to {@code versions/<version>}, on Linux and macOS;
 * {@code current.txt}, the version's name in a file, on Windows, where a folder a running program uses cannot be renamed.
 * The launcher in {@code <root>/bin} runs the version the pointer names, so a running program keeps its own files to its
 * end. Before the pointer moves, the new version is started once ({@code --version}, then one MCP greeting); one that does
 * not start or does not answer is removed, the version before runs on, and that version is not taken again by itself. The
 * version before stays beside the new one; older ones go once nothing runs from them. An install of the first layout (bin/
 * and lib/ at the root, as 0.3.25 and earlier install) takes the new layout at its first update: on Linux and macOS its
 * files go into {@code versions/<its version>/} as hard links, so a program running from the old names keeps them.
 * Settings and sessions live under ~/.codezaiku and are not touched.
 *
 * <p>{@code CODEZAIKU_UPDATE}: {@code auto} (the default) installs a newer release by itself, in a process of its own that
 * any use of the program starts ({@link AutoUpdate}); {@code check} says when a newer release exists (the same process makes the
 * day's check, and installs nothing); {@code off} does
 * neither, and asks GitHub nothing by itself. A setting the person made is kept: only it turns automatic updates off. On a
 * machine whose web app has people of its own the default is {@code check}: its operator decides when it is updated.
 * {@code codezaiku update} and {@code update now} ask in every mode, because a person asked by name. A run from the source
 * tree, a Debian package, a container image and the npm launcher's own copy never update themselves; each says how it is
 * updated. Only CodeZaiku's files are replaced here: ResearchZosho is updated by its own updater ({@link ResearchZoshoUpdate}).
 *
 * <p>Other programs update CodeZaiku too (Wyrdsekai does), so an update holds a lock file in the state folder from its
 * start to its end, and checks the version again under it against the files, which another update may have replaced.
 * The exit codes and the JSON are the same as ResearchZosho's updater gives, so a program that updates both reads one
 * contract.
 */
public final class SelfUpdate {

    private SelfUpdate() { }

    public static final String REPO = "Wyrdsekai/codezaiku";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL).build();   // a GitHub release asset is a 302 to its store; the updater must follow it

    // ── the setting ───────────────────────────────────────────────────────────────────────────────────────────────

    static final String KEY = "CODEZAIKU_UPDATE";

    /** check | auto | off: the setting when the person made one, else the default ({@link #defaultMode}). */
    public static String mode() {
        String set = setting();
        return set != null ? set : defaultMode();
    }

    /**
     * The setting as the person made it, or null when it was never made. A word this program does not know is taken for check, as
     * it always was: someone who wrote something there did not ask for automatic updates.
     */
    static String setting() {
        String m = Config.get(KEY);
        if (m == null || m.isBlank()) return null;
        m = m.strip().toLowerCase(Locale.ROOT);
        return m.equals("auto") || m.equals("off") ? m : "check";
    }

    /**
     * auto, except on a machine whose web app has people of its own (an accounts file with anyone in it): a program several people
     * use is updated when its operator decides, so there the default is check. Nothing else changes the default.
     */
    static String defaultMode() { return servesSeveral() ? "check" : "auto"; }

    static boolean servesSeveral() {
        try {
            Path accounts = Path.of(Config.get("CODEZAIKU_WEB_DIR", System.getProperty("user.home") + "/.codezaiku/web")).resolve("accounts");
            return Files.isRegularFile(accounts) && Files.size(accounts) > 0;
        } catch (IOException | RuntimeException unreadable) { return false; }
    }

    /**
     * Whether CodeZaiku asks GitHub by itself for the latest releases (from doctor, a chat's banner, and the automatic update): in check
     * and auto, never in off. Until 0.3.20 off stopped only the automatic update, and both checks were still sent.
     */
    public static boolean checks() { return !mode().equals("off"); }

    // ── the layout: versions side by side, and the pointer ──────────────────────────────────────────────────────────

    static final String VERSIONS = "versions", CURRENT = "current", POINTER = "current.txt";
    /** The file each running program holds a shared lock on, in the folder of the version it runs: how a version in use is known. */
    static final String IN_USE = ".in-use";
    /** A file an install made by a package, an image or scripts/install.sh carries at its root, saying which ("deb", "image", "source"): such an install is not ours to replace. */
    static final String INSTALLED_BY = ".installed-by";
    /** Words in every launcher this program writes into {@code <root>/bin}: how an install of the layout with versions is known. */
    static final String LAUNCHER_MARK = "CodeZaiku: runs the version";

    /** An install's folders: {@code versions/}, the pointer, the launcher. */
    record Layout(Path root, boolean windows) {
        Path versions() { return root.resolve(VERSIONS); }
        Path link() { return root.resolve(CURRENT); }
        Path pointer() { return root.resolve(POINTER); }
        Path launcher() { return root.resolve("bin").resolve(windows ? "codezaiku.bat" : "codezaiku"); }
        Path home(String version) { return versions().resolve(version); }

        /** Whether the install is of the layout with versions: its launcher is this program's own, and the pointer names a version. */
        boolean versioned() {
            try { if (!Files.isRegularFile(launcher()) || !Files.readString(launcher(), StandardCharsets.UTF_8).contains(LAUNCHER_MARK)) return false; }
            catch (IOException | RuntimeException e) { return false; }
            return current() != null;
        }

        /** The version the pointer names; null when there is none. */
        String current() {
            try {
                if (windows) {
                    if (!Files.isRegularFile(pointer())) return null;
                    String v = Files.readString(pointer(), StandardCharsets.UTF_8).strip();
                    return v.isEmpty() ? null : v;
                }
                if (!Files.isSymbolicLink(link())) return null;
                Path t = Files.readSymbolicLink(link());
                return t.getFileName() == null ? null : t.getFileName().toString();
            } catch (IOException | RuntimeException e) { return null; }
        }

        /** The versions kept, oldest first: the folders under versions/ that hold a lib/. */
        List<String> installed() {
            List<String> out = new ArrayList<>();
            if (!Files.isDirectory(versions())) return out;
            try (var s = Files.list(versions())) {
                for (Path p : s.toList()) { String n = p.getFileName().toString(); if (n.matches("\\d+\\.\\d+\\.\\d+.*") && Files.isDirectory(p.resolve("lib"))) out.add(n); }
            } catch (IOException ignored) { }
            out.sort(ResearchZoshoInstall::compareVersions);
            return out;
        }
    }

    /** The install root: the folder above {@code versions/<version>/lib} holding this jar, or above a {@code lib/} at the root; null from the source tree. */
    public static Path root() {
        Path lib = runningLib();
        return lib == null ? null : rootOf(lib);
    }

    /** The lib/ folder this program runs from; null when it runs from the source tree. */
    static Path runningLib() {
        try {
            Path self = Path.of(SelfUpdate.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!self.toString().endsWith(".jar")) return null;
            Path lib = self.getParent();
            return lib == null || lib.getFileName() == null || !lib.getFileName().toString().equals("lib") ? null : lib;
        } catch (Exception e) { return null; }
    }

    /** The folder of the version this program runs from (the one above its lib/); null from the source tree. */
    static Path runningHome() {
        Path lib = runningLib();
        return lib == null ? null : lib.getParent();
    }

    /** The install root of a lib/ folder: two above it under {@code versions/}, else its parent (the first layout). */
    static Path rootOf(Path lib) {
        Path home = lib.getParent();
        Path above = home == null ? null : home.getParent();
        return above != null && above.getFileName() != null && above.getFileName().toString().equals(VERSIONS) ? above.getParent() : home;
    }

    /** Whether this program runs on the Java runtime its own install carries (a jre/ beside its bin/), so the machine may have no other. */
    public static boolean runsOnOwnRuntime() {
        Path h = runningHome();
        String home = System.getProperty("java.home", "");
        try {
            return h != null && !home.isEmpty() && Path.of(home).toAbsolutePath().normalize().startsWith(h.resolve("jre").toAbsolutePath().normalize());
        } catch (RuntimeException e) { return false; }
    }

    private static final Pattern INSTALLED_JAR = Pattern.compile("^core-(\\d+\\.\\d+\\.\\d+)\\.jar$");

    /** The version the next start runs: the one the pointer names, else the jar in lib/ (the first layout); this one's when neither says. */
    static String installedVersion(Path root) { return installedVersion(new Layout(root, ResearchZoshoInstall.windows())); }

    static String installedVersion(Layout l) {
        if (l.versioned()) return l.current();
        String flat = jarVersion(l.root().resolve("lib"));
        return flat != null ? flat : FamiliarMain.VERSION;
    }

    /** The version of the program's jar in {@code lib}; null when there is none. */
    static String jarVersion(Path lib) {
        try (var s = Files.list(lib)) {
            for (Path p : s.toList()) {
                Matcher m = INSTALLED_JAR.matcher(p.getFileName().toString());
                if (m.matches()) return m.group(1);
            }
        } catch (IOException | RuntimeException unreadable) { }
        return null;
    }

    // ── installs that do not replace themselves ───────────────────────────────────────────────────────────────────

    static final String SOURCE_TREE = "This CodeZaiku runs from its source tree, not from an install, so it does not update itself. Update it with git pull and a new build.";
    static final String DEB = "A package manager installed this CodeZaiku, so it updates it too: download the new .deb from https://codezaiku.org/download/ and install it with sudo apt install ./codezaiku_<version>_all.deb.";
    static final String IMAGE = "This CodeZaiku runs in a container image, which does not change itself: build or pull a newer image (docker build -f packaging/docker/Dockerfile -t codezaiku .).";
    static final String BUILT = "This CodeZaiku was built from its source tree and installed with scripts/install.sh, so it does not update itself: git pull and scripts/install.sh update it.";
    static final String NPM = "This CodeZaiku is the npm launcher's own copy, which does not change itself: npx -y @wyrdsekai/codezaiku-mcp fetches the newest launcher at its start, and that launcher brings its own release.";
    static final String WINDOWS_FIRST = "This install keeps one version, and on Windows CodeZaiku cannot replace files it runs from. Close CodeZaiku and run the installer once more in PowerShell: irm https://codezaiku.org/install.ps1 | iex. From then on it updates itself; your settings and sessions stay.";

    /** The test hook for the container probe ("yes" or "no"); unset, the probe looks at the machine. */
    static final String CONTAINER_PROPERTY = "codezaiku.container";

    /** Whether this program runs in a container (Docker's or Podman's mark at the file system's root). */
    static boolean inContainer() {
        String said = System.getProperty(CONTAINER_PROPERTY);
        if (said != null) return said.equals("yes");
        return Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"));
    }

    /** What made the install, from its own mark: "deb", "image", "source", or null. */
    static String installedBy(Path root) {
        try {
            Path f = root.resolve(INSTALLED_BY);
            return Files.isRegularFile(f) ? Files.readString(f, StandardCharsets.UTF_8).strip() : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** Whether dpkg lists the install's root among its files: a .deb made before the mark existed, or by someone else. */
    static boolean dpkgOwns(Path root) {
        try {
            Path list = Path.of("/var/lib/dpkg/info/codezaiku.list");
            if (!Files.isRegularFile(list)) return false;
            String r = root.toAbsolutePath().normalize().toString();
            try (var lines = Files.lines(list, StandardCharsets.UTF_8)) { return lines.anyMatch(l -> l.strip().equals(r)); }
        } catch (IOException | RuntimeException e) { return false; }
    }

    /** Whether the install is the npm launcher's copy: {@code ~/.codezaiku/launcher/codezaiku-<version>/codezaiku}. */
    static boolean npmCopy(Path root) {
        Path release = root.getParent(), launcher = release == null ? null : release.getParent();
        return launcher != null && launcher.getFileName() != null && launcher.getFileName().toString().equals("launcher")
                && release.getFileName().toString().matches("codezaiku-\\d+\\.\\d+\\.\\d+.*");
    }

    /** One line saying how this install is updated when it cannot update itself; null when it can. */
    static String notHere(Path root, boolean windows) {
        if (root == null) return SOURCE_TREE;
        String by = installedBy(root);
        if ("deb".equals(by) || dpkgOwns(root)) return DEB;
        if ("image".equals(by) || inContainer()) return IMAGE;
        if ("source".equals(by)) return BUILT;
        if (npmCopy(root)) return NPM;
        if (!Files.isWritable(root)) return "This CodeZaiku is installed in " + root + ", where this user cannot write, so it does not update itself; whoever installed it updates it, with codezaiku update now or the installer again.";
        if (windows && !new Layout(root, true).versioned()) return WINDOWS_FIRST;
        return null;
    }

    /** As above, for this install. */
    static String notHere() { return notHere(root(), ResearchZoshoInstall.windows()); }

    /** Whether a package manager owns this install. */
    public static boolean packaged() {
        Path r = root();
        return r != null && ("deb".equals(installedBy(r)) || dpkgOwns(r));
    }

    // ── the result ────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * What an update came to, and the exit code `update now` ends with, for a program that runs it: 0 when it updated or
     * was already current, 75 when another update is running (the usual code for "try again later"), 3 when this install
     * cannot update itself (the source tree, a package manager's install, an image, the npm launcher's copy), 1 when it failed.
     * A usage mistake ends with 2, as every command's does. The same codes as ResearchZosho's updater.
     */
    public enum Result {
        UPDATED(0), CURRENT(0), BUSY(75), NOT_HERE(3), FAILED(1);
        public final int code;
        Result(int code) { this.code = code; }
        /** The word the JSON gives: updated, current, busy, not-here, failed. */
        public String word() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }
        /** The result a JSON word names, or null for a word this version does not know. */
        public static Result of(String word) {
            for (Result r : values()) if (r.word().equals(word)) return r;
            return null;
        }
    }

    public record Outcome(Result result, String from, String to, String note) {
        public boolean updated() { return result == Result.UPDATED; }
    }

    // ── one update at a time ──────────────────────────────────────────────────────────────────────────────────────

    /** The file an update holds locked from its start to its end. The system lets go of it when the program ends, however it ends. */
    static Path lockFile() { return Config.home().resolve("update.lock"); }

    /*
     * Within this program the lock is also kept in a flag. On Linux and macOS, closing any channel to the lock file drops
     * every lock this process holds on it, so a check that opened and closed a second channel while an update held the
     * lock would hand the lock to another program in the middle of the swap. With the flag, nothing opens the file while
     * this program holds it.
     */
    private static final Object LOCKING = new Object();
    private static boolean heldHere;

    /** Whether an update of this install is going on now, in this or another program. */
    public static boolean updating() { return updating(lockFile()); }

    static boolean updating(Path lock) {
        synchronized (LOCKING) {
            if (heldHere) return true;
            if (!Files.exists(lock)) return false;   // every update makes the file before it locks it; a check need not make it
            try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE)) {
                FileLock l;
                try { l = ch.tryLock(); } catch (OverlappingFileLockException inThisProgram) { return true; }
                if (l == null) return true;
                l.release();
                return false;
            } catch (IOException unreadable) { return false; }
        }
    }

    /**
     * Runs an update under the lock. Another update holding it makes this one BUSY at once: it does not wait, and the
     * program that asked can ask again later, when a check of the version finds the install current.
     */
    static Outcome guarded(Path lock, Supplier<Outcome> work) {
        String have = FamiliarMain.VERSION;
        Outcome busy = new Outcome(Result.BUSY, have, have, "CodeZaiku is being updated by another program now; nothing to do.");
        synchronized (LOCKING) {
            if (heldHere) return busy;
            heldHere = true;
        }
        try {
            Files.createDirectories(lock.getParent());
            try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock held;
                try { held = ch.tryLock(); } catch (OverlappingFileLockException inThisProgram) { held = null; }
                if (held == null) return busy;
                try {
                    return work.get();
                } finally {
                    if (held.isValid()) held.release();
                }
            }
        } catch (IOException e) {
            return new Outcome(Result.FAILED, have, have, "CodeZaiku was not updated: the update lock " + lock + " could not be taken (" + e.getMessage() + ").");
        } finally {
            synchronized (LOCKING) { heldHere = false; }
        }
    }

    // ── a version that did not start, held back ───────────────────────────────────────────────────────────────────

    /** The version the automatic update does not take again: one that did not start here. A newer one is taken. */
    static Path heldMark() { return Config.home().resolve("update-held"); }

    static String held() {
        try {
            if (!Files.isRegularFile(heldMark())) return null;
            String v = Files.readString(heldMark(), StandardCharsets.UTF_8).strip();
            return v.isEmpty() ? null : v;
        } catch (IOException e) { return null; }
    }

    static void hold(String version) {
        try { Files.createDirectories(heldMark().getParent()); Files.writeString(heldMark(), version + "\n", StandardCharsets.UTF_8); } catch (IOException ignored) { }
    }

    static void unhold() { try { Files.deleteIfExists(heldMark()); } catch (IOException ignored) { } }

    /** Whether {@code latest} is held back: it is the version that did not start, or older. Only that version: a newer release is taken. */
    static boolean heldBack(String latest, String held) {
        return latest != null && held != null && ResearchZoshoInstall.compareVersions(latest, held) <= 0;
    }

    // ── what a program that updates CodeZaiku reads ───────────────────────────────────────────────────────────────

    private static final ObjectMapper JSON = new ObjectMapper();

    /** `update --json`: what a program that updates CodeZaiku reads before it asks for an update. The fields of ResearchZosho's. */
    public static String statusJson() {
        Path root = root();
        return statusJson(root, notHere(root, ResearchZoshoInstall.windows()), latestVersion(), lockFile());
    }

    static String statusJson(Path root, String notHere, String latest, Path lock) {
        String installed = root == null ? FamiliarMain.VERSION : installedVersion(root);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("program", "codezaiku");
        m.put("installed", installed);
        m.put("running", FamiliarMain.VERSION);
        m.put("latest", latest);
        m.put("newer", latest != null && ResearchZoshoInstall.compareVersions(latest, installed) > 0);
        m.put("mode", mode());
        m.put("root", root == null ? null : root.toString());
        m.put("canUpdate", root != null && notHere == null);
        m.put("updating", updating(lock));
        try { return JSON.writeValueAsString(m); } catch (IOException e) { return "{}"; }
    }

    /** `update now --json`: what the update came to. finishesAfterExit is always false: CodeZaiku puts a version in place before it ends, or not at all. */
    public static String outcomeJson(Outcome o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("result", o.result().word());
        m.put("code", o.result().code);
        m.put("from", o.from());
        m.put("to", o.to());
        m.put("finishesAfterExit", false);
        m.put("note", o.note());
        try { return JSON.writeValueAsString(m); } catch (IOException e) { return "{}"; }
    }

    /** What the automatic update does, in a sentence, with the command that turns it off. */
    static final String AUTO_SAID = "CodeZaiku updates itself: once a day it looks for a new release, installs it beside the version that runs, and the next start runs it. To turn this off: codezaiku update auto off";

    /** What `codezaiku update` says about CodeZaiku: the installed version, the versions kept, the latest, the mode, and what would happen. */
    public static String status() { return status(root(), notHere(), latestVersion(), lockFile()); }

    static String status(Path root, String notHere, String latest, Path lock) {
        String installed = root == null ? FamiliarMain.VERSION : installedVersion(root);
        StringBuilder b = new StringBuilder("CodeZaiku\n");
        b.append("  installed: ").append(installed).append(root == null ? " (from the source tree; updates are git pull)" : " at " + root).append('\n');
        if (!installed.equals(FamiliarMain.VERSION)) b.append("  running:   ").append(FamiliarMain.VERSION).append(" (the next codezaiku start runs ").append(installed).append(")\n");
        if (root != null) {
            List<String> kept = new Layout(root, ResearchZoshoInstall.windows()).installed();
            if (kept.size() > 1) b.append("  kept:      ").append(String.join(", ", kept)).append('\n');
        }
        b.append("  latest:    ").append(latest == null ? "unknown (could not reach GitHub)" : latest).append('\n');
        String mode = mode();
        String why = setting() != null ? "your setting" : mode.equals("check") ? "the default here: this machine's web app has people of its own, so its operator decides when it is updated" : "the default";
        b.append("  mode:      ").append(mode).append(" (").append(why).append("; CODEZAIKU_UPDATE = auto | check | off; codezaiku update auto on|off)").append('\n');
        if (mode.equals("auto") && notHere == null) b.append("  ").append(AUTO_SAID).append('\n');
        String held = held();
        if (held != null) b.append("  held back: ").append(held).append(" did not start here, so it is not taken again by itself; a newer release is. codezaiku update now ").append(held).append(" tries it again.\n");
        if (updating(lock)) b.append("  An update of CodeZaiku is running now.\n");
        boolean newer = latest != null && ResearchZoshoInstall.compareVersions(latest, installed) > 0;
        if (newer && !(mode.equals("auto") && notHere == null && heldBack(latest, held))) b.append("  A newer release is out. ").append(howToUpdate(notHere, mode)).append('\n');
        else if (!newer && notHere != null && root != null) b.append("  ").append(notHere).append('\n');
        return b.toString();
    }

    /** How this install updates, in a line: by itself in auto, `update now` otherwise, or how an install that cannot replace itself is updated. */
    public static String howToUpdate() { return howToUpdate(notHere(), mode()); }

    static String howToUpdate(String notHere, String mode) {
        if (notHere != null) return notHere;
        if (mode.equals("auto")) return "CodeZaiku installs it by itself, beside the version that runs; the next start runs it. codezaiku update now installs it at once.";
        return "`codezaiku update now` installs it; your settings and sessions stay.";
    }

    // ── the update ────────────────────────────────────────────────────────────────────────────────────────────────

    /** Update now, to the latest release (or {@code version}), as a person asked: a version held back is tried again. */
    public static Outcome now(String version, PrintStream out) {
        Path root = root();
        boolean windows = ResearchZoshoInstall.windows();
        return now(root, notHere(root, windows), windows, lockFile(), version, SelfUpdate::latestVersion, downloadBase(), true, out);
    }

    /** Where the release's files are when they are not on GitHub (the installers' test hook); null for GitHub. */
    static String downloadBase() {
        String base = System.getenv("CODEZAIKU_DOWNLOAD_BASE");
        return base == null || base.isBlank() ? null : base;
    }

    /** The update for an install at {@code root}; {@code base} is where the release's files are, null for GitHub. */
    static Outcome now(Path root, String notHere, boolean windows, Path lock, String version, Supplier<String> latest, String base, boolean byHand, PrintStream out) {
        String running = FamiliarMain.VERSION;
        if (notHere != null) return new Outcome(Result.NOT_HERE, running, running, notHere);
        return guarded(lock, () -> nowLocked(new Layout(root, windows), version, latest, base, byHand, out, SelfUpdate::trial, runningHome()));
    }

    /** A version that was installed and did not start or did not answer: it is gone, the version before runs on. */
    static final class DidNotStart extends Exception {
        DidNotStart(String why) { super(why); }
    }

    /**
     * The update itself, under the lock: the version is checked again against the files, which another update may have replaced.
     * {@code byHand}: a person asked, so a version held back is tried again. {@code running}: the folder this program runs from.
     */
    static Outcome nowLocked(Layout l, String version, Supplier<String> latest, String base, boolean byHand, PrintStream out, Trial trial, Path running) {
        String have = installedVersion(l);
        String target = version != null ? version : latest.get();
        if (target == null) return new Outcome(Result.FAILED, have, have, "CodeZaiku was not updated: GitHub could not be reached to find the latest release. Check the network and try again.");
        if (ResearchZoshoInstall.compareVersions(target, have) <= 0) {
            String note = version == null ? "CodeZaiku " + have + " is installed, the latest release; nothing to do."
                    : ResearchZoshoInstall.compareVersions(target, have) == 0 ? "CodeZaiku " + have + " is installed already; nothing to do."
                    : "CodeZaiku " + have + " is installed, which is newer than " + target + "; nothing was changed.";
            if (!have.equals(FamiliarMain.VERSION)) note += " This command ran " + FamiliarMain.VERSION + "; the next codezaiku start runs " + have + ".";
            return new Outcome(Result.CURRENT, have, target, note);
        }
        if (byHand) unhold();
        try {
            out.println("codezaiku: updating " + have + " to " + target);   // "to", not an arrow: a Windows console has no arrow and prints "?"
            install(l, have, target, base != null ? base : "https://github.com/" + REPO + "/releases/download/v" + target, out, trial, running);
            String held = held();
            if (held != null && ResearchZoshoInstall.compareVersions(target, held) >= 0) unhold();   // the version held back, or one past it, runs now
            afterUpdate(target);   // the site told of it at once, with the install's id when the count is on (InstallCount)
            return new Outcome(Result.UPDATED, have, target, "CodeZaiku was updated from " + have + " to " + target + ". The next codezaiku start runs it; your settings and sessions stay.");
        } catch (DidNotStart e) {
            hold(target);
            return new Outcome(Result.FAILED, have, target, wentBack(have, target, e.getMessage()));
        } catch (Exception e) {
            return new Outcome(Result.FAILED, have, target, "CodeZaiku was not updated: " + e.getMessage() + ". The installed " + have + " stays.");
        }
    }

    /** What is said when a new version did not start: what happened, what runs, and the way to try it again. */
    static String wentBack(String have, String target, String why) {
        return "CodeZaiku " + target + " was downloaded but did not start here (" + why + "), so it was removed and " + have + " runs on. "
                + target + " is not taken again by itself; a newer release is. codezaiku update now " + target + " tries it again.";
    }

    /** Starts a version once, before the pointer names it; null when it started and answered, else why not, in a few words. */
    interface Trial { String run(Path home, String version); }

    /**
     * The release is fetched, checked and unpacked inside the install, and moved into {@code versions/<target>} in one rename; a version
     * kept from before is used as it is. It is started once ({@link Trial}); one that does not start is removed and nothing else changes.
     * An install of the first layout takes the new one (Linux and macOS). Then the pointer names {@code target}, the launcher is this
     * program's, and the versions other than the new one and the one before go, unless something runs from them. A failed download or
     * check leaves everything as it was, the pointer too.
     */
    static void install(Layout l, String have, String target, String base, PrintStream out, Trial trial, Path running) throws Exception {
        Path dir = l.home(target);
        Path work = null;
        try {
            clearAttempts(l.root());
            if (Files.isDirectory(dir.resolve("lib")) && Files.isDirectory(dir.resolve("bin"))) out.println("codezaiku: " + target + " is kept from before; nothing to download");
            else {
                work = Files.createTempDirectory(l.root().toAbsolutePath(), ATTEMPT);   // inside the install: one rename into versions/ on the same drive
                Path fresh = fetchAndUnpack(l, target, base, work, out);
                Files.createDirectories(l.versions());
                deleteTree(dir);   // a folder an attempt left that did not finish
                Files.move(fresh, dir, StandardCopyOption.ATOMIC_MOVE);
            }
            makeInUseFile(dir);
            String why = trial.run(dir, target);
            if (why != null) {
                // nothing runs from it: the pointer never named it
                try { deleteTree(dir); } catch (IOException ignored) { }
                throw new DidNotStart(why);
            }
            out.println("codezaiku: " + target + " started and answered");
            if (!l.versioned() && !l.windows()) migrate(l, have, out);
            point(l, target);
            launchers(l);
            out.println("codezaiku: " + target + " is in place in " + dir + ", and " + (l.windows() ? POINTER : CURRENT) + " names it");
            prune(l, Set.of(target, have), running, out);
        } finally {
            deleteTree(work);
        }
    }

    /** The prefix of the folder an update downloads into, inside the install. */
    static final String ATTEMPT = ".update-";

    /** The folders earlier attempts left inside the install (a program ended in the middle): under the lock, none of them is anyone's now. */
    static void clearAttempts(Path root) {
        try (var s = Files.list(root)) {
            for (Path p : s.toList()) if (p.getFileName().toString().startsWith(ATTEMPT)) { try { deleteTree(p); } catch (IOException ignored) { } }
        } catch (IOException ignored) { }
    }

    /** The file a running program of this version locks, made with the version so a program started from it finds it. */
    static void makeInUseFile(Path home) {
        try { Files.createFile(home.resolve(IN_USE)); } catch (FileAlreadyExistsException ok) { } catch (IOException ignored) { }
    }

    /**
     * The first layout's files (bin/, lib/, jre/ and the rest at the root) go into {@code versions/<from>}, each as a hard link (a copy
     * where the disk has none), so a program running from the old names keeps the files it has open and the ones it opens later. The
     * old names at the root go once nothing runs from them ({@link #prune}).
     */
    static void migrate(Layout l, String from, PrintStream out) throws IOException {
        Path dest = l.home(from);
        if (!Files.isDirectory(dest.resolve("lib"))) {
            Path part = l.versions().resolve("." + from + ".part");
            deleteTree(part);
            Files.createDirectories(part);
            try (var s = Files.list(l.root())) {
                for (Path p : s.toList()) {
                    String n = p.getFileName().toString();
                    if (n.equals(VERSIONS) || n.equals(CURRENT) || n.equals(POINTER) || n.startsWith(".")) continue;
                    linkTree(p, part.resolve(n));
                }
            }
            Files.move(part, dest, StandardCopyOption.ATOMIC_MOVE);
            makeInUseFile(dest);
        }
        out.println("codezaiku: this install now keeps its versions side by side, under " + l.versions() + "; " + from + " is the first of them");
    }

    /** A copy of a tree made of hard links, a symbolic link staying one: nothing is written twice, and the original names stay. */
    static void linkTree(Path from, Path to) throws IOException {
        if (Files.isSymbolicLink(from)) { Files.createSymbolicLink(to, Files.readSymbolicLink(from)); return; }
        if (Files.isDirectory(from)) {
            Files.createDirectories(to);
            try (var s = Files.list(from)) { for (Path c : s.toList()) linkTree(c, to.resolve(c.getFileName().toString())); }
            return;
        }
        try { Files.createLink(to, from); }
        catch (IOException | UnsupportedOperationException noLinks) { Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES); }
    }

    /** The pointer names {@code version}: the link replaced in one rename on Linux and macOS, the file on Windows. */
    static void point(Layout l, String version) throws IOException {
        if (l.windows()) {
            Path tmp = l.root().resolve(".current-" + ProcessHandle.current().pid() + ".txt");
            Files.writeString(tmp, version + "\r\n", StandardCharsets.US_ASCII);
            Files.move(tmp, l.pointer(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return;
        }
        Path tmp = l.root().resolve(".current-" + ProcessHandle.current().pid());
        Files.deleteIfExists(tmp);
        Files.createSymbolicLink(tmp, Path.of(VERSIONS, version));   // relative: the install can be moved whole
        try { Files.move(tmp, l.link(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (IOException e) { Files.deleteIfExists(tmp); throw e; }
    }

    /** The launcher in {@code <root>/bin} for Linux and macOS: it runs the program of the version {@code current} points at. */
    static String unixLauncher() {
        return "#!/bin/sh\n"
                + "# " + LAUNCHER_MARK + " that 'current' points at. An update installs a new version beside it in versions/ and moves the pointer.\n"
                + "p=$0\n"
                + "while [ -h \"$p\" ]; do l=$(ls -ld \"$p\"); t=${l#*' -> '}; case $t in /*) p=$t ;; *) p=$(dirname \"$p\")/$t ;; esac; done\n"
                + "root=$(cd \"$(dirname \"$p\")/..\" && pwd -P) || exit 1\n"
                + "exec \"$root/current/bin/codezaiku\" \"$@\"\n";
    }

    /** The launcher in {@code <root>\bin} for Windows: it runs the program of the version {@code current.txt} names. ASCII only, CRLF. */
    static String windowsLauncher() {
        return String.join("\r\n",
                "@echo off",
                "rem " + LAUNCHER_MARK + " that current.txt names. An update installs a new version beside it in versions\\ and rewrites the name.",
                "setlocal",
                "set \"CZ_ROOT=%~dp0..\"",
                "set /p CZ_VERSION=<\"%CZ_ROOT%\\current.txt\"",
                "endlocal & call \"%~dp0..\\versions\\%CZ_VERSION%\\bin\\codezaiku.bat\" %*",
                "exit /b %ERRORLEVEL%",
                "");
    }

    /** The launcher in {@code <root>\bin} for Git Bash on Windows, which runs neither a .bat nor a C:\ path: the version {@code current.txt} names. */
    static String gitBashLauncher() {
        return "#!/bin/sh\n"
                + "# " + LAUNCHER_MARK + " that current.txt names, from Git Bash. An update installs a new version beside it in versions/ and rewrites the name.\n"
                + "root=$(cd \"$(dirname \"$0\")/..\" && pwd) || exit 1\n"
                + "v=$(tr -d '\\r\\n' < \"$root/current.txt\")\n"
                + "exec \"$root/versions/$v/bin/codezaiku\" \"$@\"\n";
    }

    /**
     * The launchers this program writes into {@code <root>/bin}, each written when it says anything else: a new file in one rename, so a
     * launcher running now keeps reading its own. On Windows two: codezaiku.bat for PowerShell and cmd, codezaiku for Git Bash.
     */
    static void launchers(Layout l) throws IOException {
        Path bin = l.root().resolve("bin");
        if (l.windows()) { launcher(bin.resolve("codezaiku.bat"), windowsLauncher(), true); launcher(bin.resolve("codezaiku"), gitBashLauncher(), true); }
        else launcher(bin.resolve("codezaiku"), unixLauncher(), false);
    }

    private static void launcher(Path f, String text, boolean windows) throws IOException {
        try { if (Files.isRegularFile(f) && !Files.isSymbolicLink(f) && Files.readString(f, StandardCharsets.UTF_8).equals(text)) return; } catch (IOException ignored) { }
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling("." + f.getFileName() + "-" + ProcessHandle.current().pid());
        Files.writeString(tmp, text, windows ? StandardCharsets.US_ASCII : StandardCharsets.UTF_8);
        if (!windows) { try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwxr-xr-x")); } catch (UnsupportedOperationException ignored) { } }
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The names the first layout has at the root, besides bin/, which go once nothing runs from them. */
    static final List<String> FIRST_LAYOUT = List.of("lib", "jre", "ops-knowledge", "knowledge-packs", "README.md", "LICENSE", IN_USE);

    /**
     * The versions other than {@code keep} go, unless a program runs from them ({@link #inUse}); then, on an install of the new layout,
     * the first layout's names at the root, on the same terms, with the Windows start script in bin/. A folder that cannot be
     * removed now goes at a later update.
     */
    static void prune(Layout l, Set<String> keep, Path running, PrintStream out) {
        Path runningHome = running == null ? null : running.toAbsolutePath().normalize();
        for (String v : l.installed()) {
            Path d = l.home(v);
            if (keep.contains(v)) continue;
            if (inUse(d, runningHome)) { out.println("codezaiku: " + v + " is still in use; it is removed at a later update"); continue; }
            try { deleteTree(d); out.println("codezaiku: " + v + " removed; the version before the new one is kept"); }
            catch (IOException e) { out.println("codezaiku: " + v + " could not be removed now (" + e.getMessage() + "); it is removed at a later update"); }
        }
        if (!l.versioned() || !Files.isDirectory(l.root().resolve("lib")) || inUse(l.root(), runningHome)) return;
        List<String> names = new ArrayList<>(FIRST_LAYOUT);
        if (!l.windows()) names.add("bin/codezaiku.bat");   // the Windows start script the tarball carries, which no launcher of Linux or macOS runs
        for (String n : names) { try { deleteTree(l.root().resolve(n)); } catch (IOException ignored) { } }
    }

    /**
     * Whether a program runs from the version in {@code home}: it is this program's own, or another holds the shared lock on its
     * {@code .in-use} file ({@link AutoUpdate#holdInUse}), or a running process's command line names its lib/ folder (a program of a
     * version from before the lock, on Linux and macOS). This program never opens the lock file of its own version: on Linux and macOS
     * closing a channel to a file drops every lock the process holds on it.
     */
    static boolean inUse(Path home, Path runningHome) {
        Path h = home.toAbsolutePath().normalize();
        if (h.equals(runningHome)) return true;
        Path f = h.resolve(IN_USE);
        if (Files.isRegularFile(f)) {
            try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                FileLock l = ch.tryLock(0, Long.MAX_VALUE, false);
                if (l == null) return true;
                l.release();
            } catch (OverlappingFileLockException | IOException held) { return true; }
        }
        String lib = h.resolve("lib") + File.separator;
        try {
            return ProcessHandle.allProcesses().anyMatch(p -> p.info().commandLine().map(c -> c.contains(lib)).orElse(false));
        } catch (RuntimeException unreadable) { return false; }
    }

    /**
     * Starts the version in {@code home} once, as a host or a person would, with automatic updates off for that start: {@code --version}
     * must name it, and one MCP greeting must come back from it naming it, each within a minute. Null when both did.
     */
    static String trial(Path home, String version) {
        boolean windows = ResearchZoshoInstall.windows();
        Path launcher = home.resolve("bin").resolve(windows ? "codezaiku.bat" : "codezaiku");
        if (!Files.isRegularFile(launcher)) return "it carries no bin/" + launcher.getFileName();
        Path scratch = null;
        try {
            scratch = Files.createTempDirectory("codezaiku-trial-");
            Ran v = runOnce(launcher, List.of("--version"), null, scratch, TRIAL_WAIT_S);
            if (v.timedOut()) return "codezaiku --version did not answer within a minute";
            if (v.out().lines().noneMatch(s -> s.strip().equals("codezaiku " + version)))
                return "codezaiku --version " + (v.code() != 0 ? "ended with " + v.code() : "did not name " + version) + firstWords(v.out() + v.err());
            Ran m = runOnce(launcher, List.of("mcp"), MCP_GREETING + "\n", scratch, TRIAL_WAIT_S);
            if (m.timedOut()) return "codezaiku mcp did not answer a greeting within a minute";
            for (String line : m.out().split("\n")) {
                try {
                    JsonNode n = JSON.readTree(line);
                    if (n != null && n.path("id").asInt() == 1 && version.equals(n.path("result").path("serverInfo").path("version").asText())) return null;
                } catch (IOException | RuntimeException notJson) { /* the next line */ }
            }
            return "codezaiku mcp did not answer a greeting" + firstWords(m.out() + m.err());
        } catch (IOException | RuntimeException e) {
            return "it could not be started (" + e.getMessage() + ")";
        } finally {
            try { deleteTree(scratch); } catch (IOException ignored) { }
        }
    }

    static final String MCP_GREETING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
            + "\"capabilities\":{},\"clientInfo\":{\"name\":\"codezaiku-update\",\"version\":\"" + FamiliarMain.VERSION + "\"}}}";
    static final long TRIAL_WAIT_S = 60;

    private static String firstWords(String said) {
        String s = said.strip().replaceAll("\\s+", " ");
        return s.isEmpty() ? "" : ": " + (s.length() > 160 ? s.substring(0, 160) + "…" : s);
    }

    record Ran(int code, String out, String err, boolean timedOut) { }

    /** Runs {@code launcher args} to its end or for {@code seconds}, with {@code input} on its standard input, its output in files. */
    static Ran runOnce(Path launcher, List<String> args, String input, Path dir, long seconds) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(launcher.toString());
        cmd.addAll(args);
        Path o = Files.createTempFile(dir, "out", ".txt"), e = Files.createTempFile(dir, "err", ".txt");
        ProcessBuilder pb = Programs.builderForThisProgram(null, cmd).directory(dir.toFile()).redirectOutput(o.toFile()).redirectError(e.toFile());
        pb.environment().put(KEY, "check");   // the trial start does not start an update of its own
        Process p = pb.start();
        try (var in = p.getOutputStream()) { if (input != null) in.write(input.getBytes(StandardCharsets.UTF_8)); }
        catch (IOException ended) { /* it ended before it read: what it said tells */ }
        boolean done;
        try { done = p.waitFor(seconds, TimeUnit.SECONDS); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); done = false; }
        if (!done) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
        return new Ran(done ? p.exitValue() : -1, Files.readString(o, StandardCharsets.UTF_8), Files.readString(e, StandardCharsets.UTF_8), !done);
    }

    // ── the latest release ────────────────────────────────────────────────────────────────────────────────────────

    /**
     * GitHub's API, where the latest releases are asked for. The suite points it at a port nothing listens on, so no test asks
     * GitHub, and the tests of the update check at a stand-in of their own.
     */
    static String api() { return System.getProperty("codezaiku.github.api", "https://api.github.com"); }

    /**
     * The latest release's version, asked now because a person (or a program for one) asked ({@code codezaiku update}): codezaiku.org, then
     * GitHub when it does not answer; never with the install's id. Its time is written apart from the day's check, which it does not put
     * off: an install updated by hand every day would otherwise never make the one check that carries the id (ResearchZosho, 2026-12-16).
     */
    static String latestVersion() {
        long now = NOW.getAsLong();
        String v = ask(false, now);
        answered(v, now, false);
        return v;
    }

    /**
     * The latest release of {@code repo} on GitHub ("Wyrdsekai/codezaiku"), or null: one GET, under CodeZaiku's own client name.
     * ResearchZosho's latest release is asked through here too; it went out under Java's own name ("Java/25") until 0.3.20.
     */
    static String latestRelease(String repo) {
        try {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(api() + "/repos/" + repo + "/releases/latest")).timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "CodeZaiku/" + FamiliarMain.VERSION).header("Accept", "application/vnd.github+json").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return null;
            var m = Pattern.compile("\"tag_name\"\\s*:\\s*\"v?([0-9][^\"]*)\"").matcher(r.body());
            return m.find() ? m.group(1) : null;
        } catch (Exception e) { return null; }
    }

    // ── the day's check: codezaiku.org first, GitHub when it does not answer and once a week ─────────────────────────────

    /** The latest version known, written by every check; its file's time was the day's ask's until 0.3.26 (read so, when nothing newer says). */
    static Path latestCache() { return Config.home().resolve("codezaiku-latest.txt"); }
    /** When the day's check was made, whether it failed and how often in a row, when a person asked, and what GitHub last said. */
    static Path checkFile() { return Config.home().resolve("release-check"); }
    /** Held while a program makes the day's check, so two programs of one install never make it together. */
    static Path checkLock() { return Config.home().resolve("release-check.lock"); }
    static final long DAY_MS = 24L * 3600 * 1000, WEEK_MS = 7 * DAY_MS, FAILED_WAIT_MS = 3_600_000;
    /** The clock the check is timed by; a test moves it. */
    static volatile LongSupplier NOW = System::currentTimeMillis;
    private static volatile boolean refreshing;
    /** This process's own last check, a floor in memory whatever the disk says (a full disk, a folder that cannot be written). */
    private static volatile long triedHere;
    private static volatile int failuresHere;

    /** Forgets this process's own last check; for a test that plays another process, or a new home. */
    static void forgetHere() { triedHere = 0; failuresHere = 0; }

    /** Where the check asks first: the site's small file, {"latest":"X.Y.Z"}. */
    static final String SITE_LATEST = "https://codezaiku.org/v1/latest";

    /**
     * Where the site's check goes: the site, or the stand-in a test names ({@code codezaiku.site.url}). A run whose GitHub is a stand-in
     * ({@code codezaiku.github.api}, as every test's is) and names none for this asks the site nothing, so no test is counted.
     */
    static String siteAddress() {
        String set = System.getProperty("codezaiku.site.url");
        if (set != null) return set.isBlank() ? null : set;
        return System.getProperty("codezaiku.github.api") != null ? null : SITE_LATEST;
    }

    /** The wait after {@code failures} checks in a row that nobody answered: an hour, two, four, eight, then a day (ResearchZosho's). */
    static long backOff(int failures) { return failures <= 0 || failures >= 5 ? DAY_MS : FAILED_WAIT_MS << (failures - 1); }

    /**
     * When the next day's check is due: a day after the last, or after one nobody answered the back-off. Read from the disk, so programs
     * that start many times a day make one check, and from this process's memory, so a folder that cannot be written does not make every
     * start a request. A home from before 0.3.26's check file has only the cache, whose time was the last ask.
     */
    static long dueAt(long now) {
        long at = Long.MIN_VALUE;
        long here = triedHere;
        if (here > 0 && here <= now) at = here + (failuresHere > 0 ? backOff(failuresHere) : DAY_MS);
        Map<String, String> st = readState();
        long asked = millis(st.get("asked")), failed = millis(st.get("failed"));
        if (asked <= 0 || asked > now + DAY_MS) return at;   // never asked, or a clock that was set wrong
        return Math.max(at, failed > 0 ? failed + backOff(failures(st)) : asked + DAY_MS);
    }

    /** Whether the day's check is due now. */
    static boolean askDue() { long now = NOW.getAsLong(); return dueAt(now) <= now; }

    static int failures(Map<String, String> st) {
        try { return Math.max(1, Integer.parseInt(st.getOrDefault("failures", "1"))); } catch (NumberFormatException e) { return 1; }
    }

    /** What the cache says, or null. */
    static String cached() {
        try {
            Path c = latestCache();
            String v = Files.exists(c) ? Files.readString(c, StandardCharsets.UTF_8).strip() : "";
            return v.isEmpty() ? null : v;
        } catch (IOException e) { return null; }
    }

    /**
     * The day's check, made now, holding the check's lock, and only when it is still due once the lock is had: two programs of one install
     * started together make one check, and another program holding the lock makes this one none. The question ({@link #ask}), then what it
     * found written down; a program killed in the middle writes nothing. Once it was answered, the day's message from the project is read
     * too ({@link Notice}). Returns the version known after it.
     */
    static String askNow() {
        String[] found = {null};
        boolean made = underCheckLock(() -> {
            long now = NOW.getAsLong();
            if (dueAt(now) > now) { found[0] = cached(); return; }   // another program of this install made it while this one got ready
            String v = ask(true, now);
            answered(v, now, true);
            found[0] = v != null ? v : cached();
            if (v != null) Notice.refresh();
        });
        return made ? found[0] : cached();
    }

    /** The latest version, from the cache when the day's check was made, else checked now. For the process that updates; it blocks. */
    static String latestDaily() { return askDue() ? askNow() : cached(); }

    /**
     * The latest release's version, from the cache; null until known. Never blocks: in an install, the update process makes the day's
     * check ({@link AutoUpdate}); from the source tree, when it is due, it is made here in the background. One a day either way. Null
     * with the check off, and nothing is asked: what was known before it was turned off is not said either.
     */
    public static String latestCached() {
        if (!checks()) return null;
        if (askDue() && !refreshing && !AutoUpdate.checksHere()) {
            refreshing = true;
            Thread t = new Thread(() -> { try { askNow(); } catch (RuntimeException ignored) { } finally { refreshing = false; } }, "codezaiku-version-check");
            t.setDaemon(true); t.start();
        }
        return cached();
    }

    /** What the site answered: the status (-1 when it did not answer at all) and the version, null unless a 200 said one well. */
    record Answer(int status, String latest) { }

    /**
     * The question: codezaiku.org, with the install's id on its three occasions when the check is the day's ({@link InstallCount}); GitHub,
     * never with the id, when the site gives no version, and on the first day's check a week after GitHub was last asked. The newer of the
     * site's answer and GitHub's of the last week: a site whose file is late with a release does not hide it for more than a week. From the
     * source tree GitHub alone, as before: it is no install, and nothing of it is counted.
     */
    static String ask(boolean automatic, long now) {
        String running = FamiliarMain.VERSION;
        boolean install = InstallCount.anInstall() && siteAddress() != null;
        InstallCount.Sending send = automatic && install ? InstallCount.toSend(running, now) : null;
        Answer site = install ? askSite(running, send) : new Answer(-1, null);
        if (send != null && site.status() >= 200 && site.status() < 300) InstallCount.accepted(send, running, now);
        Map<String, String> st = readState();
        long github = millis(st.get("github"));
        boolean weekly = automatic && github > 0 && now - github >= WEEK_MS;
        if (site.latest() == null || weekly) {
            String g = latestRelease(REPO);
            if (g != null) { st.put("github", Instant.ofEpochMilli(now).toString()); st.put("github_said", g); }
        } else if (automatic && github <= 0) {
            st.put("github", Instant.ofEpochMilli(now).toString());   // the week is counted from the first check the site answered
            st.remove("github_said");
        }
        st.put("from", site.latest() != null ? "site" : "github");
        writeState(st);
        String recent = st.get("github_said") != null && now - millis(st.get("github")) < WEEK_MS + DAY_MS ? st.get("github_said") : null;
        return newest(site.latest(), recent);
    }

    /** The site's question, whole: the version, the system, the processor, and the id with its reason when it is sent. Nothing else. */
    static String siteRequest(String running, InstallCount.Sending send) {
        return siteAddress() + "?v=" + running + "&os=" + os(System.getProperty("os.name", "")) + "&arch=" + arch(System.getProperty("os.arch", ""))
                + (send == null ? "" : "&id=" + send.id() + "&why=" + send.why());
    }

    /** The site's own client: HTTP/1.1, so the request is the one line and the few headers its log shows; no redirect, so the id goes nowhere else. */
    private static final HttpClient SITE_HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    static Answer askSite(String running, InstallCount.Sending send) {
        try {
            String address = siteAddress();
            if (address == null) return new Answer(-1, null);
            HttpRequest q = HttpRequest.newBuilder(URI.create(siteRequest(running, send))).timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "CodeZaiku/" + running).GET().build();
            HttpResponse<InputStream> r = SITE_HTTP.send(q, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = r.body()) { body = in.readNBytes(1024); }
            return new Answer(r.statusCode(), r.statusCode() == 200 ? parseLatest(new String(body, StandardCharsets.UTF_8)) : null);
        } catch (Exception e) { return new Answer(-1, null); }
    }

    private static final Pattern SITE_ANSWER = Pattern.compile("\\s*\\{\\s*\"latest\"\\s*:\\s*\"(\\d+\\.\\d+\\.\\d+)\"\\s*}\\s*");

    /** The version in the site's answer, {"latest":"X.Y.Z"} and nothing else; null for anything other. */
    static String parseLatest(String body) {
        Matcher m = SITE_ANSWER.matcher(body);
        return m.matches() ? m.group(1) : null;
    }

    /** The system as the check names it: linux, macos, windows, or other. */
    static String os(String osName) {
        String n = osName.toLowerCase(Locale.ROOT);
        return n.startsWith("linux") ? "linux" : n.startsWith("mac") || n.contains("darwin") ? "macos" : n.startsWith("windows") ? "windows" : "other";
    }

    /** The processor as the check names it: x64, arm64, or other. */
    static String arch(String osArch) {
        String a = osArch.toLowerCase(Locale.ROOT);
        return a.equals("amd64") || a.equals("x86_64") || a.equals("x64") ? "x64" : a.equals("aarch64") || a.equals("arm64") ? "arm64" : "other";
    }

    /** The newer of two versions, either of which may be null. */
    static String newest(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return ResearchZoshoInstall.compareVersions(a, b) >= 0 ? a : b;
    }

    /**
     * Keeps what a check found, and the answer. The day's check writes when it was made, whether it failed and how many times in a row: the
     * day and its back-off are timed by these alone. A check by hand writes only its own time.
     */
    static void answered(String v, long now, boolean automatic) {
        synchronized (SelfUpdate.class) {
            Map<String, String> st = readState();
            if (automatic) {
                int failed = v == null ? (millis(st.get("failed")) > 0 ? failures(st) + 1 : 1) : 0;
                st.put("asked", Instant.ofEpochMilli(now).toString());
                st.put("failed", v == null ? Instant.ofEpochMilli(now).toString() : "");
                st.put("failures", failed == 0 ? "" : String.valueOf(failed));
                triedHere = now;
                failuresHere = v == null ? Math.max(failed, failuresHere + 1) : 0;
            } else st.put("byhand", Instant.ofEpochMilli(now).toString());
            writeState(st);
            if (v == null) return;
            try { Files.createDirectories(latestCache().getParent()); Files.writeString(latestCache(), v, StandardCharsets.UTF_8); } catch (IOException ignored) { }
        }
    }

    /** How long an update waits at most for the check that tells the site of it. */
    static final long UPDATE_CHECK_MS = 2_000;

    /**
     * The check that belongs to an update just put in place (by hand, by itself, or by another program through update now --json):
     * codezaiku.org is told the version that now runs, with the id and why, made at once, because the day's check is a day off. Only when
     * the count is on and an id is owed for that version and may go today ({@link InstallCount#toSend}): otherwise no request at all.
     * Never to GitHub. Waited for two seconds at most; it says nothing and never throws, so an update is never slower by more than that.
     */
    static void afterUpdate(String to) {
        try {
            if (InstallCount.whyNoCheck() != null || siteAddress() == null) return;
            long now = NOW.getAsLong();
            Thread t = new Thread(() -> {
                InstallCount.Sending send = InstallCount.toSend(to, now);
                if (send == null) return;
                Answer a = askSite(to, send);
                if (a.status() >= 200 && a.status() < 300) InstallCount.accepted(send, to, now);
            }, "update-count");
            t.setDaemon(true);
            t.start();
            t.join(UPDATE_CHECK_MS);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (RuntimeException ignored) { }
    }

    /**
     * Runs {@code work} while this program holds the check's lock; false when another program holds it. Where no lock can be made (a folder
     * that cannot be written) the work runs all the same, and this program's memory keeps the day.
     */
    static boolean underCheckLock(Runnable work) {
        synchronized (CHECKING) {
            FileChannel ch = null;
            FileLock held = null;
            try {
                try {
                    Files.createDirectories(checkLock().getParent());
                    ch = FileChannel.open(checkLock(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    try { held = ch.tryLock(); } catch (OverlappingFileLockException inThisProgram) { return false; }
                    if (held == null) return false;
                } catch (IOException noLock) { /* the work runs without one */ }
                work.run();
                return true;
            } finally {
                try { if (held != null) held.release(); } catch (IOException ignored) { }
                try { if (ch != null) ch.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static final Object CHECKING = new Object();

    static Map<String, String> readState() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(checkFile())) {
                if (Files.isRegularFile(latestCache())) out.put("asked", Files.getLastModifiedTime(latestCache()).toInstant().toString());
                return out;
            }
            for (String line : Files.readAllLines(checkFile(), StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (line.startsWith("#") || eq < 0) continue;
                String k = line.substring(0, eq).strip(), v = line.substring(eq + 1).strip();
                if (!v.isEmpty()) out.put(k, v);
            }
        } catch (IOException | RuntimeException unreadable) { }
        return out;
    }

    static void writeState(Map<String, String> st) {
        StringBuilder b = new StringBuilder("# CodeZaiku: when it last checked for a newer version on its own (asked), at most once a day; after a check nobody answered, again after an hour, two, four, eight, then a day.\n"
                + "# byhand: when a person last asked (codezaiku update), which does not move the day's check. github, github_said: GitHub's last answer, asked when the site does not answer and once a week.\n");
        for (String k : new String[]{"asked", "failed", "failures", "byhand", "from", "github", "github_said"}) b.append(k).append(" = ").append(st.getOrDefault(k, "")).append('\n');
        Path f = checkFile(), tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        try {
            Files.createDirectories(f.getParent());
            Files.writeString(tmp, b.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ignored) { }
    }

    static long millis(String iso) {
        if (iso == null || iso.isBlank()) return 0;
        try { return Instant.parse(iso.strip()).toEpochMilli(); } catch (RuntimeException e) { return 0; }
    }

    /** One line when a newer CodeZaiku than the installed one is released, from the cache; "" otherwise, when unknown, or where it updates itself. */
    public static String updateNotice() {
        String latest = latestCached();
        Path root = root();
        String installed = root == null ? FamiliarMain.VERSION : installedVersion(root);
        if (latest == null || ResearchZoshoInstall.compareVersions(latest, installed) <= 0) return "";
        // an install that updates itself installs it, or said once that it did not start here (codezaiku update keeps saying so)
        if (AutoUpdate.takesTheTurn()) return "";
        return "CodeZaiku " + latest + " is available (this is " + FamiliarMain.VERSION + "). " + howToUpdate();
    }

    // ── the download ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Download {@code codezaiku-<version>.tar.gz} and SHA256SUMS from {@code base} into {@code work}, check the one against the other,
     * and unpack it there. Returns the unpacked {@code codezaiku} folder. Throws with a plain reason.
     */
    static Path fetchAndUnpack(Layout l, String version, String base, Path work, PrintStream out) throws Exception {
        // an install that carries its own Java (a jre/ in the version the pointer names, or at the root of the first layout) stays one
        String cur = l.current();
        boolean runtime = Files.isDirectory(l.root().resolve("jre")) || (cur != null && Files.isDirectory(l.home(cur).resolve("jre")));
        String tar = "codezaiku-" + version + (runtime ? "-" + platformTag() : "") + ".tar.gz";
        Path tarPath = work.resolve(tar);
        fetch(base + "/" + tar, tarPath);
        Path sums = work.resolve("SHA256SUMS");
        try { fetch(base + "/SHA256SUMS", sums); } catch (IOException e) { throw new IOException("the release has no SHA256SUMS; refusing an unchecked download"); }
        String expect = null;
        for (String line : Files.readAllLines(sums, StandardCharsets.UTF_8)) {
            String[] p = line.strip().split("\\s+");
            if (p.length >= 2 && (p[1].equals(tar) || p[1].equals("./" + tar) || p[1].equals("*" + tar))) expect = p[0].toLowerCase(Locale.ROOT);
        }
        if (expect == null) throw new IOException(tar + " is not listed in SHA256SUMS");
        String actual = sha256(tarPath);
        if (!expect.equals(actual)) throw new IOException("checksum mismatch for " + tar + "; refusing to install\n  expected " + expect + "\n  got      " + actual);
        out.println("codezaiku: checksum verified");
        Path unpack = work.resolve("x");
        Files.createDirectories(unpack);
        Process p = Programs.builder(null, "tar", "xzf", tarPath.toString(), "-C", unpack.toString()).redirectErrorStream(true).start();
        String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException("could not unpack " + tar + ": " + o.strip());
        Path fresh = unpack.resolve("codezaiku");
        if (!Files.isDirectory(fresh.resolve("lib"))) throw new IOException(tar + " does not contain codezaiku/lib");
        if (runtime && !Files.isDirectory(fresh.resolve("jre"))) throw new IOException(tar + " carries no runtime; this install has one, and the next must too");
        return fresh;
    }

    /** The release's name for this machine's build with its own runtime: linux-x64, linux-arm64, macos-x64, macos-arm64, windows-x64. */
    static String platformTag() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String o = os.contains("win") ? "windows" : os.contains("mac") || os.contains("darwin") ? "macos" : "linux";
        String a = arch.contains("aarch64") || arch.contains("arm64") ? "arm64" : "x64";
        return o + "-" + a;
    }

    static void fetch(String url, Path to) throws IOException {
        try {
            HttpResponse<Path> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(5))
                    .header("User-Agent", "CodeZaiku/" + FamiliarMain.VERSION).GET().build(), HttpResponse.BodyHandlers.ofFile(to));
            if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " for " + url);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
    }

    static String sha256(Path p) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(p)) { byte[] buf = new byte[1 << 16]; int n; while ((n = in.read(buf)) > 0) md.update(buf, 0, n); }
            StringBuilder sb = new StringBuilder(); for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    /** Removes a tree; a link is removed as a link and never gone through. */
    static void deleteTree(Path p) throws IOException {
        if (p == null || !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(p)) { Files.delete(p); return; }
        try (var s = Files.walk(p)) { for (Path x : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x); }
    }
}
