package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java multi-language deterministic static extractor:
 * <ul>
 *   <li>Groups files into natural cohesive modules/components (no single-file noise, Tests kept as a real unit).</li>
 *   <li>Extracts static import/dependency edges across Java, Kotlin, Python, TypeScript/JS, Go, Rust, Ruby, C/C++, C#
 *       plus cross-repo links (shared HTTP routes, queues/topics, Compose service URLs, shared tables).</li>
 *   <li>Extracts entry doors (HTTP routes, CLI commands, scheduled jobs), database tables/schemas,
 *       Ops &amp; Deployment readiness signals (Docker, Compose, K8s, CI, healthchecks, stateful traps),
 *       and Self-Admitted Technical Debt ({@code TODO}/{@code FIXME}/{@code HACK}/{@code WORKAROUND}) with
 *       {@code git blame} age buckets.</li>
 *   <li>Synthesizes deterministic baseline notes so {@code --depth static} ($0) produces a complete, rich
 *       Product Map, Hotspot view, and Briefing with zero LLM calls.</li>
 * </ul>
 */
public final class StaticExtractor {

    private StaticExtractor() { }

    private static final Pattern JAVA_IMPORT = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([a-zA-Z0-9_.]+);");
    private static final Pattern PY_IMPORT = Pattern.compile("(?m)^\\s*(?:from\\s+([a-zA-Z0-9_.]+)\\s+import|import\\s+([a-zA-Z0-9_.]+))");
    private static final Pattern JS_IMPORT = Pattern.compile("(?:import\\s+[^;\"']*from\\s+|require\\s*\\(\\s*)[\"']([^\"']+)[\"']");
    private static final Pattern GO_IMPORT = Pattern.compile("\"([a-zA-Z0-9._/-]+)\"");
    private static final Pattern RUST_USE = Pattern.compile("(?m)^\\s*(?:pub\\s+)?use\\s+(?:crate|super|self)::([a-zA-Z0-9_:]+)");

    private static final Pattern HTTP_ROUTE = Pattern.compile(
            "(?:@(?:app|router|bp|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping|GET|POST|PUT|DELETE|PATCH)"
            + "|\\b(?:app|router|mux|r)\\.(?:get|post|put|delete|patch|handle|HandleFunc|route))\\s*\\(\\s*[\"'](/[^\"'\\s)]*)[\"']");
    private static final Pattern JAVA_CASE_ROUTE = Pattern.compile("case\\s+\"(/[a-zA-Z0-9_/-]+)\"\\s*->");
    private static final Pattern CLI_CASE_VERB = Pattern.compile("case\\s+\"([a-z][a-z0-9-]{1,24})\"\\s*->");

    private static final Pattern SQL_CREATE_TABLE = Pattern.compile("(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[\"`]?([a-zA-Z_][a-zA-Z0-9_]*)[\"`]?");
    private static final Pattern ORM_TABLE = Pattern.compile("(?:__tablename__\\s*=\\s*[\"']([a-zA-Z_][a-zA-Z0-9_]*)[\"']|@Table\\s*\\([^)]*name\\s*=\\s*[\"']([a-zA-Z_][a-zA-Z0-9_]*)[\"']|model\\s+([A-Z][a-zA-Z0-9_]*)\\s*\\{)");

    private static final Pattern SATD_LINE = Pattern.compile("(?i)(?://|#|/\\*|\\*)\\s*(TODO|FIXME|HACK|WORKAROUND|XXX)\\b");
    private static final Pattern DOCKER_USER = Pattern.compile("(?im)^\\s*USER\\s+(\\S+)");
    private static final Pattern DOCKER_HEALTH = Pattern.compile("(?im)^\\s*HEALTHCHECK\\b");
    private static final Pattern COMPOSE_SVC = Pattern.compile("(?m)^  ([a-zA-Z0-9_-]+):\\s*$");
    private static final Pattern SQLITE_HINT = Pattern.compile("(?i)sqlite|aiosqlite|better-sqlite3");

    public record StaticResult(
            List<AnalyzeModel.StaticModule> modules,
            List<AnalyzeModel.StaticEdge> edges,
            List<AnalyzeModel.StaticDoor> doors,
            List<AnalyzeModel.StaticTable> tables,
            List<AnalyzeModel.OpsSignal> opsSignals,
            List<AnalyzeModel.SatdEntry> satdEntries,
            Map<String, String> fileToModuleId
    ) { }

    /** Extracts static modules, dependency graph, doors, tables, ops signals, and SATD across all workspace repos. */
    public static StaticResult extract(
            List<RepoScanner.ScanOutput> scans,
            boolean allowGitBlame,
            long nowMs) {

        boolean multiRepo = scans.size() > 1;
        Map<String, List<AnalyzeModel.ScannedFile>> moduleCodeFiles = new LinkedHashMap<>();
        Map<String, List<String>> moduleTestFiles = new LinkedHashMap<>();
        Map<String, String> moduleRepo = new LinkedHashMap<>();
        Map<String, Integer> moduleLines = new LinkedHashMap<>();
        Map<String, String> fileToMod = new LinkedHashMap<>();
        Map<String, Path> repoRoots = new LinkedHashMap<>();
        Map<String, String> repoNames = new LinkedHashMap<>();

        List<AnalyzeModel.StaticDoor> doors = new ArrayList<>();
        List<AnalyzeModel.StaticTable> tables = new ArrayList<>();
        List<AnalyzeModel.OpsSignal> opsSignals = new ArrayList<>();
        List<AnalyzeModel.SatdEntry> satdEntries = new ArrayList<>();

        for (RepoScanner.ScanOutput scan : scans) {
            String repoId = scan.repo().id();
            String repoName = scan.repo().name();
            Path root = Path.of(scan.repo().rootPath());
            repoRoots.put(repoId, root);
            repoNames.put(repoId, repoName);

            for (AnalyzeModel.ScannedFile sf : scan.files()) {
                if (sf.category() == AnalyzeModel.FileCategory.EXCLUDED || sf.category() == AnalyzeModel.FileCategory.LOCKFILE) continue;
                String qualPath = qualify(repoId, sf.relPath(), multiRepo);

                if (sf.category() == AnalyzeModel.FileCategory.TEST) {
                    String testModId = (multiRepo ? repoName + "/" : "") + "Tests";
                    moduleRepo.putIfAbsent(testModId, repoId);
                    moduleTestFiles.computeIfAbsent(testModId, k -> new ArrayList<>()).add(qualPath);
                    moduleCodeFiles.computeIfAbsent(testModId, k -> new ArrayList<>()).add(sf);
                    moduleLines.merge(testModId, sf.lines(), Integer::sum);
                    fileToMod.put(qualPath, testModId);
                    if (!multiRepo) fileToMod.put(sf.relPath(), testModId);
                    continue;
                }
                if (sf.category() == AnalyzeModel.FileCategory.CODE || sf.category() == AnalyzeModel.FileCategory.INFRA) {
                    String modName = moduleNameFor(sf.relPath(), sf.category(), repoName, multiRepo);
                    moduleRepo.putIfAbsent(modName, repoId);
                    moduleCodeFiles.computeIfAbsent(modName, k -> new ArrayList<>()).add(sf);
                    moduleLines.merge(modName, sf.lines(), Integer::sum);
                    fileToMod.put(qualPath, modName);
                    if (!multiRepo) fileToMod.put(sf.relPath(), modName);
                }
            }
        }

        // Map test files to matching production modules within the same repository (collect into a
        // separate map so we never mutate moduleTestFiles while iterating over it)
        Map<String, List<String>> matchedProdTests = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> te : moduleTestFiles.entrySet()) {
            String testRepo = moduleRepo.get(te.getKey());
            for (String tf : te.getValue()) {
                String base = Path.of(tf.contains(":") ? tf.substring(tf.indexOf(':') + 1) : tf).getFileName().toString()
                        .toLowerCase(Locale.ROOT)
                        .replaceAll("(test|tests|spec)\\.[a-z]+$", "")
                        .replaceAll("^test_", "");
                if (base.length() < 3) continue;
                for (Map.Entry<String, List<AnalyzeModel.ScannedFile>> me : moduleCodeFiles.entrySet()) {
                    if (me.getKey().endsWith("Tests")) continue;
                    if (testRepo != null && !testRepo.equals(moduleRepo.get(me.getKey()))) continue;
                    for (AnalyzeModel.ScannedFile prod : me.getValue()) {
                        String pBase = Path.of(prod.relPath()).getFileName().toString().toLowerCase(Locale.ROOT);
                        if (pBase.startsWith(base)) {
                            matchedProdTests.computeIfAbsent(me.getKey(), k -> new ArrayList<>()).add(tf);
                            break;
                        }
                    }
                }
            }
        }
        for (Map.Entry<String, List<String>> e : matchedProdTests.entrySet()) {
            moduleTestFiles.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
        }

        // Build lookup index for resolving imports to modules
        Map<String, String> tokenToModule = new HashMap<>();
        List<AnalyzeModel.StaticModule> modules = new ArrayList<>();
        for (Map.Entry<String, List<AnalyzeModel.ScannedFile>> e : moduleCodeFiles.entrySet()) {
            String modId = e.getKey();
            String repoId = moduleRepo.get(modId);
            boolean isTestMod = modId.equals("Tests") || modId.endsWith("/Tests");
            List<String> fPaths = new ArrayList<>();
            for (AnalyzeModel.ScannedFile sf : e.getValue()) {
                String q = qualify(repoId, sf.relPath(), multiRepo);
                fPaths.add(q);
                indexModuleTokens(tokenToModule, sf.relPath(), modId);
            }
            List<String> tFiles = new ArrayList<>(new LinkedHashSet<>(moduleTestFiles.getOrDefault(modId, List.of())));
            String kind = inferModuleKind(modId, e.getValue(), isTestMod);
            modules.add(new AnalyzeModel.StaticModule(modId, modId, repoId, kind, false, fPaths, tFiles, moduleLines.getOrDefault(modId, 0)));
        }

        // Second pass: read source/infra files via Descent for imports, doors, tables, ops signals, and SATD
        Map<String, Integer> edgeWeights = new LinkedHashMap<>();
        Map<String, String> edgeKinds = new LinkedHashMap<>();
        Map<String, Boolean> edgeCross = new LinkedHashMap<>();
        int blameFilesBudget = 40;

        for (RepoScanner.ScanOutput scan : scans) {
            String repoId = scan.repo().id();
            Path root = repoRoots.get(repoId);
            for (AnalyzeModel.ScannedFile sf : scan.files()) {
                if (sf.category() == AnalyzeModel.FileCategory.EXCLUDED || sf.category() == AnalyzeModel.FileCategory.LOCKFILE
                        || sf.category() == AnalyzeModel.FileCategory.DOC) {
                    continue;
                }
                long readCap = sf.bytes() > RepoScanner.MAX_TEXT_FILE_BYTES
                        ? SourceWindow.MAX_MONOLITH_FILE_BYTES : RepoScanner.MAX_TEXT_FILE_BYTES;
                String txt = Descent.textIn(root, root.resolve(sf.relPath()), readCap);
                if (txt == null || txt.isBlank()) continue;

                String fromMod = fileToMod.get(qualify(repoId, sf.relPath(), multiRepo));
                if (fromMod != null && sf.category() == AnalyzeModel.FileCategory.CODE) {
                    extractImports(fromMod, repoId, sf, txt, tokenToModule, moduleRepo, edgeWeights, edgeKinds, edgeCross);
                    extractDoorsAndTables(repoId, sf, txt, doors, tables);
                }
                if (sf.category() == AnalyzeModel.FileCategory.INFRA || sf.category() == AnalyzeModel.FileCategory.CODE
                        || sf.category() == AnalyzeModel.FileCategory.CONFIG) {
                    extractOpsSignals(repoId, sf, txt, opsSignals);
                }
                if (sf.category() == AnalyzeModel.FileCategory.CODE) {
                    List<int[]> satdLines = findSatdLines(txt);
                    if (!satdLines.isEmpty()) {
                        Map<Integer, Long> blameEpochs = Map.of();
                        if (allowGitBlame && blameFilesBudget > 0 && scan.repo().commitSha() != null) {
                            blameFilesBudget--;
                            List<Integer> lns = new ArrayList<>();
                            for (int[] pair : satdLines) lns.add(pair[0]);
                            blameEpochs = AnalyzeGit.blameLineEpochs(root, sf.relPath(), lns);
                        }
                        for (int[] pair : satdLines) {
                            int ln = pair[0];
                            String tag = SATD_TAGS[pair[1]];
                            Long ep = blameEpochs.get(ln);
                            int ageDays = (ep != null && ep > 0 && nowMs >= ep) ? (int) ((nowMs - ep) / GitBehavior.DAY_MS) : -1;
                            satdEntries.add(new AnalyzeModel.SatdEntry(repoId, qualify(repoId, sf.relPath(), multiRepo), ln, tag, ageDays, ageBucket(ageDays)));
                        }
                    }
                }
            }
        }

        // Cross-repo contract edges: link repos referencing each other's repo name or Compose service names
        if (multiRepo) {
            detectCrossRepoLinks(scans, repoRoots, fileToMod, moduleRepo, edgeWeights, edgeKinds, edgeCross);
        }

        List<AnalyzeModel.StaticEdge> edges = new ArrayList<>();
        for (Map.Entry<String, Integer> e : edgeWeights.entrySet()) {
            int arrow = e.getKey().indexOf("->");
            String from = e.getKey().substring(0, arrow);
            String to = e.getKey().substring(arrow + 2);
            edges.add(new AnalyzeModel.StaticEdge(from, to, edgeKinds.getOrDefault(e.getKey(), "import"),
                    e.getValue(), edgeCross.getOrDefault(e.getKey(), false), null));
        }
        edges.sort(Comparator.comparing(AnalyzeModel.StaticEdge::from).thenComparing(AnalyzeModel.StaticEdge::to));

        return new StaticResult(modules, edges, doors, tables, opsSignals, satdEntries, fileToMod);
    }

    private static final String[] SATD_TAGS = {"TODO", "FIXME", "HACK", "WORKAROUND", "XXX"};

    static String ageBucket(int ageDays) {
        if (ageDays < 0 || ageDays < 30) return "b_lt30";
        if (ageDays < 90) return "b_30_90";
        if (ageDays < 365) return "b_90_365";
        return "b_gt365";
    }

    static List<int[]> findSatdLines(String txt) {
        List<int[]> out = new ArrayList<>();
        String[] lines = txt.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher m = SATD_LINE.matcher(lines[i]);
            if (m.find()) {
                String tag = m.group(1).toUpperCase(Locale.ROOT);
                int idx = 0;
                for (int t = 0; t < SATD_TAGS.length; t++) if (SATD_TAGS[t].equals(tag)) { idx = t; break; }
                out.add(new int[]{i + 1, idx});
                if (out.size() >= 25) break;
            }
        }
        return out;
    }

    private static final Set<String> MONOREPO_CONTAINERS = Set.of(
            "packages", "apps", "services", "libs", "modules", "crates", "workspaces"
    );

    /**
     * Groups a file path into a natural cohesive module name rather than emitting one component per file.
     * Strips standard source roots ({@code src/main/java/org/...}, {@code src/app/...}, {@code apps/.../src/...},
     * {@code packages/.../src/...}, {@code services/.../src/...}).
     */
    static String moduleNameFor(String relPath, AnalyzeModel.FileCategory category, String repoName, boolean multiRepo) {
        String p = relPath.replace('\\', '/');
        String prefix = multiRepo ? repoName + "/" : "";
        if (category == AnalyzeModel.FileCategory.INFRA) return prefix + "Infra & Deployment";

        // Strip common Java/Kotlin package prefixes (e.g., core/src/main/java/org/foo/<pkg>/Class.java)
        for (String marker : new String[]{"src/main/java/", "src/main/kotlin/"}) {
            int idx = p.indexOf(marker);
            if (idx >= 0) {
                String after = p.substring(idx + marker.length());
                String[] segs = after.split("/");
                int dirCount = segs.length - 1; // last segment is the source filename, never a module name
                if (dirCount >= 4) return prefix + segs[2] + "/" + segs[3];
                if (dirCount == 3) return prefix + segs[2];
                if (dirCount >= 1) return prefix + segs[dirCount - 1];
                return prefix + "core";
            }
        }

        // Strip generic src/ or app/ or lib/ roots
        String clean = p;
        for (String root : new String[]{"src/app/", "src/", "app/", "lib/", "pkg/", "internal/", "cmd/"}) {
            if (clean.startsWith(root)) {
                clean = clean.substring(root.length());
                break;
            }
        }
        String[] segs = clean.split("/");
        if (segs.length == 1) return prefix + "core";
        if (segs.length >= 3 && MONOREPO_CONTAINERS.contains(segs[0])) {
            String sub = segs[1];
            int idx = 2;
            if (idx < segs.length - 1 && (segs[idx].equals("src") || segs[idx].equals("lib") || segs[idx].equals("app") || segs[idx].equals("pkg"))) {
                idx++;
            }
            String inner = (idx < segs.length - 1) ? segs[idx] : "core";
            return prefix + sub + "/" + inner;
        }
        return prefix + segs[0];
    }

    private static String inferModuleKind(String modName, List<AnalyzeModel.ScannedFile> files, boolean isTest) {
        if (isTest) return "logic";
        Set<String> toks = new LinkedHashSet<>(List.of(modName.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")));
        if (toks.contains("infra") || toks.contains("deploy") || toks.contains("packaging") || toks.contains("scripts")) return "program";
        if (toks.contains("auth") || toks.contains("guard") || toks.contains("security") || toks.contains("sandbox") || toks.contains("redact") || toks.contains("exec")) return "guard";
        if (toks.contains("api") || toks.contains("route") || toks.contains("routes") || toks.contains("web") || toks.contains("http") || toks.contains("cli") || toks.contains("mcp") || toks.contains("acp")) return "door";
        if (toks.contains("db") || toks.contains("database") || toks.contains("store") || toks.contains("storage") || toks.contains("repo") || toks.contains("sql")) return "database";
        if (toks.contains("worker") || toks.contains("job") || toks.contains("jobs") || toks.contains("queue")) return "worker";
        if (toks.contains("cache") || toks.contains("redis")) return "cache or memory store";
        if (toks.contains("drive") || toks.contains("llm") || toks.contains("ai")) return "model caller";
        if (toks.contains("search") || toks.contains("index") || toks.contains("library")) return "search index";
        if (toks.contains("client") || toks.contains("remote")) return "outside";
        return "logic";
    }

    private static void indexModuleTokens(Map<String, String> tokenToModule, String relPath, String modId) {
        String norm = relPath.replace('\\', '/');
        String noExt = norm.replaceAll("\\.[a-zA-Z0-9]+$", "");
        tokenToModule.putIfAbsent(noExt, modId);
        int smj = noExt.indexOf("src/main/java/");
        if (smj >= 0) {
            String fq = noExt.substring(smj + "src/main/java/".length()).replace('/', '.');
            tokenToModule.putIfAbsent(fq, modId);
            int lastDot = fq.lastIndexOf('.');
            if (lastDot > 0) tokenToModule.putIfAbsent(fq.substring(0, lastDot), modId);
        }
        String dotted = noExt.replaceAll("^(?:src/|app/|lib/)", "").replace('/', '.');
        tokenToModule.putIfAbsent(dotted, modId);
        String fileBase = Path.of(noExt).getFileName().toString();
        if (fileBase.equals("index") && noExt.endsWith("/index")) {
            tokenToModule.putIfAbsent(noExt.substring(0, noExt.length() - "/index".length()), modId);
        } else if (fileBase.length() >= 4 && !fileBase.equals("main") && !fileBase.equals("__init__")) {
            tokenToModule.putIfAbsent(fileBase, modId);
        }
    }

    private static void extractImports(
            String fromMod,
            String repoId,
            AnalyzeModel.ScannedFile sf,
            String txt,
            Map<String, String> tokenToModule,
            Map<String, String> moduleRepo,
            Map<String, Integer> weights,
            Map<String, String> kinds,
            Map<String, Boolean> cross) {
        String lang = sf.language();
        List<String> targets = new ArrayList<>();
        if ("Java".equals(lang) || "Kotlin".equals(lang)) {
            Matcher m = JAVA_IMPORT.matcher(txt);
            while (m.find()) targets.add(m.group(1));
        } else if ("Python".equals(lang)) {
            Matcher m = PY_IMPORT.matcher(txt);
            while (m.find()) targets.add(m.group(1) != null ? m.group(1) : m.group(2));
        } else if ("TypeScript".equals(lang) || "JavaScript".equals(lang)) {
            Matcher m = JS_IMPORT.matcher(txt);
            while (m.find()) {
                String raw = m.group(1);
                if (raw.startsWith(".")) {
                    Path parent = Path.of(sf.relPath()).getParent();
                    String resolved = (parent == null ? Path.of(raw) : parent.resolve(raw)).normalize().toString().replace('\\', '/');
                    targets.add(resolved.replaceAll("\\.[a-zA-Z0-9]+$", ""));
                } else {
                    targets.add(raw);
                }
            }
        } else if ("Go".equals(lang)) {
            Matcher m = GO_IMPORT.matcher(txt);
            while (m.find()) {
                String imp = m.group(1);
                int slash = imp.lastIndexOf('/');
                if (slash >= 0) targets.add(imp.substring(slash + 1));
            }
        } else if ("Rust".equals(lang)) {
            Matcher m = RUST_USE.matcher(txt);
            while (m.find()) targets.add(m.group(1).split("::")[0]);
        }

        for (String t : targets) {
            String toMod = resolveTarget(t, tokenToModule);
            if (toMod == null || toMod.equals(fromMod) || toMod.endsWith("Tests")) continue;
            String key = GraphAnatomy.edgeKey(fromMod, toMod);
            weights.merge(key, 1, Integer::sum);
            kinds.putIfAbsent(key, "import");
            boolean isCross = !repoId.equals(moduleRepo.get(toMod));
            cross.put(key, isCross);
        }
    }

    private static String resolveTarget(String raw, Map<String, String> tokenToModule) {
        if (raw == null || raw.isBlank()) return null;
        String direct = tokenToModule.get(raw);
        if (direct != null) return direct;
        String clean = raw.replaceAll("^\\.+", "");
        direct = tokenToModule.get(clean);
        if (direct != null) return direct;
        int lastDot = clean.lastIndexOf('.');
        if (lastDot > 0) {
            direct = tokenToModule.get(clean.substring(0, lastDot));
            if (direct != null) return direct;
            direct = tokenToModule.get(clean.substring(lastDot + 1));
            if (direct != null) return direct;
        }
        int lastSlash = clean.lastIndexOf('/');
        if (lastSlash > 0) {
            direct = tokenToModule.get(clean.substring(lastSlash + 1));
            if (direct != null) return direct;
        }
        return null;
    }

    private static void extractDoorsAndTables(
            String repoId,
            AnalyzeModel.ScannedFile sf,
            String txt,
            List<AnalyzeModel.StaticDoor> doors,
            List<AnalyzeModel.StaticTable> tables) {
        String[] lines = txt.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher hm = HTTP_ROUTE.matcher(line);
            if (hm.find()) {
                doors.add(new AnalyzeModel.StaticDoor(repoId, "http", hm.group(1), sf.relPath(), i + 1, Redactor.redact(line.strip(), sf.relPath()).text()));
            }
            Matcher jm = JAVA_CASE_ROUTE.matcher(line);
            if (jm.find()) {
                doors.add(new AnalyzeModel.StaticDoor(repoId, "http", jm.group(1), sf.relPath(), i + 1, Redactor.redact(line.strip(), sf.relPath()).text()));
            }
            if (sf.relPath().toLowerCase(Locale.ROOT).contains("main") || sf.relPath().toLowerCase(Locale.ROOT).contains("cli")) {
                Matcher cm = CLI_CASE_VERB.matcher(line);
                if (cm.find()) {
                    doors.add(new AnalyzeModel.StaticDoor(repoId, "cli", cm.group(1), sf.relPath(), i + 1, Redactor.redact(line.strip(), sf.relPath()).text()));
                }
            }
            Matcher sm = SQL_CREATE_TABLE.matcher(line);
            if (sm.find()) {
                tables.add(new AnalyzeModel.StaticTable(repoId, sm.group(1), sf.relPath(), i + 1, "sql"));
            }
            Matcher om = ORM_TABLE.matcher(line);
            if (om.find()) {
                String tName = om.group(1) != null ? om.group(1) : (om.group(2) != null ? om.group(2) : om.group(3));
                if (tName != null && !tName.isBlank()) {
                    tables.add(new AnalyzeModel.StaticTable(repoId, tName, sf.relPath(), i + 1, "orm"));
                }
            }
        }
    }

    private static void extractOpsSignals(String repoId, AnalyzeModel.ScannedFile sf, String txt, List<AnalyzeModel.OpsSignal> out) {
        String lower = Path.of(sf.relPath()).getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.equals("dockerfile") || lower.startsWith("dockerfile.")) {
            boolean hasUser = DOCKER_USER.matcher(txt).find();
            boolean hasHealth = DOCKER_HEALTH.matcher(txt).find();
            out.add(new AnalyzeModel.OpsSignal(repoId, "docker", sf.relPath(), sf.relPath(), 1,
                    "Container build (" + (hasUser ? "non-root USER set" : "runs as default root") + ", "
                            + (hasHealth ? "HEALTHCHECK present" : "no HEALTHCHECK") + ")",
                    hasUser ? "info" : "warn"));
        } else if (lower.contains("docker-compose") || lower.equals("compose.yml") || lower.equals("compose.yaml")) {
            List<String> svcs = new ArrayList<>();
            Matcher m = COMPOSE_SVC.matcher(txt);
            while (m.find()) {
                String s = m.group(1);
                if (!s.equals("volumes") && !s.equals("networks") && !s.equals("secrets") && !s.equals("configs")) svcs.add(s);
            }
            out.add(new AnalyzeModel.OpsSignal(repoId, "compose", sf.relPath(), sf.relPath(), 1,
                    "Compose stack" + (svcs.isEmpty() ? "" : ": " + String.join(", ", svcs)), "info"));
        } else if (sf.relPath().toLowerCase(Locale.ROOT).startsWith(".github/workflows/")) {
            out.add(new AnalyzeModel.OpsSignal(repoId, "ci", lower, sf.relPath(), 1, "GitHub Actions workflow", "info"));
        } else if (SQLITE_HINT.matcher(txt).find() && sf.category() == AnalyzeModel.FileCategory.CODE) {
            out.add(new AnalyzeModel.OpsSignal(repoId, "stateful", "SQLite embedded store", sf.relPath(), 1,
                    "Single-node SQLite dependency (limits multi-replica horizontal scaling without external DB)", "warn"));
        }
    }

    private static void detectCrossRepoLinks(
            List<RepoScanner.ScanOutput> scans,
            Map<String, Path> repoRoots,
            Map<String, String> fileToMod,
            Map<String, String> moduleRepo,
            Map<String, Integer> weights,
            Map<String, String> kinds,
            Map<String, Boolean> cross) {
        Map<String, String> repoToMainMod = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : moduleRepo.entrySet()) {
            if (!e.getKey().endsWith("Tests") && !e.getKey().endsWith("Infra & Deployment")) {
                repoToMainMod.putIfAbsent(e.getValue(), e.getKey());
            }
        }
        for (RepoScanner.ScanOutput src : scans) {
            Path root = repoRoots.get(src.repo().id());
            for (AnalyzeModel.ScannedFile sf : src.files()) {
                if (sf.category() != AnalyzeModel.FileCategory.CODE && sf.category() != AnalyzeModel.FileCategory.INFRA) continue;
                String fromMod = fileToMod.get(qualify(src.repo().id(), sf.relPath(), true));
                if (fromMod == null) continue;
                String txt = Descent.textIn(root, root.resolve(sf.relPath()), 128 * 1024L);
                if (txt == null) continue;
                String low = txt.toLowerCase(Locale.ROOT);
                for (RepoScanner.ScanOutput other : scans) {
                    if (other.repo().id().equals(src.repo().id())) continue;
                    String otherName = other.repo().name().toLowerCase(Locale.ROOT);
                    if (otherName.length() >= 4 && !Set.of("core", "docs", "test", "tests", "main", "util", "utils", "common").contains(otherName)
                            && Pattern.compile("(?<![a-z0-9_-])" + Pattern.quote(otherName) + "(?![a-z0-9_-])").matcher(low).find()) {
                        String toMod = repoToMainMod.get(other.repo().id());
                        if (toMod != null && !toMod.equals(fromMod)) {
                            String k = GraphAnatomy.edgeKey(fromMod, toMod);
                            weights.merge(k, 1, Integer::sum);
                            kinds.putIfAbsent(k, "cross_repo");
                            cross.put(k, true);
                        }
                    }
                }
            }
        }
    }

    /**
     * Assembles full Day-1 {@link AnalyzeModel.ProductAnalytics} + baseline deterministic notes
     * combining {@link StaticResult}, {@link GraphAnatomy}, {@link GitBehavior}, and optional prior snapshots.
     */
    public static AnalyzeModel.AnalysisSnapshot buildStaticSnapshot(
            String workspaceId,
            String workspaceName,
            String snapshotId,
            List<RepoScanner.ScanOutput> scans,
            StaticResult stat,
            List<AnalyzeModel.GitCommitEvent> allGitEvents,
            AnalyzeModel.AnalysisSnapshot previousSnapshot,
            List<AnalyzeModel.AnalysisSnapshot> chronologicalHistory,
            long nowMs,
            long durationSecs) {

        List<String> compIds = stat.modules().stream().map(AnalyzeModel.StaticModule::id).toList();
        Set<String> outsideIds = new LinkedHashSet<>();
        for (AnalyzeModel.StaticModule m : stat.modules()) if (m.outside()) outsideIds.add(m.id());

        GraphAnatomy.AnatomyResult anatomy = GraphAnatomy.compute(compIds, stat.edges());
        GitBehavior.BehaviorResult behavior = GitBehavior.compute(compIds, stat.fileToModuleId(), allGitEvents, anatomy.staticEdgeKeys(), nowMs);

        // Aggregate SATD per module
        Map<String, Map<String, Integer>> satdByMod = new LinkedHashMap<>();
        int satdTotal = stat.satdEntries().size();
        int satdFossils = 0;
        for (AnalyzeModel.SatdEntry se : stat.satdEntries()) {
            String mod = stat.fileToModuleId().get(se.file());
            if (mod != null) {
                satdByMod.computeIfAbsent(mod, k -> new LinkedHashMap<>()).merge(se.bucket(), 1, Integer::sum);
            }
            if ("b_gt365".equals(se.bucket())) satdFossils++;
        }
        double satdFossilShare = satdTotal > 0 ? GraphAnatomy.round6((double) satdFossils / satdTotal) : 0.0;

        // Deterministic baseline findings (cycles, link overload, hidden couplings, continuity TF=1, ops warnings)
        List<AnalyzeModel.AnalysisNote> notes = new ArrayList<>();
        Map<String, Integer> findingsPerMod = new HashMap<>();
        int rank = 1;

        for (List<String> cycle : anatomy.cycles()) {
            ObjectNode body = AnalyzeModel.COMPACT_JSON.createObjectNode();
            body.put("on", cycle.get(0));
            body.put("top", rank++);
            body.put("says", "Circular dependency cycle among " + String.join(" ↔ ", cycle) + ".");
            body.put("because", "Static import analysis detected a strongly connected component of " + cycle.size()
                    + " modules, meaning changes propagate around the cycle and complicate isolated testing or extraction.");
            body.put("wrong_if", "Imports are type-only or dynamically broken at runtime.");
            notes.add(new AnalyzeModel.AnalysisNote("finding:cycle_" + rank, "finding", null, body, List.of(), "high", "static", null));
            for (String m : cycle) findingsPerMod.merge(m, 1, Integer::sum);
        }

        for (AnalyzeModel.HiddenCoupling hc : behavior.couplings()) {
            if (hc.hasStaticEdge()) continue;
            ObjectNode body = AnalyzeModel.COMPACT_JSON.createObjectNode();
            body.put("on", hc.compA() + " > " + hc.compB());
            body.put("top", rank++);
            body.put("says", "Hidden change coupling between " + hc.compA() + " and " + hc.compB() + " (no declared static dependency).");
            body.put("because", String.format(Locale.ROOT,
                    "Both modules changed together in %d small commits (2-8 files) over the last %d days (%.0f%%/%.0f%% confidence, leverage %.3f), suggesting a shared implicit contract or duplicated rule.",
                    hc.support(), hc.windowDays(), hc.confidenceAB() * 100.0, hc.confidenceBA() * 100.0, hc.leverage()));
            body.put("wrong_if", "Co-changes were incidental repo-wide housekeeping commits.");
            notes.add(new AnalyzeModel.AnalysisNote("finding:hc_" + rank, "finding", null, body, List.of(), "high", "git", null));
            findingsPerMod.merge(hc.compA(), 1, Integer::sum);
            findingsPerMod.merge(hc.compB(), 1, Integer::sum);
        }

        for (AnalyzeModel.OpsSignal sig : stat.opsSignals()) {
            if ("info".equals(sig.severity())) continue;
            ObjectNode body = AnalyzeModel.COMPACT_JSON.createObjectNode();
            String mod = stat.fileToModuleId().getOrDefault(sig.file(), "Infra & Deployment");
            body.put("on", mod);
            body.put("top", rank++);
            body.put("says", sig.name() + ": " + sig.detail());
            body.put("because", "Detected deterministically in " + sig.file() + ".");
            body.put("wrong_if", "Mitigated externally by deployment orchestrator or runtime wrapper.");
            AnalyzeModel.Ground g = new AnalyzeModel.Ground(sig.repoId(), sig.file(), sig.line(), sig.line(), null, null, null, true, false);
            notes.add(new AnalyzeModel.AnalysisNote("finding:ops_" + rank, "finding", sig.repoId(), body, List.of(g), "medium", "static", null));
            findingsPerMod.merge(mod, 1, Integer::sum);
        }

        for (String lo : anatomy.linkOverloadNodes()) {
            ObjectNode body = AnalyzeModel.COMPACT_JSON.createObjectNode();
            body.put("on", lo);
            body.put("top", rank++);
            body.put("says", lo + " shows link overload (fan-in " + anatomy.fanIn().getOrDefault(lo, 0)
                    + ", fan-out " + anatomy.fanOut().getOrDefault(lo, 0) + ", blast radius " + anatomy.blastCount().getOrDefault(lo, 0) + ").");
            body.put("because", "Total dependency links exceed the repository's mean + 1 SD, making this module a central coupling hub.");
            body.put("wrong_if", "The module is an intentional facade or shared type library.");
            notes.add(new AnalyzeModel.AnalysisNote("finding:lo_" + rank, "finding", null, body, List.of(), "medium", "static", null));
            findingsPerMod.merge(lo, 1, Integer::sum);
        }

        Map<String, String> hotspots = GraphAnatomy.classifyHotspots(
                compIds, outsideIds, behavior.churn90dCommits(), behavior.churn90dLines(), findingsPerMod);

        Map<String, Double> prevBetweenness = new HashMap<>();
        String currBetweennessMode = anatomy.betweennessMode();
        boolean betweennessModeChanged = false;
        String betweennessModeNote = null;
        if (previousSnapshot != null && previousSnapshot.analytics() != null) {
            String prevMode = previousSnapshot.analytics().betweennessMode();
            if (prevMode == null || prevMode.isBlank()) prevMode = "exact";
            if (!prevMode.equals(currBetweennessMode)) {
                betweennessModeChanged = true;
                betweennessModeNote = "centrality_delta:betweenness_mode_changed(" + prevMode + "->" + currBetweennessMode + ")";
            } else {
                for (AnalyzeModel.ComponentMetrics cm : previousSnapshot.analytics().components()) {
                    prevBetweenness.put(cm.id(), cm.betweenness());
                }
            }
        }

        List<AnalyzeModel.ComponentMetrics> compMetrics = new ArrayList<>();
        int tfAtRisk = 0;
        int activeBursts = 0;
        for (AnalyzeModel.StaticModule m : stat.modules()) {
            Integer tf = behavior.truckFactor().get(m.id());
            if (tf != null && tf == 1) tfAtRisk++;
            int burst = behavior.activeBurstLen().getOrDefault(m.id(), 0);
            if (burst >= GitBehavior.BURST_MIN_LEN) activeBursts++;
            Double prevB = betweennessModeChanged ? null : prevBetweenness.get(m.id());
            double currB = anatomy.betweenness().getOrDefault(m.id(), 0.0);
            Double delta = prevB == null ? null : GraphAnatomy.round6(currB - prevB);
            Map<String, Integer> sb = new TreeMap<>(satdByMod.getOrDefault(m.id(), Map.of()));
            int fossils = sb.getOrDefault("b_gt365", 0);

            compMetrics.add(new AnalyzeModel.ComponentMetrics(
                    m.id(), m.name(), m.repoId(), m.outside(), m.files(), m.testFiles(), m.lines(),
                    anatomy.blastCount().getOrDefault(m.id(), 0),
                    anatomy.blastShare().getOrDefault(m.id(), 0.0),
                    anatomy.outboundReach().getOrDefault(m.id(), 0),
                    0,
                    anatomy.fanIn().getOrDefault(m.id(), 0),
                    anatomy.fanOut().getOrDefault(m.id(), 0),
                    currB,
                    anatomy.pageRank().getOrDefault(m.id(), 0.0),
                    delta,
                    anatomy.inCycleNodes().contains(m.id()),
                    anatomy.linkOverloadNodes().contains(m.id()),
                    behavior.churn90dCommits().getOrDefault(m.id(), 0),
                    behavior.churn90dLines().getOrDefault(m.id(), 0),
                    burst,
                    tf,
                    behavior.ownershipEntropy90d().get(m.id()),
                    behavior.topAuthorDoaShare().get(m.id()),
                    hotspots.getOrDefault(m.id(), "stable_low"),
                    findingsPerMod.getOrDefault(m.id(), 0),
                    0,
                    sb,
                    fossils
            ));

            // Add deterministic component note
            ObjectNode cBody = AnalyzeModel.COMPACT_JSON.createObjectNode();
            cBody.put("name", m.name());
            cBody.put("kind", m.kind());
            cBody.put("plain", m.files().size() + " file(s), " + m.lines() + " lines"
                    + (m.testFiles().isEmpty() ? "" : ", " + m.testFiles().size() + " related test(s)"));
            cBody.put("for", "Static module grouping (" + m.kind() + ") across " + m.files().size() + " file(s).");
            cBody.put("how", String.format(Locale.ROOT,
                    "Fan-in %d, fan-out %d, blast radius %d upstream module(s), %d commit(s) in 90d%s.",
                    anatomy.fanIn().getOrDefault(m.id(), 0),
                    anatomy.fanOut().getOrDefault(m.id(), 0),
                    anatomy.blastCount().getOrDefault(m.id(), 0),
                    behavior.churn90dCommits().getOrDefault(m.id(), 0),
                    tf != null ? ", truck factor " + tf : ""));
            ArrayNode fa = cBody.putArray("files");
            for (String f : m.files()) fa.add(f);
            notes.add(new AnalyzeModel.AnalysisNote("component:" + AnalyzeGit.shortSha(m.id()), "component", m.repoId(), cBody, List.of(), "high", "static", null));
        }

        // Add deterministic connection, brief, band, tech, door, table notes
        for (AnalyzeModel.StaticEdge e : stat.edges()) {
            ObjectNode eb = AnalyzeModel.COMPACT_JSON.createObjectNode();
            eb.put("from", e.from());
            eb.put("to", e.to());
            eb.put("form", e.kind());
            eb.put("passes", e.weight() + " static " + e.kind() + " reference(s)");
            notes.add(new AnalyzeModel.AnalysisNote("connection:" + AnalyzeGit.shortSha(e.from() + ">" + e.to()), "connection", null, eb, List.of(), "high", "static", null));
        }

        List<AnalyzeModel.RepoRef> repos = scans.stream().map(RepoScanner.ScanOutput::repo).toList();
        List<AnalyzeModel.PinnedDep> allDeps = new ArrayList<>();
        List<String> allLimits = new ArrayList<>();
        int totalFiles = 0;
        int totalLoc = 0;
        for (RepoScanner.ScanOutput s : scans) {
            allDeps.addAll(s.pinnedDeps());
            allLimits.addAll(s.limits());
            for (AnalyzeModel.ScannedFile f : s.files()) {
                if (f.category() != AnalyzeModel.FileCategory.EXCLUDED && f.category() != AnalyzeModel.FileCategory.LOCKFILE) {
                    totalFiles++;
                    totalLoc += f.lines();
                }
            }
        }
        allLimits.add("Static analysis mode ($0): run `codezaiku analyze --depth standard` or `--depth deep` for grounded LLM Q&A, end-to-end flows, and Staff-Engineer findings.");

        ObjectNode briefBody = AnalyzeModel.COMPACT_JSON.createObjectNode();
        briefBody.put("text", String.format(Locale.ROOT,
                "%s spans %d repository/repositories (%d files, %,d LOC) organized into %d static module(s) with %d dependency edge(s), %.1f%% DSM propagation cost, and %d circular dependency cycle(s).",
                workspaceName, repos.size(), totalFiles, totalLoc, stat.modules().size(), stat.edges().size(),
                anatomy.dsmPropagationCost() * 100.0, anatomy.cycleCount()));
        notes.add(new AnalyzeModel.AnalysisNote("brief:static", "brief", null, briefBody, List.of(), "high", "static", null));

        ObjectNode bandBody = AnalyzeModel.COMPACT_JSON.createObjectNode();
        bandBody.put("text", workspaceName + " · " + stat.modules().size() + " modules · " + stat.doors().size() + " entry doors · " + stat.tables().size() + " tables");
        notes.add(new AnalyzeModel.AnalysisNote("band:static", "band", null, bandBody, List.of(), "high", "static", null));

        int hiddenNoStatic = (int) behavior.couplings().stream().filter(c -> !c.hasStaticEdge()).count();
        List<String> suppressed = new ArrayList<>(behavior.suppressedReasons());
        if (betweennessModeNote != null) suppressed.add(betweennessModeNote);

        GraphAnatomy.SurvivalMedian km = SnapshotDiff.findingSurvival(chronologicalHistory);
        if (km.suppressedReason() != null) suppressed.add(km.suppressedReason());

        AnalyzeModel.ProductAnalytics analytics = new AnalyzeModel.ProductAnalytics(
                anatomy.dsmPropagationCost(),
                anatomy.cycleCount(),
                anatomy.cycles(),
                anatomy.crossRepoEdgeCount(),
                tfAtRisk,
                hiddenNoStatic,
                activeBursts,
                behavior.rework14dRatio(),
                behavior.reworkTrendDir(),
                behavior.reworkPValue(),
                km.medianDays(),
                km.ciLowDays(),
                km.ciHighDays(),
                satdTotal,
                satdFossilShare,
                suppressed,
                compMetrics,
                behavior.couplings(),
                allGitEvents.size(),
                !allGitEvents.isEmpty(),
                currBetweennessMode
        );

        int findingCount = (int) notes.stream().filter(n -> "finding".equals(n.type())).count();
        AnalyzeModel.SnapshotManifest manifest = new AnalyzeModel.SnapshotManifest(
                snapshotId, workspaceId, workspaceName, nowMs,
                AnalyzeModel.Depth.STATIC.wire(), AnalyzeModel.Optimize.LOCAL_ONLY.wire(),
                null, null, 0.0, durationSecs, repos,
                notes.size(), findingCount, List.of(), AnalyzeModel.PROMPT_VERSION
        );

        AnalyzeModel.AnalysisSnapshot snap = new AnalyzeModel.AnalysisSnapshot(
                manifest, repos, allDeps, stat.doors(), stat.tables(), stat.opsSignals(),
                stat.modules(), stat.edges(), analytics, notes, List.of(), null, allLimits
        );

        if (previousSnapshot != null) {
            AnalyzeModel.SnapshotDiffData diff = SnapshotDiff.compare(previousSnapshot, snap, Set.of());
            snap = new AnalyzeModel.AnalysisSnapshot(
                    manifest, repos, allDeps, stat.doors(), stat.tables(), stat.opsSignals(),
                    stat.modules(), stat.edges(), analytics, notes, List.of(), diff, allLimits
            );
        }
        return snap;
    }

    static String qualify(String repoId, String relPath, boolean multiRepo) {
        return multiRepo ? repoId + ":" + relPath : relPath;
    }
}
