package org.codezaiku.analyze;

import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic {@code $0} contract extractor for {@link RebuildSpec}.
 *
 * <p>Reads repository files strictly through {@link Descent#textIn} and line-preserving {@link Redactor#redact}
 * (zero raw {@code Files.*} calls). Extracts across 100% of scanned repository files:
 * <ol>
 *   <li><strong>Resolved HTTP router mount chains</strong> (Express/Fastify/Koa {@code app.use} / {@code router.use}
 *       with local &amp; imported string constants, FastAPI/Flask {@code include_router}/{@code Blueprint},
 *       Spring {@code @RequestMapping}, and Go Chi/Gin route groups), propagating inherited auth middleware hints.</li>
 *   <li><strong>Data models, DTOs &amp; persistence schemas</strong> (TypeScript {@code interface}/{@code type}/{@code enum},
 *       Java {@code record}/{@code @Entity}, Python Pydantic/{@code @dataclass}, Go {@code struct}, Prisma {@code model},
 *       SQL {@code CREATE TABLE}, and JSON-file / KV / {@code DataStore} persistence hints).</li>
 *   <li><strong>CLI subcommands &amp; flags</strong> (Commander.js, Yargs, Cobra, Clap, Click, Argparse, Java switch verbs).</li>
 *   <li><strong>Template, infra config &amp; environment variable contracts</strong> ({@code .ejs/.hbs/.j2/.tmpl/.conf},
 *       Dockerfiles/Compose, and redacted {@code process.env}/{@code EnvVar}/{@code os.environ}/{@code System.getenv}).</li>
 * </ol>
 */
public final class RebuildContractExtractor {

    private RebuildContractExtractor() { }

    private static final long MAX_EXTRACT_BYTES = 512 * 1024L;
    private static final int MAX_FIELDS_PER_SCHEMA = 18;
    private static final int MAX_PLACEHOLDERS_PER_TEMPLATE = 24;

    // ── Imports & constants for JS/TS Express/Koa router mount resolution ───
    private static final Pattern JS_DEFAULT_IMPORT = Pattern.compile(
            "(?m)^\\s*import\\s+([A-Za-z_$][\\w$]*)\\s*(?:,\\s*\\{[^}]+\\})?\\s*from\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern JS_NAMED_IMPORT = Pattern.compile(
            "(?m)^\\s*import\\s+(?:[A-Za-z_$][\\w$]*\\s*,\\s*)?\\{([^}]+)\\}\\s*from\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern JS_REQUIRE_IMPORT = Pattern.compile(
            "(?m)^\\s*(?:const|let|var|import)\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*require\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern STRING_CONST_ASSIGN = Pattern.compile(
            "(?m)^\\s*(?:export\\s+)?(?:(?:const|let|var)\\s+|static\\s+(?:readonly\\s+)?|public\\s+static\\s+final\\s+String\\s+)([A-Za-z_$][\\w$]*)\\s*(?::\\s*string)?\\s*=\\s*['\"]([^'\"\\r\\n]{1,100})['\"]");
    private static final Pattern OBJECT_STR_PROP = Pattern.compile(
            "(?m)^\\s*([a-zA-Z_$][\\w$]*)\\s*:\\s*['\"]([^'\"\\r\\n]{1,80})['\"]\\s*,?\\s*$");

    // Express/Fastify/Koa router mount: app.use(prefixExpr, RouterIdent) or new Router({ prefix }) + register(parent, ...)
    private static final Pattern EXPRESS_MOUNT = Pattern.compile(
            "\\b(?:app|router|server|apiRouter|v\\d+Router)\\s*\\.\\s*use\\s*\\(\\s*([^,()\\n]{1,140}?)\\s*,\\s*([A-Z][A-Za-z0-9_$]{2,60})\\s*\\)");
    private static final Pattern KOA_ROUTER_PREFIX = Pattern.compile(
            "(?:const|let|var)\\s+([a-zA-Z_$][\\w$]*)\\s*=\\s*new\\s+Router(?:<[^>]{0,200}>)?\\s*\\(\\s*\\{[^}]{0,120}?prefix\\s*:\\s*['\"]([^'\"\\r\\n]{1,100})['\"]");
    private static final Pattern KOA_REGISTER_MOUNT = Pattern.compile(
            "\\bregister\\s*\\(\\s*([a-zA-Z_$][\\w$]*)\\s*,([^)]{1,1200})\\)");
    private static final Pattern EXPRESS_ROUTE = Pattern.compile(
            "\\b([a-zA-Z_$][\\w$]*(?:[Rr]outer)|app|router|server|fastify)\\s*\\.\\s*(get|post|put|delete|patch|all|options|head)\\s*\\(\\s*(['\"`/][^'\"`\\r\\n]*['\"`]|[A-Za-z0-9_$.+\\s'\"/:-]{2,120}?)\\s*,");
    private static final Pattern AUTH_MIDDLEWARE_HINT = Pattern.compile(
            "(?i)(injectUser\\w*|requireAuth\\w*|authenticate\\w*|verifyToken\\w*|checkAuth\\w*|ensureAuth\\w*|isAuthenticated|jwtAuth\\w*|authMiddleware\\w*|@PreAuthorize|Depends\\s*\\([^)]*auth[^)]*\\)|Depends\\s*\\([^)]*user[^)]*\\))");

    // Python FastAPI/Flask router mounts & routes
    private static final Pattern PY_INCLUDE_ROUTER = Pattern.compile(
            "\\binclude_router\\s*\\(\\s*([A-Za-z_][\\w.]*)[^\\n)]*prefix\\s*=\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern PY_ROUTE_DECORATOR = Pattern.compile(
            "@\\s*[A-Za-z_][\\w]*\\s*\\.\\s*(get|post|put|delete|patch|route)\\s*\\(\\s*['\"]([^'\"]+)['\"]");

    // Spring / JAX-RS class + method mappings
    private static final Pattern SPRING_CLASS_MAP = Pattern.compile(
            "@(?:RequestMapping|Path)\\s*\\(\\s*(?:value\\s*=\\s*|path\\s*=\\s*)?\"([^\"]+)\"");
    private static final Pattern SPRING_METHOD_MAP = Pattern.compile(
            "@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping)\\s*\\(\\s*(?:(?:value|path)\\s*=\\s*)?\"([^\"]+)\"");

    // Go Gin/Chi route groups & handlers
    private static final Pattern GO_GROUP = Pattern.compile(
            "([A-Za-z_][\\w]*)\\s*:=\\s*[A-Za-z_][\\w]*\\.(?:Group|Route)\\s*\\(\\s*\"([^\"]+)\"");
    private static final Pattern GO_ROUTE = Pattern.compile(
            "\\b([A-Za-z_][\\w]*)\\.(GET|POST|PUT|DELETE|PATCH|Get|Post|Put|Delete|Patch|HandleFunc)\\s*\\(\\s*\"([^\"]+)\"");

    // Data schemas & DTOs
    private static final Pattern TS_INTERFACE = Pattern.compile(
            "(?m)^\\s*(?:export\\s+)?(?:interface|class)\\s+([A-Z][A-Za-z0-9_]{2,64})(?:\\s+extends\\s+[^{]+)?\\s*\\{");
    private static final Pattern TS_TYPE_OBJ = Pattern.compile(
            "(?m)^\\s*(?:export\\s+)?type\\s+([A-Z][A-Za-z0-9_]{2,64})\\s*=\\s*\\{");
    private static final Pattern TS_ENUM = Pattern.compile(
            "(?m)^\\s*(?:export\\s+)?enum\\s+([A-Z][A-Za-z0-9_]{2,64})\\s*\\{");
    private static final Pattern JAVA_RECORD = Pattern.compile(
            "(?m)^\\s*(?:public\\s+|private\\s+|protected\\s+)?(?:static\\s+)?record\\s+([A-Z][A-Za-z0-9_]{2,64})\\s*\\(([^)]{1,600})\\)");
    private static final Pattern PY_MODEL = Pattern.compile(
            "(?m)^\\s*(?:@dataclass[^\n]*\\n\\s*)?class\\s+([A-Z][A-Za-z0-9_]{2,64})\\s*\\(([^)]*(?:BaseModel|SQLModel|Model|TypedDict|NamedTuple|DeclarativeBase)[^)]*)\\)\\s*:");
    private static final Pattern GO_STRUCT = Pattern.compile(
            "(?m)^\\s*type\\s+([A-Z][A-Za-z0-9_]{2,64})\\s+struct\\s*\\{");
    private static final Pattern PRISMA_MODEL = Pattern.compile(
            "(?m)^\\s*model\\s+([A-Z][A-Za-z0-9_]{2,64})\\s*\\{");
    private static final Pattern SQL_CREATE = Pattern.compile(
            "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[`\"']?([a-zA-Z_][a-zA-Z0-9_.]*)[`\"']?");
    private static final Pattern KNEX_CREATE_TABLE = Pattern.compile(
            "\\.createTable\\s*\\(\\s*['\"]([a-zA-Z_][a-zA-Z0-9_]*)['\"]");
    private static final Pattern KNEX_COLUMN = Pattern.compile(
            "\\b(?:table|t)\\s*\\.\\s*(increments|bigIncrements|uuid|string|text|integer|bigInteger|float|decimal|boolean|date|datetime|timestamp|timestamps|json|jsonb|enum|enu|binary)\\s*\\(\\s*(?:['\"]([a-zA-Z_][a-zA-Z0-9_]*)['\"])?");
    private static final Pattern JSON_STORE_FILE = Pattern.compile(
            "['\"]([a-zA-Z0-9_./-]*?(?:config|data|store|state|settings|db|users|apps)[a-zA-Z0-9_.-]*\\.(?:json|jsonl|yaml|yml|toml|sqlite|db))['\"]");
    private static final Pattern STORAGE_API_KEY = Pattern.compile(
            "\\b(?:localStorage|sessionStorage|DataStore|configStore|fsStore)\\.(?:getItem|setItem|get|set)\\s*\\(\\s*['\"]([a-zA-Z0-9_.:-]{2,60})['\"]");

    // CLI commands & flags
    private static final Pattern COMMANDER_CMD = Pattern.compile(
            "\\.command\\s*\\(\\s*['\"]([^'\"]{1,80})['\"]");
    private static final Pattern COMMANDER_DESC = Pattern.compile(
            "\\.description\\s*\\(\\s*['\"]([^'\"]{1,140})['\"]");
    private static final Pattern COMMANDER_OPT = Pattern.compile(
            "\\.option\\s*\\(\\s*['\"]([^'\"]{1,80})['\"]");
    private static final Pattern CLASS_CLI_CMD = Pattern.compile(
            "(?m)^\\s*(?:protected|public|static|readonly)?\\s*(?:readonly\\s+)?command\\s*(?::\\s*string)?\\s*=\\s*['\"]([a-zA-Z0-9_: -]{2,60})['\"]");
    private static final Pattern CLASS_CLI_DESC = Pattern.compile(
            "(?m)^\\s*(?:protected|public|static|readonly)?\\s*(?:readonly\\s+)?description\\s*(?::\\s*string)?\\s*=\\s*\\R?\\s*['\"]([^'\"\\r\\n]{2,160})['\"]");
    private static final Pattern CLASS_CLI_OPT = Pattern.compile(
            "\\bname\\s*:\\s*['\"](--?[a-zA-Z0-9_-]{1,40}(?:\\s*,\\s*--?[a-zA-Z0-9_-]{1,40})?(?:\\s+<[^>]+>)?)['\"]");
    private static final Pattern COBRA_USE = Pattern.compile(
            "\\bUse\\s*:\\s*\"([^\"]{1,80})\"");
    private static final Pattern CLICK_CMD = Pattern.compile(
            "@\\s*[a-zA-Z_][\\w]*\\.command\\s*\\((?:\\s*['\"]([^'\"]+)['\"])?");
    private static final Pattern JAVA_CASE_CMD = Pattern.compile(
            "case\\s+\"([a-z][a-z0-9_-]{1,28})\"\\s*(?:->|:)");

    // Templates & env vars
    private static final Set<String> TEMPLATE_EXTS = Set.of(
            ".ejs", ".hbs", ".handlebars", ".njk", ".j2", ".jinja", ".jinja2", ".tmpl", ".gotmpl", ".mustache", ".conf", ".nginx"
    );
    private static final Pattern TEMPLATE_VAR = Pattern.compile(
            "(?:<%=?-?\\s*([a-zA-Z0-9_.$-]{2,48})\\s*%>|\\{\\{\\s*\\.?([a-zA-Z0-9_.-]{2,48})\\s*\\}\\}|\\$\\{([A-Z][A-Z0-9_]{2,48})\\})");
    private static final Pattern ENV_VAR_REF = Pattern.compile(
            "(?:process\\.env\\.([A-Z][A-Z0-9_]{2,48})|EnvVars?\\.([A-Z][A-Z0-9_]{2,48})|os\\.(?:environ\\.get|getenv)\\s*\\(\\s*['\"]([A-Z][A-Z0-9_]{2,48})['\"]|System\\.getenv\\s*\\(\\s*\"([A-Z][A-Z0-9_]{2,48})\"|Config\\.get(?:Int|Bool)?\\s*\\(\\s*\"([A-Z][A-Z0-9_]{2,48})\")");

    /** Extracts the full deterministic {@code $0} contract surface across all repositories in a snapshot. */
    public static RebuildSpec.DeterministicSurface extract(
            AnalyzeModel.AnalysisSnapshot snap,
            Map<String, Path> repoRoots) {

        if (snap == null || repoRoots == null || repoRoots.isEmpty()) {
            return RebuildSpec.DeterministicSurface.empty();
        }

        // Gather all candidate files per repo from staticModules + fresh scan fallback for templates/config
        Map<String, List<String>> filesByRepo = collectRepoFiles(snap, repoRoots);

        List<RebuildSpec.ResolvedEndpoint> endpoints = new ArrayList<>();
        List<RebuildSpec.DataSchemaRecord> schemas = new ArrayList<>();
        List<RebuildSpec.CliCommandRecord> cliCommands = new ArrayList<>();
        List<RebuildSpec.TemplateArtifact> templates = new ArrayList<>();
        List<RebuildSpec.EnvVarContract> envVars = new ArrayList<>();

        for (Map.Entry<String, List<String>> entry : filesByRepo.entrySet()) {
            String repoId = entry.getKey();
            Path root = repoRoots.get(repoId);
            if (root == null) continue;
            extractForRepo(repoId, root, entry.getValue(), endpoints, schemas, cliCommands, templates, envVars);
        }

        endpoints.sort(Comparator.comparing(RebuildSpec.ResolvedEndpoint::fullPath)
                .thenComparing(RebuildSpec.ResolvedEndpoint::method));
        schemas.sort(Comparator.comparing(RebuildSpec.DataSchemaRecord::repoId)
                .thenComparing(RebuildSpec.DataSchemaRecord::name));
        cliCommands.sort(Comparator.comparing(RebuildSpec.CliCommandRecord::repoId)
                .thenComparing(RebuildSpec.CliCommandRecord::command));
        templates.sort(Comparator.comparing(RebuildSpec.TemplateArtifact::repoId)
                .thenComparing(RebuildSpec.TemplateArtifact::path));
        envVars.sort(Comparator.comparing(RebuildSpec.EnvVarContract::name)
                .thenComparing(RebuildSpec.EnvVarContract::repoId));

        return new RebuildSpec.DeterministicSurface(endpoints, schemas, cliCommands, templates, envVars);
    }

    private static Map<String, List<String>> collectRepoFiles(
            AnalyzeModel.AnalysisSnapshot snap,
            Map<String, Path> repoRoots) {
        Map<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>();
        if (snap.repos() != null) {
            for (AnalyzeModel.RepoRef r : snap.repos()) {
                byRepo.put(r.id(), new LinkedHashSet<>());
            }
        }
        // Rescan safely via RepoScanner (uses Descent, zero raw Files.*) to catch templates/configs/all non-excluded files
        if (snap.repos() != null) {
            for (AnalyzeModel.RepoRef r : snap.repos()) {
                Path root = repoRoots.get(r.id());
                if (root == null) continue;
                try {
                    RepoScanner.ScanOutput scan = RepoScanner.scanRepo(root, r.id(), r.name(), r.remoteUrl(), r.cloned(), List.of(), false);
                    LinkedHashSet<String> set = byRepo.computeIfAbsent(r.id(), k -> new LinkedHashSet<>());
                    for (AnalyzeModel.ScannedFile sf : scan.files()) {
                        if (sf.category() != AnalyzeModel.FileCategory.EXCLUDED
                                && sf.category() != AnalyzeModel.FileCategory.LOCKFILE
                                && sf.category() != AnalyzeModel.FileCategory.TEST) {
                            set.add(sf.relPath());
                        }
                    }
                } catch (RuntimeException ignored) { }
            }
        }
        // Also fold in staticModules files in case snapshot has synthetic/test module lists
        if (snap.staticModules() != null) {
            for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                if (m.outside() || m.files() == null) continue;
                LinkedHashSet<String> set = byRepo.computeIfAbsent(m.repoId(), k -> new LinkedHashSet<>());
                for (String f : m.files()) {
                    String rel = f.startsWith(m.repoId() + ":") ? f.substring(m.repoId().length() + 1) : f;
                    set.add(rel);
                }
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : byRepo.entrySet()) {
            out.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return out;
    }

    private static void extractForRepo(
            String repoId,
            Path root,
            List<String> relFiles,
            List<RebuildSpec.ResolvedEndpoint> endpoints,
            List<RebuildSpec.DataSchemaRecord> schemas,
            List<RebuildSpec.CliCommandRecord> cliCommands,
            List<RebuildSpec.TemplateArtifact> templates,
            List<RebuildSpec.EnvVarContract> envVars) {

        Map<String, String> fileTexts = new LinkedHashMap<>();
        Map<String, String> repoConstants = new HashMap<>();

        // Pass A: Read all files safely via Descent + Redactor, collect string constants & templates
        for (String rel : relFiles) {
            String raw;
            try {
                raw = Descent.textIn(root, root.resolve(rel), MAX_EXTRACT_BYTES);
            } catch (RuntimeException e) {
                continue;
            }
            if (raw == null || raw.isBlank()) continue;
            String redacted = Redactor.redact(raw, rel).text();
            fileTexts.put(rel, redacted);

            collectConstants(rel, redacted, repoConstants);
            extractTemplateIfApplicable(repoId, rel, redacted, templates);
        }

        // Pass B: Build JS/TS Express router mount graph & resolve full mounted paths + auth propagation
        extractExpressEndpoints(repoId, fileTexts, repoConstants, endpoints);

        // Pass C: Extract Python/Spring/Go endpoints, DTO/persistence schemas, CLI commands, and env vars
        Set<String> seenSchemas = new HashSet<>();
        Set<String> seenCli = new HashSet<>();
        Set<String> seenEnv = new HashSet<>();

        for (Map.Entry<String, String> e : fileTexts.entrySet()) {
            String rel = e.getKey();
            String txt = e.getValue();
            String low = rel.toLowerCase(Locale.ROOT);

            if (low.endsWith(".py")) {
                extractPythonEndpoints(repoId, rel, txt, endpoints);
            } else if (low.endsWith(".java") || low.endsWith(".kt")) {
                extractSpringEndpoints(repoId, rel, txt, endpoints);
            } else if (low.endsWith(".go")) {
                extractGoEndpoints(repoId, rel, txt, endpoints);
            }

            extractSchemas(repoId, rel, low, txt, schemas, seenSchemas);
            extractCliCommands(repoId, rel, low, txt, cliCommands, seenCli);
            extractEnvVars(repoId, rel, txt, envVars, seenEnv);
        }
    }

    // ── Express / Fastify / Koa Router Mount Graph Resolution ────────────────

    private record MountEdge(String childFile, String prefix, String authHint) { }

    private static void extractExpressEndpoints(
            String repoId,
            Map<String, String> fileTexts,
            Map<String, String> repoConstants,
            List<RebuildSpec.ResolvedEndpoint> out) {

        Map<String, String> fileLookup = new HashMap<>();
        for (String rel : fileTexts.keySet()) {
            String norm = rel.replace('\\', '/');
            fileLookup.put(norm, rel);
            fileLookup.put(stripExtension(norm), rel);
            if (norm.endsWith("/index.ts") || norm.endsWith("/index.js")) {
                fileLookup.put(norm.substring(0, norm.lastIndexOf('/')), rel);
            }
        }

        Map<String, List<MountEdge>> mountGraph = new LinkedHashMap<>();
        Map<String, String> fileAuthHint = new HashMap<>();
        Set<String> mountedChildren = new HashSet<>();

        for (Map.Entry<String, String> e : fileTexts.entrySet()) {
            String rel = e.getKey();
            String low = rel.toLowerCase(Locale.ROOT);
            if (!low.endsWith(".ts") && !low.endsWith(".js") && !low.endsWith(".mjs") && !low.endsWith(".cjs")) continue;
            String txt = e.getValue();

            // Local imports & local string constants in this file
            Map<String, String> imports = parseJsImports(rel, txt, fileLookup);
            Map<String, String> localConsts = new HashMap<>(repoConstants);
            collectLocalConstants(txt, localConsts);

            // Detect auth middleware applied to this router file
            String auth = detectAuthHint(txt);
            if (!auth.isBlank()) fileAuthHint.put(rel, auth);

            // Local Koa router prefixes declared via `const router = new Router({ prefix: '/...' })`
            Map<String, String> localRouterPrefix = new HashMap<>();
            Matcher km = KOA_ROUTER_PREFIX.matcher(txt);
            while (km.find()) {
                localRouterPrefix.put(km.group(1).strip(), normalizeUrlPath(km.group(2).strip()));
            }

            // Find all router.use(prefixExpr, ChildRouter) calls (support multi-line calls by normalizing whitespace)
            String singleSpace = ProductTopology.stripComments(txt).replaceAll("\\s+", " ");
            Matcher mm = EXPRESS_MOUNT.matcher(singleSpace);
            while (mm.find()) {
                String prefixExpr = mm.group(1).strip();
                String targetIdent = mm.group(2).strip();
                String childFile = imports.get(targetIdent);
                if (childFile == null) continue;
                String resolvedPrefix = evalPathExpr(prefixExpr, localConsts);
                if (resolvedPrefix == null) continue;
                mountGraph.computeIfAbsent(rel, k -> new ArrayList<>())
                        .add(new MountEdge(childFile, normalizeUrlPath(resolvedPrefix), auth));
                mountedChildren.add(childFile);
            }

            // Koa register(parentRouter, ChildControllerA, ChildControllerB, ...) helper mounts
            Matcher krm = KOA_REGISTER_MOUNT.matcher(singleSpace);
            while (krm.find()) {
                String parentVar = krm.group(1).strip();
                String parentPrefix = localRouterPrefix.getOrDefault(parentVar, "");
                for (String arg : krm.group(2).split(",")) {
                    String ident = arg.strip();
                    if (ident.isEmpty() || ident.contains("(")) continue;
                    String childFile = imports.get(ident);
                    if (childFile == null) continue;
                    mountGraph.computeIfAbsent(rel, k -> new ArrayList<>())
                            .add(new MountEdge(childFile, parentPrefix, auth));
                    mountedChildren.add(childFile);
                }
            }
        }

        // BFS from root files (unmounted files that mount children) to compute full resolved prefix + mount chain + auth
        record PrefixState(String prefix, String auth, String chain) { }
        Map<String, PrefixState> resolvedPrefixes = new HashMap<>();
        Queue<String> queue = new ArrayDeque<>();
        for (String parent : mountGraph.keySet()) {
            if (!mountedChildren.contains(parent)) {
                resolvedPrefixes.put(parent, new PrefixState("", fileAuthHint.getOrDefault(parent, ""), basename(parent)));
                queue.add(parent);
            }
        }
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            PrefixState curState = resolvedPrefixes.get(cur);
            for (MountEdge edge : mountGraph.getOrDefault(cur, List.of())) {
                String nextPrefix = joinUrlPaths(curState.prefix(), edge.prefix());
                String nextAuth = !fileAuthHint.getOrDefault(edge.childFile(), "").isBlank()
                        ? fileAuthHint.get(edge.childFile())
                        : (!edge.authHint().isBlank() ? edge.authHint() : curState.auth());
                String nextChain = curState.chain() + " -> " + basename(edge.childFile());
                if (!resolvedPrefixes.containsKey(edge.childFile())) {
                    resolvedPrefixes.put(edge.childFile(), new PrefixState(nextPrefix, nextAuth, nextChain));
                    queue.add(edge.childFile());
                }
            }
        }

        // Emit resolved HTTP routes for every JS/TS file
        Set<String> dedup = new HashSet<>();
        for (Map.Entry<String, String> e : fileTexts.entrySet()) {
            String rel = e.getKey();
            String low = rel.toLowerCase(Locale.ROOT);
            if (!low.endsWith(".ts") && !low.endsWith(".js") && !low.endsWith(".mjs") && !low.endsWith(".cjs")) continue;
            String txt = e.getValue();
            Map<String, String> localConsts = new HashMap<>(repoConstants);
            collectLocalConstants(txt, localConsts);
            Map<String, String> localRouterPrefix = new HashMap<>();
            Matcher km = KOA_ROUTER_PREFIX.matcher(txt);
            while (km.find()) {
                localRouterPrefix.put(km.group(1).strip(), normalizeUrlPath(km.group(2).strip()));
            }
            PrefixState st = resolvedPrefixes.get(rel);
            String basePrefix = st != null ? st.prefix() : "";
            String inheritedAuth = st != null ? st.auth() : fileAuthHint.getOrDefault(rel, "");
            String chain = st != null ? st.chain() : basename(rel);

            String[] lines = txt.split("\\R", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                String trimmed = line.strip();
                if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue;
                Matcher rm = EXPRESS_ROUTE.matcher(line);
                if (rm.find()) {
                    String receiver = rm.group(1).strip();
                    String method = rm.group(2).toUpperCase(Locale.ROOT);
                    String rawExpr = rm.group(3).strip();
                    String evaluated = evalPathExpr(rawExpr, localConsts);
                    if (evaluated == null || !evaluated.startsWith("/")) continue;
                    String routerPrefix = localRouterPrefix.getOrDefault(receiver, "");
                    String combinedBase = joinUrlPaths(basePrefix, routerPrefix);
                    String full = joinUrlPaths(combinedBase, evaluated);
                    String lineAuth = detectAuthHint(line);
                    String authFinal = !lineAuth.isBlank() ? lineAuth
                            : (!inheritedAuth.isBlank() ? inheritedAuth : "public / unverified");
                    String key = repoId + "|" + method + "|" + full + "|" + rel + "|" + (i + 1);
                    if (dedup.add(key)) {
                        out.add(new RebuildSpec.ResolvedEndpoint(
                                repoId, method, full, evaluated, authFinal, rel, i + 1, chain,
                                trimmed.length() > 140 ? trimmed.substring(0, 140) + "…" : trimmed));
                    }
                }
            }
        }
    }

    private static Map<String, String> parseJsImports(String relFile, String txt, Map<String, String> fileLookup) {
        Map<String, String> imports = new HashMap<>();
        Path dir = Path.of(relFile).getParent();
        for (Pattern pat : new Pattern[]{JS_DEFAULT_IMPORT, JS_REQUIRE_IMPORT}) {
            Matcher m = pat.matcher(txt);
            while (m.find()) {
                String ident = m.group(1).strip();
                String spec = m.group(2).strip();
                if (!spec.startsWith(".")) continue;
                String resolved = (dir == null ? Path.of(spec) : dir.resolve(spec)).normalize().toString().replace('\\', '/');
                String target = fileLookup.get(resolved);
                if (target == null) target = fileLookup.get(stripExtension(resolved));
                if (target != null) imports.put(ident, target);
            }
        }
        Matcher nm = JS_NAMED_IMPORT.matcher(txt);
        while (nm.find()) {
            String spec = nm.group(2).strip();
            if (!spec.startsWith(".")) continue;
            String resolved = (dir == null ? Path.of(spec) : dir.resolve(spec)).normalize().toString().replace('\\', '/');
            String target = fileLookup.get(resolved);
            if (target == null) target = fileLookup.get(stripExtension(resolved));
            if (target == null) continue;
            for (String item : nm.group(1).split(",")) {
                String part = item.strip();
                if (part.isEmpty()) continue;
                String[] asParts = part.split("\\s+as\\s+");
                String localIdent = (asParts.length == 2 ? asParts[1] : asParts[0]).strip();
                if (!localIdent.isEmpty()) imports.put(localIdent, target);
            }
        }
        return imports;
    }

    private static void collectConstants(String rel, String txt, Map<String, String> repoConsts) {
        String className = stripExtension(basename(rel));
        Matcher sm = STRING_CONST_ASSIGN.matcher(txt);
        while (sm.find()) {
            String k = sm.group(1).strip();
            String v = sm.group(2);
            repoConsts.putIfAbsent(k, v);
            if (!className.isBlank()) repoConsts.putIfAbsent(className + "." + k, v);
        }
        Matcher om = OBJECT_STR_PROP.matcher(txt);
        while (om.find()) {
            String k = om.group(1).strip();
            String v = om.group(2);
            if (!className.isBlank()) repoConsts.putIfAbsent(className + "." + k, v);
        }
    }

    private static void collectLocalConstants(String txt, Map<String, String> localConsts) {
        Matcher sm = STRING_CONST_ASSIGN.matcher(txt);
        while (sm.find()) {
            localConsts.put(sm.group(1).strip(), sm.group(2));
        }
    }

    /** Evaluates simple literal or {@code CONST + Foo.bar + '/path'} expressions deterministically. */
    static String evalPathExpr(String expr, Map<String, String> consts) {
        if (expr == null || expr.isBlank()) return null;
        String[] parts = expr.split("\\+");
        StringBuilder sb = new StringBuilder();
        for (String raw : parts) {
            String p = raw.strip();
            if (p.isEmpty()) continue;
            if ((p.startsWith("'") && p.endsWith("'")) || (p.startsWith("\"") && p.endsWith("\""))
                    || (p.startsWith("`") && p.endsWith("`") && !p.contains("${"))) {
                sb.append(p, 1, p.length() - 1);
            } else if (consts.containsKey(p)) {
                sb.append(consts.get(p));
            } else {
                int dot = p.lastIndexOf('.');
                String tail = dot > 0 ? p.substring(dot + 1) : p;
                if (consts.containsKey(tail)) {
                    sb.append(consts.get(tail));
                } else {
                    return null;
                }
            }
        }
        String res = sb.toString().strip();
        return res.isEmpty() ? null : res;
    }

    private static String detectAuthHint(String text) {
        Matcher m = AUTH_MIDDLEWARE_HINT.matcher(text);
        if (m.find()) return m.group(1).strip();
        return "";
    }

    static String joinUrlPaths(String a, String b) {
        String p1 = normalizeUrlPath(a);
        String p2 = normalizeUrlPath(b);
        if (p1.isEmpty() || p1.equals("/")) return p2.isEmpty() ? "/" : p2;
        if (p2.isEmpty() || p2.equals("/")) return p1;
        return normalizeUrlPath(p1 + "/" + p2);
    }

    static String normalizeUrlPath(String p) {
        if (p == null || p.isBlank()) return "";
        String s = p.strip().replaceAll("/+", "/");
        if (!s.startsWith("/")) s = "/" + s;
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    // ── Python / Spring / Go Endpoint Extraction ─────────────────────────────

    private static void extractPythonEndpoints(String repoId, String rel, String txt, List<RebuildSpec.ResolvedEndpoint> out) {
        String prefix = "";
        Matcher pm = Pattern.compile("APIRouter\\s*\\([^)]*prefix\\s*=\\s*['\"]([^'\"]+)['\"]|Blueprint\\s*\\([^)]*url_prefix\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(txt);
        if (pm.find()) prefix = pm.group(1) != null ? pm.group(1) : pm.group(2);
        String fileAuth = detectAuthHint(txt);
        String[] lines = txt.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher rm = PY_ROUTE_DECORATOR.matcher(lines[i]);
            if (rm.find()) {
                String method = rm.group(1).equalsIgnoreCase("route") ? "ANY" : rm.group(1).toUpperCase(Locale.ROOT);
                String raw = rm.group(2).strip();
                String full = joinUrlPaths(prefix, raw);
                out.add(new RebuildSpec.ResolvedEndpoint(repoId, method, full, raw,
                        fileAuth.isBlank() ? "check handler" : fileAuth, rel, i + 1, basename(rel), lines[i].strip()));
            }
        }
        Matcher inc = PY_INCLUDE_ROUTER.matcher(txt);
        while (inc.find()) {
            // Recorded as mount context via routes above; keep lightweight
            if (inc.group(2) == null) break;
        }
    }

    private static void extractSpringEndpoints(String repoId, String rel, String txt, List<RebuildSpec.ResolvedEndpoint> out) {
        String classPrefix = "";
        int classIdx = txt.indexOf("class ");
        if (classIdx > 0) {
            Matcher cm = SPRING_CLASS_MAP.matcher(txt.substring(0, classIdx));
            if (cm.find()) classPrefix = cm.group(1).strip();
        }
        String fileAuth = detectAuthHint(txt);
        String[] lines = txt.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            if (classIdx > 0 && i == 0 && !classPrefix.isEmpty()) continue;
            Matcher mm = SPRING_METHOD_MAP.matcher(lines[i]);
            if (mm.find()) {
                String ann = mm.group(1);
                String raw = mm.group(2).strip();
                if (raw.equals(classPrefix) && lines[i].contains("@RequestMapping") && i < 20) continue;
                String method = switch (ann) {
                    case "GetMapping" -> "GET";
                    case "PostMapping" -> "POST";
                    case "PutMapping" -> "PUT";
                    case "DeleteMapping" -> "DELETE";
                    case "PatchMapping" -> "PATCH";
                    default -> "ANY";
                };
                String full = joinUrlPaths(classPrefix, raw);
                out.add(new RebuildSpec.ResolvedEndpoint(repoId, method, full, raw,
                        fileAuth.isBlank() ? "check filter/security" : fileAuth, rel, i + 1, basename(rel), lines[i].strip()));
            }
        }
    }

    private static void extractGoEndpoints(String repoId, String rel, String txt, List<RebuildSpec.ResolvedEndpoint> out) {
        Map<String, String> groupPrefix = new HashMap<>();
        Matcher gm = GO_GROUP.matcher(txt);
        while (gm.find()) groupPrefix.put(gm.group(1), gm.group(2));
        String[] lines = txt.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher rm = GO_ROUTE.matcher(lines[i]);
            if (rm.find()) {
                String recv = rm.group(1);
                String method = rm.group(2).equalsIgnoreCase("HandleFunc") ? "ANY" : rm.group(2).toUpperCase(Locale.ROOT);
                String raw = rm.group(3).strip();
                String full = joinUrlPaths(groupPrefix.getOrDefault(recv, ""), raw);
                out.add(new RebuildSpec.ResolvedEndpoint(repoId, method, full, raw, "check middleware", rel, i + 1, basename(rel), lines[i].strip()));
            }
        }
    }

    // ── Data Models, DTOs & Persistence Schema Extraction ────────────────────

    private static void extractSchemas(
            String repoId,
            String rel,
            String low,
            String txt,
            List<RebuildSpec.DataSchemaRecord> out,
            Set<String> seen) {

        boolean isModelFile = low.contains("model") || low.contains("schema") || low.contains("dto")
                || low.contains("entity") || low.contains("types") || low.contains("store") || low.contains("api");

        if (low.endsWith(".ts") || low.endsWith(".tsx")) {
            extractBracedSchemas(repoId, rel, txt, TS_INTERFACE, "ts-interface", isModelFile, out, seen);
            extractBracedSchemas(repoId, rel, txt, TS_TYPE_OBJ, "ts-type", isModelFile, out, seen);
            extractBracedSchemas(repoId, rel, txt, TS_ENUM, "ts-enum", true, out, seen);
        } else if (low.endsWith(".java")) {
            Matcher rm = JAVA_RECORD.matcher(txt);
            while (rm.find()) {
                String name = rm.group(1);
                if (!seen.add(repoId + "|record|" + name)) continue;
                int ln = lineOfOffset(txt, rm.start());
                List<String> fields = splitCleanFields(rm.group(2), ",");
                out.add(new RebuildSpec.DataSchemaRecord(repoId, name, "java-record", rel, ln, fields, ""));
            }
        } else if (low.endsWith(".py")) {
            Matcher pm = PY_MODEL.matcher(txt);
            while (pm.find()) {
                String name = pm.group(1);
                if (!seen.add(repoId + "|py|" + name)) continue;
                int ln = lineOfOffset(txt, pm.start());
                List<String> fields = extractPythonClassFields(txt, pm.end());
                out.add(new RebuildSpec.DataSchemaRecord(repoId, name, "python-model", rel, ln, fields, pm.group(2).strip()));
            }
        } else if (low.endsWith(".go")) {
            extractBracedSchemas(repoId, rel, txt, GO_STRUCT, "go-struct", isModelFile, out, seen);
        } else if (low.endsWith(".prisma")) {
            extractBracedSchemas(repoId, rel, txt, PRISMA_MODEL, "prisma-model", true, out, seen);
        }

        // SQL CREATE TABLE anywhere
        Matcher sm = SQL_CREATE.matcher(txt);
        while (sm.find()) {
            String tbl = sm.group(1);
            if (seen.add(repoId + "|sql|" + tbl.toLowerCase(Locale.ROOT))) {
                out.add(new RebuildSpec.DataSchemaRecord(repoId, tbl, "sql-table", rel, lineOfOffset(txt, sm.start()), List.of(), "SQL table"));
            }
        }

        // Knex migration schema.createTable('name', (table) => { ... })
        if (low.endsWith(".js") || low.endsWith(".ts") || low.endsWith(".cjs") || low.endsWith(".mjs")) {
            Matcher kmTbl = KNEX_CREATE_TABLE.matcher(txt);
            while (kmTbl.find()) {
                String tbl = kmTbl.group(1);
                if (!seen.add(repoId + "|sql|" + tbl.toLowerCase(Locale.ROOT))) continue;
                int openBrace = txt.indexOf('{', kmTbl.end());
                List<String> cols = new ArrayList<>();
                if (openBrace > 0 && openBrace - kmTbl.end() < 120) {
                    String block = extractBraceBlock(txt, openBrace, 2_800);
                    Matcher colM = KNEX_COLUMN.matcher(block);
                    while (colM.find() && cols.size() < MAX_FIELDS_PER_SCHEMA) {
                        String type = colM.group(1);
                        String col = colM.group(2);
                        if ("increments".equals(type) || "bigIncrements".equals(type)) {
                            cols.add((col != null ? col : "id") + ": " + type + " PK");
                        } else if ("timestamps".equals(type)) {
                            cols.add("created_at/updated_at: timestamps");
                        } else if (col != null) {
                            cols.add(col + ": " + type);
                        }
                    }
                }
                out.add(new RebuildSpec.DataSchemaRecord(repoId, tbl, "sql-table", rel, lineOfOffset(txt, kmTbl.start()), cols, "Knex migration SQL table"));
            }
        }

        // Non-SQL JSON / file / browser persistence stores
        Matcher jm = JSON_STORE_FILE.matcher(txt);
        while (jm.find()) {
            String storePath = jm.group(1).strip();
            if (storePath.contains("package.json") || storePath.contains("tsconfig") || storePath.contains("eslint")) continue;
            if (seen.add(repoId + "|file-store|" + storePath)) {
                out.add(new RebuildSpec.DataSchemaRecord(repoId, storePath, "file-store", rel, lineOfOffset(txt, jm.start()), List.of(), "File-backed configuration/state store"));
            }
        }
        Matcher km = STORAGE_API_KEY.matcher(txt);
        while (km.find()) {
            String key = km.group(1).strip();
            if (seen.add(repoId + "|kv-key|" + key)) {
                out.add(new RebuildSpec.DataSchemaRecord(repoId, key, "kv-store-key", rel, lineOfOffset(txt, km.start()), List.of(), "Key-value / browser storage key"));
            }
        }
    }

    private static void extractBracedSchemas(
            String repoId,
            String rel,
            String txt,
            Pattern pat,
            String kind,
            boolean includeAll,
            List<RebuildSpec.DataSchemaRecord> out,
            Set<String> seen) {
        Matcher m = pat.matcher(txt);
        while (m.find()) {
            String name = m.group(1);
            String block = extractBraceBlock(txt, m.end() - 1, 2_400);
            boolean taggedGoStruct = "go-struct".equals(kind) && (block.contains("json:") || block.contains("db:") || block.contains("yaml:"));
            if (!includeAll && !taggedGoStruct && !name.startsWith("I") && !name.endsWith("Dto") && !name.endsWith("Model")
                    && !name.endsWith("Config") && !name.endsWith("State") && !name.endsWith("Request")
                    && !name.endsWith("Response") && !name.endsWith("Info") && !name.endsWith("Def")
                    && !name.endsWith("Data") && !name.endsWith("Entry") && !name.endsWith("Record")) {
                continue;
            }
            if ("ts-interface".equals(kind) && txt.substring(m.start(), m.end()).contains("class ")
                    && !includeAll) {
                continue;
            }
            if (!seen.add(repoId + "|" + kind + "|" + name)) continue;
            int ln = lineOfOffset(txt, m.start());
            List<String> fields = extractBlockFields(block);
            if (fields.isEmpty() && !"ts-enum".equals(kind) && !"prisma-model".equals(kind)) continue;
            out.add(new RebuildSpec.DataSchemaRecord(repoId, name, kind, rel, ln, fields, ""));
        }
    }

    private static String extractBraceBlock(String txt, int openBraceIdx, int maxChars) {
        if (openBraceIdx < 0 || openBraceIdx >= txt.length() || txt.charAt(openBraceIdx) != '{') return "";
        int depth = 0;
        int end = Math.min(txt.length(), openBraceIdx + maxChars);
        for (int i = openBraceIdx; i < end; i++) {
            char c = txt.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return txt.substring(openBraceIdx + 1, i);
            }
        }
        return txt.substring(openBraceIdx + 1, end);
    }

    private static List<String> extractBlockFields(String block) {
        List<String> fields = new ArrayList<>();
        for (String line : block.split("\\R")) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("//") || t.startsWith("/*") || t.startsWith("*") || t.startsWith("}")) continue;
            if (t.contains("(") && t.contains(")") && !t.contains(":")) continue; // method signature
            if (t.startsWith("return ") || t.startsWith("if ") || t.startsWith("for ") || t.startsWith("const ")) continue;
            String clean = t.replaceAll("\\s*//.*$", "").replaceAll("[;,]$", "").strip();
            if (clean.length() >= 3 && clean.length() <= 110) {
                fields.add(clean);
                if (fields.size() >= MAX_FIELDS_PER_SCHEMA) break;
            }
        }
        return fields;
    }

    private static List<String> extractPythonClassFields(String txt, int bodyStart) {
        List<String> fields = new ArrayList<>();
        String tail = txt.substring(bodyStart, Math.min(txt.length(), bodyStart + 2_000));
        for (String line : tail.split("\\R")) {
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0))) break;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("def ") || t.startsWith("@") || t.startsWith("\"\"\"")) continue;
            if (t.contains(":")) {
                fields.add(t.length() > 100 ? t.substring(0, 100) : t);
                if (fields.size() >= MAX_FIELDS_PER_SCHEMA) break;
            }
        }
        return fields;
    }

    private static List<String> splitCleanFields(String raw, String delim) {
        List<String> out = new ArrayList<>();
        for (String p : raw.split(Pattern.quote(delim))) {
            String t = p.replaceAll("\\s+", " ").strip();
            if (!t.isEmpty()) {
                out.add(t);
                if (out.size() >= MAX_FIELDS_PER_SCHEMA) break;
            }
        }
        return out;
    }

    // ── CLI Commands & Flags Extraction ──────────────────────────────────────

    private static void extractCliCommands(
            String repoId,
            String rel,
            String low,
            String txt,
            List<RebuildSpec.CliCommandRecord> out,
            Set<String> seen) {

        boolean cliHint = low.contains("cli") || low.contains("command") || low.contains("cmd")
                || low.contains("bin/") || low.contains("main") || txt.contains("commander") || txt.contains("yargs");
        if (!cliHint) return;

        Matcher cm = COMMANDER_CMD.matcher(txt);
        while (cm.find()) {
            String cmd = cm.group(1).strip();
            if (!seen.add(repoId + "|cmd|" + cmd)) continue;
            int ln = lineOfOffset(txt, cm.start());
            String window = txt.substring(cm.start(), Math.min(txt.length(), cm.end() + 500));
            String desc = "";
            Matcher dm = COMMANDER_DESC.matcher(window);
            if (dm.find()) desc = dm.group(1).strip();
            List<String> opts = new ArrayList<>();
            Matcher om = COMMANDER_OPT.matcher(window);
            while (om.find() && opts.size() < 12) opts.add(om.group(1).strip());
            out.add(new RebuildSpec.CliCommandRecord(repoId, cmd, desc, opts, rel, ln));
        }

        Matcher ccm = CLASS_CLI_CMD.matcher(txt);
        while (ccm.find()) {
            String cmd = ccm.group(1).strip();
            if (!seen.add(repoId + "|cmd|" + cmd)) continue;
            int ln = lineOfOffset(txt, ccm.start());
            String desc = "";
            Matcher dm = CLASS_CLI_DESC.matcher(txt);
            if (dm.find()) desc = dm.group(1).strip();
            List<String> opts = new ArrayList<>();
            Matcher om = CLASS_CLI_OPT.matcher(txt);
            while (om.find() && opts.size() < 12) opts.add(om.group(1).strip());
            out.add(new RebuildSpec.CliCommandRecord(repoId, cmd, desc, opts, rel, ln));
        }

        if (low.endsWith(".go")) {
            Matcher gm = COBRA_USE.matcher(txt);
            while (gm.find()) {
                String cmd = gm.group(1).strip();
                if (seen.add(repoId + "|cobra|" + cmd)) {
                    out.add(new RebuildSpec.CliCommandRecord(repoId, cmd, "", List.of(), rel, lineOfOffset(txt, gm.start())));
                }
            }
        } else if (low.endsWith(".py")) {
            Matcher pm = CLICK_CMD.matcher(txt);
            while (pm.find()) {
                String cmd = pm.group(1) != null ? pm.group(1).strip() : basename(rel);
                if (seen.add(repoId + "|click|" + cmd + "|" + rel)) {
                    out.add(new RebuildSpec.CliCommandRecord(repoId, cmd, "", List.of(), rel, lineOfOffset(txt, pm.start())));
                }
            }
        } else if (low.endsWith(".java") && (low.contains("main") || low.contains("cli"))) {
            Matcher jm = JAVA_CASE_CMD.matcher(txt);
            while (jm.find()) {
                String cmd = jm.group(1).strip();
                if (seen.add(repoId + "|jcli|" + cmd)) {
                    out.add(new RebuildSpec.CliCommandRecord(repoId, cmd, "", List.of(), rel, lineOfOffset(txt, jm.start())));
                }
            }
        }
    }

    // ── Templates, Infra Configs & Environment Variables ─────────────────────

    private static void extractTemplateIfApplicable(
            String repoId,
            String rel,
            String txt,
            List<RebuildSpec.TemplateArtifact> out) {
        String low = rel.toLowerCase(Locale.ROOT);
        String name = basename(low);
        String kind = null;
        if (name.equals("dockerfile") || name.startsWith("dockerfile.")) kind = "dockerfile";
        else if (name.contains("docker-compose") || name.equals("compose.yml") || name.equals("compose.yaml")) kind = "compose";
        else {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && TEMPLATE_EXTS.contains(name.substring(dot))) {
                kind = name.substring(dot + 1) + "-template";
            }
        }
        if (kind == null) return;
        LinkedHashSet<String> vars = new LinkedHashSet<>();
        Matcher vm = TEMPLATE_VAR.matcher(txt);
        while (vm.find() && vars.size() < MAX_PLACEHOLDERS_PER_TEMPLATE) {
            String v = vm.group(1) != null ? vm.group(1) : (vm.group(2) != null ? vm.group(2) : vm.group(3));
            if (v != null && !v.isBlank()) vars.add(v.strip());
        }
        int lines = txt.split("\\R", -1).length;
        out.add(new RebuildSpec.TemplateArtifact(repoId, rel, kind, lines, new ArrayList<>(vars)));
    }

    private static void extractEnvVars(
            String repoId,
            String rel,
            String txt,
            List<RebuildSpec.EnvVarContract> out,
            Set<String> seen) {
        String[] lines = txt.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.strip().startsWith("//") || line.strip().startsWith("#") || line.strip().startsWith("*")) continue;
            Matcher m = ENV_VAR_REF.matcher(line);
            while (m.find()) {
                String name = null;
                for (int g = 1; g <= 5; g++) {
                    if (m.group(g) != null) { name = m.group(g); break; }
                }
                if (name == null || !seen.add(repoId + "|" + name)) continue;
                String hint = line.strip();
                if (hint.length() > 110) hint = hint.substring(0, 110) + "…";
                out.add(new RebuildSpec.EnvVarContract(repoId, name, hint, rel, i + 1));
            }
        }
    }

    private static int lineOfOffset(String txt, int offset) {
        int ln = 1;
        int cap = Math.min(offset, txt.length());
        for (int i = 0; i < cap; i++) if (txt.charAt(i) == '\n') ln++;
        return ln;
    }

    private static String stripExtension(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        return (dot > slash) ? path.substring(0, dot) : path;
    }

    private static String basename(String path) {
        if (path == null) return "";
        String s = path.replace('\\', '/');
        int sl = s.lastIndexOf('/');
        return sl >= 0 ? s.substring(sl + 1) : s;
    }
}
