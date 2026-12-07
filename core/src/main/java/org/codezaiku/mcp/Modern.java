package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.FamiliarMain;

import java.util.List;
import java.util.Set;

/**
 * The rules of MCP revision 2026-07-28, which this server keeps beside the earlier ones over stdio. That revision has no greeting and no
 * sessions: every request names its revision and the client's capabilities in its own {@code params._meta}, and every result says
 * whether it is complete. A request that opens with {@code initialize}, or names no revision, or names an earlier one, is served as
 * before ({@link #asks}). Over stdio there are no headers: the body is all there is.
 */
public final class Modern {
    private Modern() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The revision served without a greeting, and the earlier ones served after their greeting, newest first. */
    public static final String VERSION = "2026-07-28";
    public static final List<String> LEGACY = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    /** Every revision this server answers, as server/discover and an unsupported revision's error name them. */
    public static final List<String> SUPPORTED = List.of(VERSION, "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

    /** The keys of a request's and a result's {@code _meta}. */
    public static final String PROTOCOL = "io.modelcontextprotocol/protocolVersion", CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities",
            SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    /** The revision's own error codes. */
    public static final int MISSING_CAPABILITY = -32021, UNSUPPORTED_VERSION = -32022;

    /** The extensions served: a job handed back as a task; the skill handed over. */
    public static final String TASKS = "io.modelcontextprotocol/tasks", SKILLS = "io.modelcontextprotocol/skills";

    /** The methods of the revision this server has; any other (ping and initialize among them) is a method it does not have. */
    static final Set<String> METHODS = Set.of("server/discover", "tools/list", "tools/call", "tasks/get", "tasks/update", "tasks/cancel");
    /** The skills extension's methods and the resources its file needs, while the skill is handed over. */
    static final Set<String> SKILL_METHODS = Set.of("skills/list", "skills/get", "resources/list", "resources/read", "resources/templates/list");

    static boolean has(String method) { return METHODS.contains(method) || SKILL_METHODS.contains(method) && ServedSkill.on(); }

    /** How long a client may keep the list of tools and the server's description of itself, in milliseconds. */
    public static final long LIST_TTL_MS = 3_600_000, DISCOVER_TTL_MS = 3_600_000;

    /** The version a greeting of an earlier revision is answered with: the client's own when it is one served, else 2024-11-05, as always. */
    public static String greeting(String asked) { return asked != null && LEGACY.contains(asked) ? asked : "2024-11-05"; }

    /** The revision a request names in its body, or null. */
    static String named(JsonNode req) {
        JsonNode v = req.path("params").path("_meta").get(PROTOCOL);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    /**
     * Whether a request is of revision 2026-07-28 (or a later one, then refused with the revisions served): it names in its {@code _meta} a
     * revision that is not an earlier one. A greeting is always of an earlier revision, and so is a request that names none.
     */
    public static boolean asks(JsonNode req) {
        if (!req.isObject() || "initialize".equals(req.path("method").asText(""))) return false;
        JsonNode meta = req.path("params").path("_meta");
        if (!meta.isObject() || !meta.has(PROTOCOL)) return false;
        String v = named(req);
        return v == null || !LEGACY.contains(v);
    }

    /** Why a request's {@code _meta} is not whole (its revision and the client's capabilities are required), in a sentence; null when it is. */
    static String malformed(JsonNode req) {
        JsonNode meta = req.path("params").path("_meta");
        if (!meta.isObject()) return "The request's params._meta is missing: it names " + PROTOCOL + " and " + CLIENT_CAPABILITIES + ".";
        if (!meta.path(PROTOCOL).isTextual() || meta.path(PROTOCOL).asText().isBlank()) return "The request's params._meta names no " + PROTOCOL + ".";
        if (!meta.path(CLIENT_CAPABILITIES).isObject())
            return "The request's params._meta names no " + CLIENT_CAPABILITIES + " (an object, empty when the client declares none).";
        return null;
    }

    /** Whether a request declares the extension {@code id} in its own capabilities: every request says it again, and none is inferred. */
    static boolean declares(JsonNode req, String id) {
        JsonNode ext = req.path("params").path("_meta").path(CLIENT_CAPABILITIES).path("extensions");
        return ext.isObject() && ext.path(id).isObject();
    }

    /** The data of a missing capability's error: the extension the request needs. */
    static ObjectNode required(String extension) {
        ObjectNode d = M.createObjectNode();
        d.putObject("requiredCapabilities").putObject("extensions").putObject(extension);
        return d;
    }

    /** The data of an unsupported revision's error: the revisions served and the one asked for. */
    static ObjectNode unsupported(String requested) {
        ObjectNode d = M.createObjectNode();
        d.set("supported", M.valueToTree(SUPPORTED));
        d.put("requested", requested);
        return d;
    }

    /** The server's description of itself, as every result's {@code _meta} carries it. */
    static ObjectNode serverInfo() {
        ObjectNode info = M.createObjectNode();
        info.put("name", "codezaiku");
        info.put("version", FamiliarMain.VERSION);
        return info;
    }

    /** A result of the revision: complete, with the server named in its {@code _meta}. */
    static ObjectNode complete(ObjectNode result) {
        result.put("resultType", "complete");
        return withServer(result);
    }

    /** The server named in a result's {@code _meta}. */
    static ObjectNode withServer(ObjectNode result) {
        ObjectNode meta = result.has("_meta") && result.get("_meta").isObject() ? (ObjectNode) result.get("_meta") : result.putObject("_meta");
        meta.set(SERVER_INFO, serverInfo());
        return result;
    }

    /** A result a client may keep for {@code ttlMs}, the same for every caller. */
    static ObjectNode cacheable(ObjectNode result, long ttlMs) {
        result.put("ttlMs", ttlMs);
        result.put("cacheScope", "public");
        return result;
    }

    /** server/discover: the revisions served, what the server can do, named in its {@code _meta}; the same for every caller. */
    static ObjectNode discover() {
        ObjectNode r = M.createObjectNode();
        r.set("supportedVersions", M.valueToTree(SUPPORTED));
        ObjectNode caps = r.putObject("capabilities");
        caps.putObject("tools");
        if (ServedSkill.on()) caps.putObject("resources");   // the skill's file is a resource: the skills extension needs the capability
        ObjectNode extensions = caps.putObject("extensions");
        extensions.putObject(TASKS);
        if (ServedSkill.on()) extensions.putObject(SKILLS);
        r.put("instructions", "CodeZaiku codes, reviews and answers questions about a project on this machine, with a model of the person's "
                + "choosing. code, review and ask take the options of `codezaiku run`, `review` and `ask` as their arguments and return the "
                + "job's document; where the client runs tasks, a job comes back as a task." + (ServedSkill.on() ? " The skill "
                + ServedSkill.URI + " says when to use which." : ""));
        return cacheable(complete(r), DISCOVER_TTL_MS);
    }
}
