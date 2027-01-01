package org.codezaiku.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.mcp.McpClient;
import org.codezaiku.tools.WebLedger;
import org.researchzosho.client.LibrarianClient;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Dual-mode, multi-instance ResearchZosho registry.
 *
 * <p>Unifies every ResearchZosho backend reachable by CodeZaiku behind one clean {@link Backend}
 * interface:
 * <ol>
 *   <li>The primary HTTP ResearchZosho daemon from {@link LibraryBridge} ({@code default})</li>
 *   <li>Additional named HTTP ResearchZosho instances declared in {@code ~/.codezaiku/libraries.json}</li>
 *   <li>Any attached {@link McpClient} server advertising ResearchZosho {@code library_*} tools
 *       (including patent endpoints such as {@code library_patents}, {@code library_patent_abstracts},
 *       and {@code library_patent_claims})</li>
 * </ol>
 *
 * <p>Tokens are never embedded in tool responses and are resolved from {@code Config} / environment
 * variables (via {@code token_env} or {@code token_key}) rather than plaintext JSON whenever possible.
 */
public final class LibraryRegistry {

    private static final ObjectMapper J = new ObjectMapper();
    private static volatile List<Backend> testOverride;

    /** Unified ResearchZosho backend over native HTTP ({@link LibrarianClient}) or MCP passthrough. */
    public interface Backend {
        String name();
        String transport();   // "http" or "mcp"
        String role();        // e.g. "primary", "deep", "fast", "mcp"
        String endpoint();    // URL for HTTP or "mcp:<server>" for MCP
        boolean supportsPatents();

        JsonNode status() throws Exception;
        JsonNode ask(String question, int k) throws Exception;
        JsonNode search(String query, int limit, String subject, String kind) throws Exception;
        JsonNode get(String id) throws Exception;
        JsonNode read(String id, int maxChars) throws Exception;
        JsonNode established(String topic) throws Exception;
        JsonNode research(String question, String mode, int turns, List<String> subQuestions) throws Exception;
        JsonNode job(String jobId) throws Exception;
        JsonNode jobs(int limit, String state) throws Exception;
        JsonNode patents(String action, String query, List<String> ids, int limit) throws Exception;
    }

    /** Named HTTP instance definition loaded from {@code ~/.codezaiku/libraries.json}. */
    public record InstanceSpec(String name, String url, String tokenKey, String role) { }

    private final List<McpClient> mcpClients;
    private volatile List<Backend> cachedMcpBackends;

    public LibraryRegistry() {
        this(List.of());
    }

    public LibraryRegistry(List<McpClient> mcpClients) {
        this.mcpClients = mcpClients == null ? List.of() : List.copyOf(mcpClients);
    }

    /** Test seam for hermetic Tier-1 testing without opening real HTTP sockets or MCP processes. */
    public static void overrideForTests(List<Backend> backends) {
        testOverride = backends == null ? null : List.copyOf(backends);
    }

    /** Path to optional multi-instance ResearchZosho registry under CodeZaiku home. */
    public static Path configFile() {
        return Config.home().resolve("libraries.json");
    }

    /** Loads additional named HTTP instances from {@code ~/.codezaiku/libraries.json}, if present. */
    public static List<InstanceSpec> configuredInstances() {
        Path f = configFile();
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try {
            JsonNode root = J.readTree(Files.readString(f, StandardCharsets.UTF_8));
            JsonNode map = root.path("instances");
            if (!map.isObject()) return List.of();
            List<InstanceSpec> out = new ArrayList<>();
            map.fields().forEachRemaining(entry -> {
                String name = normalizeName(entry.getKey());
                JsonNode v = entry.getValue();
                if (name.isEmpty() || !v.isObject()) return;
                String url = v.path("url").asText("").strip().replaceAll("/+$", "");
                if (url.isEmpty()) return;
                String tokenKey = v.path("token_env").asText(v.path("token_key").asText("")).strip();
                String role = v.path("role").asText("secondary").strip();
                out.add(new InstanceSpec(name, url, tokenKey, role.isEmpty() ? "secondary" : role));
            });
            return List.copyOf(out);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** Writes or updates a named HTTP ResearchZosho instance in {@code ~/.codezaiku/libraries.json}. */
    public static void putInstance(InstanceSpec spec) throws IOException {
        if (spec == null || spec.name().isBlank() || spec.url().isBlank()) {
            throw new IllegalArgumentException("instance name and url are required");
        }
        String name = normalizeName(spec.name());
        Path f = configFile();
        ObjectNode root;
        if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
            JsonNode parsed = J.readTree(Files.readString(f, StandardCharsets.UTF_8));
            root = parsed.isObject() ? (ObjectNode) parsed : J.createObjectNode();
        } else {
            root = J.createObjectNode();
        }
        ObjectNode instances = root.path("instances").isObject()
                ? (ObjectNode) root.path("instances")
                : root.putObject("instances");
        ObjectNode item = instances.putObject(name);
        item.put("url", spec.url().strip().replaceAll("/+$", ""));
        if (spec.tokenKey() != null && !spec.tokenKey().isBlank()) {
            item.put("token_env", spec.tokenKey().strip());
        }
        if (spec.role() != null && !spec.role().isBlank()) {
            item.put("role", spec.role().strip());
        }
        Files.createDirectories(f.getParent());
        Files.writeString(f, J.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
    }

    /** Returns every currently configured or discovered ResearchZosho backend in priority order. */
    public List<Backend> backends() {
        List<Backend> ov = testOverride;
        if (ov != null) return ov;

        Map<String, Backend> ordered = new LinkedHashMap<>();
        // 1. Primary HTTP daemon (LibraryBridge) whenever configured or answering
        if (LibraryBridge.configured() || LibraryBridge.answers()) {
            ordered.put("default", new HttpBackend("default", LibraryBridge.url(), LibraryBridge.token(), "primary"));
        }
        // 2. Named HTTP instances from ~/.codezaiku/libraries.json
        for (InstanceSpec spec : configuredInstances()) {
            String tok = resolveToken(spec.tokenKey());
            ordered.putIfAbsent(spec.name(), new HttpBackend(spec.name(), spec.url(), tok, spec.role()));
        }
        // 3. Attached MCP servers exposing library_* tools
        for (Backend mcp : discoverMcpBackends()) {
            ordered.putIfAbsent(mcp.name(), mcp);
        }
        return List.copyOf(ordered.values());
    }

    /** True if at least one HTTP or MCP ResearchZosho backend is configured or reachable. */
    public boolean hasAnyBackend() {
        return !backends().isEmpty();
    }

    /** Resolves a backend by explicit instance name (case-insensitive) or returns the primary backend. */
    public Optional<Backend> resolve(String instanceName) {
        List<Backend> all = backends();
        if (all.isEmpty()) return Optional.empty();
        if (instanceName == null || instanceName.isBlank()) {
            return Optional.of(all.get(0));
        }
        String want = normalizeName(instanceName);
        for (Backend b : all) {
            if (b.name().equalsIgnoreCase(want) || b.role().equalsIgnoreCase(want)) {
                return Optional.of(b);
            }
        }
        return Optional.empty();
    }

    /** Resolves a patent-capable backend (preferring an explicitly requested instance if patent-capable). */
    public Optional<Backend> resolvePatentBackend(String instanceName) {
        if (instanceName != null && !instanceName.isBlank()) {
            Optional<Backend> named = resolve(instanceName);
            if (named.isPresent() && named.get().supportsPatents()) return named;
        }
        for (Backend b : backends()) {
            if (b.supportsPatents()) return Optional.of(b);
        }
        return Optional.empty();
    }

    /** Human-readable instance summary for {@code /librarian status} and {@code /librarian instances}. */
    public String formatSummary() {
        List<Backend> all = backends();
        if (all.isEmpty()) {
            return "No ResearchZosho instances configured or attached. " + LibraryBridge.noneLine();
        }
        StringBuilder sb = new StringBuilder();
        for (Backend b : all) {
            sb.append("  ").append(b.name())
                    .append(" [").append(b.transport()).append(", role=").append(b.role())
                    .append(b.supportsPatents() ? ", patents" : "")
                    .append("]  ").append(b.endpoint()).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private List<Backend> discoverMcpBackends() {
        List<Backend> cached = cachedMcpBackends;
        if (cached != null) return cached;
        if (mcpClients.isEmpty()) {
            cachedMcpBackends = List.of();
            return List.of();
        }
        List<Backend> found = new ArrayList<>();
        for (McpClient client : mcpClients) {
            try {
                List<McpClient.RemoteTool> tools = client.listTools();
                Set<String> names = new LinkedHashSet<>();
                for (McpClient.RemoteTool t : tools) {
                    if (t.name() != null && t.name().startsWith("library_")) {
                        names.add(t.name());
                    }
                }
                if (names.contains("library_ask") || names.contains("library_status") || names.contains("library_search")) {
                    found.add(new McpBackend(normalizeName(client.serverName()), client, Set.copyOf(names)));
                }
            } catch (IOException | RuntimeException ignored) {
                // Skip non-responsive MCP servers; other tools still work cleanly.
            }
        }
        cachedMcpBackends = List.copyOf(found);
        return cachedMcpBackends;
    }

    private static String resolveToken(String tokenKey) {
        if (tokenKey == null || tokenKey.isBlank()) return null;
        String env = System.getenv(tokenKey);
        if (env != null && !env.isBlank()) return env.strip();
        String cfg = Config.get(tokenKey, "");
        return (cfg == null || cfg.isBlank()) ? null : cfg.strip();
    }

    private static String normalizeName(String raw) {
        if (raw == null) return "";
        return raw.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
    }

    /** Native HTTP ResearchZosho backend via {@link LibrarianClient}. */
    static final class HttpBackend implements Backend {
        private final String name;
        private final String url;
        private final String token;
        private final String role;

        HttpBackend(String name, String url, String token, String role) {
            this.name = name;
            this.url = url;
            this.token = token;
            this.role = role;
        }

        private LibrarianClient client() {
            return new LibrarianClient(URI.create(url), token, "codezaiku", Duration.ofSeconds(60));
        }

        @Override public String name() { return name; }
        @Override public String transport() { return "http"; }
        @Override public String role() { return role; }
        @Override public String endpoint() { return url; }
        @Override public boolean supportsPatents() { return false; }

        @Override public JsonNode status() { return client().status(); }

        @Override
        public JsonNode ask(String question, int k) {
            WebLedger.sent(URI.create(url), question);
            return client().ask(question, k);
        }

        @Override
        public JsonNode search(String query, int limit, String subject, String kind) {
            WebLedger.sent(URI.create(url), query);
            return client().search(query, limit, emptyToNull(subject), emptyToNull(kind));
        }

        @Override public JsonNode get(String id) { return client().get(id); }

        @Override public JsonNode read(String id, int maxChars) { return client().read(id, maxChars); }

        @Override
        public JsonNode established(String topic) {
            WebLedger.sent(URI.create(url), topic);
            return client().established(topic);
        }

        @Override
        public JsonNode research(String question, String mode, int turns, List<String> subQuestions) {
            WebLedger.sent(URI.create(url), question);
            if (subQuestions != null && !subQuestions.isEmpty()) {
                return client().research(question, mode, turns, subQuestions);
            }
            return client().research(question, mode, turns);
        }

        @Override public JsonNode job(String jobId) { return client().job(jobId); }

        @Override public JsonNode jobs(int limit, String state) { return client().jobs(limit, emptyToNull(state)); }

        @Override
        public JsonNode patents(String action, String query, List<String> ids, int limit) {
            throw new UnsupportedOperationException(
                    "Patent endpoints require an attached ResearchZosho MCP server exposing library_patents.");
        }

        private static String emptyToNull(String s) {
            return (s == null || s.isBlank()) ? null : s.strip();
        }
    }

    /** MCP passthrough ResearchZosho backend calling {@code library_*} tools on an attached {@link McpClient}. */
    static final class McpBackend implements Backend {
        private final String name;
        private final McpClient client;
        private final Set<String> tools;

        McpBackend(String name, McpClient client, Set<String> tools) {
            this.name = name.isEmpty() ? "mcp-librarian" : name;
            this.client = client;
            this.tools = tools;
        }

        @Override public String name() { return name; }
        @Override public String transport() { return "mcp"; }
        @Override public String role() { return "mcp"; }
        @Override public String endpoint() { return "mcp:" + client.serverName(); }
        @Override
        public boolean supportsPatents() {
            return tools.contains("library_patents")
                    || tools.contains("library_patent_abstracts")
                    || tools.contains("library_patent_claims");
        }

        @Override public JsonNode status() throws Exception { return call("library_status", J.createObjectNode()); }

        @Override
        public JsonNode ask(String question, int k) throws Exception {
            return call("library_ask", J.createObjectNode().put("question", question).put("k", k));
        }

        @Override
        public JsonNode search(String query, int limit, String subject, String kind) throws Exception {
            ObjectNode args = J.createObjectNode().put("query", query).put("limit", limit);
            if (subject != null && !subject.isBlank()) args.put("subject", subject.strip());
            if (kind != null && !kind.isBlank()) args.put("kind", kind.strip());
            return call("library_search", args);
        }

        @Override
        public JsonNode get(String id) throws Exception {
            return call("library_get", J.createObjectNode().put("id", id));
        }

        @Override
        public JsonNode read(String id, int maxChars) throws Exception {
            ObjectNode args = J.createObjectNode().put("id", id);
            if (maxChars > 0) args.put("max_chars", maxChars);
            return call("library_read", args);
        }

        @Override
        public JsonNode established(String topic) throws Exception {
            return call("library_established", J.createObjectNode().put("topic", topic));
        }

        @Override
        public JsonNode research(String question, String mode, int turns, List<String> subQuestions) throws Exception {
            ObjectNode args = J.createObjectNode().put("question", question).put("mode", mode);
            if (turns > 0) args.put("turns", turns);
            if (subQuestions != null && !subQuestions.isEmpty()) {
                ArrayNode sq = args.putArray("sub_questions");
                for (String s : subQuestions) sq.add(s);
            }
            return call("library_research", args);
        }

        @Override
        public JsonNode job(String jobId) throws Exception {
            return call("library_job", J.createObjectNode().put("id", jobId));
        }

        @Override
        public JsonNode jobs(int limit, String state) throws Exception {
            ObjectNode args = J.createObjectNode().put("limit", limit);
            if (state != null && !state.isBlank()) args.put("state", state.strip());
            return call("library_job", args);
        }

        @Override
        public JsonNode patents(String action, String query, List<String> ids, int limit) throws Exception {
            String act = action == null ? "search" : action.strip().toLowerCase(Locale.ROOT);
            return switch (act) {
                case "abstracts" -> {
                    ObjectNode args = J.createObjectNode();
                    ArrayNode arr = args.putArray("ids");
                    if (ids != null) for (String id : ids) arr.add(id);
                    yield call("library_patent_abstracts", args);
                }
                case "claims" -> {
                    ObjectNode args = J.createObjectNode();
                    if (ids != null && !ids.isEmpty()) args.put("id", ids.get(0));
                    yield call("library_patent_claims", args);
                }
                default -> {
                    ObjectNode args = J.createObjectNode().put("query", query == null ? "" : query);
                    if (limit > 0) args.put("limit", limit);
                    yield call("library_patents", args);
                }
            };
        }

        private JsonNode call(String toolName, ObjectNode args) throws IOException {
            if (!tools.contains(toolName)) {
                throw new UnsupportedOperationException("MCP server '" + client.serverName() + "' does not advertise " + toolName);
            }
            String text = client.callTool(toolName, args);
            try {
                JsonNode parsed = J.readTree(text);
                if (parsed.isObject() || parsed.isArray()) return parsed;
            } catch (IOException ignored) { }
            return J.createObjectNode().put("rendered", text);
        }
    }
}
