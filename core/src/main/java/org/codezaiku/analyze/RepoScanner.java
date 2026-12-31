package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.exec.Descent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic repository scanner strictly reading project files via {@link Descent} (never following
 * escaping symlinks or blocking on FIFOs). Classifies source, tests, docs, infra/CI, lockfiles, and
 * excluded artifacts; extracts compact pinned library versions from lockfiles; and discovers related
 * local repositories referenced from Compose, workspace, or build manifests.
 */
public final class RepoScanner {

    private RepoScanner() { }

    public static final int MAX_WALK_ENTRIES = 60_000;
    public static final long MAX_TEXT_FILE_BYTES = 512 * 1024L;
    public static final long MAX_LOCKFILE_BYTES = 2 * 1024 * 1024L;

    private static final Set<String> PRUNE_DIRS = Set.of(
            ".git", ".hg", ".svn", "node_modules", "build", ".gradle", "target", "dist", "out",
            "__pycache__", ".venv", "venv", ".mypy_cache", ".pytest_cache", ".ruff_cache",
            ".next", ".nuxt", ".turbo", ".idea", ".vscode", ".mvn", "coverage", "htmlcov",
            "vendor", "third_party", "Pods", "DerivedData", "bin", "obj", ".cache", "snap"
    );

    private static final Set<String> ALLOWED_DOT_DIRS = Set.of(".github", ".gitlab", ".circleci");

    private static final Set<String> SECRET_FILE_NAMES = Set.of(
            ".env", ".env.local", ".env.prod", ".env.production", ".env.staging", ".env.dev",
            "id_rsa", "id_ed25519", "id_ecdsa", "credentials.json", "service-account.json"
    );

    private static final Set<String> SECRET_EXTENSIONS = Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore");

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp", ".tiff", ".svgz",
            ".pdf", ".zip", ".tar", ".gz", ".tgz", ".bz2", ".xz", ".7z", ".rar",
            ".jar", ".war", ".ear", ".class", ".so", ".dll", ".dylib", ".exe", ".bin", ".o", ".a",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".mp3", ".mp4", ".wav", ".mov", ".avi",
            ".sqlite", ".sqlite3", ".db", ".gguf", ".onnx", ".safetensors", ".pt", ".pth", ".parquet", ".pyc"
    );

    private static final Map<String, String> CODE_EXT_LANG = Map.ofEntries(
            Map.entry(".java", "Java"), Map.entry(".kt", "Kotlin"), Map.entry(".kts", "Kotlin"),
            Map.entry(".scala", "Scala"), Map.entry(".groovy", "Groovy"),
            Map.entry(".py", "Python"), Map.entry(".pyi", "Python"),
            Map.entry(".ts", "TypeScript"), Map.entry(".tsx", "TypeScript"),
            Map.entry(".js", "JavaScript"), Map.entry(".jsx", "JavaScript"), Map.entry(".mjs", "JavaScript"), Map.entry(".cjs", "JavaScript"),
            Map.entry(".go", "Go"), Map.entry(".rs", "Rust"),
            Map.entry(".rb", "Ruby"), Map.entry(".php", "PHP"),
            Map.entry(".c", "C"), Map.entry(".h", "C"), Map.entry(".cc", "C++"), Map.entry(".cpp", "C++"), Map.entry(".hpp", "C++"),
            Map.entry(".cs", "C#"), Map.entry(".swift", "Swift"), Map.entry(".m", "Objective-C"),
            Map.entry(".sh", "Shell"), Map.entry(".bash", "Shell"), Map.entry(".zsh", "Shell"), Map.entry(".ps1", "PowerShell"),
            Map.entry(".sql", "SQL"), Map.entry(".graphql", "GraphQL"), Map.entry(".gql", "GraphQL"), Map.entry(".proto", "Protobuf"),
            Map.entry(".html", "HTML"), Map.entry(".htm", "HTML"), Map.entry(".css", "CSS"), Map.entry(".scss", "CSS"),
            Map.entry(".vue", "Vue"), Map.entry(".svelte", "Svelte"),
            Map.entry(".jinja", "Template"), Map.entry(".j2", "Template"), Map.entry(".ejs", "Template"),
            Map.entry(".hbs", "Template"), Map.entry(".handlebars", "Template"), Map.entry(".njk", "Template"),
            Map.entry(".tmpl", "Template"), Map.entry(".gotmpl", "Template"), Map.entry(".mustache", "Template"),
            Map.entry(".prisma", "Prisma")
    );

    private static final Set<String> LOCKFILE_NAMES = Set.of(
            "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "bun.lockb",
            "uv.lock", "poetry.lock", "pipfile.lock", "cargo.lock", "go.sum",
            "gradle.lockfile", "gemfile.lock", "composer.lock"
    );

    private static final Set<String> DOC_EXTENSIONS = Set.of(".md", ".mdx", ".rst", ".adoc", ".txt");

    private static final Pattern REL_PATH_REF = Pattern.compile("(?:\"|'|\\s|:|=)(\\.\\./[A-Za-z0-9._/-]+)");
    private static final Pattern GRADLE_DEP = Pattern.compile("(?:implementation|api|runtimeOnly|compileOnly)\\s*\\(\\s*\"([a-zA-Z0-9._-]+:[a-zA-Z0-9._-]+):([^\"${}]+)\"");
    private static final Pattern REQ_LINE = Pattern.compile("^([A-Za-z0-9._-]+)\\s*(?:==|>=|~=)\\s*([A-Za-z0-9._+-]+)");
    private static final Pattern GOMOD_REQ = Pattern.compile("^\\s*([a-zA-Z0-9._-]+/[a-zA-Z0-9._/-]+)\\s+(v[0-9][^\\s]+)");
    private static final Pattern CARGO_PKG = Pattern.compile("(?m)^name\\s*=\\s*\"([^\"]+)\"\\s*\\Rversion\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern UV_PKG = Pattern.compile("(?m)^name\\s*=\\s*\"([^\"]+)\"\\s*\\Rversion\\s*=\\s*\"([^\"]+)\"");

    public record ScanOutput(
            AnalyzeModel.RepoRef repo,
            List<AnalyzeModel.ScannedFile> files,
            List<AnalyzeModel.PinnedDep> pinnedDeps,
            List<AnalyzeModel.DiscoveredRepo> relatedRepos,
            List<String> limits
    ) { }

    /** Scans one repository root deterministically via {@link Descent}, honoring git visibility and user excludes. */
    public static ScanOutput scanRepo(
            Path rawRoot,
            String repoId,
            String displayName,
            String remoteUrl,
            boolean cloned,
            List<String> extraExcludes,
            boolean allowGit) {
        Path root = rawRoot.toAbsolutePath().normalize();
        String name = (displayName == null || displayName.isBlank()) ? AnalyzeGit.repoDisplayName(root.toString()) : displayName;
        String commitSha = allowGit ? AnalyzeGit.headCommit(root) : "";
        String rootCommit = allowGit ? AnalyzeGit.rootCommit(root) : "";
        String origin = (remoteUrl != null && !remoteUrl.isBlank()) ? AnalyzeGit.sanitizeUrl(remoteUrl) : (allowGit ? AnalyzeGit.originUrl(root) : "");
        AnalyzeModel.RepoRef ref = new AnalyzeModel.RepoRef(repoId, name, root.toString(), origin.isBlank() ? null : origin,
                commitSha.isBlank() ? null : commitSha, rootCommit.isBlank() ? null : rootCommit, cloned);

        Set<String> gitVisible = allowGit ? AnalyzeGit.gitVisibleFiles(root) : Set.of();
        List<String> customIgnores = new ArrayList<>();
        if (extraExcludes != null) customIgnores.addAll(extraExcludes);
        String czIgnore = Descent.textIn(root, root.resolve(".codezaikuignore"), 64 * 1024L);
        if (czIgnore != null) {
            for (String l : czIgnore.split("\\R")) {
                String t = l.strip();
                if (!t.isEmpty() && !t.startsWith("#")) customIgnores.add(t);
            }
        }

        List<Descent.Entry> entries = Descent.walkIn(root, root, dir -> shouldPruneDir(dir, root, customIgnores), MAX_WALK_ENTRIES);
        entries.sort(Comparator.comparing(e -> root.relativize(e.path()).toString().replace('\\', '/')));

        List<AnalyzeModel.ScannedFile> files = new ArrayList<>();
        List<AnalyzeModel.PinnedDep> pinned = new ArrayList<>();
        List<String> limits = new ArrayList<>();
        int generatedSkipped = 0;
        int secretSkipped = 0;
        int oversizedSkipped = 0;
        int monolithWindowed = 0;

        if (entries.size() >= MAX_WALK_ENTRIES) {
            limits.add(name + ": walk hit the " + MAX_WALK_ENTRIES + "-entry cap; use --exclude for generated/vendor trees.");
        }

        for (Descent.Entry e : entries) {
            if (!e.file()) continue; // never follow links outside or recurse into dirs
            String rel = root.relativize(e.path()).toString().replace('\\', '/');
            if (!gitVisible.isEmpty() && !gitVisible.contains(rel) && !rel.startsWith(".github/")) continue;
            if (matchesAnyExclude(rel, customIgnores)) {
                files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                continue;
            }
            String lowerName = e.path().getFileName().toString().toLowerCase(Locale.ROOT);
            String ext = extOf(lowerName);

            if (isSecretFile(lowerName, ext)) {
                secretSkipped++;
                files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                continue;
            }
            if (LOCKFILE_NAMES.contains(lowerName)) {
                files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.LOCKFILE, "", e.size(), 0));
                if (e.size() <= MAX_LOCKFILE_BYTES) {
                    String txt = Descent.textIn(root, e.path(), MAX_LOCKFILE_BYTES);
                    if (txt != null) extractLockfileDeps(repoId, rel, lowerName, txt, pinned);
                }
                continue;
            }
            if (BINARY_EXTENSIONS.contains(ext) || isGeneratedPath(rel, lowerName)) {
                if (isGeneratedPath(rel, lowerName)) generatedSkipped++;
                files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                continue;
            }
            long readCap = MAX_TEXT_FILE_BYTES;
            boolean monolithCandidate = false;
            if (e.size() > MAX_TEXT_FILE_BYTES) {
                if (e.size() <= SourceWindow.MAX_MONOLITH_FILE_BYTES && SourceWindow.isWindowablePath(rel)) {
                    readCap = SourceWindow.MAX_MONOLITH_FILE_BYTES;
                    monolithCandidate = true;
                } else {
                    oversizedSkipped++;
                    files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                    continue;
                }
            }

            AnalyzeModel.FileCategory cat = classifyFile(rel, lowerName, ext);
            String lang = languageOf(lowerName, ext);
            String txt = Descent.textIn(root, e.path(), readCap);
            if (txt == null) {
                if (monolithCandidate) oversizedSkipped++;
                files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                continue;
            }
            if (monolithCandidate) {
                if (!SourceWindow.isHandWrittenMonolith(rel, txt)) {
                    oversizedSkipped++;
                    files.add(new AnalyzeModel.ScannedFile(repoId, rel, AnalyzeModel.FileCategory.EXCLUDED, "", e.size(), 0));
                    continue;
                }
                monolithWindowed++;
            }
            int lineCount = countLines(txt);
            files.add(new AnalyzeModel.ScannedFile(repoId, rel, cat, lang, e.size(), lineCount));

            if (isManifestFile(lowerName)) {
                extractManifestDeps(repoId, rel, lowerName, txt, pinned);
            }
        }

        if (secretSkipped > 0) limits.add(name + ": " + secretSkipped + " secret/key file(s) excluded by name (never sent to models).");
        if (generatedSkipped > 0) limits.add(name + ": " + generatedSkipped + " generated/minified file(s) excluded.");
        if (oversizedSkipped > 0) limits.add(name + ": " + oversizedSkipped + " oversized/generated file(s) (>512 KB) excluded.");
        if (monolithWindowed > 0) limits.add(name + ": " + monolithWindowed + " large hand-written source file(s) (>512 KB) included via windowed reading.");

        List<AnalyzeModel.PinnedDep> dedupedDeps = dedupeDeps(pinned);
        List<AnalyzeModel.DiscoveredRepo> related = discoverRelatedRepos(root, files);
        return new ScanOutput(ref, files, dedupedDeps, related, limits);
    }

    /** Discovers related sibling repositories referenced by Compose/workspace/build manifests. */
    public static List<AnalyzeModel.DiscoveredRepo> discoverRelatedRepos(Path root, List<AnalyzeModel.ScannedFile> files) {
        Path parent = root.getParent();
        if (parent == null) return List.of();
        Map<String, AnalyzeModel.DiscoveredRepo> found = new LinkedHashMap<>();
        String selfPath = root.toAbsolutePath().normalize().toString();

        for (AnalyzeModel.ScannedFile sf : files) {
            String lower = Path.of(sf.relPath()).getFileName().toString().toLowerCase(Locale.ROOT);
            if (!(lower.contains("compose") || lower.equals("package.json") || lower.equals("pnpm-workspace.yaml")
                    || lower.startsWith("settings.gradle") || lower.equals("cargo.toml") || lower.equals("go.mod"))) {
                continue;
            }
            String txt = Descent.textIn(root, root.resolve(sf.relPath()), 128 * 1024L);
            if (txt == null) continue;
            Matcher m = REL_PATH_REF.matcher(txt);
            while (m.find()) {
                String ref = m.group(1).replaceAll("[,;)}\\]'\"]+$", "");
                try {
                    Path baseDir = root.resolve(sf.relPath()).getParent();
                    if (baseDir == null) baseDir = root;
                    Path candidate = baseDir.resolve(ref).toAbsolutePath().normalize();
                    if (candidate.toString().equals(selfPath)) continue;
                    // Walk up to sibling root directly under parent if ref pointed to a subfolder
                    Path repoCand = candidate;
                    while (repoCand.getParent() != null && !repoCand.getParent().equals(parent)) {
                        if (Descent.isFolderIn(repoCand, repoCand.resolve(".git"))) break;
                        repoCand = repoCand.getParent();
                    }
                    if (repoCand.getParent() == null || !repoCand.getParent().equals(parent)) continue;
                    if (repoCand.toString().equals(selfPath)) continue;
                    if (Descent.isFolderIn(repoCand, repoCand) && (Descent.isFolderIn(repoCand, repoCand.resolve(".git"))
                            || looksLikeCodeFolder(repoCand))) {
                        found.putIfAbsent(repoCand.toString(),
                                new AnalyzeModel.DiscoveredRepo(repoCand.getFileName().toString(), repoCand.toString(), "referenced in " + sf.relPath()));
                    }
                } catch (Exception ignored) { }
            }
        }
        return new ArrayList<>(found.values());
    }

    private static boolean looksLikeCodeFolder(Path dir) {
        return Descent.isFileIn(dir, dir.resolve("package.json"))
                || Descent.isFileIn(dir, dir.resolve("pyproject.toml"))
                || Descent.isFileIn(dir, dir.resolve("Cargo.toml"))
                || Descent.isFileIn(dir, dir.resolve("go.mod"))
                || Descent.isFileIn(dir, dir.resolve("build.gradle.kts"))
                || Descent.isFileIn(dir, dir.resolve("build.gradle"))
                || Descent.isFileIn(dir, dir.resolve("pom.xml"));
    }

    private static boolean shouldPruneDir(Path dir, Path root, List<String> excludes) {
        if (dir.equals(root)) return false;
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        if (PRUNE_DIRS.contains(name)) return true;
        if (name.startsWith(".") && !ALLOWED_DOT_DIRS.contains(name)) return true;
        String rel = root.relativize(dir).toString().replace('\\', '/');
        return matchesAnyExclude(rel, excludes);
    }

    static boolean matchesAnyExclude(String rel, List<String> excludes) {
        if (excludes == null || excludes.isEmpty()) return false;
        String norm = rel.replace('\\', '/');
        for (String raw : excludes) {
            if (raw == null || raw.isBlank()) continue;
            String p = raw.strip().replace('\\', '/');
            while (p.startsWith("./")) p = p.substring(2);
            while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            if (p.isEmpty()) continue;
            if (norm.equals(p) || norm.startsWith(p + "/") || norm.endsWith("/" + p)) return true;
            if (p.contains("*") && globMatches(p, norm)) return true;
        }
        return false;
    }

    /** Linear non-backtracking wildcard matcher supporting {@code *} and {@code **}. Pure. */
    public static boolean globMatches(String pattern, String text) {
        StringBuilder rx = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    rx.append(".*");
                    i++;
                } else {
                    rx.append("[^/]*");
                }
            } else if ("\\.^$|?+()[]{}".indexOf(c) >= 0) {
                rx.append('\\').append(c);
            } else {
                rx.append(c);
            }
        }
        rx.append("$");
        return Pattern.matches(rx.toString(), text);
    }

    static boolean isSecretFile(String lowerName, String ext) {
        if (SECRET_FILE_NAMES.contains(lowerName)) return true;
        if (lowerName.startsWith(".env.") && !lowerName.endsWith(".example") && !lowerName.endsWith(".sample") && !lowerName.endsWith(".template")) {
            return true;
        }
        return SECRET_EXTENSIONS.contains(ext);
    }

    static boolean isGeneratedPath(String rel, String lowerName) {
        return lowerName.endsWith(".min.js") || lowerName.endsWith(".min.css") || lowerName.endsWith(".bundle.js")
                || lowerName.endsWith(".map") || lowerName.endsWith(".pb.go") || lowerName.endsWith("_pb2.py")
                || rel.contains("/generated/") || rel.startsWith("generated/");
    }

    static AnalyzeModel.FileCategory classifyFile(String rel, String lowerName, String ext) {
        if (isTestPath(rel, lowerName)) return AnalyzeModel.FileCategory.TEST;
        if (isInfraPath(rel, lowerName)) return AnalyzeModel.FileCategory.INFRA;
        if (DOC_EXTENSIONS.contains(ext) || lowerName.equals("readme") || lowerName.equals("license") || lowerName.equals("changelog")) {
            return AnalyzeModel.FileCategory.DOC;
        }
        if (CODE_EXT_LANG.containsKey(ext) || lowerName.equals("makefile") || lowerName.equals("justfile")) {
            return AnalyzeModel.FileCategory.CODE;
        }
        if (ext.equals(".json") || ext.equals(".json5") || ext.equals(".yaml") || ext.equals(".yml")
                || ext.equals(".toml") || ext.equals(".xml") || ext.equals(".properties") || ext.equals(".ini") || ext.equals(".cfg") || ext.equals(".conf")) {
            return AnalyzeModel.FileCategory.CONFIG;
        }
        return AnalyzeModel.FileCategory.EXCLUDED;
    }

    public static boolean isTestPath(String rel, String lowerName) {
        String low = rel.toLowerCase(Locale.ROOT);
        return low.startsWith("test/") || low.startsWith("tests/") || low.startsWith("spec/")
                || low.contains("/test/") || low.contains("/tests/") || low.contains("/__tests__/") || low.contains("/spec/")
                || lowerName.startsWith("test_") || lowerName.endsWith("_test.go") || lowerName.endsWith("_test.py")
                || lowerName.endsWith("_test.rs") || lowerName.endsWith("test.java") || lowerName.endsWith("tests.java")
                || lowerName.endsWith(".test.ts") || lowerName.endsWith(".test.tsx") || lowerName.endsWith(".test.js")
                || lowerName.endsWith(".spec.ts") || lowerName.endsWith(".spec.tsx") || lowerName.endsWith(".spec.js");
    }

    static boolean isInfraPath(String rel, String lowerName) {
        String low = rel.toLowerCase(Locale.ROOT);
        return lowerName.equals("dockerfile") || lowerName.startsWith("dockerfile.")
                || lowerName.contains("docker-compose") || lowerName.equals("compose.yml") || lowerName.equals("compose.yaml")
                || low.startsWith(".github/workflows/") || low.startsWith("k8s/") || low.startsWith("helm/")
                || low.startsWith("deploy/") || low.startsWith("infra/") || low.startsWith("terraform/")
                || lowerName.endsWith(".tf") || lowerName.endsWith(".service");
    }

    static boolean isManifestFile(String lowerName) {
        return lowerName.equals("package.json") || lowerName.equals("build.gradle.kts") || lowerName.equals("build.gradle")
                || lowerName.equals("pyproject.toml") || lowerName.equals("requirements.txt") || lowerName.equals("go.mod")
                || lowerName.equals("cargo.toml") || lowerName.equals("pom.xml");
    }

    static String languageOf(String lowerName, String ext) {
        if (lowerName.equals("dockerfile") || lowerName.startsWith("dockerfile.")) return "Docker";
        if (lowerName.equals("makefile")) return "Make";
        return CODE_EXT_LANG.getOrDefault(ext, ext.isEmpty() ? "" : ext.substring(1).toUpperCase(Locale.ROOT));
    }

    static String extOf(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot >= 0 ? lowerName.substring(dot) : "";
    }

    static int countLines(String text) {
        if (text == null || text.isEmpty()) return 0;
        int lines = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') lines++;
        return lines;
    }

    static void extractManifestDeps(String repoId, String rel, String lowerName, String txt, List<AnalyzeModel.PinnedDep> out) {
        if (lowerName.equals("package.json")) {
            try {
                JsonNode root = AnalyzeModel.COMPACT_JSON.readTree(txt);
                for (String sec : new String[]{"dependencies", "devDependencies"}) {
                    JsonNode obj = root.path(sec);
                    if (obj.isObject()) {
                        obj.fields().forEachRemaining(e -> out.add(new AnalyzeModel.PinnedDep(repoId, e.getKey(), e.getValue().asText(""), rel, "npm")));
                    }
                }
            } catch (Exception ignored) { }
        } else if (lowerName.equals("build.gradle.kts") || lowerName.equals("build.gradle")) {
            Matcher m = GRADLE_DEP.matcher(txt);
            while (m.find()) out.add(new AnalyzeModel.PinnedDep(repoId, m.group(1), m.group(2), rel, "gradle"));
        } else if (lowerName.equals("requirements.txt")) {
            for (String l : txt.split("\\R")) {
                Matcher m = REQ_LINE.matcher(l.strip());
                if (m.find()) out.add(new AnalyzeModel.PinnedDep(repoId, m.group(1), m.group(2), rel, "pypi"));
            }
        } else if (lowerName.equals("go.mod")) {
            for (String l : txt.split("\\R")) {
                Matcher m = GOMOD_REQ.matcher(l);
                if (m.find()) out.add(new AnalyzeModel.PinnedDep(repoId, m.group(1), m.group(2), rel, "go"));
            }
        }
    }

    static void extractLockfileDeps(String repoId, String rel, String lowerName, String txt, List<AnalyzeModel.PinnedDep> out) {
        int cap = 120;
        int added = 0;
        if (lowerName.equals("uv.lock") || lowerName.equals("poetry.lock")) {
            Matcher m = UV_PKG.matcher(txt);
            while (m.find() && added++ < cap) {
                out.add(new AnalyzeModel.PinnedDep(repoId, m.group(1), m.group(2), rel, "pypi"));
            }
        } else if (lowerName.equals("cargo.lock")) {
            Matcher m = CARGO_PKG.matcher(txt);
            while (m.find() && added++ < cap) {
                out.add(new AnalyzeModel.PinnedDep(repoId, m.group(1), m.group(2), rel, "cargo"));
            }
        } else if (lowerName.equals("package-lock.json")) {
            try {
                JsonNode pkgs = AnalyzeModel.COMPACT_JSON.readTree(txt).path("packages");
                if (pkgs.isObject()) {
                    var it = pkgs.fields();
                    while (it.hasNext() && added < cap) {
                        var e = it.next();
                        if (!e.getKey().startsWith("node_modules/")) continue;
                        String pkgName = e.getKey().substring("node_modules/".length());
                        if (pkgName.contains("node_modules/")) continue;
                        String ver = e.getValue().path("version").asText("");
                        if (!ver.isEmpty()) {
                            out.add(new AnalyzeModel.PinnedDep(repoId, pkgName, ver, rel, "npm"));
                            added++;
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    private static List<AnalyzeModel.PinnedDep> dedupeDeps(List<AnalyzeModel.PinnedDep> raw) {
        Map<String, AnalyzeModel.PinnedDep> byKey = new LinkedHashMap<>();
        for (AnalyzeModel.PinnedDep d : raw) {
            String k = d.repoId() + "|" + d.ecosystem() + "|" + d.name().toLowerCase(Locale.ROOT);
            // Prefer exact lockfile version over loose manifest range
            AnalyzeModel.PinnedDep prev = byKey.get(k);
            if (prev == null || (prev.sourceFile() != null && !prev.sourceFile().contains("lock") && d.sourceFile() != null && d.sourceFile().contains("lock"))) {
                byKey.put(k, d);
            }
        }
        return new ArrayList<>(byKey.values());
    }
}
