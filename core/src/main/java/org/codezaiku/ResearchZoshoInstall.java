package org.codezaiku;

import org.codezaiku.exec.Programs;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import java.io.File;
import java.io.UncheckedIOException;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.codezaiku.research.LibraryBridge;
import org.codezaiku.research.ResearchMemory;
/**
 * {@code codezaiku install researchzosho}: the door from CodeZaiku to its sibling. Downloads the
 * ResearchZosho release for this platform, checks it against the release's own SHA256SUMS, puts the
 * command on the path, and hands over to {@code researchzosho setup}, which asks the few questions
 * that make a working library. If researchzosho is already installed, its own updater brings it up to
 * date ({@link ResearchZoshoUpdate}) and then it goes to setup: CodeZaiku downloads ResearchZosho only
 * where there is none yet.
 *
 * <p>The same rules as ResearchZosho's own one-line installers: the artifact and the checksums come
 * from the same release, a mismatch is refused, and only the version named or the latest is fetched.
 * {@code CODEZAIKU_RESEARCHZOSHO_DOWNLOAD_BASE} is the test hook (a directory holding the tarball and
 * SHA256SUMS, as a URL).
 */
public final class ResearchZoshoInstall {

    static final String REPO = "Wyrdsekai/researchzosho";

    private ResearchZoshoInstall() { }

    /** The installed command, or null when none is on the path. */
    public static Path installed() {
        // on the PATH where no job writes (Programs): a researchzosho a job put in a folder of the PATH (a project's .venv/bin, a "."
        // entry) is not the installed one, and is never run outside the sandbox
        for (String name : windows() ? new String[]{"researchzosho.bat", "researchzosho.cmd"} : new String[]{"researchzosho"}) {
            Programs.Found f = Programs.find(null, name);
            if (f.found()) return f.path();
        }
        Path home = defaultLauncher();
        return Files.isRegularFile(home) ? home : null;
    }

    static boolean windows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    static Path defaultPrefix() {
        String env = System.getenv("RESEARCHZOSHO_PREFIX");
        if (env != null && !env.isBlank()) return Path.of(env);
        if (windows()) {
            String lad = System.getenv("LOCALAPPDATA");
            return Path.of(lad == null ? System.getProperty("user.home") : lad, "Programs");
        }
        return Path.of(System.getProperty("user.home"), ".local");
    }

    static Path defaultLauncher() {
        Path prefix = defaultPrefix();
        return windows() ? prefix.resolve("researchzosho").resolve("bin").resolve("researchzosho.bat")
                         : prefix.resolve("share").resolve("researchzosho").resolve("bin").resolve("researchzosho");
    }

    /** Where the installed command is looked for. The tests stand in for it, so that no test runs a ResearchZosho of the machine. */
    static Supplier<Path> whereInstalled = ResearchZoshoInstall::installed;

    /** The installed command's version ("0.1.2"), or null when none is installed or it does not say. */
    public static String installedVersion() {
        Path launcher = whereInstalled.get();
        return launcher == null ? null : installedVersion(launcher);
    }

    /** The version {@code launcher --version} names, or null when it does not say. */
    static String installedVersion(Path launcher) {
        try {
            Process p = Programs.builder(null, launcher.toString(), "--version").redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            var m = Pattern.compile("researchzosho\\s+(\\d+\\.\\d+\\.\\d+)").matcher(o);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) { return null; }
    }

    /**
     * Names only ResearchZosho makes in its home. One of them in CodeZaiku's folder, with no {@code ~/.researchzosho}, is a ResearchZosho
     * from before 0.8.3 that still keeps its files there (until then it lived in CodeZaiku's folder whenever that folder was there first).
     */
    static final List<String> ITS_NAMES = List.of("researchzosho.pid", "latest-version.txt", "site-list", "help", "labse", "likeness", "metricx",
            "searxng", "shelf", "helpers.secret", "databases.json", "dna", "recalls", "podcastindex", "career-cache", "comic", "share.json", "prefs");

    /** Whether a ResearchZosho from before 0.8.3 keeps its files in CodeZaiku's folder: read from the names there, nothing changed. */
    static boolean livesInOurFolder() {
        Path home = Path.of(System.getProperty("user.home"));
        Path ours = home.resolve(".codezaiku");
        if (Files.isDirectory(home.resolve(".researchzosho")) || !Files.isDirectory(ours)) return false;
        for (String n : ITS_NAMES) if (Files.exists(ours.resolve(n), LinkOption.NOFOLLOW_LINKS)) return true;
        return Files.exists(ours.resolve("logs").resolve("librarian-serve.log"), LinkOption.NOFOLLOW_LINKS);
    }

    /** The line doctor and `model serve status` say when it does; "" otherwise. */
    static String livesInOurFolderSaid() {
        if (!livesInOurFolder()) return "";
        return "ResearchZosho keeps its files in CodeZaiku's folder (" + Path.of(System.getProperty("user.home")).resolve(".codezaiku")
                + "), as its versions before 0.8.3 did. From 0.8.3 it moves them to ~/.researchzosho by itself at its next start "
                + "(researchzosho home move --dry-run shows what moves); CodeZaiku leaves them as they are.";
    }

    static Path latestCache() { return Config.home().resolve("research").resolve("researchzosho-latest.txt"); }
    private static volatile boolean refreshing;

    /**
     * The latest release's version, from a cache refreshed in the background at most once a day; null until known. Never blocks.
     * Under CodeZaiku's update setting: null with it off, and nothing is asked.
     */
    public static String latestCached() {
        if (!SelfUpdate.checks()) return null;
        try {
            Path c = latestCache();
            long age = Files.exists(c) ? System.currentTimeMillis() - Files.getLastModifiedTime(c).toMillis() : Long.MAX_VALUE;
            String cached = Files.exists(c) ? Files.readString(c, StandardCharsets.UTF_8).strip() : null;
            if (age > 24L * 3600 * 1000 && !refreshing) {
                refreshing = true;
                Thread t = new Thread(() -> { try { String v = latestVersion(); if (v != null) { Files.createDirectories(c.getParent()); Files.writeString(c, v, StandardCharsets.UTF_8); } } catch (Exception ignored) { } finally { refreshing = false; } }, "researchzosho-version-check");
                t.setDaemon(true); t.start();
            }
            return cached == null || cached.isEmpty() ? null : cached;
        } catch (Exception e) { return null; }
    }

    /** "a.b.c" against "x.y.z": positive when the first is newer. */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0, q = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p - q;
        }
        return 0;
    }

    /**
     * One line when a newer ResearchZosho than the installed one is released, from the cache; "" otherwise or when unknown. GitHub is
     * asked only where ResearchZosho is installed: until 0.3.20 the check went out on every chat's start, installed or not.
     */
    public static String updateNotice() {
        if (!SelfUpdate.checks()) return "";
        String have = installedVersion();
        if (have == null) return "";
        String latest = latestCached();
        if (latest == null || compareVersions(latest, have) <= 0) return "";
        return "ResearchZosho " + latest + " is available (installed: " + have + "). `codezaiku update now` has ResearchZosho's own updater install it; the library and settings stay.";
    }

    /** The latest release's version from GitHub, or null: asked as CodeZaiku's own is, under CodeZaiku's client name. */
    static String latestVersion() { return SelfUpdate.latestRelease(REPO); }

    /**
     * Download, verify, unpack and put on the path, where no ResearchZosho is installed yet. Returns the launcher. Throws
     * with a plain reason. {@code runtime}: take the build for this platform that carries its own Java, as ResearchZosho's
     * own installer does on a machine without Java 21.
     */
    public static Path install(String version, Path prefix, String base, boolean runtime, PrintStream out) throws IOException, InterruptedException {
        if (version == null || version.isBlank()) {
            version = latestVersion();
            if (version == null) throw new IOException("could not find the latest ResearchZosho release; pass --version");
        }
        if (base == null || base.isBlank()) base = "https://github.com/" + REPO + "/releases/download/v" + version;
        String tar = "researchzosho-" + version + (runtime ? "-" + SelfUpdate.platformTag() : "") + ".tar.gz";
        Path tmp = Files.createTempDirectory("researchzosho-install");
        try {
            if (runtime) out.println("codezaiku: this CodeZaiku runs on the Java it carries, so ResearchZosho comes as the " + SelfUpdate.platformTag() + " build, which carries its own Java too");
            out.println("codezaiku: downloading " + tar);
            Path tarPath = tmp.resolve(tar);
            fetch(base + "/" + tar, tarPath);
            Path sums = tmp.resolve("SHA256SUMS");
            try { fetch(base + "/SHA256SUMS", sums); }
            catch (IOException e) { throw new IOException("the release has no SHA256SUMS; refusing to install something unchecked"); }
            String expect = null;
            for (String line : Files.readAllLines(sums, StandardCharsets.UTF_8)) {
                String[] p = line.strip().split("\\s+");
                if (p.length >= 2 && (p[1].equals(tar) || p[1].equals("./" + tar) || p[1].equals("*" + tar))) expect = p[0].toLowerCase(Locale.ROOT);
            }
            if (expect == null) throw new IOException(tar + " is not listed in SHA256SUMS");
            String actual = sha256(tarPath);
            if (!expect.equals(actual)) throw new IOException("checksum mismatch for " + tar + "; refusing to install\n  expected " + expect + "\n  got      " + actual);
            out.println("codezaiku: checksum verified");

            Path unpack = tmp.resolve("x");
            Files.createDirectories(unpack);
            Process p = Programs.builder(null, "tar", "xzf", tarPath.toString(), "-C", unpack.toString()).redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IOException("could not unpack " + tar + ": " + o.strip());
            Path unpacked = unpack.resolve("researchzosho");
            if (!Files.isDirectory(unpacked)) throw new IOException(tar + " did not contain a researchzosho folder");
            if (runtime && !Files.isDirectory(unpacked.resolve("jre"))) throw new IOException(tar + " carries no Java runtime; install Java 21 or newer and run this again");

            Path launcher;
            if (windows()) {
                Path dest = prefix.resolve("researchzosho");
                deleteTree(dest);
                Files.createDirectories(prefix);
                move(unpacked, dest);
                launcher = dest.resolve("bin").resolve("researchzosho.bat");
                addToUserPath(dest.resolve("bin"), out);
            } else {
                Path lib = prefix.resolve("share").resolve("researchzosho");
                Path bin = prefix.resolve("bin");
                deleteTree(lib);
                Files.createDirectories(lib.getParent());
                Files.createDirectories(bin);
                move(unpacked, lib);
                for (String name : new String[]{"researchzosho", "zosho"}) {
                    Path w = bin.resolve(name);
                    Files.writeString(w, "#!/bin/sh\nexec \"" + lib + "/bin/" + name + "\" \"$@\"\n", StandardCharsets.UTF_8);
                    w.toFile().setExecutable(true, false);
                }
                launcher = bin.resolve("researchzosho");
                String path = System.getenv("PATH");
                if (path != null && !(":" + path + ":").contains(":" + bin + ":")) out.println("codezaiku: " + bin + " is not on your PATH. Add it:  export PATH=\"" + bin + ":$PATH\"");
            }
            out.println("codezaiku: installed researchzosho " + version + " at " + launcher);
            return launcher;
        } finally {
            deleteTree(tmp);
        }
    }

    /** One file of the release, under CodeZaiku's own client name as the update checks send it; a file: address (the test hook's) is copied. */
    static void fetch(String url, Path to) throws IOException {
        try {
            if (url.startsWith("file:")) { try (InputStream in = new URL(url).openStream()) { Files.copy(in, to); } }
            else SelfUpdate.fetch(url, to);
        } catch (IOException e) { throw new IOException("download failed: " + url); }
    }

    static String sha256(Path f) throws IOException {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(f)) { byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) > 0) d.update(buf, 0, n); }
            StringBuilder sb = new StringBuilder();
            for (byte b : d.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    static void move(Path from, Path to) throws IOException {
        try { Files.move(from, to); }
        catch (IOException e) {   // across file systems: copy
            Files.walk(from).forEach(src -> {
                try { Path dst = to.resolve(from.relativize(src).toString()); if (Files.isDirectory(src)) Files.createDirectories(dst); else Files.copy(src, dst); }
                catch (IOException ex) { throw new UncheckedIOException(ex); }
            });
        }
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var s = Files.walk(p)) { s.sorted(Comparator.reverseOrder()).forEach(q -> { try { Files.deleteIfExists(q); } catch (IOException ignored) { } }); }
    }

    static void addToUserPath(Path bin, PrintStream out) {
        try {
            Process p = Programs.builder(null, "powershell", "-NoProfile", "-Command",
                    "$b='" + bin + "'; $u=[Environment]::GetEnvironmentVariable('Path','User'); if ($u -notlike \"*$b*\") { [Environment]::SetEnvironmentVariable('Path', \"$b;$u\", 'User'); 'added' } else { 'present' }")
                    .redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            p.waitFor();
            if (o.contains("added")) out.println("codezaiku: added " + bin + " to your user PATH (open a new terminal to pick it up)");
        } catch (Exception e) {
            out.println("codezaiku: could not add " + bin + " to your PATH; add it yourself");
        }
    }

    /** The verb: install if needed, then hand over to setup with the terminal. Returns the exit code. */
    public static int door(String[] args, PrintStream out) { return door(args, out, installed()); }

    /** {@code launcher}: the installed ResearchZosho, or null when there is none. */
    static int door(String[] args, PrintStream out, Path launcher) {
        String version = null; boolean setup = true;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--version") && i + 1 < args.length) version = args[++i];
            else if (args[i].equals("--no-setup")) setup = false;
            else if (args[i].equals("--token")) return newToken(launcher, out);
        }
        boolean failed = false;
        if (launcher != null) {
            // installed already: its own updater brings it up to date. It holds its own lock, keeps its kind of build and restarts its own service.
            out.println("codezaiku: ResearchZosho is installed at " + launcher + ". Asking its own updater for " + (version == null ? "the latest release" : version) + "; the library and settings stay.");
            ResearchZoshoUpdate.Answer a = ResearchZoshoUpdate.now(launcher, version, out);
            out.println("codezaiku: " + ResearchZoshoUpdate.words(a));
            failed = a.result() == SelfUpdate.Result.FAILED;
            if (setup && a.finishesAfterExit()) {
                // Windows: its helper swaps the files now that the updater has ended, and a setup started now would hold the old ones
                out.println("codezaiku: when the update has finished, in a minute or so, open a new terminal and run researchzosho setup to go on.");
                return 0;
            }
        } else {
            try {
                launcher = install(version, defaultPrefix(), System.getenv("CODEZAIKU_RESEARCHZOSHO_DOWNLOAD_BASE"), SelfUpdate.runsOnOwnRuntime(), out);
            } catch (Exception e) {
                out.println("codezaiku: " + e.getMessage());
                return 1;
            }
        }
        if (!setup) return failed ? 1 : 0;
        out.println("codezaiku: handing over to researchzosho setup");
        int rc;
        try {
            List<String> cmd = new ArrayList<>(List.of(launcher.toString(), "setup"));
            Process p = Programs.builder(null, cmd).inheritIO().start();
            rc = p.waitFor();
        } catch (Exception e) {
            out.println("codezaiku: could not start setup (" + e.getMessage() + "); run: " + launcher + " setup");
            return 1;
        }
        if (rc == 0) connect(launcher, out);
        return rc;
    }

    /** The did CodeZaiku writes to the library under. */
    static final String DID = "did:key:local-codezaiku";

    /**
     * After setup: the upgrade from CodeZaiku's own research memory to the library. A write token for
     * this program (so the chat can file runs), stored as CODEZAIKU_LIBRARIAN_TOKEN, and every question
     * the research memory has seen handed to the library's open questions, so the library knows what
     * the person has been asking and its housekeeping can pick them up.
     */
    static void connect(Path launcher, PrintStream out) {
        if (LibraryBridge.elsewhere()) {
            // the library CodeZaiku is set to use is on another computer: a sign-in made by this machine's ResearchZosho is for this
            // machine's library and would be refused there, so none is made, and the person is told which library CodeZaiku uses
            out.println("codezaiku: CodeZaiku is set to use the library at " + LibraryBridge.url() + " (CODEZAIKU_LIBRARIAN_URL), not the one just set up here.");
            out.println("           To use this one: codezaiku config unset CODEZAIKU_LIBRARIAN_URL, then codezaiku install researchzosho --token.");
            return;
        }
        if (LibraryBridge.token() == null) {
            String token = mintToken(launcher);
            if (token != null) {
                try { Config.set("CODEZAIKU_LIBRARIAN_TOKEN", token); out.println("codezaiku: the chat can file research runs (token stored as CODEZAIKU_LIBRARIAN_TOKEN)"); }
                catch (Exception e) { out.println("codezaiku: could not store the token: " + e.getMessage()); }
            } else {
                out.println("codezaiku: no write token made — filing runs from the chat needs one: researchzosho reader token " + DID);
            }
        }
        LibraryBridge.reprobe();
        handOver(out);
    }

    /** `researchzosho reader allow <did> write codezaiku`, then `reader token <did>`; the token is the last line printed. */
    static String mintToken(Path launcher) {
        try {
            run(launcher, "reader", "allow", DID, "write", "codezaiku");
            String o = run(launcher, "reader", "token", DID);
            String[] ls = o.strip().split("\\R");
            String last = ls[ls.length - 1].strip();
            return last.isEmpty() || last.contains(" ") ? null : last;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * {@code install researchzosho --token}: a new token for CodeZaiku from the ResearchZosho installed here, stored, and what the library
     * says to it then. For a library that answers but refuses CodeZaiku's token, or where none was set.
     */
    public static int newToken(Path launcher, PrintStream out) {
        if (LibraryBridge.elsewhere()) { out.println("codezaiku: the library CodeZaiku uses is at " + LibraryBridge.url() + ", on another computer, so its sign-in is made there: " + LibraryBridge.fixCommand(false)); return 1; }
        if (launcher == null) { out.println("codezaiku: ResearchZosho is not installed on this machine. " + LibraryBridge.fixCommand(false)); return 1; }
        String token = mintToken(launcher);
        if (token == null) { out.println("codezaiku: no token was made; " + launcher + " reader token " + DID + " says why"); return 1; }
        try { Config.set("CODEZAIKU_LIBRARIAN_TOKEN", token); } catch (Exception e) { out.println("codezaiku: could not store the token: " + e.getMessage()); return 1; }
        out.println("codezaiku: a new token for CodeZaiku is stored as CODEZAIKU_LIBRARIAN_TOKEN");
        LibraryBridge.reprobe();
        LibraryBridge.Seen s = LibraryBridge.seenPatiently();
        switch (s.door()) {
            case IN -> { out.println("codezaiku: the library at " + LibraryBridge.url() + " lets CodeZaiku in"); return 0; }
            case REFUSED -> { out.println("codezaiku: " + LibraryBridge.refusedLine(s.why(), true)); return 1; }
            case BUSY -> { out.println("codezaiku: " + LibraryBridge.busyLine() + "; the token is kept"); return 0; }
            default -> { out.println("codezaiku: " + s.why() + "; the token is kept for when it answers"); return 0; }
        }
    }

    /** The research memory's topics become the library's open questions; the answers stay readable here. */
    static void handOver(PrintStream out) {
        if (!LibraryBridge.answers()) {
            // the person ran the install: a library that answers and refuses CodeZaiku is said, not skipped in silence
            LibraryBridge.Seen s = LibraryBridge.seen();
            if (s.door() == LibraryBridge.Door.REFUSED) out.println("codezaiku: the research memory's questions were not handed over: " + LibraryBridge.refusedLine(s.why(), true));
            return;
        }
        LinkedHashSet<String> topics = new LinkedHashSet<>();
        for (var f : ResearchMemory.all()) if (f.topic() != null && !f.topic().isBlank()) topics.add(f.topic().strip());
        if (topics.isEmpty()) return;
        int n = 0;
        try {
            var client = LibraryBridge.client();
            for (String t : topics) { client.frontierAdd(t); n++; }
            out.println("codezaiku: " + n + " question(s) from the research memory are now on the library's open-questions list");
        } catch (Exception e) {
            out.println("codezaiku: handed over " + n + " of " + topics.size() + " research-memory questions (" + e.getMessage() + ")");
        }
    }

    private static String run(Path launcher, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(); cmd.add(launcher.toString()); cmd.addAll(List.of(args));
        Process p = Programs.builder(null, cmd).redirectErrorStream(true).start();
        String o = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", args) + ": " + o.strip());
        return o;
    }

    /**
     * `codezaiku librarian …`: the installed researchzosho command with the same arguments. Without
     * one, says how to get it; nothing of the library runs in this process.
     */
    public static int alias(String[] args, PrintStream out) {
        Path launcher = installed();
        if (launcher == null) {
            if (LibraryBridge.elsewhere()) {   // the library CodeZaiku uses is on another computer: its commands are run there
                out.println("codezaiku: ResearchZosho is not installed on this computer. The library CodeZaiku uses is at " + LibraryBridge.url() + ";");
                out.println("           run researchzosho on the computer that keeps it. `codezaiku doctor` says whether it lets CodeZaiku in.");
                return 1;
            }
            out.println("codezaiku: ResearchZosho is not installed. `codezaiku install researchzosho` fetches it and runs its setup;");
            out.println("           until then, `codezaiku research \"…\"` answers from the web and keeps what it finds in the research memory.");
            return 1;
        }
        try {
            List<String> cmd = new ArrayList<>(); cmd.add(launcher.toString()); cmd.addAll(List.of(args));
            return Programs.builder(null, cmd).inheritIO().start().waitFor();
        } catch (Exception e) {
            out.println("codezaiku: could not run " + launcher + ": " + e.getMessage());
            return 1;
        }
    }
}
