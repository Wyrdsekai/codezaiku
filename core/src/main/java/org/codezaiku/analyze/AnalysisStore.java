package org.codezaiku.analyze;

import org.codezaiku.Config;
import org.codezaiku.exec.RulePaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Local-first storage for {@code codezaiku analyze} under {@code ~/.codezaiku/analysis/<workspace-id>/}.
 * Never writes inside target repositories (only under CodeZaiku's own home folder, owner-only 0700/0600
 * where POSIX permissions are supported, atomic temp-to-final writes).
 *
 * <pre>
 * ~/.codezaiku/analysis/
 *   &lt;workspace-id&gt;/
 *     workspace.json
 *     snapshots/
 *       &lt;snapshot-id&gt;/
 *         base/
 *           snapshot.json        (complete structured snapshot)
 *           manifest.json        (lightweight summary for fast status/lookup)
 *         lenses/
 *           &lt;lens-slug&gt;.json     (persistent follow-up Focus Lenses)
 *         exports/
 *           briefing.html
 *           briefing.md
 *           briefing.json
 *     runs/
 *       &lt;run-id&gt;/                (resumable step checkpoints for interrupted LLM reads)
 * </pre>
 */
public final class AnalysisStore {

    private AnalysisStore() { }

    private static final DateTimeFormatter SNAP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final Set<String> WIN_RESERVED = Set.of(
            "con", "prn", "aux", "nul", "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    public static Path rootDir() {
        return Config.home().resolve("analysis").toAbsolutePath().normalize();
    }

    public static Path workspaceDir(String workspaceId) {
        return rootDir().resolve(safeId(workspaceId));
    }

    public static Path snapshotDir(String workspaceId, String snapshotId) {
        return workspaceDir(workspaceId).resolve("snapshots").resolve(safeId(snapshotId));
    }

    public static Path runCheckpointDir(String workspaceId, String runId) {
        return workspaceDir(workspaceId).resolve("runs").resolve(safeId(runId));
    }

    /** Stable workspace ID from sorted canonical repo identities (root commit SHA + remote URL, or normalized path). Pure. */
    public static String workspaceIdFor(List<AnalyzeModel.RepoRef> repos) {
        List<String> keys = new ArrayList<>();
        for (AnalyzeModel.RepoRef r : repos) {
            boolean hasRoot = r.rootCommitSha() != null && !r.rootCommitSha().isBlank();
            boolean hasUrl = r.remoteUrl() != null && !r.remoteUrl().isBlank();
            if (hasRoot && hasUrl) keys.add("git:" + r.rootCommitSha() + ":" + AnalyzeGit.canonicalUrlSlug(r.remoteUrl()));
            else if (hasRoot) keys.add("git:" + r.rootCommitSha());
            else if (hasUrl) keys.add("url:" + AnalyzeGit.canonicalUrlSlug(r.remoteUrl()));
            else keys.add("path:" + Path.of(r.rootPath()).toAbsolutePath().normalize());
        }
        keys.sort(Comparator.naturalOrder());
        String label = repos.isEmpty() ? "workspace" : slugify(repos.get(0).name());
        return label + "-" + AnalyzeGit.shortSha(String.join("|", keys));
    }

    public static String newSnapshotId(long epochMs) {
        return "snap-" + SNAP_FMT.format(Instant.ofEpochMilli(epochMs)) + "-" + AnalyzeGit.shortSha(Long.toString(epochMs) + System.nanoTime()).substring(0, 6);
    }

    public static String slugify(String raw) {
        if (raw == null || raw.isBlank()) return "lens";
        String s = raw.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (s.length() > 42) s = s.substring(0, 42).replaceAll("-+$", "");
        return s.isEmpty() ? "lens" : s;
    }

    static String safeId(String raw) {
        String s = raw == null ? "" : raw.strip().replaceAll("[^a-zA-Z0-9._-]", "_");
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.length() > 120) s = s.substring(0, 120);
        String base = s.contains(".") ? s.substring(0, s.indexOf('.')) : s;
        if (s.isEmpty() || s.equals(".") || s.equals("..") || WIN_RESERVED.contains(base.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Invalid analysis identifier: " + raw);
        }
        return s;
    }

    private static final int SNAPSHOT_CACHE_MAX = 12;
    private record CachedSnap(long snapMtimeMs, long lensesMtimeMs, AnalyzeModel.AnalysisSnapshot snapshot) { }
    private static final Map<String, CachedSnap> SNAPSHOT_CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedSnap> eldest) {
            return size() > SNAPSHOT_CACHE_MAX;
        }
    };

    private static String cacheKey(String wsId, String snapId) {
        return rootDir() + "\u0000" + wsId + "\u0000" + snapId;
    }

    private static void evictCache(String wsId, String snapId) {
        synchronized (SNAPSHOT_CACHE) {
            SNAPSHOT_CACHE.remove(cacheKey(wsId, snapId));
        }
    }

    private static long mtimeMs(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return -1L;
        }
    }

    /** Saves a complete snapshot + manifest and updates {@code workspace.json}. */
    public static void saveSnapshot(AnalyzeModel.WorkspaceConfig workspace, AnalyzeModel.AnalysisSnapshot snapshot) throws IOException {
        String wsId = workspace.workspaceId();
        String snapId = snapshot.manifest().snapshotId();
        Path baseDir = snapshotDir(wsId, snapId).resolve("base");
        Path lensesDir = snapshotDir(wsId, snapId).resolve("lenses");
        mkdirsPrivate(baseDir);
        mkdirsPrivate(lensesDir);

        writeAtomic(baseDir.resolve("manifest.json"), AnalyzeModel.JSON.writeValueAsString(snapshot.manifest()));
        writeAtomic(baseDir.resolve("snapshot.json"), AnalyzeModel.JSON.writeValueAsString(snapshot));

        if (snapshot.lenses() != null) {
            for (AnalyzeModel.FocusLens lens : snapshot.lenses()) {
                writeAtomic(lensesDir.resolve(safeId(lens.slug()) + ".json"), AnalyzeModel.JSON.writeValueAsString(lens));
            }
        }

        AnalyzeModel.WorkspaceConfig updatedWs = new AnalyzeModel.WorkspaceConfig(
                wsId, workspace.name(), workspace.repos(), workspace.excludes(), snapId, snapshot.manifest().createdMs());
        writeAtomic(workspaceDir(wsId).resolve("workspace.json"), AnalyzeModel.JSON.writeValueAsString(updatedWs));
        evictCache(wsId, snapId);
    }

    /** Persists or replaces one Focus Lens on an existing snapshot without altering the base reading. */
    public static synchronized AnalyzeModel.AnalysisSnapshot saveLens(String workspaceId, String snapshotId, AnalyzeModel.FocusLens lens) throws IOException {
        Path lensesDir = snapshotDir(workspaceId, snapshotId).resolve("lenses");
        mkdirsPrivate(lensesDir);
        writeAtomic(lensesDir.resolve(safeId(lens.slug()) + ".json"), AnalyzeModel.JSON.writeValueAsString(lens));
        evictCache(workspaceId, snapshotId);
        AnalyzeModel.AnalysisSnapshot snap = loadSnapshot(workspaceId, snapshotId);
        if (snap != null) {
            Path baseDir = snapshotDir(workspaceId, snapshotId).resolve("base");
            writeAtomic(baseDir.resolve("manifest.json"), AnalyzeModel.JSON.writeValueAsString(snap.manifest()));
        }
        return snap;
    }

    /** Saves an exported file (HTML/MD/JSON) into the snapshot's {@code exports/} folder. */
    public static Path saveExport(String workspaceId, String snapshotId, String filename, String content) throws IOException {
        Path expDir = snapshotDir(workspaceId, snapshotId).resolve("exports");
        mkdirsPrivate(expDir);
        Path target = expDir.resolve(safeId(filename));
        writeAtomic(target, content);
        return target;
    }

    /**
     * Persists a Clean-Room Rebuild Specification ({@code spec/rebuild-spec.json}), its master Markdown export
     * ({@code exports/REBUILD_SPEC.md}), JSON export ({@code exports/rebuild-spec.json}), and per-milestone
     * task files ({@code exports/milestones/M01-*.md}) atomically under the snapshot directory.
     */
    public static Path saveRebuildSpec(
            String workspaceId,
            String snapshotId,
            RebuildSpec.SpecDocument spec,
            String markdown,
            Map<String, String> milestoneFiles) throws IOException {
        Path specDir = snapshotDir(workspaceId, snapshotId).resolve("spec");
        mkdirsPrivate(specDir);
        String json = AnalyzeModel.JSON.writeValueAsString(spec);
        writeAtomic(specDir.resolve("rebuild-spec.json"), json);
        Path mdFile = saveExport(workspaceId, snapshotId, "REBUILD_SPEC.md", markdown);
        saveExport(workspaceId, snapshotId, "rebuild-spec.json", json);
        if (milestoneFiles != null && !milestoneFiles.isEmpty()) {
            Path msDir = snapshotDir(workspaceId, snapshotId).resolve("exports").resolve("milestones");
            mkdirsPrivate(msDir);
            for (Map.Entry<String, String> e : milestoneFiles.entrySet()) {
                writeAtomic(msDir.resolve(safeId(e.getKey())), e.getValue());
            }
        }
        return mdFile;
    }

    /** Loads a persisted {@link RebuildSpec.SpecDocument} for a snapshot, or {@code null} if not yet generated. */
    public static RebuildSpec.SpecDocument loadRebuildSpec(String workspaceId, String snapshotId) {
        String raw = readIfRegular(snapshotDir(workspaceId, snapshotId).resolve("spec").resolve("rebuild-spec.json"));
        if (raw == null || raw.isBlank()) return null;
        try {
            return AnalyzeModel.JSON.readValue(raw, RebuildSpec.SpecDocument.class);
        } catch (IOException e) {
            return null;
        }
    }

    /** Loads a snapshot merged with all saved Focus Lenses in {@code lenses/}, using a bounded mtime-checked LRU cache. */
    public static AnalyzeModel.AnalysisSnapshot loadSnapshot(String workspaceId, String snapshotId) {
        Path snapDir = snapshotDir(workspaceId, snapshotId);
        Path snapFile = snapDir.resolve("base").resolve("snapshot.json");
        long sMtime = mtimeMs(snapFile);
        if (sMtime < 0) return null;
        Path lensesDir = snapDir.resolve("lenses");
        long lMtime = mtimeMs(lensesDir);
        String ck = cacheKey(workspaceId, snapshotId);
        synchronized (SNAPSHOT_CACHE) {
            CachedSnap hit = SNAPSHOT_CACHE.get(ck);
            if (hit != null && hit.snapMtimeMs() == sMtime && hit.lensesMtimeMs() == lMtime) {
                return hit.snapshot();
            }
        }
        try {
            String raw = readIfRegular(snapFile);
            if (raw == null) return null;
            AnalyzeModel.AnalysisSnapshot base = AnalyzeModel.JSON.readValue(raw, AnalyzeModel.AnalysisSnapshot.class);
            List<AnalyzeModel.FocusLens> lenses = loadLenses(lensesDir);
            AnalyzeModel.AnalysisSnapshot merged = (lenses.isEmpty() && base.lenses() != null) ? base : base.withLenses(lenses);
            synchronized (SNAPSHOT_CACHE) {
                SNAPSHOT_CACHE.put(ck, new CachedSnap(sMtime, lMtime, merged));
            }
            return merged;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Cross-workspace same-commit lookup ({@code $0} dedup): checks all saved workspaces' lightweight
     * manifests for an existing snapshot covering the exact same repository commits at {@code >= minDepth}
     * (e.g., when analyzing a second checkout, git worktree, or freshly cloned URL of an already-analyzed repo).
     */
    public static AnalyzeModel.SnapshotManifest findMatchingSnapshotByCommit(
            List<AnalyzeModel.RepoRef> currentRepos,
            AnalyzeModel.Depth minDepth) {
        if (currentRepos == null || currentRepos.isEmpty()) return null;
        List<String> wantSigs = commitSignatures(currentRepos);
        if (wantSigs == null) return null;
        for (AnalyzeModel.WorkspaceConfig ws : listWorkspaces()) {
            if (ws.latestSnapshotId() == null || ws.repos() == null || ws.repos().size() != currentRepos.size()) continue;
            String raw = readIfRegular(snapshotDir(ws.workspaceId(), ws.latestSnapshotId()).resolve("base").resolve("manifest.json"));
            if (raw == null) continue;
            try {
                AnalyzeModel.SnapshotManifest m = AnalyzeModel.JSON.readValue(raw, AnalyzeModel.SnapshotManifest.class);
                if (m == null || m.repos() == null || m.repos().size() != currentRepos.size()) continue;
                if (AnalyzeModel.Depth.parse(m.depth()).ordinal() < minDepth.ordinal()) continue;
                List<String> haveSigs = commitSignatures(m.repos());
                if (wantSigs.equals(haveSigs)) return m;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static List<String> commitSignatures(List<AnalyzeModel.RepoRef> repos) {
        List<String> sigs = new ArrayList<>(repos.size());
        for (AnalyzeModel.RepoRef r : repos) {
            if (r == null || r.commitSha() == null || r.commitSha().isBlank()) return null;
            String rootPart = r.rootCommitSha() == null ? "" : r.rootCommitSha().strip();
            String urlPart = (r.remoteUrl() == null || r.remoteUrl().isBlank()) ? "" : AnalyzeGit.canonicalUrlSlug(r.remoteUrl());
            sigs.add(rootPart + "|" + urlPart + "|" + r.commitSha().strip());
        }
        sigs.sort(Comparator.naturalOrder());
        return sigs;
    }

    private static List<AnalyzeModel.FocusLens> loadLenses(Path lensesDir) {
        if (!Files.isDirectory(lensesDir)) return List.of();
        List<AnalyzeModel.FocusLens> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(lensesDir)) {
            for (Path p : s.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().toList()) {
                try {
                    out.add(AnalyzeModel.JSON.readValue(Files.readString(p, StandardCharsets.UTF_8), AnalyzeModel.FocusLens.class));
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        out.sort(Comparator.comparingLong(AnalyzeModel.FocusLens::createdMs));
        return out;
    }

    public static AnalyzeModel.WorkspaceConfig loadWorkspace(String workspaceId) {
        String raw = readIfRegular(workspaceDir(workspaceId).resolve("workspace.json"));
        if (raw == null) return null;
        try {
            return AnalyzeModel.JSON.readValue(raw, AnalyzeModel.WorkspaceConfig.class);
        } catch (IOException e) {
            return null;
        }
    }

    /** Lists all saved workspaces, newest updated first. */
    public static List<AnalyzeModel.WorkspaceConfig> listWorkspaces() {
        Path root = rootDir();
        if (!Files.isDirectory(root)) return List.of();
        List<AnalyzeModel.WorkspaceConfig> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(root)) {
            for (Path d : s.filter(Files::isDirectory).toList()) {
                if ("clones".equals(d.getFileName().toString())) continue;
                Path wf = d.resolve("workspace.json");
                if (!Files.isRegularFile(wf)) continue;
                try {
                    out.add(AnalyzeModel.JSON.readValue(Files.readString(wf, StandardCharsets.UTF_8), AnalyzeModel.WorkspaceConfig.class));
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        out.sort(Comparator.comparingLong(AnalyzeModel.WorkspaceConfig::updatedMs).reversed());
        return out;
    }

    /** Lists all snapshots of a workspace, oldest first (chronological for survival/drift). */
    public static List<AnalyzeModel.AnalysisSnapshot> loadAllSnapshots(String workspaceId) {
        Path dir = workspaceDir(workspaceId).resolve("snapshots");
        if (!Files.isDirectory(dir)) return List.of();
        List<AnalyzeModel.AnalysisSnapshot> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path d : s.filter(Files::isDirectory).sorted().toList()) {
                AnalyzeModel.AnalysisSnapshot snap = loadSnapshot(workspaceId, d.getFileName().toString());
                if (snap != null) out.add(snap);
            }
        } catch (IOException ignored) { }
        out.sort(Comparator.comparingLong(a -> a.manifest().createdMs()));
        return out;
    }

    /**
     * Zero-config lookup matching a local directory (or git worktree!) to its most recently updated
     * saved workspace by normalized path OR git root-commit SHA.
     * Returns immediately without spawning git when no saved workspaces exist or exact path matches.
     */
    public static AnalyzeModel.WorkspaceConfig findForProject(Path projectRoot) {
        if (projectRoot == null) return null;
        List<AnalyzeModel.WorkspaceConfig> all = listWorkspaces();
        if (all.isEmpty()) return null;
        String normPath = projectRoot.toAbsolutePath().normalize().toString();
        // Exact path match first (case-insensitive on Windows) — zero subprocesses
        boolean anyRootSha = false;
        for (AnalyzeModel.WorkspaceConfig ws : all) {
            if (ws.repos() == null) continue;
            for (AnalyzeModel.RepoRef r : ws.repos()) {
                if (samePath(normPath, r.rootPath())) return ws;
                if (r.rootCommitSha() != null && !r.rootCommitSha().isBlank()) anyRootSha = true;
            }
        }
        // Fallback: same git root-commit SHA (worktree / second checkout), guarding against monorepo-split repos with distinct remotes
        if (!anyRootSha) return null;
        String rootSha = AnalyzeGit.rootCommit(projectRoot);
        if (rootSha != null && !rootSha.isBlank()) {
            String origin = AnalyzeGit.originUrl(projectRoot);
            String originSlug = origin.isBlank() ? "" : AnalyzeGit.canonicalUrlSlug(origin);
            for (AnalyzeModel.WorkspaceConfig ws : all) {
                if (ws.repos() == null) continue;
                for (AnalyzeModel.RepoRef r : ws.repos()) {
                    if (!rootSha.equals(r.rootCommitSha())) continue;
                    if (!originSlug.isBlank() && r.remoteUrl() != null && !r.remoteUrl().isBlank()
                            && !originSlug.equals(AnalyzeGit.canonicalUrlSlug(r.remoteUrl()))) {
                        continue;
                    }
                    return ws;
                }
            }
        }
        return null;
    }

    public static AnalyzeModel.AnalysisSnapshot latestForProject(Path projectRoot) {
        AnalyzeModel.WorkspaceConfig ws = findForProject(projectRoot);
        if (ws == null || ws.latestSnapshotId() == null) return null;
        return loadSnapshot(ws.workspaceId(), ws.latestSnapshotId());
    }

    /** Saves a resumable checkpoint piece for an in-progress LLM analysis run. */
    public static void writeCheckpoint(String workspaceId, String runId, String stepKey, String content) throws IOException {
        Path dir = runCheckpointDir(workspaceId, runId);
        mkdirsPrivate(dir);
        writeAtomic(dir.resolve(safeId(stepKey) + ".json"), content);
    }

    public static String readCheckpoint(String workspaceId, String runId, String stepKey) {
        return readIfRegular(runCheckpointDir(workspaceId, runId).resolve(safeId(stepKey) + ".json"));
    }

    /** Returns the most recently modified checkpoint run ID under {@code runs/}, or {@code null} if none exists. */
    public static String latestRunId(String workspaceId) {
        Path runsDir = workspaceDir(workspaceId).resolve("runs");
        if (!isExistingDir(runsDir)) return null;
        String latest = null;
        long latestMtime = Long.MIN_VALUE;
        try (Stream<Path> s = Files.list(runsDir)) {
            for (Path d : s.filter(AnalysisStore::isExistingDir).toList()) {
                long mt = mtimeMs(d);
                String name = d.getFileName().toString();
                if (mt > latestMtime || (mt == latestMtime && (latest == null || name.compareTo(latest) > 0))) {
                    latestMtime = mt;
                    latest = name;
                }
            }
        } catch (IOException ignored) { }
        return latest;
    }

    /** Path-only lookup across saved workspaces without invoking git (safe for untrusted query strings). */
    public static AnalyzeModel.WorkspaceConfig findForProjectPathOnly(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        String normPath;
        try {
            normPath = Path.of(rawPath).toAbsolutePath().normalize().toString();
        } catch (RuntimeException e) {
            return null;
        }
        for (AnalyzeModel.WorkspaceConfig ws : listWorkspaces()) {
            if (ws.repos() == null) continue;
            for (AnalyzeModel.RepoRef r : ws.repos()) {
                if (samePath(normPath, r.rootPath())) return ws;
            }
        }
        return null;
    }

    static boolean samePath(String a, String b) {
        if (a == null || b == null) return false;
        return WINDOWS ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    private static final Set<String> SYSTEM_ROOT_LINKS = Set.of("var", "tmp", "etc", "home");

    /**
     * Writes a user-requested export file (e.g. {@code --out ./report.html}), refusing symlinks at
     * the target path itself or any non-system parent directory (macOS {@code /var -> /private/var}
     * and {@code /tmp -> /private/tmp} are permitted top-level OS mount aliases).
     */
    public static void writeUserExport(Path target, String content) throws IOException {
        Path abs = target.toAbsolutePath().normalize();
        for (Path cur = abs; cur != null; cur = cur.getParent()) {
            if (Files.isSymbolicLink(cur) && (cur.equals(abs) || !isSystemRootSymlink(cur))) {
                throw new IOException("Refusing to write through symbolic link: " + cur);
            }
        }
        if (abs.getParent() != null) Files.createDirectories(abs.getParent());
        writeAtomic(abs, content);
    }

    /**
     * Writes an explicit context export (e.g. {@code ARCHITECTURE.md} / {@code AGENTS.md}) inside
     * {@code repoRoot}, refusing any symbolic link or escape inside {@code repoRoot} while allowing
     * OS-level symlinks above the repository (such as macOS {@code /var -> /private/var}).
     */
    public static void writeProjectExport(Path repoRoot, String relPath, String content) throws IOException {
        RulePaths.Walked rootWalk = RulePaths.walk(repoRoot, List.of());
        if (rootWalk.refused() || rootWalk.real() == null) {
            throw new IOException("Cannot resolve repository root safely: " + repoRoot);
        }
        Path realRoot = rootWalk.real();
        RulePaths.Walked targetWalk = RulePaths.walk(realRoot.resolve(relPath), List.of(realRoot));
        if (targetWalk.refused() || targetWalk.real() == null || !targetWalk.real().startsWith(realRoot)) {
            throw new IOException("Refusing to write project export through symbolic link or outside root: " + relPath);
        }
        writeAtomic(targetWalk.real(), content);
    }

    static boolean isSystemRootSymlink(Path p) {
        if (p == null) return false;
        Path root = p.getRoot();
        Path parent = p.getParent();
        Path name = p.getFileName();
        if (root == null || parent == null || name == null) return false;
        return parent.equals(root) && SYSTEM_ROOT_LINKS.contains(name.toString().toLowerCase(Locale.ROOT));
    }

    /** Safe check whether a user-named local folder exists on disk. */
    public static boolean isExistingDir(Path dir) {
        return dir != null && Files.isDirectory(dir);
    }

    // ── Cross-Repo Topology Registry (~/.codezaiku/analysis/registry.json) ───

    public static Path registryFile() {
        return rootDir().resolve("registry.json");
    }

    /** Loads the cross-repo topology registry (returns empty registry if not yet created). */
    public static synchronized AnalyzeModel.TopologyRegistry loadRegistry() {
        String raw = readIfRegular(registryFile());
        if (raw == null || raw.isBlank()) return AnalyzeModel.TopologyRegistry.empty();
        try {
            AnalyzeModel.TopologyRegistry reg = AnalyzeModel.JSON.readValue(raw, AnalyzeModel.TopologyRegistry.class);
            return reg == null ? AnalyzeModel.TopologyRegistry.empty() : reg;
        } catch (IOException e) {
            return AnalyzeModel.TopologyRegistry.empty();
        }
    }

    public static synchronized void saveRegistry(AnalyzeModel.TopologyRegistry reg) throws IOException {
        mkdirsPrivate(rootDir());
        writeAtomic(registryFile(), AnalyzeModel.JSON.writeValueAsString(reg));
    }

    /** Registers or updates one or more repository fingerprints atomically in {@code registry.json}. */
    public static synchronized AnalyzeModel.TopologyRegistry upsertFingerprints(List<AnalyzeModel.RepoFingerprint> fps) throws IOException {
        AnalyzeModel.TopologyRegistry cur = loadRegistry();
        Map<String, AnalyzeModel.RepoFingerprint> repos = new LinkedHashMap<>(cur.repos() == null ? Map.of() : cur.repos());
        if (fps != null) {
            for (AnalyzeModel.RepoFingerprint fp : fps) {
                if (fp != null && fp.repoKey() != null) repos.put(fp.repoKey(), fp);
            }
        }
        AnalyzeModel.TopologyRegistry next = new AnalyzeModel.TopologyRegistry(
                1, System.currentTimeMillis(), repos,
                cur.overrides() == null ? List.of() : cur.overrides(),
                cur.ignoredMissing() == null ? List.of() : cur.ignoredMissing());
        saveRegistry(next);
        return next;
    }

    /** Records an explicit user {@code link} or {@code unlink} override between two repositories. */
    public static synchronized AnalyzeModel.TopologyRegistry addProductOverride(
            String kind, String repoA, String repoB, String productName) throws IOException {
        AnalyzeModel.TopologyRegistry cur = loadRegistry();
        List<AnalyzeModel.ProductOverride> ovs = new ArrayList<>(cur.overrides() == null ? List.of() : cur.overrides());
        ovs.add(new AnalyzeModel.ProductOverride(kind, repoA, repoB, productName));
        AnalyzeModel.TopologyRegistry next = new AnalyzeModel.TopologyRegistry(
                1, System.currentTimeMillis(),
                cur.repos() == null ? Map.of() : cur.repos(),
                ovs,
                cur.ignoredMissing() == null ? List.of() : cur.ignoredMissing());
        saveRegistry(next);
        return next;
    }

    /** Marks a missing-repo candidate name as intentionally ignored by the user. */
    public static synchronized AnalyzeModel.TopologyRegistry ignoreMissingRepo(String name) throws IOException {
        AnalyzeModel.TopologyRegistry cur = loadRegistry();
        Set<String> ignored = new LinkedHashSet<>(cur.ignoredMissing() == null ? List.of() : cur.ignoredMissing());
        String norm = ProductTopology.normalizeTargetName(name);
        if (!norm.isBlank()) ignored.add(norm);
        AnalyzeModel.TopologyRegistry next = new AnalyzeModel.TopologyRegistry(
                1, System.currentTimeMillis(),
                cur.repos() == null ? Map.of() : cur.repos(),
                cur.overrides() == null ? List.of() : cur.overrides(),
                new ArrayList<>(ignored));
        saveRegistry(next);
        return next;
    }

    /** Evaluates live cross-repo product topology across all saved repos in {@code registry.json}. */
    public static ProductTopology.TopologyReport evaluateTopology() {
        AnalyzeModel.TopologyRegistry reg = loadRegistry();
        if (reg.repos() == null || reg.repos().isEmpty()) {
            return new ProductTopology.TopologyReport(List.of(), List.of(), Map.of());
        }
        Map<String, String> stitchedMap = new HashMap<>();
        for (AnalyzeModel.WorkspaceConfig ws : listWorkspaces()) {
            if (ws.repos() == null || ws.repos().size() < 2) continue;
            List<String> keys = ws.repos().stream().map(ProductTopology::repoKeyFor).sorted().toList();
            stitchedMap.putIfAbsent(String.join("|", keys), ws.workspaceId());
        }
        return ProductTopology.analyze(reg.repos().values(), reg.overrides(), reg.ignoredMissing(), stitchedMap);
    }

    private static String readIfRegular(Path f) {
        if (!Files.isRegularFile(f)) return null;
        try {
            return Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static void mkdirsPrivate(Path dir) throws IOException {
        Files.createDirectories(dir);
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) { }
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) mkdirsPrivate(parent);
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp." + System.nanoTime());
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) { }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            throw e;
        }
    }
}
