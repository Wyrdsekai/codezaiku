package org.codezaiku.analyze;

import org.codezaiku.Config;
import org.codezaiku.exec.Programs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The single git subprocess boundary for {@code org.codezaiku.analyze}. Every git invocation goes
 * through {@link Programs#builder} with hooks disabled, symlinks disabled on untrusted clones,
 * interactive prompts off, and bounded output/time limits.
 *
 * <p>All parsers ({@link #parseLogOutput}, {@link #parseBlameEpoch}, {@link #isGitUrl},
 * {@link #canonicalUrlSlug}) are pure functions testable in Tier 1 without spawning git.
 */
public final class AnalyzeGit {

    private AnalyzeGit() { }

    public static final int MAX_COMMITS = 5000;
    private static final int MAX_OUTPUT_BYTES = 16 * 1024 * 1024;
    private static final Pattern REVERT_MSG = Pattern.compile("(?i)^(?:revert\\b|rollback\\b|backout\\b)");
    private static final Pattern URL_HTTPS = Pattern.compile("^https://[^\\s]+$");
    private static final Pattern URL_SSH = Pattern.compile(
            "^(?:ssh://(?:[A-Za-z0-9_][A-Za-z0-9._-]*@)?[A-Za-z0-9][A-Za-z0-9._-]*(?::\\d{1,5})?/[^\\s]+|[A-Za-z0-9_][A-Za-z0-9._-]*@[A-Za-z0-9][A-Za-z0-9._-]*:[^\\s-]+[^\\s]*)$");
    private static final Pattern COMMIT_SHA = Pattern.compile("^[0-9a-fA-F]{7,64}$");
    private static final Pattern BLAME_TIME = Pattern.compile("(?m)^author-time\\s+(\\d+)\\s*$");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final ConcurrentHashMap<String, Object> CLONE_LOCKS = new ConcurrentHashMap<>();

    /** Result of a bounded git command. */
    public record CmdOut(int exitCode, String stdout, String stderr) {
        public boolean ok() { return exitCode == 0; }
    }

    /** True when {@code input} is a safe remote git URL (HTTPS or SSH; never {@code file://}, plaintext {@code http://}, or leading-dash options). */
    public static boolean isGitUrl(String input) {
        if (input == null || input.isBlank()) return false;
        String s = input.strip();
        String low = s.toLowerCase(Locale.ROOT);
        if (low.startsWith("file://") || low.startsWith("ext::") || s.startsWith("-")) return false;
        if (URL_HTTPS.matcher(s).matches()) {
            try {
                URI u = URI.create(s);
                String host = u.getHost();
                return host != null && !host.isBlank() && !host.startsWith("-");
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return URL_SSH.matcher(s).matches();
    }

    /** Strips any embedded {@code user[:pass]@} credentials from a remote URL before storing, logging, or slugifying. Pure. */
    public static String sanitizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        String s = rawUrl.strip();
        if (s.startsWith("https://") || s.startsWith("http://") || s.startsWith("ssh://")) {
            int schemeEnd = s.indexOf("://") + 3;
            int pathStart = s.indexOf('/', schemeEnd);
            String auth = pathStart < 0 ? s.substring(schemeEnd) : s.substring(schemeEnd, pathStart);
            int at = auth.lastIndexOf('@');
            if (at >= 0) {
                return s.substring(0, schemeEnd) + auth.substring(at + 1) + (pathStart < 0 ? "" : s.substring(pathStart));
            }
            return s;
        }
        // SCP-style git@host:org/repo -> strip any :password before @
        int at = s.indexOf('@');
        int colon = s.indexOf(':');
        if (at > 0 && colon > 0 && colon < at) {
            return s.substring(0, colon) + s.substring(at);
        }
        return s;
    }

    /** Normalizes a remote git URL (with credentials stripped) to a safe lowercase slug for clone cache folders. Pure. */
    public static String canonicalUrlSlug(String rawUrl) {
        String cleanUrl = sanitizeUrl(rawUrl);
        String s = cleanUrl.replaceAll("^https?://", "").replaceAll("^ssh://", "");
        s = s.replaceAll("^[^@/]+@", "");
        s = s.replace(':', '/');
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        String clean = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("-+", "-");
        if (clean.length() > 60) clean = clean.substring(clean.length() - 60);
        clean = clean.replaceAll("^-+|-+$", "");
        if (clean.isEmpty()) clean = "repo";
        return clean + "-" + shortSha(cleanUrl);
    }

    /** Human-readable repo name derived from a remote URL or local folder path. Pure. */
    public static String repoDisplayName(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) return "repo";
        String s = pathOrUrl.strip().replace('\\', '/');
        while (s.endsWith("/") && s.length() > 1) s = s.substring(0, s.length() - 1);
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf(':'));
        String tail = slash >= 0 && slash + 1 < s.length() ? s.substring(slash + 1) : s;
        if (tail.endsWith(".git") && tail.length() > 4) tail = tail.substring(0, tail.length() - 4);
        return tail.isBlank() ? "repo" : tail;
    }

    /** Short deterministic 12-hex SHA-256 prefix for opaque IDs and slugs. Pure. */
    public static String shortSha(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.ROOT, "%02x", d[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Runs git via {@link Programs#builder} with hooks, fsmonitor, symlinks, external diff, and unsafe
     * protocols disabled, UTF-8 unquoted paths enabled, interactive prompts off, and bounded output/time limits.
     */
    public static CmdOut run(Path workDir, int timeoutSeconds, List<String> args) throws IOException {
        List<String> cmd = new ArrayList<>(args.size() + 20);
        cmd.add("git");
        cmd.add("-c"); cmd.add("core.hooksPath=" + (WINDOWS ? "NUL" : "/dev/null"));
        cmd.add("-c"); cmd.add("core.fsmonitor=false");
        cmd.add("-c"); cmd.add("core.symlinks=false");
        cmd.add("-c"); cmd.add("core.quotePath=false");
        cmd.add("-c"); cmd.add("diff.external=");
        cmd.add("-c"); cmd.add("protocol.allow=never");
        cmd.add("-c"); cmd.add("protocol.https.allow=always");
        cmd.add("-c"); cmd.add("protocol.ssh.allow=always");
        if (workDir != null) {
            cmd.add("-C");
            cmd.add(workDir.toAbsolutePath().normalize().toString());
        }
        cmd.addAll(args);

        ProcessBuilder pb = Programs.builder(null, cmd);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_PAGER", "cat");
        pb.environment().putIfAbsent("GIT_SSH_COMMAND", "ssh -o BatchMode=yes");
        Process p = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = Thread.ofVirtual().start(() -> drainBounded(p.getInputStream(), outBuf));
        Thread tErr = Thread.ofVirtual().start(() -> drainBounded(p.getErrorStream(), errBuf));
        boolean finished;
        try {
            finished = p.waitFor(Math.max(5, timeoutSeconds), TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(3, TimeUnit.SECONDS);
            }
            tOut.join(2000);
            tErr.join(2000);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("git command interrupted");
        }
        int code = finished ? p.exitValue() : 124;
        return new CmdOut(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream dst) {
        byte[] buf = new byte[8192];
        int total = 0;
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buf)) >= 0) {
                if (total < MAX_OUTPUT_BYTES) {
                    int keep = Math.min(n, MAX_OUTPUT_BYTES - total);
                    dst.write(buf, 0, keep);
                    total += keep;
                }
            }
        } catch (IOException ignored) { }
    }

    /** Rejects loopback, link-local, and cloud-metadata hosts for HTTPS clones to prevent SSRF. */
    private static void verifySafeCloneHost(String url) throws IOException {
        if (!url.startsWith("https://")) return;
        try {
            String host = URI.create(url).getHost();
            if (host == null || host.isBlank()) throw new IOException("Invalid clone URL host");
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isAnyLocalAddress()) {
                    throw new IOException("Refusing to clone from loopback/link-local address: " + host);
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid clone URL", e);
        }
    }

    /**
     * Safely clones or updates a remote git URL into {@code ~/.codezaiku/analysis/clones/<slug>}.
     * Disables hooks, fsmonitor, symlinks, and unsafe protocols; serializes concurrent clones per slug.
     */
    public static Path cloneOrFetch(String url) throws IOException {
        if (!isGitUrl(url)) throw new IllegalArgumentException("Unsupported git URL: " + sanitizeUrl(url));
        String trimmed = url.strip();
        verifySafeCloneHost(trimmed);
        Path clonesDir = Config.home().resolve("analysis").resolve("clones");
        Files.createDirectories(clonesDir);
        String slug = canonicalUrlSlug(trimmed);
        Path target = clonesDir.resolve(slug).toAbsolutePath().normalize();
        if (!target.startsWith(clonesDir.toAbsolutePath().normalize())) {
            throw new IOException("Refused invalid clone target");
        }
        Object lock = CLONE_LOCKS.computeIfAbsent(slug, k -> new Object());
        synchronized (lock) {
            if (Files.isDirectory(target.resolve(".git"))) {
                CmdOut fetch = run(target, 120, List.of("fetch", "--all", "--prune", "--quiet"));
                if (fetch.ok()) {
                    CmdOut pull = run(target, 30, List.of("pull", "--ff-only", "--quiet"));
                    if (!pull.ok()) {
                        // Managed read-only clone: follow upstream even across force-pushes
                        run(target, 30, List.of("reset", "--hard", "FETCH_HEAD"));
                    }
                }
                return target;
            }
            CmdOut clone = run(null, 300, List.of(
                    "clone",
                    "--no-recurse-submodules",
                    "--",
                    trimmed,
                    target.toString()));
            if (!clone.ok()) {
                throw new IOException("git clone failed for " + sanitizeUrl(trimmed) + ": " + clone.stderr().strip());
            }
            return target;
        }
    }

    public static String headCommit(Path repoRoot) {
        try {
            CmdOut o = run(repoRoot, 10, List.of("rev-parse", "HEAD"));
            return o.ok() ? o.stdout().strip() : "";
        } catch (IOException e) { return ""; }
    }

    public static String rootCommit(Path repoRoot) {
        try {
            CmdOut o = run(repoRoot, 10, List.of("rev-list", "--max-parents=0", "HEAD"));
            if (!o.ok()) return "";
            String[] lines = o.stdout().strip().split("\\R");
            return lines.length > 0 ? lines[0].strip() : "";
        } catch (IOException e) { return ""; }
    }

    public static String originUrl(Path repoRoot) {
        try {
            CmdOut o = run(repoRoot, 10, List.of("remote", "get-url", "origin"));
            return o.ok() ? sanitizeUrl(o.stdout().strip()) : "";
        } catch (IOException e) { return ""; }
    }

    /** Files tracked or untracked-but-not-ignored by git, or empty if not a git repo. */
    public static Set<String> gitVisibleFiles(Path repoRoot) {
        try {
            CmdOut o = run(repoRoot, 20, List.of("ls-files", "-co", "--exclude-standard", "-z"));
            if (!o.ok()) return Set.of();
            Set<String> out = new LinkedHashSet<>();
            for (String part : o.stdout().split("\0")) {
                if (!part.isEmpty()) out.add(part.replace('\\', '/'));
            }
            return out;
        } catch (IOException e) { return Set.of(); }
    }

    /** Commits count and changed files between {@code fromSha} and {@code HEAD}, plus dirty working-tree paths. */
    public record Freshness(boolean gitRepo, String headSha, int commitsBehind, Set<String> changedFiles, Set<String> dirtyFiles) {
        public boolean current() { return commitsBehind == 0 && changedFiles.isEmpty() && dirtyFiles.isEmpty(); }
        public Set<String> allTouched() {
            Set<String> all = new LinkedHashSet<>(changedFiles);
            all.addAll(dirtyFiles);
            return all;
        }
    }

    public static Freshness freshness(Path repoRoot, String snapshotCommitSha) {
        String head = headCommit(repoRoot);
        if (head.isEmpty()) return new Freshness(false, "", 0, Set.of(), Set.of());
        int behind = 0;
        Set<String> changed = new LinkedHashSet<>();
        if (snapshotCommitSha != null && COMMIT_SHA.matcher(snapshotCommitSha.strip()).matches()
                && !snapshotCommitSha.strip().equals(head)) {
            String safeSha = snapshotCommitSha.strip();
            try {
                CmdOut cnt = run(repoRoot, 10, List.of("rev-list", "--count", "--end-of-options", safeSha + "..HEAD"));
                if (cnt.ok()) behind = Integer.parseInt(cnt.stdout().strip());
            } catch (Exception ignored) { }
            try {
                CmdOut diff = run(repoRoot, 15, List.of("diff", "--name-only", "--end-of-options", safeSha + "..HEAD"));
                if (diff.ok()) {
                    for (String l : diff.stdout().split("\\R")) {
                        if (!l.isBlank()) changed.add(l.strip().replace('\\', '/'));
                    }
                }
            } catch (IOException ignored) { }
        }
        Set<String> dirty = new LinkedHashSet<>();
        try {
            CmdOut st = run(repoRoot, 10, List.of("status", "--porcelain", "-uall"));
            if (st.ok()) {
                for (String l : st.stdout().split("\\R")) {
                    if (l.length() > 3) {
                        String p = l.substring(3).strip();
                        int arrow = p.indexOf(" -> ");
                        if (arrow >= 0) p = p.substring(arrow + 4).strip();
                        if (p.startsWith("\"") && p.endsWith("\"") && p.length() >= 2) p = p.substring(1, p.length() - 1);
                        String norm = p.replace('\\', '/');
                        if (!norm.isEmpty() && !isInternalMetadataPath(norm)) dirty.add(norm);
                    }
                }
            }
        } catch (IOException ignored) { }
        return new Freshness(true, head, behind, changed, dirty);
    }

    /** CodeZaiku's own per-project state files (e.g. {@code .codezaiku/project-id}) are not source edits. */
    static boolean isInternalMetadataPath(String relPath) {
        if (relPath == null) return false;
        String p = relPath.replace('\\', '/');
        while (p.startsWith("./")) p = p.substring(2);
        return p.equals(".codezaiku") || p.startsWith(".codezaiku/")
                || p.equals(".codeplane") || p.startsWith(".codeplane/");
    }

    /**
     * Reads up to {@link #MAX_COMMITS} commits with numstat for behavioral git analytics.
     * Author emails are immediately hashed to opaque keys so analytics never stores PII.
     */
    public static List<AnalyzeModel.GitCommitEvent> readHistory(Path repoRoot, int maxCommits) {
        int cap = Math.min(MAX_COMMITS, Math.max(1, maxCommits));
        try {
            CmdOut o = run(repoRoot, 60, List.of(
                    "log",
                    "--no-merges",
                    "-n", Integer.toString(cap),
                    "--format=@@@%H|%at|%ae|%s",
                    "--numstat"));
            if (!o.ok()) return List.of();
            return parseLogOutput(o.stdout());
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Pure parser for {@code git log --no-merges --format=@@@%H|%at|%ae|%s --numstat}. */
    public static List<AnalyzeModel.GitCommitEvent> parseLogOutput(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<AnalyzeModel.GitCommitEvent> events = new ArrayList<>();
        String sha = null;
        long ms = 0;
        String authorKey = "";
        boolean revert = false;
        Set<String> files = new LinkedHashSet<>();
        int added = 0;
        int deleted = 0;

        for (String line : raw.split("\\R")) {
            if (line.startsWith("@@@")) {
                if (sha != null) {
                    events.add(new AnalyzeModel.GitCommitEvent(sha, ms, authorKey, revert, List.copyOf(files), added, deleted));
                }
                String[] parts = line.substring(3).split("\\|", 4);
                sha = parts.length > 0 ? parts[0].strip() : "";
                long sec = 0;
                if (parts.length > 1) {
                    try { sec = Long.parseLong(parts[1].strip()); } catch (NumberFormatException ignored) { }
                }
                ms = sec * 1000L;
                String email = parts.length > 2 ? parts[2].strip().toLowerCase(Locale.ROOT) : "";
                authorKey = email.isEmpty() ? "anon" : "a_" + shortSha(email);
                String subj = parts.length > 3 ? parts[3].strip() : "";
                revert = REVERT_MSG.matcher(subj).find();
                files = new LinkedHashSet<>();
                added = 0;
                deleted = 0;
            } else if (sha != null && !line.isBlank()) {
                String[] cols = line.split("\t", 3);
                if (cols.length == 3) {
                    if (!"-".equals(cols[0])) {
                        try { added += Integer.parseInt(cols[0].strip()); } catch (NumberFormatException ignored) { }
                    }
                    if (!"-".equals(cols[1])) {
                        try { deleted += Integer.parseInt(cols[1].strip()); } catch (NumberFormatException ignored) { }
                    }
                    String path = normalizeRenamePath(cols[2].strip());
                    if (!path.isEmpty()) files.add(path);
                }
            }
        }
        if (sha != null) {
            events.add(new AnalyzeModel.GitCommitEvent(sha, ms, authorKey, revert, List.copyOf(files), added, deleted));
        }
        return events;
    }

    /** Handles git rename syntax ({@code a/{old => new}/b} or {@code old => new}) cleanly. Pure. */
    static String normalizeRenamePath(String raw) {
        String p = raw.replace('\\', '/');
        if (p.contains("{") && p.contains(" => ") && p.contains("}")) {
            int open = p.indexOf('{');
            int arrow = p.indexOf(" => ", open);
            int close = p.indexOf('}', arrow);
            if (open >= 0 && arrow > open && close > arrow) {
                String prefix = p.substring(0, open);
                String newMid = p.substring(arrow + 4, close);
                String suffix = p.substring(close + 1);
                p = (prefix + newMid + suffix).replace("//", "/");
            }
        } else if (p.contains(" => ")) {
            p = p.substring(p.indexOf(" => ") + 4).strip();
        }
        while (p.startsWith("./")) p = p.substring(2);
        return p;
    }

    /**
     * Looks up commit timestamps (epoch ms) for specific line numbers of one file via bounded
     * {@code git blame --line-porcelain}, capped to avoid slowness on huge files.
     */
    public static Map<Integer, Long> blameLineEpochs(Path repoRoot, String relPath, List<Integer> lines) {
        Map<Integer, Long> out = new LinkedHashMap<>();
        if (lines == null || lines.isEmpty()) return out;
        List<String> args = new ArrayList<>();
        args.add("blame");
        args.add("--line-porcelain");
        int count = 0;
        for (int ln : lines) {
            if (ln <= 0) continue;
            args.add("-L");
            args.add(ln + "," + ln);
            if (++count >= 25) break;
        }
        if (count == 0) return out;
        args.add("--");
        args.add(relPath);
        try {
            CmdOut o = run(repoRoot, 15, args);
            if (!o.ok()) return out;
            List<Long> epochs = parseBlameEpochs(o.stdout());
            int idx = 0;
            for (int ln : lines) {
                if (ln <= 0) continue;
                if (idx >= epochs.size()) break;
                out.put(ln, epochs.get(idx++));
            }
        } catch (IOException ignored) { }
        return out;
    }

    /** Extracts {@code author-time} epoch milliseconds in order from porcelain blame output. Pure. */
    public static List<Long> parseBlameEpochs(String raw) {
        List<Long> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        Matcher m = BLAME_TIME.matcher(raw);
        while (m.find()) {
            try { out.add(Long.parseLong(m.group(1)) * 1000L); } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    /** Reads concise recent git log summaries (bounded for LLM history/why context). */
    public static String recentCommitSummaries(Path repoRoot, int maxCommits) {
        try {
            CmdOut o = run(repoRoot, 20, List.of(
                    "log",
                    "-n", Integer.toString(Math.min(200, Math.max(1, maxCommits))),
                    "--date=short",
                    "--format=%h %ad %s",
                    "--stat=80,60"));
            return o.ok() ? o.stdout() : "";
        } catch (IOException e) { return ""; }
    }
}
