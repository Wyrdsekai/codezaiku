package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.chat.OwnPage;
import org.codezaiku.drive.SavedModels;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.codezaiku.drive.Ceiling;

/**
 * Interactive Browser Explorer for {@code codezaiku analyze} — zero Node/React/bundler, pure vanilla
 * HTML/CSS/SVG/ES2020 JS served directly by Java's {@link HttpServer}.
 *
 * <p>Operates in two modes:
 * <ul>
 *   <li><strong>Mounted inside {@code codezaiku web}</strong> at {@code /analyze*} (inheriting {@code WebChat}'s
 *       authentication and {@code OwnPage} CSRF protection, plus one-click "Open in Chat" handoff!).</li>
 *   <li><strong>Standalone via {@code codezaiku analyze serve}</strong> on loopback with {@code OwnPage} CSRF.</li>
 * </ul>
 *
 * <p>All untrusted repository text rendered in the browser uses XSS-safe DOM {@code textContent} builders
 * (never interpolating repo text into {@code innerHTML}) under a strict Content-Security-Policy.
 */
public final class WebAnalyze {

    static final int SLIM_NOTE_THRESHOLD = 2_500;
    static final int MODULE_CLUSTER_THRESHOLD = 40;
    private static final int SLIM_MAX_FINDINGS = 200;
    private static final int SLIM_MAX_ANSWERS = 200;
    private static final int SLIM_MAX_DECISIONS = 100;

    /** Optional hook supplied by WebChat to queue a context note into a project's chat loop and return its URL. */
    @FunctionalInterface
    public interface ChatHandoff {
        String handoff(Path projectRoot, String message) throws IOException;
    }

    private static final int MAX_POST_BYTES = 1_048_576;

    private final ChatHandoff chatHandoff;
    private final Supplier<List<Path>> allowedProjects;
    private final Supplier<Double> maxUsdSupplier;
    private HttpServer standaloneServer;
    private ExecutorService standalonePool;

    public WebAnalyze(ChatHandoff chatHandoff) {
        this(chatHandoff, null, null);
    }

    /**
     * Mounted constructor used by {@code WebChat}: restricts visible workspaces strictly to registered
     * {@code allowedProjects} (so viewers/users cannot browse unrelated private repos in {@code ~/.codezaiku/analysis})
     * and enforces {@code maxUsdSupplier} on browser-triggered Focus Lens / catch-up runs.
     */
    public WebAnalyze(ChatHandoff chatHandoff, Supplier<List<Path>> allowedProjects, Supplier<Double> maxUsdSupplier) {
        this.chatHandoff = chatHandoff;
        this.allowedProjects = allowedProjects;
        this.maxUsdSupplier = maxUsdSupplier;
    }

    public HttpServer startStandalone(String host, int port) throws IOException {
        String h = host == null || host.isBlank() ? "127.0.0.1" : host.strip();
        if (!OwnPage.thisComputer(h)) {
            throw new IllegalArgumentException(
                    "codezaiku analyze serve listens on loopback only (127.0.0.1 / localhost / ::1) because it has no authentication. "
                    + "For network access with sign-in and roles, use `codezaiku web --host 0.0.0.0` and open /analyze.");
        }
        standaloneServer = HttpServer.create(new InetSocketAddress(h, port), 0);
        standaloneServer.createContext("/", x -> {
            try {
                if (!OwnPage.thisComputer(x.getRequestHeaders().getFirst("Host"))) {
                    send(x, 403, "text/plain; charset=utf-8", OwnPage.NAME_REFUSED);
                    return;
                }
                if (!OwnPage.formAllowed(x)) {
                    send(x, 403, "text/plain; charset=utf-8", OwnPage.FORM_REFUSED);
                    return;
                }
                String path = x.getRequestURI().getPath();
                if ("/".equals(path)) {
                    x.getResponseHeaders().add("Location", "/analyze");
                    x.sendResponseHeaders(302, -1);
                    x.close();
                    return;
                }
                handle(x, path, x.getRequestMethod());
            } catch (IllegalArgumentException e) {
                sendJsonError(x, 400, e.getMessage());
            } catch (Exception e) {
                sendJsonError(x, 500, e.getMessage());
            }
        });
        standalonePool = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "cz-analyze-http");
            t.setDaemon(true);
            return t;
        });
        standaloneServer.setExecutor(standalonePool);
        standaloneServer.start();
        return standaloneServer;
    }

    public int port() { return standaloneServer == null ? -1 : standaloneServer.getAddress().getPort(); }
    public void stop() {
        if (standaloneServer != null) standaloneServer.stop(0);
        if (standalonePool != null) standalonePool.shutdownNow();
    }

    /** Handles any {@code /analyze*} request (caller must already enforce auth + {@link OwnPage} CSRF). */
    public boolean handle(HttpExchange x, String path, String method) throws IOException {
        if (!path.equals("/analyze") && !path.startsWith("/analyze/")) return false;
        Map<String, String> q = parseQuery(x.getRequestURI().getRawQuery());

        if (path.equals("/analyze") && "GET".equals(method)) {
            sendHtml(x, 200, EXPLORER_HTML);
            return true;
        }
        if (path.equals("/analyze/explorer.js") && "GET".equals(method)) {
            sendJs(x, EXPLORER_JS);
            return true;
        }
        if (path.equals("/analyze/workspaces") && "GET".equals(method)) {
            handleWorkspaces(x);
            return true;
        }
        if (path.equals("/analyze/products") && "GET".equals(method)) {
            handleProducts(x);
            return true;
        }
        if (path.equals("/analyze/data") && "GET".equals(method)) {
            handleData(x, q);
            return true;
        }
        if (path.equals("/analyze/component") && "GET".equals(method)) {
            handleComponent(x, q);
            return true;
        }
        if (path.equals("/analyze/export") && "GET".equals(method)) {
            handleExport(x, q);
            return true;
        }
        if (path.equals("/analyze/ask") && "POST".equals(method)) {
            handleAsk(x);
            return true;
        }
        if (path.equals("/analyze/lens") && "POST".equals(method)) {
            handleLens(x);
            return true;
        }
        if (path.equals("/analyze/catch-up") && "POST".equals(method)) {
            handleCatchUp(x);
            return true;
        }
        if (path.equals("/analyze/handoff") && "POST".equals(method)) {
            handleHandoff(x);
            return true;
        }
        sendJsonError(x, 404, "Not found: " + path);
        return true;
    }

    private void handleWorkspaces(HttpExchange x) throws IOException {
        ObjectNode root = AnalyzeModel.COMPACT_JSON.createObjectNode();
        ArrayNode arr = root.putArray("workspaces");
        for (AnalyzeModel.WorkspaceConfig ws : visibleWorkspaces()) {
            ObjectNode o = arr.addObject();
            o.put("workspaceId", ws.workspaceId());
            o.put("name", ws.name());
            o.put("latestSnapshotId", ws.latestSnapshotId() == null ? "" : ws.latestSnapshotId());
            o.put("updatedMs", ws.updatedMs());
            o.put("repoCount", ws.repos() == null ? 0 : ws.repos().size());
        }
        ArrayNode presets = root.putArray("presets");
        for (QuestionCatalog.FocusPreset fp : QuestionCatalog.presets().values()) {
            presets.addObject().put("slug", fp.slug()).put("title", fp.title()).put("prompt", fp.prompt());
        }
        root.put("chatEnabled", chatHandoff != null);
        sendJson(x, 200, root);
    }

    private void handleProducts(HttpExchange x) throws IOException {
        if (allowedProjects != null) {
            Set<String> allowedWs = new HashSet<>();
            for (AnalyzeModel.WorkspaceConfig ws : visibleWorkspaces()) allowedWs.add(ws.workspaceId());
            List<Path> allowedDirs = allowedProjects.get();
            AnalyzeModel.TopologyRegistry reg = AnalysisStore.loadRegistry();
            List<AnalyzeModel.RepoFingerprint> allowedFps = new ArrayList<>();
            if (reg.repos() != null) {
                for (AnalyzeModel.RepoFingerprint fp : reg.repos().values()) {
                    boolean ok = (fp.workspaceId() != null && allowedWs.contains(fp.workspaceId()));
                    if (!ok && allowedDirs != null && fp.rootPath() != null && !fp.rootPath().isBlank()) {
                        for (Path p : allowedDirs) {
                            if (AnalysisStore.samePath(p.toAbsolutePath().normalize().toString(), fp.rootPath())) {
                                ok = true;
                                break;
                            }
                        }
                    }
                    if (ok) allowedFps.add(fp);
                }
            }
            ProductTopology.TopologyReport scoped = ProductTopology.analyze(
                    allowedFps, reg.overrides(), reg.ignoredMissing(), Map.of());
            sendJson(x, 200, AnalyzeModel.COMPACT_JSON.valueToTree(scoped));
            return;
        }
        sendJson(x, 200, AnalyzeModel.COMPACT_JSON.valueToTree(AnalysisStore.evaluateTopology()));
    }

    private void handleData(HttpExchange x, Map<String, String> q) throws IOException {
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(q.get("workspace"), q.get("project"));
        if (ws == null) {
            ObjectNode empty = AnalyzeModel.COMPACT_JSON.createObjectNode();
            empty.put("empty", true);
            empty.put("chatEnabled", chatHandoff != null);
            sendJson(x, 200, empty);
            return;
        }
        String snapId = q.get("snapshot");
        if (snapId == null || snapId.isBlank()) snapId = ws.latestSnapshotId();
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.loadSnapshot(ws.workspaceId(), snapId);
        if (snap == null) {
            sendJsonError(x, 404, "Snapshot not found");
            return;
        }

        List<AnalyzeModel.AnalysisSnapshot> allSnaps = AnalysisStore.loadAllSnapshots(ws.workspaceId());
        boolean wantSlim = "1".equals(q.get("slim")) || "true".equalsIgnoreCase(q.get("slim"))
                || (snap.notes() != null && snap.notes().size() > SLIM_NOTE_THRESHOLD);
        AnalyzeModel.AnalysisSnapshot payloadSnap = wantSlim ? slimSnapshot(snap) : snap;
        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.put("empty", false);
        out.put("chatEnabled", chatHandoff != null);
        out.put("slim", wantSlim);
        out.put("totalNoteCount", snap.notes() == null ? 0 : snap.notes().size());
        out.set("clusters", buildModuleClusters(snap));
        out.set("workspace", AnalyzeModel.COMPACT_JSON.valueToTree(ws));
        out.set("snapshot", AnalyzeModel.COMPACT_JSON.valueToTree(payloadSnap));

        ArrayNode snapList = out.putArray("snapshots");
        for (AnalyzeModel.AnalysisSnapshot s : allSnaps) {
            ObjectNode sm = snapList.addObject();
            sm.put("snapshotId", s.manifest().snapshotId());
            sm.put("createdMs", s.manifest().createdMs());
            sm.put("depth", s.manifest().depth());
            sm.put("findingCount", s.manifest().findingCount());
            sm.put("dsm", s.analytics() == null ? 0.0 : s.analytics().dsmPropagationCost());
            sm.put("cycles", s.analytics() == null ? 0 : s.analytics().cycleCount());
        }

        // Freshness check
        String freshness = "current";
        int behind = 0;
        if (!snap.repos().isEmpty()) {
            AnalysisAwareness.Context ctx = AnalysisAwareness.detect(Path.of(snap.repos().get(0).rootPath()));
            if (ctx != null) {
                freshness = ctx.freshnessBadge();
                behind = ctx.commitsBehind();
            }
        }
        out.put("freshness", freshness);
        out.put("commitsBehind", behind);
        sendJson(x, 200, out);
    }

    /**
     * Projects a huge snapshot into a browser-safe slim view keeping all structural map data
     * (brief, stories, features, bases, places, components, connections, flows/stages/cards/asks,
     * whatifs, top findings, recent decisions, and top answers) while bounding massive Q&amp;A payloads.
     */
    static AnalyzeModel.AnalysisSnapshot slimSnapshot(AnalyzeModel.AnalysisSnapshot snap) {
        if (snap == null || snap.notes() == null || snap.notes().size() <= SLIM_NOTE_THRESHOLD) return snap;
        List<AnalyzeModel.AnalysisNote> kept = new ArrayList<>();
        int findings = 0;
        int answers = 0;
        int decisions = 0;
        for (AnalyzeModel.AnalysisNote n : snap.notes()) {
            String t = n.type() == null ? "" : n.type();
            switch (t) {
                case "finding" -> {
                    if (findings++ < SLIM_MAX_FINDINGS) kept.add(n);
                }
                case "answer" -> {
                    if (answers++ < SLIM_MAX_ANSWERS) kept.add(n);
                }
                case "decision", "waiting", "promise", "moment", "change" -> {
                    if (decisions++ < SLIM_MAX_DECISIONS) kept.add(n);
                }
                default -> kept.add(n);
            }
        }
        return new AnalyzeModel.AnalysisSnapshot(
                snap.manifest(), snap.repos(), snap.pinnedDeps(), snap.doors(), snap.tables(), snap.opsSignals(),
                snap.staticModules(), snap.staticEdges(), snap.analytics(), kept, snap.lenses(), snap.diff(), snap.limits());
    }

    /** Lazy on-demand component detail endpoint serving unclipped notes/doors/tables for one clicked component. */
    private void handleComponent(HttpExchange x, Map<String, String> q) throws IOException {
        String comp = q.get("component");
        if (comp == null || comp.isBlank()) {
            sendJsonError(x, 400, "Query parameter 'component' is required");
            return;
        }
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(q.get("workspace"), q.get("project"));
        if (ws == null) { sendJsonError(x, 404, "Workspace not found"); return; }
        String snapId = q.get("snapshot");
        if (snapId == null || snapId.isBlank()) snapId = ws.latestSnapshotId();
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.loadSnapshot(ws.workspaceId(), snapId);
        if (snap == null) { sendJsonError(x, 404, "Snapshot not found"); return; }
        ObjectNode detail = buildComponentDetail(snap, comp);
        if (detail == null) { sendJsonError(x, 404, "Component not found: " + comp); return; }
        sendJson(x, 200, detail);
    }

    /**
     * Extracts full unclipped details (metrics, module metadata, all findings, all Staff-Engineer Q&amp;A answers,
     * decisions, screens, entry doors, data tables, edges, and hidden couplings) for a single component. Pure.
     */
    static ObjectNode buildComponentDetail(AnalyzeModel.AnalysisSnapshot snap, String componentIdOrName) {
        if (snap == null || componentIdOrName == null || componentIdOrName.isBlank()) return null;
        String needle = componentIdOrName.strip();

        AnalyzeModel.ComponentMetrics matchedMetrics = null;
        if (snap.analytics() != null && snap.analytics().components() != null) {
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                if (cm.id().equals(needle) || cm.name().equals(needle)) { matchedMetrics = cm; break; }
            }
            if (matchedMetrics == null) {
                for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                    if (cm.id().equalsIgnoreCase(needle) || cm.name().equalsIgnoreCase(needle)) { matchedMetrics = cm; break; }
                }
            }
        }
        AnalyzeModel.StaticModule matchedModule = null;
        if (snap.staticModules() != null) {
            for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                if (m.id().equals(needle) || m.name().equals(needle)) { matchedModule = m; break; }
            }
            if (matchedModule == null) {
                for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                    if (m.id().equalsIgnoreCase(needle) || m.name().equalsIgnoreCase(needle)) { matchedModule = m; break; }
                }
            }
        }
        if (matchedMetrics == null && matchedModule == null) return null;

        String id = matchedMetrics != null ? matchedMetrics.id() : matchedModule.id();
        String name = matchedMetrics != null ? matchedMetrics.name() : matchedModule.name();
        String repoId = matchedMetrics != null ? matchedMetrics.repoId() : matchedModule.repoId();
        List<String> files = matchedMetrics != null ? matchedMetrics.files() : matchedModule.files();
        Set<String> fileSet = new LinkedHashSet<>();
        if (files != null) {
            for (String f : files) {
                String norm = f.replace('\\', '/');
                fileSet.add(norm);
                int col = norm.indexOf(':');
                if (col > 0) fileSet.add(norm.substring(col + 1));
            }
        }

        AnalyzeModel.AnalysisNote compNote = null;
        List<AnalyzeModel.AnalysisNote> findings = new ArrayList<>();
        List<AnalyzeModel.AnalysisNote> answers = new ArrayList<>();
        List<AnalyzeModel.AnalysisNote> decisions = new ArrayList<>();
        List<AnalyzeModel.AnalysisNote> screens = new ArrayList<>();

        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                String t = n.type() == null ? "" : n.type();
                if ("component".equals(t) && (name.equals(n.field("name")) || id.equals(n.field("name")))) {
                    compNote = n;
                    continue;
                }
                if (!noteMatchesComponent(n, id, name, fileSet)) continue;
                switch (t) {
                    case "finding" -> findings.add(n);
                    case "answer" -> answers.add(n);
                    case "decision", "waiting", "promise", "moment", "change" -> decisions.add(n);
                    case "screen" -> screens.add(n);
                    default -> { }
                }
            }
        }

        List<AnalyzeModel.StaticDoor> doors = new ArrayList<>();
        if (snap.doors() != null) {
            for (AnalyzeModel.StaticDoor d : snap.doors()) {
                if (matchesRepoFile(d.repoId(), d.file(), repoId, fileSet)) doors.add(d);
            }
        }
        List<AnalyzeModel.StaticTable> tables = new ArrayList<>();
        if (snap.tables() != null) {
            for (AnalyzeModel.StaticTable tb : snap.tables()) {
                if (matchesRepoFile(tb.repoId(), tb.file(), repoId, fileSet)) tables.add(tb);
            }
        }
        List<AnalyzeModel.StaticEdge> incoming = new ArrayList<>();
        List<AnalyzeModel.StaticEdge> outgoing = new ArrayList<>();
        if (snap.staticEdges() != null) {
            for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
                if (e.to().equals(id) || e.to().equals(name)) incoming.add(e);
                if (e.from().equals(id) || e.from().equals(name)) outgoing.add(e);
            }
        }
        List<AnalyzeModel.HiddenCoupling> hcs = new ArrayList<>();
        if (snap.analytics() != null && snap.analytics().hiddenCouplings() != null) {
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                if (hc.compA().equals(id) || hc.compA().equals(name) || hc.compB().equals(id) || hc.compB().equals(name)) {
                    hcs.add(hc);
                }
            }
        }

        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.put("id", id);
        out.put("name", name);
        out.put("repoId", repoId == null ? "" : repoId);
        out.put("moduleGroup", deriveModuleGroup(id, name, repoId, files));
        if (matchedMetrics != null) out.set("metrics", AnalyzeModel.COMPACT_JSON.valueToTree(matchedMetrics));
        if (matchedModule != null) out.set("module", AnalyzeModel.COMPACT_JSON.valueToTree(matchedModule));
        if (compNote != null) out.set("componentNote", AnalyzeModel.COMPACT_JSON.valueToTree(compNote));
        out.set("findings", AnalyzeModel.COMPACT_JSON.valueToTree(findings));
        out.set("answers", AnalyzeModel.COMPACT_JSON.valueToTree(answers));
        out.set("decisions", AnalyzeModel.COMPACT_JSON.valueToTree(decisions));
        out.set("screens", AnalyzeModel.COMPACT_JSON.valueToTree(screens));
        out.set("doors", AnalyzeModel.COMPACT_JSON.valueToTree(doors));
        out.set("tables", AnalyzeModel.COMPACT_JSON.valueToTree(tables));
        out.set("incomingEdges", AnalyzeModel.COMPACT_JSON.valueToTree(incoming));
        out.set("outgoingEdges", AnalyzeModel.COMPACT_JSON.valueToTree(outgoing));
        out.set("hiddenCouplings", AnalyzeModel.COMPACT_JSON.valueToTree(hcs));
        return out;
    }

    private static boolean noteMatchesComponent(AnalyzeModel.AnalysisNote n, String id, String name, Set<String> fileSet) {
        String on = n.field("on");
        if (!on.isBlank()) {
            if (on.equals(id) || on.equals(name) || on.equalsIgnoreCase(name)) return true;
            // Hidden-coupling findings format "compA > compB"
            if (on.contains(" > ")) {
                for (String part : on.split("\\s*>\\s*")) {
                    if (part.equals(id) || part.equals(name)) return true;
                }
            }
        }
        if (n.grounds() != null && !fileSet.isEmpty()) {
            for (AnalyzeModel.Ground g : n.grounds()) {
                if (g.file() == null || g.file().isBlank()) continue;
                String gf = g.file().replace('\\', '/');
                if (fileSet.contains(gf)) return true;
                int col = gf.indexOf(':');
                if (col > 0 && fileSet.contains(gf.substring(col + 1))) return true;
            }
        }
        return false;
    }

    private static boolean matchesRepoFile(String itemRepo, String itemFile, String compRepo, Set<String> fileSet) {
        if (itemFile == null || itemFile.isBlank() || fileSet.isEmpty()) return false;
        if (compRepo != null && !compRepo.isBlank() && itemRepo != null && !itemRepo.isBlank() && !compRepo.equals(itemRepo)) {
            return false;
        }
        String norm = itemFile.replace('\\', '/');
        if (fileSet.contains(norm)) return true;
        return itemRepo != null && !itemRepo.isBlank() && fileSet.contains(itemRepo + ":" + norm);
    }

    /**
     * Derives a concise hierarchical module group for Repo → Module → Component clustering by
     * stripping standard Java/TS/Python/Go/Terraform source roots. Pure.
     */
    static String deriveModuleGroup(String compId, String compName, String repoId, List<String> files) {
        if (files != null && !files.isEmpty()) {
            Map<String, Integer> freq = new LinkedHashMap<>();
            for (String raw : files) {
                String p = raw.replace('\\', '/');
                int col = p.indexOf(':');
                if (col > 0) p = p.substring(col + 1);
                String group = groupFromFilePath(p);
                if (!group.isBlank()) freq.merge(group, 1, Integer::sum);
            }
            if (!freq.isEmpty()) {
                return freq.entrySet().stream()
                        .max(Map.Entry.comparingByValue())
                        .map(Map.Entry::getKey)
                        .orElse("core");
            }
        }
        String base = (compName == null || compName.isBlank()) ? (compId == null ? "core" : compId) : compName;
        if (repoId != null && !repoId.isBlank() && base.startsWith(repoId + "/")) {
            base = base.substring(repoId.length() + 1);
        }
        int sl = base.indexOf('/');
        return sl > 0 ? base.substring(0, sl) : base;
    }

    private static String groupFromFilePath(String relPath) {
        String p = relPath.replace('\\', '/');
        for (String marker : new String[]{"src/main/java/", "src/main/kotlin/", "src/test/java/"}) {
            int idx = p.indexOf(marker);
            if (idx >= 0) {
                String after = p.substring(idx + marker.length());
                String[] segs = after.split("/");
                int dirs = segs.length - 1;
                if (dirs >= 4) return segs[2] + "/" + segs[3];
                if (dirs >= 3) return segs[2];
                if (dirs >= 1) return segs[0];
                return "core";
            }
        }
        String clean = p;
        for (String root : new String[]{"packages/", "services/", "apps/", "modules/", "crates/", "src/app/", "src/", "app/", "lib/", "pkg/", "internal/", "cmd/"}) {
            if (clean.startsWith(root)) {
                clean = clean.substring(root.length());
                break;
            }
        }
        String[] segs = clean.split("/");
        if (segs.length <= 1) return "core";
        return segs[0];
    }

    /**
     * Builds Repo → Module hierarchical cluster metadata for the interactive map. Recommends grouped
     * view automatically when any single repo or the workspace exceeds {@value #MODULE_CLUSTER_THRESHOLD}
     * internal components. Pure.
     */
    static ObjectNode buildModuleClusters(AnalyzeModel.AnalysisSnapshot snap) {
        ObjectNode root = AnalyzeModel.COMPACT_JSON.createObjectNode();
        root.put("threshold", MODULE_CLUSTER_THRESHOLD);
        ArrayNode groupsArr = root.putArray("groups");
        if (snap == null || snap.analytics() == null || snap.analytics().components() == null) {
            root.put("recommended", false);
            return root;
        }
        Map<String, String> repoNames = new HashMap<>();
        if (snap.repos() != null) {
            for (AnalyzeModel.RepoRef r : snap.repos()) repoNames.put(r.id(), r.name());
        }

        record GroupAccum(String id, String repoId, String repoName, String groupName,
                          List<String> compIds, int[] stats) { }
        // stats: [0]=lines, [1]=maxBlast, [2]=hotspots, [3]=cycles, [4]=findings, [5]=tf1
        Map<String, GroupAccum> groups = new LinkedHashMap<>();
        Map<String, Integer> compsPerRepo = new HashMap<>();
        int totalInternal = 0;

        for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
            if (cm.outside()) continue;
            totalInternal++;
            String rId = cm.repoId() == null ? "" : cm.repoId();
            compsPerRepo.merge(rId, 1, Integer::sum);
            String rName = repoNames.getOrDefault(rId, rId.isBlank() ? snap.manifest().workspaceName() : rId);
            String grp = deriveModuleGroup(cm.id(), cm.name(), rId, cm.files());
            String gid = (rId.isBlank() ? "" : rId + "::") + grp;
            GroupAccum acc = groups.computeIfAbsent(gid, k -> new GroupAccum(gid, rId, rName, grp, new ArrayList<>(), new int[6]));
            acc.compIds().add(cm.id());
            acc.stats()[0] += cm.lines();
            acc.stats()[1] = Math.max(acc.stats()[1], cm.blastRadiusCount());
            if ("hotspot_high".equals(cm.hotspotQuadrant())) acc.stats()[2]++;
            if (cm.inCycle()) acc.stats()[3]++;
            acc.stats()[4] += cm.openFindingsCount();
            if (cm.truckFactor() != null && cm.truckFactor() == 1) acc.stats()[5]++;
        }

        boolean recommended = totalInternal > MODULE_CLUSTER_THRESHOLD
                || compsPerRepo.values().stream().anyMatch(c -> c > MODULE_CLUSTER_THRESHOLD);
        root.put("recommended", recommended);
        root.put("totalComponents", totalInternal);

        List<GroupAccum> ordered = new ArrayList<>(groups.values());
        ordered.sort(Comparator.comparingInt((GroupAccum g) -> g.compIds().size()).reversed()
                .thenComparing(g -> g.repoName() + "/" + g.groupName(), String.CASE_INSENSITIVE_ORDER));
        for (GroupAccum g : ordered) {
            ObjectNode o = groupsArr.addObject();
            o.put("id", g.id());
            o.put("repoId", g.repoId());
            o.put("repoName", g.repoName());
            o.put("groupName", g.groupName());
            o.put("componentCount", g.compIds().size());
            o.put("totalLines", g.stats()[0]);
            o.put("maxBlastRadius", g.stats()[1]);
            o.put("hotspotCount", g.stats()[2]);
            o.put("cycleCount", g.stats()[3]);
            o.put("findingCount", g.stats()[4]);
            o.put("tfAtRiskCount", g.stats()[5]);
            ArrayNode ids = o.putArray("componentIds");
            for (String cid : g.compIds()) ids.add(cid);
        }
        return root;
    }

    private void handleExport(HttpExchange x, Map<String, String> q) throws IOException {
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(q.get("workspace"), q.get("project"));
        if (ws == null) { sendJsonError(x, 404, "Workspace not found"); return; }
        String snapId = q.get("snapshot");
        if (snapId == null || snapId.isBlank()) snapId = ws.latestSnapshotId();
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.loadSnapshot(ws.workspaceId(), snapId);
        if (snap == null) { sendJsonError(x, 404, "Snapshot not found"); return; }

        String format = q.getOrDefault("format", "html").toLowerCase(Locale.ROOT);
        String lens = q.get("lens");
        String safeSlug = AnalysisStore.slugify(ws.name());
        String filename;
        String mime;
        String body;
        switch (format) {
            case "md", "markdown" -> {
                filename = safeSlug + "-briefing.md";
                mime = "text/markdown; charset=utf-8";
                body = BriefingRenderer.renderMarkdown(snap, lens);
            }
            case "json" -> {
                filename = safeSlug + "-snapshot.json";
                mime = "application/json; charset=utf-8";
                body = AnalyzeModel.JSON.writeValueAsString(snap);
            }
            case "architecture" -> {
                filename = "ARCHITECTURE.md";
                mime = "text/markdown; charset=utf-8";
                body = BriefingRenderer.renderArchitectureDoc(snap);
            }
            case "agents" -> {
                filename = "AGENTS.md";
                mime = "text/markdown; charset=utf-8";
                body = BriefingRenderer.renderAgentsDoc(snap);
            }
            default -> {
                filename = safeSlug + "-briefing.html";
                mime = "text/html; charset=utf-8";
                body = BriefingRenderer.renderHtml(snap, lens);
            }
        }
        x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        x.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        send(x, 200, mime, body);
    }

    private void handleAsk(HttpExchange x) throws IOException {
        JsonNode req = readJsonBody(x);
        if (req == null) { sendJsonError(x, 413, "Request body too large"); return; }
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(req.path("workspace").asText(null), req.path("project").asText(null));
        if (ws == null) { sendJsonError(x, 404, "Workspace not found"); return; }
        String snapId = req.path("snapshot").asText("");
        if (snapId.isBlank()) snapId = ws.latestSnapshotId();
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.loadSnapshot(ws.workspaceId(), snapId);
        if (snap == null) { sendJsonError(x, 404, "Snapshot not found"); return; }

        String mode = req.path("mode").asText("search").toLowerCase(Locale.ROOT);
        String query = req.path("query").asText("");
        String answer = switch (mode) {
            case "part" -> AnalysisSearch.partDetail(snap, query, Set.of());
            case "impact" -> AnalysisSearch.impactOf(snap, query, Set.of());
            case "lens" -> AnalysisSearch.lensDetail(snap, query);
            case "parts" -> AnalysisSearch.partsSummary(snap);
            default -> AnalysisSearch.formatHits(AnalysisSearch.search(snap, query, Set.of(), 10), query);
        };
        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.put("answer", answer);
        sendJson(x, 200, out);
    }

    private void handleLens(HttpExchange x) throws IOException {
        JsonNode req = readJsonBody(x);
        if (req == null) { sendJsonError(x, 413, "Request body too large"); return; }
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(req.path("workspace").asText(null), null);
        if (ws == null) { sendJsonError(x, 404, "Workspace not found"); return; }
        String snapId = req.path("snapshot").asText("");
        if (snapId.isBlank()) snapId = ws.latestSnapshotId();
        AnalyzeModel.AnalysisSnapshot snap = AnalysisStore.loadSnapshot(ws.workspaceId(), snapId);
        if (snap == null) { sendJsonError(x, 404, "Snapshot not found"); return; }

        String focus = req.path("focus").asText("").strip();
        if (focus.isEmpty()) { sendJsonError(x, 400, "Focus prompt is required"); return; }
        String slug = req.path("slug").asText(null);
        String fromLens = req.path("fromLens").asText(null);
        String optRaw = req.path("optimize").asText("balanced");
        boolean preview = req.path("preview").asBoolean(false);

        QuestionCatalog.ResolvedFocus rf = QuestionCatalog.resolveFocus(focus, slug);
        AnalyzeModel.Optimize opt = AnalyzeModel.Optimize.parse(optRaw);
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(SavedModels.all(), null, null, opt);
        List<AnalyzeModel.StaticModule> targets = FocusLensRunner.selectTargetModules(snap, rf, null);
        long estBytes = Math.max(6_000L, targets.stream().mapToLong(AnalyzeModel.StaticModule::lines).sum() * 42L);
        PreflightEstimator.DepthOption est = PreflightEstimator.estimateFocusLens(estBytes, targets.size(), assign);

        if (preview) {
            ObjectNode p = AnalyzeModel.COMPACT_JSON.createObjectNode();
            p.put("slug", rf.slug());
            p.put("title", rf.title());
            p.put("model", assign.deepEntry().model());
            p.put("hosted", assign.deepEntry().hosted());
            p.put("costLowUsd", est.costLowUsd());
            p.put("costHighUsd", est.costHighUsd());
            p.put("minutesLow", est.minutesLow());
            p.put("minutesHigh", est.minutesHigh());
            ArrayNode tArr = p.putArray("targets");
            for (AnalyzeModel.StaticModule m : targets) tArr.add(m.name());
            sendJson(x, 200, p);
            return;
        }

        Map<String, Path> repoRoots = new LinkedHashMap<>();
        for (AnalyzeModel.RepoRef r : snap.repos()) repoRoots.put(r.id(), Path.of(r.rootPath()));
        Double maxUsd = effectiveMaxUsd(req);
        Ceiling ceil = (maxUsd != null && maxUsd > 0) ? new Ceiling(maxUsd) : null;
        ModelRouter router = ModelRouter.live(assign, ceil, opt);
        AnalyzeModel.FocusLens lens = FocusLensRunner.run(snap, repoRoots, focus, slug, fromLens, router, true, null);
        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.set("lens", AnalyzeModel.COMPACT_JSON.valueToTree(lens));
        sendJson(x, 200, out);
    }

    private void handleCatchUp(HttpExchange x) throws IOException {
        JsonNode req = readJsonBody(x);
        if (req == null) { sendJsonError(x, 413, "Request body too large"); return; }
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(req.path("workspace").asText(null), null);
        if (ws == null) { sendJsonError(x, 404, "Workspace not found"); return; }
        AnalyzeModel.AnalysisSnapshot prev = AnalysisStore.loadSnapshot(ws.workspaceId(), ws.latestSnapshotId());
        if (prev == null) { sendJsonError(x, 404, "Latest snapshot not found"); return; }

        AnalyzeModel.Depth depth = AnalyzeModel.Depth.parse(req.path("depth").asText("static"));
        AnalyzeModel.Optimize opt = AnalyzeModel.Optimize.parse(req.path("optimize").asText("balanced"));
        Double maxUsd = effectiveMaxUsd(req);
        Ceiling ceil = (maxUsd != null && maxUsd > 0) ? new Ceiling(maxUsd) : null;
        ModelRouter router = depth == AnalyzeModel.Depth.STATIC ? null
                : ModelRouter.live(PreflightEstimator.resolveModels(SavedModels.all(), null, null, opt), ceil, opt);
        CatchUpRunner.CatchUpResult res = CatchUpRunner.catchUp(ws, prev, depth, opt, router, false, true, null);
        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.put("upToDate", res.upToDate());
        out.put("snapshotId", res.snapshot().manifest().snapshotId());
        out.set("diff", AnalyzeModel.COMPACT_JSON.valueToTree(res.snapshot().diff()));
        out.set("staleLenses", AnalyzeModel.COMPACT_JSON.valueToTree(res.staleLenses()));
        sendJson(x, 200, out);
    }

    private void handleHandoff(HttpExchange x) throws IOException {
        if (chatHandoff == null) {
            sendJsonError(x, 400, "Chat handoff is only available when running under `codezaiku web`.");
            return;
        }
        JsonNode req = readJsonBody(x);
        if (req == null) { sendJsonError(x, 413, "Request body too large"); return; }
        AnalyzeModel.WorkspaceConfig ws = resolveWorkspace(req.path("workspace").asText(null), null);
        if (ws == null || ws.repos() == null || ws.repos().isEmpty()) {
            sendJsonError(x, 404, "Workspace not found");
            return;
        }
        String message = req.path("message").asText("").strip();
        if (message.isEmpty()) { sendJsonError(x, 400, "Empty handoff message"); return; }
        String cleanMsg = "[Codebase Map reference — verify in source files] "
                + message.replaceAll("[\\r\\n\\p{Cntrl}]+", " ").strip();
        if (cleanMsg.length() > 600) cleanMsg = cleanMsg.substring(0, 597) + "...";
        String url = chatHandoff.handoff(Path.of(ws.repos().get(0).rootPath()), cleanMsg);
        ObjectNode out = AnalyzeModel.COMPACT_JSON.createObjectNode();
        out.put("url", url);
        sendJson(x, 200, out);
    }

    private Double effectiveMaxUsd(JsonNode req) {
        Double fromServer = maxUsdSupplier == null ? null : maxUsdSupplier.get();
        if (fromServer != null && fromServer <= 0) fromServer = null;
        Double fromReq = req.has("maxUsd") && req.get("maxUsd").isNumber() && req.get("maxUsd").asDouble() > 0
                ? req.get("maxUsd").asDouble() : null;
        if (fromServer != null && fromReq != null) return Math.min(fromServer, fromReq);
        return fromServer != null ? fromServer : fromReq;
    }

    /** Workspaces visible to this server: all saved workspaces standalone, or scoped to registered WebChat projects. */
    private List<AnalyzeModel.WorkspaceConfig> visibleWorkspaces() {
        List<AnalyzeModel.WorkspaceConfig> all = AnalysisStore.listWorkspaces();
        if (allowedProjects == null) return all;
        List<Path> allowed = allowedProjects.get();
        if (allowed == null || allowed.isEmpty()) return List.of();
        List<String> allowedNorm = allowed.stream().map(p -> p.toAbsolutePath().normalize().toString()).toList();
        List<AnalyzeModel.WorkspaceConfig> scoped = new ArrayList<>();
        for (AnalyzeModel.WorkspaceConfig ws : all) {
            if (ws.repos() == null) continue;
            for (AnalyzeModel.RepoRef r : ws.repos()) {
                for (String a : allowedNorm) {
                    if (AnalysisStore.samePath(a, r.rootPath())) {
                        scoped.add(ws);
                        break;
                    }
                }
                if (!scoped.isEmpty() && scoped.get(scoped.size() - 1) == ws) break;
            }
        }
        return scoped;
    }

    /** Resolves workspace strictly from {@link #visibleWorkspaces()} without ever spawning git on untrusted paths. */
    private AnalyzeModel.WorkspaceConfig resolveWorkspace(String workspaceId, String projectPath) {
        List<AnalyzeModel.WorkspaceConfig> visible = visibleWorkspaces();
        if (projectPath != null && !projectPath.isBlank()) {
            try {
                String norm = Path.of(projectPath).toAbsolutePath().normalize().toString();
                for (AnalyzeModel.WorkspaceConfig ws : visible) {
                    if (ws.repos() == null) continue;
                    for (AnalyzeModel.RepoRef r : ws.repos()) {
                        if (AnalysisStore.samePath(norm, r.rootPath())) return ws;
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        if (workspaceId != null && !workspaceId.isBlank()) {
            for (AnalyzeModel.WorkspaceConfig ws : visible) {
                if (ws.workspaceId().equals(workspaceId)) return ws;
            }
            return null;
        }
        return visible.isEmpty() ? null : visible.get(0);
    }

    private static JsonNode readJsonBody(HttpExchange x) throws IOException {
        try (InputStream in = x.getRequestBody()) {
            byte[] raw = in.readNBytes(MAX_POST_BYTES + 1);
            if (raw.length > MAX_POST_BYTES) return null;
            if (raw.length == 0) return AnalyzeModel.COMPACT_JSON.createObjectNode();
            return AnalyzeModel.COMPACT_JSON.readTree(raw);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return m;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                m.put(k, v);
            }
        }
        return m;
    }

    private static void sendHtml(HttpExchange x, int status, String html) throws IOException {
        x.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        send(x, status, "text/html; charset=utf-8", html);
    }

    private static void sendJs(HttpExchange x, String js) throws IOException {
        x.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        send(x, 200, "text/javascript; charset=utf-8", js);
    }

    private static void sendJson(HttpExchange x, int status, JsonNode node) throws IOException {
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        send(x, status, "application/json; charset=utf-8", AnalyzeModel.COMPACT_JSON.writeValueAsString(node));
    }

    private static void sendJsonError(HttpExchange x, int status, String msg) throws IOException {
        ObjectNode o = AnalyzeModel.COMPACT_JSON.createObjectNode().put("error", msg == null ? "error" : msg);
        sendJson(x, status, o);
    }

    private static void send(HttpExchange x, int status, String mime, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", mime);
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }

    // ── Zero-Dependency Interactive Explorer HTML/CSS/SVG/JS ─────────────────

    static final String EXPLORER_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>CodeZaiku — Codebase Analysis Explorer</title>
            <style>
            :root{--bg:#0d1117;--panel:#161b22;--card:#1c2330;--ink:#e6edf3;--muted:#8b949e;--line:#30363d;--accent:#58a6ff;--warn:#d29922;--bad:#f85149;--ok:#3fb950;--lens:#bc8cff}
            body.light{--bg:#f6f8fa;--panel:#ffffff;--card:#ffffff;--ink:#1f2328;--muted:#656d76;--line:#d0d7de;--accent:#0969da;--warn:#9a6700;--bad:#cf222e;--ok:#1a7f37;--lens:#8250df}
            *{box-sizing:border-box}
            body{margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--ink);font-size:14px;line-height:1.5}
            header{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:10px 16px;background:var(--panel);border-bottom:1px solid var(--line);position:sticky;top:0;z-index:20}
            .brand{font-weight:700;letter-spacing:.2px;margin-right:6px}
            select,input,button{font:inherit;color:var(--ink);background:var(--card);border:1px solid var(--line);border-radius:6px;padding:5px 9px}
            button{cursor:pointer}
            button:hover{border-color:var(--accent)}
            button.primary{background:var(--accent);color:#fff;border-color:var(--accent)}
            .badge{display:inline-block;padding:2px 7px;border-radius:999px;font-size:11px;font-weight:600;border:1px solid var(--line);background:var(--card)}
            .badge.ok{color:var(--ok);border-color:var(--ok)}
            .badge.warn{color:var(--warn);border-color:var(--warn)}
            .badge.bad{color:var(--bad);border-color:var(--bad)}
            .badge.lens{color:var(--lens);border-color:var(--lens)}
            .tabs{display:flex;gap:4px;padding:8px 16px;background:var(--panel);border-bottom:1px solid var(--line);overflow-x:auto}
            .tab{padding:6px 12px;border-radius:6px;border:1px solid transparent;background:transparent;color:var(--muted)}
            .tab.active{color:var(--ink);background:var(--card);border-color:var(--line);font-weight:600}
            .lens-bar{display:flex;align-items:center;gap:8px;flex-wrap:wrap;padding:7px 16px;background:var(--bg);border-bottom:1px solid var(--line)}
            .layout{display:grid;grid-template-columns:1fr 360px;min-height:calc(100vh - 140px)}
            @media(max-width:960px){.layout{grid-template-columns:1fr}}
            main{padding:16px;overflow-x:auto}
            aside{border-left:1px solid var(--line);background:var(--panel);padding:14px;overflow-y:auto;max-height:calc(100vh - 130px);position:sticky;top:120px}
            .kpi-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(145px,1fr));gap:10px;margin-bottom:16px}
            .kpi{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:10px}
            .kpi-l{font-size:11px;text-transform:uppercase;color:var(--muted)}
            .kpi-v{font-size:20px;font-weight:700;margin-top:2px}
            .card{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:12px;margin-bottom:10px}
            .card h3,.card h4{margin:0 0 6px 0}
            .muted{color:var(--muted)}
            .overlay-bar{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:10px;align-items:center}
            .overlay-bar button.active{background:var(--accent);color:#fff;border-color:var(--accent)}
            svg.map{width:100%;height:auto;background:var(--panel);border:1px solid var(--line);border-radius:8px;display:block}
            .node{cursor:pointer}
            .node rect{rx:8;ry:8;stroke-width:1.6}
            .node.selected rect{stroke:var(--accent);stroke-width:3}
            .node.impacted rect{stroke:var(--warn);stroke-width:2.6}
            .flow-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:10px}
            .lane{border-left:3px solid var(--line);padding:4px 8px;margin:6px 0;background:var(--panel);border-radius:4px}
            .lane-see{border-color:var(--accent)}
            .lane-does{border-color:var(--ok)}
            .lane-rule{border-color:var(--lens)}
            .lane-wrong{border-color:var(--bad)}
            pre{background:var(--bg);border:1px solid var(--line);border-radius:6px;padding:8px;overflow-x:auto;font-size:12px;white-space:pre-wrap}
            .modal{position:fixed;inset:0;background:rgba(0,0,0,.6);display:none;align-items:center;justify-content:center;z-index:50}
            .modal.open{display:flex}
            .modal-box{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:18px;width:min(540px,92vw)}
            .row{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-top:8px}
            </style>
            </head>
            <body>
            <header>
              <span class="brand">CodeZaiku Analyze</span>
              <select id="wsSel" title="Workspace"></select>
              <select id="snapSel" title="Snapshot"></select>
              <span id="freshBadge" class="badge"></span>
              <button id="catchUpBtn" title="Refresh changed modules incrementally">Catch up ($0 static)</button>
              <button id="voiceBtn">Product view</button>
              <button id="themeBtn">Light</button>
              <input id="searchBox" placeholder="Search map, risks, lenses..." style="min-width:200px">
              <a id="dlHtml" style="text-decoration:none"><button type="button">Export HTML</button></a>
              <a id="backChat" href="/" style="text-decoration:none;display:none"><button type="button">Back to Chat</button></a>
            </header>
            <div class="lens-bar" id="lensBar"></div>
            <nav class="tabs" id="tabBar"></nav>
            <div class="layout">
              <main id="mainPane"></main>
              <aside id="sidePane"><div class="muted">Click any module on the map or any finding to inspect details, blast radius, and code quotes.</div></aside>
            </div>
            <div class="modal" id="lensModal">
              <div class="modal-box">
                <h3 style="margin-top:0">New Focus Lens (reuses Base at $0)</h3>
                <div class="muted" style="margin-bottom:8px">Pick a preset or type any custom bias (e.g. "How could the data model be improved?").</div>
                <select id="presetPick" style="width:100%;margin-bottom:8px"></select>
                <input id="focusInput" placeholder="Custom focus question or preset slug..." style="width:100%;margin-bottom:8px">
                <div class="row">
                  <select id="fromLensSel"><option value="">No prior lens</option></select>
                  <select id="optSel">
                    <option value="balanced">balanced</option>
                    <option value="local-only">local-only ($0)</option>
                    <option value="hybrid">hybrid</option>
                    <option value="cost">cost</option>
                    <option value="quality">quality</option>
                  </select>
                  <button id="previewLensBtn" type="button">Estimate cost ($0)</button>
                </div>
                <div id="lensPreview" class="card" style="margin-top:10px;display:none"></div>
                <div class="row" style="justify-content:flex-end">
                  <button id="cancelLensBtn" type="button">Cancel</button>
                  <button id="runLensBtn" type="button" class="primary">Run Focus Lens</button>
                </div>
              </div>
            </div>
            <script src="/analyze/explorer.js"></script>
            </body>
            </html>
            """;

    static final String EXPLORER_JS = """
            (function(){
              const state = {
                workspaces:[], presets:[], data:null, tab:'map', voice:'product',
                overlay:'structure', activeLens:'', selectedComp:'', whatIfIdx:-1, search:'',
                groupedMode:null, activeGroup:'', compReqSeq:0
              };
              const TABS = [
                ['map','Map'], ['overview','Overview'], ['risks','Risks & What-ifs'],
                ['history','Decisions & History'], ['flows','Flows'], ['screens','Screens'], ['tech','Technical']
              ];

              function el(tag, attrs, ...children) {
                const n = document.createElement(tag);
                if (attrs) for (const [k,v] of Object.entries(attrs)) {
                  if (k === 'class') n.className = v;
                  else if (k === 'onclick') n.addEventListener('click', v);
                  else if (k === 'style') n.setAttribute('style', v);
                  else n.setAttribute(k, String(v));
                }
                for (const c of children) {
                  if (c == null) continue;
                  n.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
                }
                return n;
              }
              function svgEl(tag, attrs, text) {
                const n = document.createElementNS('http://www.w3.org/2000/svg', tag);
                if (attrs) for (const [k,v] of Object.entries(attrs)) n.setAttribute(k, String(v));
                if (text != null) n.textContent = text;
                return n;
              }
              function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); }

              async function api(url, opts) {
                const r = await fetch(url, opts);
                const j = await r.json();
                if (!r.ok) throw new Error(j.error || ('HTTP ' + r.status));
                return j;
              }

              async function boot() {
                const params = new URLSearchParams(location.search);
                const info = await api('/analyze/workspaces');
                state.workspaces = info.workspaces || [];
                state.presets = info.presets || [];
                if (info.chatEnabled) document.getElementById('backChat').style.display = '';

                const wsSel = document.getElementById('wsSel');
                clear(wsSel);
                for (const w of state.workspaces) wsSel.appendChild(el('option', {value:w.workspaceId}, w.name));
                const prefWs = params.get('workspace');
                if (prefWs && state.workspaces.some(w => w.workspaceId === prefWs)) wsSel.value = prefWs;

                const pp = document.getElementById('presetPick');
                clear(pp);
                pp.appendChild(el('option', {value:''}, '-- Pick a preset (optional) --'));
                for (const p of state.presets) pp.appendChild(el('option', {value:p.slug}, p.slug + ' — ' + p.title));
                pp.addEventListener('change', () => { if (pp.value) document.getElementById('focusInput').value = pp.value; });

                wsSel.addEventListener('change', () => loadData(wsSel.value, ''));
                document.getElementById('snapSel').addEventListener('change', e => loadData(wsSel.value, e.target.value));
                document.getElementById('voiceBtn').addEventListener('click', () => {
                  state.voice = state.voice === 'product' ? 'engineering' : 'product';
                  document.getElementById('voiceBtn').textContent = state.voice === 'product' ? 'Product view' : 'Engineering view';
                  render();
                });
                document.getElementById('themeBtn').addEventListener('click', () => {
                  document.body.classList.toggle('light');
                  document.getElementById('themeBtn').textContent = document.body.classList.contains('light') ? 'Dark' : 'Light';
                });
                document.getElementById('searchBox').addEventListener('input', e => { state.search = e.target.value.trim().toLowerCase(); render(); });
                document.getElementById('catchUpBtn').addEventListener('click', doCatchUp);
                document.getElementById('previewLensBtn').addEventListener('click', () => runOrPreviewLens(true));
                document.getElementById('runLensBtn').addEventListener('click', () => runOrPreviewLens(false));
                document.getElementById('cancelLensBtn').addEventListener('click', () => document.getElementById('lensModal').classList.remove('open'));

                const prefProject = params.get('project') || '';
                const initWs = prefProject ? '' : wsSel.value;
                await loadData(initWs, params.get('snapshot') || '', prefProject);
              }

              async function loadData(wsId, snapId, project) {
                const qs = new URLSearchParams();
                if (wsId) qs.set('workspace', wsId);
                if (snapId) qs.set('snapshot', snapId);
                if (project) qs.set('project', project);
                state.data = await api('/analyze/data?' + qs.toString());
                state.activeGroup = '';
                state.groupedMode = (state.data && state.data.clusters && state.data.clusters.recommended) ? true : false;
                if (state.data && !state.data.empty) {
                  const snap = state.data.snapshot;
                  document.getElementById('wsSel').value = snap.manifest.workspaceId;
                  const sSel = document.getElementById('snapSel');
                  clear(sSel);
                  for (const s of (state.data.snapshots || []).slice().reverse()) {
                    const dt = new Date(s.createdMs).toISOString().slice(0,16).replace('T',' ');
                    sSel.appendChild(el('option', {value:s.snapshotId}, dt + ' (' + s.depth + ')'));
                  }
                  sSel.value = snap.manifest.snapshotId;
                  const fb = document.getElementById('freshBadge');
                  fb.textContent = state.data.freshness || 'current';
                  fb.className = 'badge ' + (state.data.freshness === 'current' ? 'ok' : 'warn');
                  document.getElementById('dlHtml').href = '/analyze/export?workspace=' + encodeURIComponent(snap.manifest.workspaceId)
                    + '&snapshot=' + encodeURIComponent(snap.manifest.snapshotId) + '&format=html'
                    + (state.activeLens ? '&lens=' + encodeURIComponent(state.activeLens) : '');
                }
                render();
              }

              async function doCatchUp() {
                if (!state.data || state.data.empty) return;
                const btn = document.getElementById('catchUpBtn');
                btn.disabled = true; btn.textContent = 'Updating...';
                try {
                  const res = await api('/analyze/catch-up', {
                    method:'POST', headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({workspace: state.data.snapshot.manifest.workspaceId, depth:'static'})
                  });
                  await loadData(state.data.snapshot.manifest.workspaceId, res.snapshotId || '');
                } catch (e) { alert('Catch-up failed: ' + e.message); }
                finally { btn.disabled = false; btn.textContent = 'Catch up ($0 static)'; }
              }

              async function runOrPreviewLens(preview) {
                if (!state.data || state.data.empty) return;
                const focus = document.getElementById('focusInput').value.trim();
                if (!focus) return alert('Enter a focus prompt or choose a preset.');
                const box = document.getElementById('lensPreview');
                box.style.display = '';
                clear(box);
                box.appendChild(el('div', {class:'muted'}, preview ? 'Estimating...' : 'Running Focus Lens (this may take a moment)...'));
                try {
                  const res = await api('/analyze/lens', {
                    method:'POST', headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({
                      workspace: state.data.snapshot.manifest.workspaceId,
                      snapshot: state.data.snapshot.manifest.snapshotId,
                      focus, fromLens: document.getElementById('fromLensSel').value,
                      optimize: document.getElementById('optSel').value,
                      preview
                    })
                  });
                  if (preview) {
                    clear(box);
                    box.appendChild(el('div', {}, 'Slug: ' + res.slug + ' · Model: ' + res.model));
                    box.appendChild(el('div', {}, 'Estimated cost: $' + res.costLowUsd.toFixed(2) + ' - $' + res.costHighUsd.toFixed(2)
                      + ' · Est. ' + res.minutesLow.toFixed(1) + '-' + res.minutesHigh.toFixed(1) + ' min'));
                    box.appendChild(el('div', {class:'muted'}, 'Targets: ' + (res.targets || []).join(', ')));
                  } else {
                    document.getElementById('lensModal').classList.remove('open');
                    state.activeLens = res.lens.slug;
                    state.overlay = 'focus';
                    await loadData(state.data.snapshot.manifest.workspaceId, state.data.snapshot.manifest.snapshotId);
                  }
                } catch (e) {
                  clear(box);
                  box.appendChild(el('div', {class:'badge bad'}, e.message));
                }
              }

              async function openInChat(contextMsg) {
                if (!state.data || state.data.empty) return;
                try {
                  const r = await api('/analyze/handoff', {
                    method:'POST', headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({workspace: state.data.snapshot.manifest.workspaceId, message: contextMsg})
                  });
                  if (r.url) location.href = r.url;
                } catch (e) { alert(e.message); }
              }

              function updateExportLink() {
                if (!state.data || state.data.empty) return;
                const snap = state.data.snapshot;
                document.getElementById('dlHtml').href = '/analyze/export?workspace=' + encodeURIComponent(snap.manifest.workspaceId)
                  + '&snapshot=' + encodeURIComponent(snap.manifest.snapshotId) + '&format=html'
                  + (state.activeLens ? '&lens=' + encodeURIComponent(state.activeLens) : '');
              }

              function render() {
                renderTabs();
                renderLensBar();
                updateExportLink();
                const main = document.getElementById('mainPane');
                clear(main);
                if (!state.data || state.data.empty) {
                  main.appendChild(el('div', {class:'card'},
                    el('h3', {}, 'No saved codebase analysis yet'),
                    el('p', {class:'muted'}, 'Run `codezaiku analyze` in any repository to generate a Product Map, hotspot analytics, and Focus Lenses.')));
                  return;
                }
                const snap = state.data.snapshot;
                if (state.search) { renderSearch(main, snap); return; }
                switch (state.tab) {
                  case 'map': renderMapTab(main, snap); break;
                  case 'overview': renderOverviewTab(main, snap); break;
                  case 'risks': renderRisksTab(main, snap); break;
                  case 'history': renderHistoryTab(main, snap); break;
                  case 'flows': renderFlowsTab(main, snap); break;
                  case 'screens': renderScreensTab(main, snap); break;
                  case 'tech': renderTechTab(main, snap); break;
                }
              }

              function renderTabs() {
                const bar = document.getElementById('tabBar');
                clear(bar);
                for (const [id, label] of TABS) {
                  bar.appendChild(el('button', {
                    class: 'tab' + (state.tab === id ? ' active' : ''),
                    onclick: () => { state.tab = id; state.search = ''; document.getElementById('searchBox').value = ''; render(); }
                  }, label));
                }
              }

              function renderLensBar() {
                const bar = document.getElementById('lensBar');
                clear(bar);
                bar.appendChild(el('strong', {}, 'Focus Lenses:'));
                const lenses = (state.data && !state.data.empty && state.data.snapshot.lenses) ? state.data.snapshot.lenses : [];
                bar.appendChild(el('button', {
                  class: state.activeLens === '' ? 'primary' : '',
                  onclick: () => { state.activeLens = ''; render(); }
                }, 'Base Map'));
                for (const l of lenses) {
                  bar.appendChild(el('button', {
                    class: state.activeLens === l.slug ? 'primary' : '',
                    onclick: () => { state.activeLens = l.slug; state.overlay = 'focus'; render(); showLensDrawer(l); }
                  }, l.title + (l.stale ? ' [stale]' : '')));
                }
                if (state.data && !state.data.empty) {
                  bar.appendChild(el('button', {
                    onclick: () => {
                      const fl = document.getElementById('fromLensSel');
                      clear(fl);
                      fl.appendChild(el('option', {value:''}, 'No prior lens'));
                      for (const l of lenses) fl.appendChild(el('option', {value:l.slug}, 'Chain from: ' + l.slug));
                      document.getElementById('lensPreview').style.display = 'none';
                      document.getElementById('lensModal').classList.add('open');
                    }
                  }, '+ New Focus Lens'));
                }
              }

              function renderMapTab(main, snap) {
                const ob = el('div', {class:'overlay-bar'}, el('span', {class:'muted'}, 'Overlay:'));
                for (const [id, label] of [['structure','Structure'],['hotspots','Hotspots'],['coupling','Hidden Coupling'],['continuity','Continuity (TF=1)'],['focus','Focus Lens']]) {
                  ob.appendChild(el('button', {
                    class: state.overlay === id ? 'active' : '',
                    onclick: () => { state.overlay = id; render(); }
                  }, label));
                }
                const clusters = (state.data && state.data.clusters && state.data.clusters.groups) ? state.data.clusters.groups : [];
                if (clusters.length > 1) {
                  ob.appendChild(el('button', {
                    class: state.groupedMode ? 'active' : '',
                    onclick: () => { state.groupedMode = !state.groupedMode; state.activeGroup = ''; render(); }
                  }, state.groupedMode ? 'Grouped (Repo → Module)' : 'Group by Module'));
                }
                if (state.groupedMode && state.activeGroup) {
                  ob.appendChild(el('button', {
                    onclick: () => { state.activeGroup = ''; render(); }
                  }, '← All Module Groups'));
                }
                main.appendChild(ob);

                const allComps = (snap.analytics && snap.analytics.components) ? snap.analytics.components.filter(c => !c.outside) : [];
                if (state.groupedMode && !state.activeGroup && clusters.length > 1) {
                  const cols = Math.min(4, Math.max(1, Math.ceil(Math.sqrt(clusters.length))));
                  const cellW = 240, cellH = 98, pad = 28;
                  const rows = Math.max(1, Math.ceil(clusters.length / cols));
                  const svg = svgEl('svg', {class:'map', viewBox:'0 0 ' + Math.max(760, cols * cellW + pad * 2) + ' ' + Math.max(240, rows * cellH + pad * 2 + 20)});
                  clusters.forEach((grp, idx) => {
                    const r = Math.floor(idx / cols), col = idx % cols;
                    const x = pad + col * cellW, y = pad + r * cellH;
                    const stroke = grp.hotspotCount > 0 ? 'var(--bad)' : (grp.cycleCount > 0 ? 'var(--warn)' : 'var(--line)');
                    const fill = grp.hotspotCount > 0 ? 'rgba(248,81,73,.14)' : 'var(--card)';
                    const g = svgEl('g', {class:'node'});
                    g.appendChild(svgEl('rect', {x, y, width:216, height:74, fill, stroke}));
                    const title = (snap.repos && snap.repos.length > 1 ? grp.repoName + '/' : '') + grp.groupName;
                    g.appendChild(svgEl('text', {x:x+10, y:y+24, fill:'var(--ink)', 'font-weight':'600', 'font-size':'13'}, title.length > 26 ? title.slice(0,25)+'…' : title));
                    g.appendChild(svgEl('text', {x:x+10, y:y+44, fill:'var(--muted)', 'font-size':'11'}, grp.componentCount + ' comps · ' + grp.totalLines + ' LOC'));
                    g.appendChild(svgEl('text', {x:x+10, y:y+61, fill:'var(--muted)', 'font-size':'11'}, 'Findings: ' + grp.findingCount + ' · Hotspots: ' + grp.hotspotCount));
                    g.addEventListener('click', () => { state.activeGroup = grp.id; render(); });
                    svg.appendChild(g);
                  });
                  main.appendChild(svg);
                  return;
                }

                let comps = allComps;
                if (state.groupedMode && state.activeGroup) {
                  const grpObj = clusters.find(g => g.id === state.activeGroup);
                  if (grpObj && grpObj.componentIds) {
                    const allow = new Set(grpObj.componentIds);
                    comps = allComps.filter(c => allow.has(c.id));
                  }
                }
                const edges = snap.staticEdges || [];
                const hcs = (snap.analytics && snap.analytics.hiddenCouplings) ? snap.analytics.hiddenCouplings.filter(h => !h.hasStaticEdge) : [];
                const activeLensObj = (snap.lenses || []).find(l => l.slug === state.activeLens);
                const hlMap = {};
                if (activeLensObj && activeLensObj.highlights) for (const h of activeLensObj.highlights) hlMap[h.component] = h;

                // Compute upstream blast radius if a component is selected
                const impacted = new Set();
                if (state.selectedComp) {
                  const rev = {};
                  for (const e of edges) { (rev[e.to] = rev[e.to] || []).push(e.from); }
                  const q = [state.selectedComp];
                  while (q.length) {
                    const u = q.shift();
                    for (const p of (rev[u] || [])) if (!impacted.has(p) && p !== state.selectedComp) { impacted.add(p); q.push(p); }
                  }
                }

                // What-if marks if active
                const whatifs = (snap.notes || []).filter(n => n.type === 'whatif');
                const wiMarks = (state.whatIfIdx >= 0 && whatifs[state.whatIfIdx] && whatifs[state.whatIfIdx].body && whatifs[state.whatIfIdx].body.marks)
                  ? whatifs[state.whatIfIdx].body.marks : null;

                const cols = Math.min(4, Math.max(1, Math.ceil(Math.sqrt(comps.length || 1))));
                const cellW = 220, cellH = 92, pad = 28;
                const rows = Math.max(1, Math.ceil(comps.length / cols));
                const svgW = Math.max(760, cols * cellW + pad * 2);
                const svgH = Math.max(240, rows * cellH + pad * 2 + 20);
                const svg = svgEl('svg', {class:'map', viewBox:'0 0 ' + svgW + ' ' + svgH});

                const pos = {};
                comps.forEach((c, idx) => {
                  const r = Math.floor(idx / cols), col = idx % cols;
                  pos[c.id] = { x: pad + col * cellW, y: pad + r * cellH, w: 196, h: 68, cx: pad + col * cellW + 98, cy: pad + r * cellH + 34 };
                });

                // Static edges
                for (const e of edges) {
                  const a = pos[e.from], b = pos[e.to];
                  if (!a || !b) continue;
                  const hi = state.selectedComp && (e.from === state.selectedComp || e.to === state.selectedComp);
                  svg.appendChild(svgEl('line', {
                    x1:a.cx, y1:a.cy, x2:b.cx, y2:b.cy,
                    stroke: hi ? 'var(--accent)' : 'var(--line)',
                    'stroke-width': hi ? 2.4 : 1.1, 'stroke-opacity': hi ? 0.95 : 0.55
                  }));
                }

                // Hidden couplings (dashed amber arcs)
                if (state.overlay === 'coupling' || state.overlay === 'structure') {
                  for (const hc of hcs) {
                    const a = pos[hc.compA], b = pos[hc.compB];
                    if (!a || !b) continue;
                    const mx = (a.cx + b.cx) / 2, my = (a.cy + b.cy) / 2 - 24;
                    svg.appendChild(svgEl('path', {
                      d: 'M ' + a.cx + ' ' + a.cy + ' Q ' + mx + ' ' + my + ' ' + b.cx + ' ' + b.cy,
                      fill:'none', stroke:'var(--warn)', 'stroke-width': state.overlay === 'coupling' ? 2.6 : 1.6,
                      'stroke-dasharray':'6 4'
                    }));
                  }
                }

                // Nodes
                for (const c of comps) {
                  const p = pos[c.id];
                  let fill = 'var(--card)', stroke = 'var(--line)', tag = c.lines + ' LOC · blast ' + c.blastRadiusCount;
                  if (state.overlay === 'hotspots' && c.hotspotQuadrant === 'hotspot_high') { fill = 'rgba(248,81,73,.18)'; stroke = 'var(--bad)'; tag = 'HOTSPOT · ' + c.churn90dCommits + ' commits/90d'; }
                  else if (state.overlay === 'continuity' && c.truckFactor === 1) { fill = 'rgba(210,153,34,.20)'; stroke = 'var(--warn)'; tag = 'TF=1 (single maintainer)'; }
                  else if (state.overlay === 'focus' && hlMap[c.name]) { fill = 'rgba(188,140,255,.22)'; stroke = 'var(--lens)'; tag = hlMap[c.name].badge || hlMap[c.name].level; }
                  else if (c.inCycle) { stroke = 'var(--warn)'; }
                  if (wiMarks && wiMarks[c.name]) {
                    const lv = wiMarks[c.name][0];
                    stroke = lv === 'bad' ? 'var(--bad)' : (lv === 'ok' ? 'var(--ok)' : 'var(--warn)');
                    tag = wiMarks[c.name][1] || lv;
                  }
                  const g = svgEl('g', {class:'node' + (state.selectedComp === c.id ? ' selected' : '') + (impacted.has(c.id) ? ' impacted' : '')});
                  g.appendChild(svgEl('rect', {x:p.x, y:p.y, width:p.w, height:p.h, fill, stroke}));
                  g.appendChild(svgEl('text', {x:p.x+10, y:p.y+24, fill:'var(--ink)', 'font-weight':'600', 'font-size':'13'}, c.name.length > 24 ? c.name.slice(0,23)+'…' : c.name));
                  g.appendChild(svgEl('text', {x:p.x+10, y:p.y+46, fill:'var(--muted)', 'font-size':'11'}, tag.length > 30 ? tag.slice(0,29)+'…' : tag));
                  g.addEventListener('click', () => { state.selectedComp = c.id; render(); showComponentDrawer(snap, c, impacted); });
                  svg.appendChild(g);
                }
                main.appendChild(svg);

                if (whatifs.length) {
                  const wb = el('div', {class:'card', style:'margin-top:12px'}, el('h4', {}, 'What-If Failure Simulator'));
                  const row = el('div', {class:'row'});
                  row.appendChild(el('button', {class: state.whatIfIdx < 0 ? 'primary' : '', onclick: () => { state.whatIfIdx = -1; render(); }}, 'Reset'));
                  whatifs.forEach((w, idx) => {
                    row.appendChild(el('button', {class: state.whatIfIdx === idx ? 'primary' : '', onclick: () => { state.whatIfIdx = idx; render(); }}, (w.body && w.body.q) || ('Scenario ' + (idx+1))));
                  });
                  wb.appendChild(row);
                  if (state.whatIfIdx >= 0 && whatifs[state.whatIfIdx]) {
                    wb.appendChild(el('p', {style:'margin-top:8px'}, (whatifs[state.whatIfIdx].body && whatifs[state.whatIfIdx].body.says) || ''));
                  }
                  main.appendChild(wb);
                }
              }

              function showComponentDrawer(snap, c, impacted) {
                const side = document.getElementById('sidePane');
                clear(side);
                side.appendChild(el('h3', {style:'margin-top:0'}, c.name));
                const badges = el('div', {class:'row'});
                if (c.hotspotQuadrant === 'hotspot_high') badges.appendChild(el('span', {class:'badge bad'}, 'Hotspot'));
                if (c.inCycle) badges.appendChild(el('span', {class:'badge warn'}, 'In Cycle'));
                if (c.truckFactor === 1) badges.appendChild(el('span', {class:'badge warn'}, 'TF=1'));
                badges.appendChild(el('span', {class:'badge'}, 'Blast: ' + c.blastRadiusCount));
                side.appendChild(badges);

                const cn = (snap.notes || []).find(n => n.type === 'component' && n.body && n.body.name === c.name);
                if (cn && cn.body) {
                  if (cn.body.plain) side.appendChild(el('p', {}, cn.body.plain));
                  if (state.voice === 'engineering' && cn.body.how) side.appendChild(el('p', {class:'muted'}, cn.body.how));
                }
                side.appendChild(el('div', {class:'card'},
                  el('div', {}, 'Files: ' + (c.files || []).length + ' · Tests: ' + (c.testFiles || []).length + ' · LOC: ' + c.lines),
                  el('div', {class:'muted'}, 'Fan-in: ' + c.fanIn + ' · Fan-out: ' + c.fanOut + ' · 90d churn: ' + c.churn90dCommits + ' commits'),
                  impacted.size ? el('div', {class:'muted', style:'margin-top:6px'}, 'Upstream blast radius: ' + Array.from(impacted).join(', ')) : null
                ));

                const relFindings = (snap.notes || []).filter(n => n.type === 'finding' && n.body && (n.body.on === c.name || n.body.on === c.id));
                const detailSlot = el('div', {});
                if (relFindings.length) {
                  detailSlot.appendChild(el('h4', {}, 'Findings (' + relFindings.length + ')'));
                  for (const f of relFindings) detailSlot.appendChild(renderFindingCard(f));
                }
                if (state.data && state.data.slim) {
                  detailSlot.appendChild(el('div', {class:'muted', style:'margin-top:6px'}, 'Loading full component details...'));
                }
                side.appendChild(detailSlot);

                if (state.data.chatEnabled) {
                  side.appendChild(el('button', {
                    class:'primary', style:'width:100%;margin-top:10px',
                    onclick: () => openInChat('Inspect component ' + c.name + ' (blast radius ' + c.blastRadiusCount + ', ' + relFindings.length + ' findings) from the saved codebase map.')
                  }, 'Open in Chat'));
                }

                // Lazy on-demand component detail load (essential for slim snapshots > 2,500 notes, enriches doors/Q&A on all snapshots)
                const reqId = ++state.compReqSeq;
                const qs = new URLSearchParams({
                  workspace: snap.manifest.workspaceId,
                  snapshot: snap.manifest.snapshotId,
                  component: c.id
                });
                api('/analyze/component?' + qs.toString()).then(detail => {
                  if (reqId !== state.compReqSeq) return;
                  clear(detailSlot);
                  const df = detail.findings || [];
                  if (df.length) {
                    detailSlot.appendChild(el('h4', {}, 'Findings (' + df.length + ')'));
                    for (const f of df) detailSlot.appendChild(renderFindingCard(f));
                  }
                  const da = detail.answers || [];
                  if (da.length && state.voice === 'engineering') {
                    detailSlot.appendChild(el('h4', {}, 'Staff-Engineer Q&A (' + da.length + ')'));
                    for (const a of da.slice(0, 20)) {
                      detailSlot.appendChild(el('div', {class:'card'},
                        el('strong', {}, '[' + ((a.body && a.body.q) || '') + '] '),
                        el('span', {}, (a.body && a.body.says) || '')));
                    }
                  }
                  const dd = detail.doors || [];
                  if (dd.length) {
                    detailSlot.appendChild(el('h4', {}, 'Entry Doors (' + dd.length + ')'));
                    for (const d of dd.slice(0, 12)) {
                      detailSlot.appendChild(el('div', {class:'muted'}, '[' + d.kind + '] ' + d.name));
                    }
                  }
                }).catch(() => {});
              }

              function showLensDrawer(l) {
                const side = document.getElementById('sidePane');
                clear(side);
                side.appendChild(el('h3', {style:'margin-top:0'}, l.title));
                side.appendChild(el('div', {class:'muted'}, 'Focus: ' + l.prompt));
                if (l.summary) side.appendChild(el('p', {}, l.summary));
                if (l.recommendations && l.recommendations.length) {
                  side.appendChild(el('h4', {}, 'Recommendations'));
                  for (const r of l.recommendations) {
                    side.appendChild(el('div', {class:'card'},
                      el('strong', {}, '#' + r.priority + ' ' + r.title),
                      el('p', {style:'margin:4px 0'}, r.proposal),
                      el('div', {class:'muted'}, 'Effort: ' + (r.migrationEffort || 'n/a'))
                    ));
                  }
                }
                if (state.data.chatEnabled) {
                  side.appendChild(el('button', {
                    class:'primary', style:'width:100%;margin-top:8px',
                    onclick: () => openInChat('Let us act on Focus Lens "' + l.title + '" (' + l.slug + '): ' + (l.summary || l.prompt))
                  }, 'Plan in Chat'));
                }
              }

              function renderOverviewTab(main, snap) {
                const a = snap.analytics || {};
                const kpis = el('div', {class:'kpi-grid'},
                  kpi('DSM Propagation', ((a.dsmPropagationCost||0)*100).toFixed(1) + '%'),
                  kpi('Modules', String((a.components||[]).filter(c=>!c.outside).length)),
                  kpi('Cycles', String(a.cycleCount||0)),
                  kpi('Hidden Couplings', String(a.hiddenCouplingCount||0)),
                  kpi('Active Bursts', String(a.activeBurstCount||0)),
                  kpi('TF=1 Modules', String(a.truckFactorAtRiskCount||0)),
                  kpi('SATD Debt', String(a.satdTotal||0))
                );
                main.appendChild(kpis);
                for (const n of (snap.notes || [])) {
                  if (n.type === 'brief') main.appendChild(el('div', {class:'card'}, el('h3', {}, n.body.text || '')));
                  if (n.type === 'story') main.appendChild(el('div', {class:'card'}, el('h4', {}, n.body.title || 'Story'), el('p', {}, n.body.text || '')));
                }
                if (snap.diff) {
                  main.appendChild(el('div', {class:'card'}, el('h4', {}, 'Changes Since ' + snap.diff.fromSnapshotId),
                    el('div', {}, 'Added components: ' + (snap.diff.addedComponents||[]).length + ' · Changed: ' + (snap.diff.changedComponents||[]).length
                      + ' · Resolved findings: ' + (snap.diff.resolvedFindings||[]).length + ' · New findings: ' + (snap.diff.newFindings||[]).length)));
                }
              }

              function renderRisksTab(main, snap) {
                const findings = (snap.notes || []).filter(n => n.type === 'finding');
                if (!findings.length) { main.appendChild(el('div', {class:'card'}, 'No findings recorded.')); return; }
                for (const f of findings) main.appendChild(renderFindingCard(f));
              }

              function renderFindingCard(f) {
                const b = f.body || {};
                const card = el('div', {class:'card'},
                  el('h4', {}, (b.top ? '#' + b.top + ' ' : '') + (b.says || '')),
                  el('div', {class:'row'},
                    b.on ? el('span', {class:'badge'}, b.on) : null,
                    f.sure ? el('span', {class:'badge'}, f.sure) : null,
                    f.secondLook ? el('span', {class:'badge ok'}, '2nd look: ' + f.secondLook.verdict) : null
                  ),
                  b.because ? el('p', {}, b.because) : null
                );
                if (state.voice === 'engineering' && f.grounds && f.grounds.length) {
                  for (const g of f.grounds) {
                    card.appendChild(el('div', {class:'muted'}, (g.file || '') + (g.from ? ':' + g.from : '') + (g.verified ? ' [verified]' : '')));
                    if (g.quote) card.appendChild(el('pre', {}, g.quote));
                  }
                }
                return card;
              }

              function renderHistoryTab(main, snap) {
                const items = (snap.notes || []).filter(n => ['decision','waiting','promise','moment','change'].includes(n.type));
                if (!items.length) { main.appendChild(el('div', {class:'card'}, 'No decisions or history notes in this snapshot (run standard or deep analysis).')); return; }
                for (const h of items) {
                  main.appendChild(el('div', {class:'card'},
                    el('h4', {}, (h.body.what || h.body.says || '') + ' ', el('span', {class:'badge'}, h.type)),
                    h.body.why ? el('p', {}, h.body.why) : null
                  ));
                }
              }

              function renderFlowsTab(main, snap) {
                const flows = (snap.notes || []).filter(n => n.type === 'flow');
                const stages = (snap.notes || []).filter(n => n.type === 'stage');
                const cards = (snap.notes || []).filter(n => n.type === 'card');
                if (!flows.length) { main.appendChild(el('div', {class:'card'}, 'No 4-lane flow blueprints yet (run standard or deep analysis).')); return; }
                for (const fl of flows) {
                  const box = el('div', {class:'card'}, el('h3', {}, fl.body.name || 'Flow'), el('p', {}, fl.body.plain || ''));
                  const grid = el('div', {class:'flow-grid'});
                  const fs = stages.filter(s => s.body && s.body.flow === fl.body.name).sort((a,b) => (a.body.order||0)-(b.body.order||0));
                  for (const st of fs) {
                    const col = el('div', {class:'card'}, el('h4', {}, (st.body.order||'') + '. ' + (st.body.name||'')));
                    for (const lane of ['see','does','rule','wrong']) {
                      const lc = cards.filter(c => c.body && c.body.flow === fl.body.name && c.body.stage === st.body.order && c.body.lane === lane);
                      for (const c of lc) col.appendChild(el('div', {class:'lane lane-' + lane}, el('strong', {}, lane.toUpperCase() + ': '), c.body.text || ''));
                    }
                    grid.appendChild(col);
                  }
                  box.appendChild(grid);
                  main.appendChild(box);
                }
              }

              function renderScreensTab(main, snap) {
                const screens = (snap.notes || []).filter(n => n.type === 'screen');
                if (!screens.length) { main.appendChild(el('div', {class:'card'}, 'No screen/surface wireframes recorded in this snapshot.')); return; }
                for (const sc of screens) {
                  main.appendChild(el('div', {class:'card'}, el('h4', {}, sc.body.name || ''), el('p', {class:'muted'}, sc.body.plain || '')));
                }
              }

              function renderTechTab(main, snap) {
                main.appendChild(el('div', {class:'card'}, el('h4', {}, 'Pinned Dependencies (' + (snap.pinnedDeps||[]).length + ')'),
                  el('div', {class:'row'}, ...(snap.pinnedDeps||[]).slice(0,50).map(d => el('span', {class:'badge'}, d.name + ' ' + d.version)))));
                main.appendChild(el('div', {class:'card'}, el('h4', {}, 'Entry Doors (' + (snap.doors||[]).length + ')'),
                  ...(snap.doors||[]).slice(0,40).map(d => el('div', {class:'muted'}, '[' + d.kind + '] ' + d.name + ' — ' + d.file + ':' + d.line))));
                const ans = (snap.notes || []).filter(n => n.type === 'answer');
                if (ans.length) {
                  main.appendChild(el('h3', {}, 'Staff-Engineer Q&A (' + ans.length + ')'));
                  for (const a of ans) main.appendChild(el('div', {class:'card'}, el('strong', {}, '[' + (a.body.q||'') + '] ' + (a.body.on||'')), el('p', {}, a.body.says||'')));
                }
              }

              function renderSearch(main, snap) {
                const q = state.search;
                const matches = (snap.notes || []).filter(n => JSON.stringify(n.body || {}).toLowerCase().includes(q));
                main.appendChild(el('h3', {}, 'Search results for "' + q + '" (' + matches.length + ')'));
                for (const m of matches.slice(0, 40)) {
                  main.appendChild(el('div', {class:'card'},
                    el('span', {class:'badge'}, m.type), ' ',
                    el('strong', {}, (m.body && (m.body.name || m.body.title || m.body.says || m.body.what)) || m.id),
                    el('p', {class:'muted'}, (m.body && (m.body.plain || m.body.because || m.body.text || m.body.how)) || '')
                  ));
                }
              }

              function kpi(label, val) {
                return el('div', {class:'kpi'}, el('div', {class:'kpi-l'}, label), el('div', {class:'kpi-v'}, val));
              }

              boot().catch(e => {
                const m = document.getElementById('mainPane');
                clear(m);
                m.appendChild(el('div', {class:'card'}, 'Failed to load Explorer: ' + e.message));
              });
            })();
            """;
}
