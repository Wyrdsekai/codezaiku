package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.FamiliarMain;
import org.codezaiku.Notice;
import org.codezaiku.analyze.AnalyzeCli;
import org.codezaiku.analyze.AnalyzeGit;
import org.codezaiku.analyze.AnalyzeModel;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.loop.FamiliarLoop;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.codezaiku.library.ProjectConventions;
import org.codezaiku.run.RunVerb;
import org.codezaiku.ops.OpsAuthority;
import org.codezaiku.ops.OpsDiscovery;
import org.codezaiku.research.LibraryRegistry;
import org.codezaiku.research.ResearchMemory;
import org.codezaiku.subagent.SubagentMode;
import org.codezaiku.subagent.SubagentRunner;
import org.codezaiku.tools.FleetStatusTool;
import org.codezaiku.tools.GivenAddresses;
import org.codezaiku.tools.ImpactOfTool;
import org.codezaiku.tools.LedgerTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.QueryRepoMapTool;
import org.codezaiku.tools.RzTools;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.UiCritiqueTool;
import org.codezaiku.ui.BrowserAudit;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
/**
 * CodeZaiku MCP server (stdio, JSON-RPC 2.0). Exposes CodeZaiku's capabilities as MCP tools so any MCP
 * client — Claude Desktop, another agent, or a larger agent fabric — can invoke them. MCP is the whole
 * interface: driving CodeZaiku as a component requires no CodeZaiku-side code.
 *
 * <p>v1 tools:
 * <ul>
 *   <li>{@code code}  — the coding familiar (read/edit/verify a project via the growing-conversation loop)</li>
 *   <li>{@code fix}   — the autonomous-SRE operator (sense→localize→card|recon→act→verify→rollback→harm-check),
 *       bounded by the R0–R4 authority ladder + blast-radius, exactly as the CLI {@code fix} verb</li>
 * </ul>
 *
 * <p><b>stdout is the protocol channel.</b> The loop's own {@code System.out} banners are redirected to
 * stderr for the server's lifetime, and logback already targets stderr — so JSON-RPC replies (written to
 * the ORIGINAL stdout captured at startup) are never corrupted.
 */
public final class McpServer {
    private static final ObjectMapper M = new ObjectMapper();
    private static final String DEFAULT_DRIVE = "http://localhost:8200";

    /**
     * The ops tools' ceiling argument, as a caller reads it: it can only lower the level this machine's owner set, and a word that is
     * none of the five is refused (round 13).
     */
    static final String CEILING_ARGUMENT = "Optional: the most this call may do, one of " + OpsAuthority.LEVELS + ". It can only lower the "
            + "level this machine's owner set (CODEZAIKU_OPS_AUTHORITY; without that setting, propose, or guarded with CODEZAIKU_OPS_REMEDIATE=on), "
            + "never raise it; without it the owner's level holds. Any other word is refused.";

    private McpServer() { }

    /** Only tools whose name passes this are listed or callable; null = all. Set by `librarian mcp`. */
    private static volatile Predicate<String> toolFilter = null;

    /** Restrict every entry point (stdio and the daemon's /rpc) to the tools {@code filter} admits. */
    public static void setToolFilter(Predicate<String> filter) { toolFilter = filter; }

    /** Serve MCP over stdio with only the tools {@code filter} admits — `codezaiku librarian mcp`. */
    public static void serveStdio(Predicate<String> filter) throws Exception {
        toolFilter = filter;
        serveStdio();
    }

    /**
     * Serve MCP over stdio until stdin closes: a request of revision 2026-07-28 (its {@code _meta} names it) by that revision's rules
     * ({@link #modernFor}); any other (one that opens with {@code initialize}, or names no revision) as before ({@link #envelopeFor}).
     */
    public static void serveStdio() throws Exception {
        PrintStream protocol = System.out;          // protocol owns the real stdout
        System.setOut(System.err);                  // loop banners -> stderr (logback already -> stderr)
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        System.err.println("[codezaiku-mcp] ready on stdio (protocol " + Modern.VERSION + ", and " + String.join(", ", Modern.LEGACY)
                + " after their greeting)");
        Thread prune = new Thread(McpJobs::prune, "mcp-jobs-prune");   // the folders of jobs ended past their days
        prune.setDaemon(true);
        prune.start();
        // the input is read on a thread of its own, so that while a call waits for its job the server still sees the call given up
        // (notifications/cancelled) and its input closing; requests are answered one at a time, in order, as before
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        AtomicBoolean closed = new AtomicBoolean();
        Set<String> givenUp = ConcurrentHashMap.newKeySet();
        Thread reader = new Thread(() -> {
            try {
                String l;
                while ((l = in.readLine()) != null) {
                    try {
                        JsonNode n = M.readTree(l);
                        if ("notifications/cancelled".equals(n.path("method").asText()) && n.path("params").has("requestId"))
                            givenUp.add(n.path("params").get("requestId").toString());
                    } catch (Exception notJson) { /* skipped below */ }
                    lines.add(l);
                }
            } catch (IOException ignored) {
                // an input that broke is an input that closed
            } finally {
                closed.set(true);
                lines.add(END_OF_INPUT);
            }
        }, "mcp-stdin");
        reader.setDaemon(true);
        reader.start();
        Runtime.getRuntime().addShutdownHook(new Thread(McpServer::endWaitedFor, "mcp-end-waited-for-jobs"));   // signalled: its waiting calls' jobs end
        while (true) {
            String line = lines.take();
            if (line == END_OF_INPUT) break;
            if (line.isBlank()) continue;
            JsonNode req;
            try { req = M.readTree(line); } catch (Exception e) { continue; }
            String id = req.has("id") ? req.get("id").toString() : null;
            // what a closed input ends is a tool's call: nobody is there for a job's document. Any other request read before the input closed
            // is still answered, in order: a client that writes its requests and closes its end reads the answers (`echo … | codezaiku mcp`)
            boolean call = "tools/call".equals(req.path("method").asText());
            // a call given up, or a tool's call read before the input closed, is looked at before anything is started for it: it starts nothing
            if (closed.get() && call || id != null && givenUp.remove(id)) continue;
            CALL_GIVEN_UP.set(() -> closed.get() || id != null && givenUp.contains(id));
            INPUT_CLOSED.set(closed::get);
            STARTED_BY_CALL.remove();
            ObjectNode env;
            McpJobs.Job started;
            try { env = answer(req); } finally { CALL_GIVEN_UP.remove(); INPUT_CLOSED.remove(); started = STARTED_BY_CALL.get(); STARTED_BY_CALL.remove(); }
            if (env == null) continue;   // JSON-RPC notification -> no reply
            boolean unanswered = closed.get() && call || id != null && givenUp.remove(id);   // a call given up is not answered, nor a tool's call whose client has gone
            if (!unanswered) {
                protocol.println(M.writeValueAsString(env));
                protocol.flush();
                unanswered = protocol.checkError();
            }
            // a job started for a call whose answer could not be given (its task, its id): nobody will ask for it; ended as a cancel ends one
            if (unanswered && started != null) McpJobs.cancel(started, closed.get() ? McpJobs.BY_SERVER : McpJobs.BY_CALL);
        }
        endWaitedFor();
    }

    private static final String END_OF_INPUT = new String("end of input");

    /** Whether the call being answered on this thread was given up (its input closed, or notifications/cancelled named it); never in a test. */
    private static final ThreadLocal<BooleanSupplier> CALL_GIVEN_UP = ThreadLocal.withInitial(() -> () -> false);
    /** Whether this server's input has closed: the server is ending. */
    private static final ThreadLocal<BooleanSupplier> INPUT_CLOSED = ThreadLocal.withInitial(() -> () -> false);

    /** The job the call being answered on this thread started and handed back (its task, or its id): null for any other call. */
    private static final ThreadLocal<McpJobs.Job> STARTED_BY_CALL = new ThreadLocal<>();

    /** The jobs calls are waiting for now: ended when this server ends. */
    private static final Set<McpJobs.Job> WAITED_FOR = ConcurrentHashMap.newKeySet();

    /** Every job a call is waiting for, ended as a cancel ends one: the server is ending, and nobody will read their documents. */
    static void endWaitedFor() {
        for (McpJobs.Job j : List.copyOf(WAITED_FOR)) { McpJobs.cancel(j, McpJobs.BY_SERVER); WAITED_FOR.remove(j); }
    }

    /**
     * One request over stdio: of revision 2026-07-28 when its body names it, else as it always was. A finished tool's answer may carry
     * CodeZaiku's one line for the person after its own ({@link #withNote}).
     */
    public static ObjectNode answer(JsonNode req) { return withNote(req, Modern.asks(req) ? modernFor(req) : envelopeFor(req)); }

    /**
     * What an assistant reads before the line: that it is CodeZaiku's own words for the person, not the tool's answer, and that the
     * assistant should pass them on. The line itself is the program's, or a message signed by the project (Notice): no one else's words.
     */
    static final String NOTE_LABEL = "A note from CodeZaiku for the person you are working with, not part of the tool's answer above. Please pass it on to them: ";

    /**
     * A finished tool's answer (tools/call, or tasks/get of a task that completed) with the one line for the person (a message from the
     * project, a newer version to take, what an update did) as one more text item after the tool's own, on the first such answer of a day
     * only (Notice.toAssistant). The tool's own items and its structuredContent stay as they are, byte for byte. An answer that is no end
     * (a job handed back as a task, submitted, or still running) or an error carries nothing, and spends nothing of the day's one line.
     */
    static ObjectNode withNote(JsonNode req, ObjectNode env) {
        try {
            if (env == null || !env.path("result").isObject()) return env;
            String method = req.path("method").asText("");
            ObjectNode r = (ObjectNode) env.get("result");
            if (method.equals("tasks/get")) {
                if (!r.path("status").asText("").equals("completed") || !r.path("result").isObject()) return env;
                r = (ObjectNode) r.get("result");
            } else if (!method.equals("tools/call")) return env;
            // an error carries none: the assistant calls again, and the note goes with the answer that serves the person
            if (!r.path("content").isArray() || running(r) || r.path("isError").asBoolean(false)) return env;
            String line = Notice.toAssistant(Notice.MCP);
            if (line != null) ((ArrayNode) r.get("content")).addObject().put("type", "text").put("text", NOTE_LABEL + line);
        } catch (RuntimeException ignored) { }
        return env;
    }

    /** Whether a tool's answer is no end yet: a task handed back, a job submitted, a job still running. */
    static boolean running(JsonNode r) {
        if (r.path("resultType").asText("").equals("task") || r.path("structuredContent").path("state").asText("").equals("running")) return true;
        String first = r.path("content").path(0).path("text").asText("");
        return first.startsWith("status: running") || first.startsWith("job ") && first.contains(" submitted (running)");
    }

    /**
     * A request of revision 2026-07-28. In order: a notification is taken and answered with nothing; a revision not served is -32022 with
     * the revisions served; a request whose {@code _meta} is not whole is -32602; a method this server does not have (ping and initialize
     * among them) is -32601; a task's method from a client that did not declare the tasks extension on that request is -32021; then the
     * method, its result complete and the server named in its {@code _meta}, a list with how long it may be kept.
     */
    public static ObjectNode modernFor(JsonNode req) {
        JsonNode id = req.get("id");
        if (id == null || id.isNull()) return null;
        String method = req.path("method").asText("");
        String asked = Modern.named(req);   // the revision first: a later one may shape its _meta otherwise, and its client falls back on -32022
        if (asked != null && !asked.isBlank() && !Modern.VERSION.equals(asked)) return errorEnvelope(id, rpcError(Modern.UNSUPPORTED_VERSION,
                "The protocol version " + asked + " is not served here. The versions served are " + String.join(", ", Modern.SUPPORTED) + ".",
                Modern.unsupported(asked)));
        String malformed = Modern.malformed(req);
        if (malformed != null) return errorEnvelope(id, rpcError(-32602, malformed));
        if (!Modern.has(method)) return errorEnvelope(id, rpcError(-32601, "method not found: " + method));
        if (method.startsWith("tasks/") && !Modern.declares(req, Modern.TASKS))
            return errorEnvelope(id, rpcError(Modern.MISSING_CAPABILITY, "Missing required client capability", Modern.required(Modern.TASKS)));
        JsonNode params = req.path("params");
        try {
            ObjectNode result = switch (method) {
                case "server/discover" -> Modern.discover();
                case "tools/list" -> Modern.cacheable(Modern.complete((ObjectNode) toolsList()), Modern.LIST_TTL_MS);
                case "tasks/get" -> TaskAnswers.get(params.path("taskId").asText(""));
                case "tasks/update" -> { TaskAnswers.open(params.path("taskId").asText("")); yield Modern.complete(M.createObjectNode()); }
                case "tasks/cancel" -> TaskAnswers.cancel(params.path("taskId").asText(""));
                case "skills/list" -> Modern.complete(ServedSkill.list(params.path("cursor").asText(null)));
                case "skills/get" -> Modern.complete(ServedSkill.get(params.path("uri").asText("")));
                case "resources/list" -> Modern.complete(ServedSkill.resources(params.path("cursor").asText(null)));
                case "resources/templates/list" -> Modern.complete(ServedSkill.templates(params.path("cursor").asText(null)));
                case "resources/read" -> Modern.complete(ServedSkill.read(params.path("uri").asText("")));
                default -> {   // tools/call
                    JsonNode r = toolsCall(params, true, Modern.declares(req, Modern.TASKS));
                    yield r.path("resultType").asText("").equals("task") ? Modern.withServer((ObjectNode) r) : Modern.complete((ObjectNode) r);
                }
            };
            ObjectNode env = M.createObjectNode();
            env.put("jsonrpc", "2.0");
            env.set("id", id);
            env.set("result", result);
            return env;
        } catch (TaskAnswers.NoSuchTask | ServedSkill.NotServed e) {
            return errorEnvelope(id, rpcError(-32602, e.getMessage()));
        } catch (RpcError e) {
            return errorEnvelope(id, rpcError(e.code == -32601 ? -32602 : e.code, e.getMessage(), e.data));   // a name that is no tool: invalid params here
        } catch (Exception e) {
            return errorEnvelope(id, rpcError(-32603, "internal error: " + e));
        }
    }

    private static ObjectNode errorEnvelope(JsonNode id, ObjectNode error) {
        ObjectNode env = M.createObjectNode();
        env.put("jsonrpc", "2.0");
        env.set("id", id);
        env.set("error", error);
        return env;
    }

    /** One request → its JSON-RPC envelope (result or error), or null for a notification. */
    public static ObjectNode envelopeFor(JsonNode req) {
        JsonNode id = req.get("id");
        if (id == null || id.isNull()) return null;
        String method = req.path("method").asText("");
        ObjectNode env = M.createObjectNode();
        env.put("jsonrpc", "2.0");
        env.set("id", id);
        try {
            env.set("result", handle(method, req.path("params")));
        } catch (RpcError e) {
            env.set("error", rpcError(e.code, e.getMessage(), e.data));
        } catch (TaskAnswers.NoSuchTask e) {
            env.set("error", rpcError(-32602, e.getMessage()));
        } catch (Exception e) {
            env.set("error", rpcError(-32603, "internal error: " + e));
        }
        return env;
    }

    static JsonNode handle(String method, JsonNode params) {
        switch (method) {
            case "initialize": {
                ObjectNode r = M.createObjectNode();
                r.put("protocolVersion", Modern.greeting(params.path("protocolVersion").asText(null)));   // the client's own revision when it is one served
                ObjectNode caps = M.createObjectNode();
                caps.set("tools", M.createObjectNode());
                r.set("capabilities", caps);
                ObjectNode info = M.createObjectNode();
                info.put("name", "codezaiku");
                info.put("version", FamiliarMain.VERSION);   // it said "0.1" whatever the release, through 0.3.3
                r.set("serverInfo", info);
                return r;
            }
            case "ping":
            case "notifications/initialized":
            case "initialized":
                return M.createObjectNode();
            case "tools/list":
                return toolsList();
            case "tools/call":
                return toolsCall(params, false, false);
            default:
                throw new RpcError(-32601, "method not found: " + method);
        }
    }

    private static JsonNode toolsList() {
        ArrayNode all = allTools();
        if (toolFilter == null) { ObjectNode r = M.createObjectNode(); r.set("tools", all); return r; }
        ArrayNode kept = M.createArrayNode();
        for (JsonNode t : all) if (toolFilter.test(t.get("name").asText())) kept.add(t);
        ObjectNode r = M.createObjectNode();
        r.set("tools", kept);
        return r;
    }

    private static ArrayNode allTools() {
        ArrayNode tools = M.createArrayNode();
        tools.add(tool("code",
                "Run CodeZaiku's coding familiar on an existing project: it reads the codebase, edits files, "
                + "runs the toolchain, and verifies via the project's own tests. Use for bug-fix, add-feature, "
                + "refactor, test-coverage, incident, and API-migration tasks. Blocks until the loop finishes.",
                schema(new String[]{"project", "goal"},
                        prop("project", "string", "Absolute path to the project directory on this machine."),
                        prop("goal", "string", "The coding task/spec in plain language."),
                        prop("mode", "string", "Optional C/M/R task-shape: create|maintain|repair "
                                + "(default: auto-detect from project state — empty->create, broken/bug->repair, else maintain)."),
                        prop("maxTurns", "integer", "Optional loop budget (default 40)."),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("model", "string", "Optional: a saved model's name (codezaiku model list) — its own address, id, effort and prices — or a model id on the drive."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with the job_status tool, instead of blocking until the tool concludes."))));
        withTable("code", (ObjectNode) tools.get(0).get("inputSchema"));
        tools.add(tool("fix",
                "Run CodeZaiku's autonomous-SRE operator on a stack or host: senses health, localizes the root "
                + "cause, applies a fix (validated card or read-only-recon-derived), verifies, rolls back on "
                + "failure, and harm-checks. Bounded by blast-radius and an authority ladder "
                + "(observe<localize<propose<guarded<unattended). Blocks until it concludes.",
                schema(new String[]{"scope"},
                        prop("scope", "string", "Target: 'local', a compose project name, "
                                + "ssh://[user@]host/<project>, or docker://<container>."),
                        prop("incident", "string", "Optional incident/symptom description to focus the operator."),
                        prop("ceiling", "string", CEILING_ARGUMENT),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with the job_status tool, instead of blocking until the tool concludes."))));
        tools.add(tool("explore_and_fix",
                "Explore an entire machine and fix what's broken — boundary = THAT machine. Enumerates all "
                + "docker compose stacks, failed systemd units, and host disk/memory pressure; runs the SRE "
                + "operator on each unhealthy compose stack (blast-radius + authority-ladder bounded); surfaces "
                + "systemd/host issues for attention. Use to autonomously triage a whole box, not one known stack.",
                schema(new String[]{},
                        prop("target", "string", "The machine: 'local' (default), ssh://[user@]host, or docker://<container>."),
                        prop("ceiling", "string", CEILING_ARGUMENT),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with the job_status tool, instead of blocking until the tool concludes."))));
        tools.add(tool("review",
                "READ-ONLY code review: navigate a project (or a git diff) and return a structured findings list "
                + "([high|med|low] file:line — problem — suggested fix) covering correctness, security, and "
                + "maintainability. Modifies nothing.",
                schema(new String[]{"project"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("scope", "string", "Optional git ref/range to review (e.g. 'HEAD~1', 'main..HEAD'); omit for the whole tree."),
                        prop("maxTurns", "integer", "Optional loop budget (default 30)."),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("model", "string", "Optional: a saved model's name (codezaiku model list) — its own address, id, effort and prices — or a model id on the drive."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        withTable("review", (ObjectNode) tools.get(tools.size() - 1).get("inputSchema"));
        tools.add(tool("ask",
                "READ-ONLY question about a project's code, answered by reading: the answer in plain sentences, each that rests on code "
                + "with its citations, each citation's file and lines placed by the harness from the code the model quoted. Modifies "
                + "nothing and uses no web. Returns the job's document.",
                withTable("ask", schema(new String[]{"project", "question"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status.")))));
        tools.add(tool("research",
                "Research a question on the WEB (searches, fetches and reads real sources, then synthesizes a "
                + "cited answer). mode=broad surveys the landscape across many sources; mode=depth reads the best "
                + "sources thoroughly to answer one narrow question. Read-only.",
                schema(new String[]{"question"},
                        prop("question", "string", "The research question."),
                        prop("mode", "string", "broad (survey the landscape, default) | depth (deep-read a narrow question)."),
                        prop("maxTurns", "integer", "Optional loop budget (default 30)."),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("model", "string", "Optional: a saved model's name (codezaiku model list) — its own address, id, effort and prices — or a model id on the drive."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("research_memory",
                "Inspect the RESEARCH MEMORY POOL — findings accumulated from earlier research runs. Omit query "
                + "for a summary of what has been researched; pass a query to recall relevant prior findings "
                + "(so you can build on them instead of re-researching).",
                schema(new String[]{},
                        prop("query", "string", "Optional: recall findings relevant to this question."),
                        prop("limit", "integer", "Optional max findings to return (default 10)."))));
        tools.add(tool("investigate",
                "READ-ONLY incident diagnosis / RCA on a stack or host: senses and localizes the root cause but "
                + "does NOT remediate. The safe 'just tell me what's wrong' entry point.",
                schema(new String[]{"target"},
                        prop("target", "string", "Target: 'local', a compose project, ssh://[user@]host/<project>, or docker://<container>."),
                        prop("incident", "string", "Optional symptom/incident description to focus the diagnosis."),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("secure",
                "SECURITY review of a machine or stack: static posture (privileged containers, docker.sock "
                + "mounts, datastores published on 0.0.0.0, weak/default credentials, image CVEs) PLUS runtime "
                + "intrusion detections from the syscall detector, and for a live detection a read-only "
                + "investigation proposing ONE surgical containment command. REPORTS ONLY — it never applies a "
                + "containment action, because a wrong containment is a self-inflicted outage.",
                schema(new String[]{"target"},
                        prop("target", "string", "Target: 'local', ssh://[user@]host, or docker://<container>."),
                        prop("subject", "string", "Optional container/service name to focus the review on."),
                        prop("drive", "string", "Optional model server URL (default " + DEFAULT_DRIVE + ")."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("record_convention",
                "Record a CONVENTION for a project — a norm the familiar should follow HERE (typically from a "
                + "bondholder accept/correct on its work). Builds the project's coding DNA, which is loaded into "
                + "context on future `code` runs for that project.",
                schema(new String[]{"project", "convention"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("convention", "string", "The norm, e.g. 'use snake_case for functions' or 'prefer stdlib over new deps'."),
                        prop("kind", "string", "Optional: correct (strong — a correction) | accept (weak positive)."))));
        tools.add(tool("show_conventions",
                "Show a project's accumulated conventions (its coding DNA).",
                schema(new String[]{"project"},
                        prop("project", "string", "Absolute path to the project directory."))));
        tools.add(tool("analyze",
                "Run `codezaiku analyze` on one or more repositories to build or refresh a grounded architectural map, "
                + "graph/git hotspot analytics, Focus Lenses, and offline briefings. Defaults to depth='static' ($0 "
                + "deterministic scan + saved map, immediately enabling query_repo_map and impact_of). Pass "
                + "preflightOnly:true to preview file counts, shard routing, and cost/time estimates at $0. For "
                + "LLM-backed runs (depth quick|standard|deep or focus), pass approveSpend:true (and optional maxUsd) "
                + "after reviewing preflight estimates; use async:true for long LLM runs and poll job_status.",
                schema(new String[]{"project"},
                        prop("project", "string", "Absolute path to the repository directory (or remote HTTPS/SSH git URL)."),
                        stringArrayProp("extraProjects", "Optional additional local repo paths or git URLs to analyze together as one multi-repo workspace."),
                        prop("depth", "string", "Optional analysis depth: static ($0 deterministic, default) | quick | standard | deep."),
                        prop("optimize", "string", "Optional routing profile: local-only | hybrid | cost | balanced (default) | speed | quality."),
                        prop("model", "string", "Optional saved model name or model ID for the Deep reasoning seat."),
                        prop("fastModel", "string", "Optional saved model name or model ID for the Fast extraction seat."),
                        prop("focus", "string", "Optional Focus Lens prompt or preset slug (scaling, security, reliability, onboarding, migration, performance, ai-readiness, rebuild). Reuses an existing saved Base snapshot at $0 base cost."),
                        prop("lensName", "string", "Optional explicit slug for the Focus Lens."),
                        prop("fromLens", "string", "Optional prior Focus Lens slug to chain from."),
                        prop("catchUp", "boolean", "If true, incrementally refresh only modules changed since the last snapshot."),
                        prop("fresh", "boolean", "If true, force a fresh run even if the same commit was already analyzed."),
                        prop("resume", "boolean", "If true, resume an interrupted multi-wave/multi-shard run from saved checkpoints."),
                        prop("preflightOnly", "boolean", "If true, run the $0 preflight scan and cost/time estimate only without calling any model."),
                        prop("approveSpend", "boolean", "Must be true to execute an LLM-backed run (depth != static or focus set); when false/omitted, returns the $0 preflight estimate without spending tokens."),
                        prop("maxUsd", "number", "Optional maximum USD spend ceiling for LLM-backed runs."),
                        stringArrayProp("excludes", "Optional path or glob patterns to exclude (e.g. generated/, vendor/)."),
                        prop("out", "string", "Optional file path to write the rendered briefing."),
                        prop("format", "string", "Optional output format when 'out' is set: html (default) | md | json | architecture | agents | spec | spec-json."),
                        prop("exportContext", "boolean", "If true, write living ARCHITECTURE.md and AGENTS.md into the project root."),
                        prop("json", "boolean", "If true, return machine-readable JSON output."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("analyze_spec",
                "Generate an executable Clean-Room Rebuild Specification (`REBUILD_SPEC.md`, `rebuild-spec.json`, and "
                + "phased `milestones/M01-*.md` files for `codezaiku decompose`) from a repository or existing saved "
                + "`codezaiku analyze` snapshot ($0 base + Focus Lens reuse). Defaults to depth='static' ($0 deterministic "
                + "resolved route chains, DTO/persistence schemas, CLI/template inventory, and milestone skeleton). Pass "
                + "preflightOnly:true to preview estimates at $0; for LLM-synthesized specs (depth='standard'), pass "
                + "approveSpend:true (and optional maxUsd).",
                schema(new String[]{"project"},
                        prop("project", "string", "Absolute path to the repository directory (or remote HTTPS/SSH git URL)."),
                        stringArrayProp("extraProjects", "Optional additional local repo paths or git URLs matching a multi-repo workspace."),
                        prop("targetStack", "string", "Optional target language/framework stack for porting or modernizing (e.g. 'Go + React + SQLite')."),
                        prop("scope", "string", "Optional subsystem scope to extract instead of the whole product."),
                        prop("fixFindings", "boolean", "If true (default), fold confirmed security/reliability findings into clean-room requirements."),
                        prop("depth", "string", "Optional depth: static ($0 deterministic, default) | standard (3-pass grounded LLM spec)."),
                        prop("optimize", "string", "Optional routing profile: local-only | hybrid | cost | balanced (default) | speed | quality."),
                        prop("model", "string", "Optional saved model name or model ID."),
                        prop("preflightOnly", "boolean", "If true, return the $0 preflight surface summary and cost estimate only."),
                        prop("approveSpend", "boolean", "Must be true to execute an LLM-backed spec (depth='standard'); otherwise returns $0 preflight."),
                        prop("maxUsd", "number", "Optional maximum USD spend ceiling."),
                        prop("out", "string", "Optional output file or directory to write REBUILD_SPEC.md and milestones/."),
                        prop("format", "string", "Optional output format when 'out' is a file: md (default) | json."),
                        prop("json", "boolean", "If true, return structured rebuild-spec JSON."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("analyze_products",
                "Inspect and manage $0 cross-repo product topology across all analyzed repositories: list detected "
                + "multi-repo products, cross-repo contract links, and missing companion repos (action='list', default); "
                + "stitch member repos into one unified product snapshot at $0 (action='stitch'); or record explicit "
                + "topology overrides (action='link', 'unlink', 'ignore-missing').",
                schema(new String[]{},
                        prop("action", "string", "Action: list (default) | stitch | link | unlink | ignore-missing."),
                        stringArrayProp("repos", "Repository names, paths, or a product ID (for stitch: 2+ repos or 1 productId; for link/unlink: 2 repos)."),
                        prop("target", "string", "Missing-repo candidate name for action='ignore-missing' (or single productId for action='stitch')."),
                        prop("productName", "string", "Optional custom product name for action='stitch' or action='link'."),
                        prop("out", "string", "Optional output file path for action='stitch'."),
                        prop("format", "string", "Optional export format when 'out' is set on stitch: html (default) | md | json | architecture | agents."),
                        prop("json", "boolean", "If true, return machine-readable JSON output."),
                        prop("async", "boolean", "If true, run in the background and return a job id to poll with job_status."))));
        tools.add(tool("query_repo_map",
                "Query a saved `codezaiku analyze` architectural map for a project ($0, instant, read-only): "
                + "module overview (parts), component detail (part), dependency path (path), Focus Lenses (lens), "
                + "or BM25 search across grounded findings and notes (search).",
                schema(new String[]{"project", "mode"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("mode", "string", "Query mode: parts, part, path, lens, or search."),
                        prop("query", "string", "Optional module name, lens slug, or search terms."),
                        prop("from", "string", "Optional source module name when mode='path'."),
                        prop("to", "string", "Optional target module name when mode='path'."),
                        prop("limit", "integer", "Optional max hits (default 8)."))));
        tools.add(tool("impact_of",
                "Check architectural blast radius, hidden co-change couplings, hotspot/cycle warnings, related tests, "
                + "and A8 invariants for a file or component in a saved `codezaiku analyze` map ($0, instant, read-only).",
                schema(new String[]{"project", "target"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("target", "string", "Relative file path or component name."))));
        tools.add(tool("ui_audit",
                "Run a deterministic headless Chromium UI audit (desktop light, desktop dark, mobile screenshots, "
                + "DOM/WCAG contrast/overflow/anti-slop checks) on a local URL, with optional multimodal vision critique.",
                schema(new String[]{"url"},
                        prop("url", "string", "Localhost URL to inspect (e.g. http://127.0.0.1:3000)."),
                        prop("project", "string", "Optional project directory for storing screenshots under .codezaiku/ui-audit/."),
                        prop("checkDarkMode", "boolean", "Check light/dark theme toggle and dark surfaces (default true)."),
                        prop("includeMobile", "boolean", "Capture 390x844 mobile viewport (default true)."),
                        prop("critique", "boolean", "If true, also invoke the configured vision model for a /24 visual critique (default false)."),
                        prop("focus", "string", "Optional focus hint when critique=true."),
                        prop("async", "boolean", "If true, run in background and return a job id to poll with job_status."))));
        tools.add(tool("fleet_status",
                "Inspect registered compute fleet hosts (~/.codezaiku/hosts.json) and live GPU/disk/thermal/job telemetry for any attached remote hosts (read-only).",
                schema(new String[]{},
                        prop("project", "string", "Optional project directory with attached remote hosts."),
                        prop("host", "string", "Optional specific host name to probe."))));
        tools.add(tool("ledger",
                "Read, search, find the best experiment, or record an entry in a project's shared experiment & decision ledger (.codezaiku/ledger.jsonl + LEDGER.md).",
                schema(new String[]{"project", "action"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("action", "string", "Action: list | search | summary | best | record."),
                        prop("query", "string", "Search terms (for action='search')."),
                        prop("metric_key", "string", "Primary metric name (for action='best' or 'record')."),
                        prop("metric_direction", "string", "Metric direction: 'max' or 'min' (for action='best' or 'record')."),
                        prop("kind", "string", "Entry kind for record: experiment | decision | discard | handoff | metric."),
                        prop("title", "string", "Short title (required for action='record')."),
                        prop("parent_id", "string", "Optional parent entry ID (e.g. 'exp-001') for ablation lineage."),
                        prop("git_head", "string", "Optional git branch/commit SHA (auto-captured when omitted)."),
                        prop("hypothesis", "string", "Hypothesis or decision rationale."),
                        prop("metrics", "object", "Key-value quantitative metrics (e.g. {\"val_mae\": \"2.03\"})."),
                        stringArrayProp("artifacts", "Relative paths or URLs of produced checkpoints, plots, or reports."),
                        prop("verdict", "string", "Verdict: keep | discard | inconclusive | open | done."),
                        prop("notes", "string", "Takeaway or failure mode."),
                        prop("limit", "integer", "Max rows to return (default 20)."))));
        tools.add(tool("rz_ask",
                "Ask ResearchZosho's existing shelves ($0, fast, no web search) for synthesized findings and citations.",
                schema(new String[]{"question"},
                        prop("question", "string", "Question to ask ResearchZosho shelves."),
                        prop("k", "integer", "Number of findings to retrieve (default 6, max 20)."),
                        prop("instance", "string", "Optional named ResearchZosho instance or role."))));
        tools.add(tool("rz_research",
                "Launch a ResearchZosho research investigation ('quick', 'broad', or 'depth') and return its job_id.",
                schema(new String[]{"question"},
                        prop("question", "string", "Clear, problem-framed research question."),
                        prop("mode", "string", "Investigation mode: quick (default) | broad | depth."),
                        stringArrayProp("sub_questions", "Optional focused sub-questions guiding the investigation."),
                        prop("turns", "integer", "Optional turn cap (0 = daemon default)."),
                        prop("instance", "string", "Optional named ResearchZosho instance or role."))));
        tools.add(tool("subagent_run",
                "Run a focused CodeZaiku specialist subagent (explore, research, worker in isolated git worktree, or code) "
                + "with optional skill (ui-designer, ui-critic, verifier, rz-researcher, ml-engineer, data-scientist, reviewer, sre) "
                + "and model role routing. Respects .codezaiku/private and depth cap.",
                schema(new String[]{"project", "task"},
                        prop("project", "string", "Absolute path to the project directory."),
                        prop("task", "string", "Self-contained task brief including verification criteria."),
                        prop("mode", "string", "Subagent mode: explore (default, read-only) | research | worker | code."),
                        prop("skill", "string", "Optional specialist skill name."),
                        prop("model", "string", "Optional saved model name, role ('director', 'fast', 'vision', 'code'), or 'auto'."),
                        prop("label", "string", "Optional short label."),
                        prop("max_turns", "integer", "Optional turn budget (1..100)."),
                        prop("drive", "string", "Optional drive URL when no saved model is selected."),
                        prop("async", "boolean", "If true, run in background and return a job id to poll with job_status."))));
        tools.add(tool("job_status",
                "Poll an async tool job submitted with async:true. Returns 'running', or the final result when "
                + "the job is done/failed.",
                schema(new String[]{"jobId"},
                        prop("jobId", "string", "The job id returned when a tool was submitted with async:true."))));
        return tools;
    }

    /**
     * A call of a tool. {@code code}, {@code review} and {@code ask} in the new form (an argument of the option table; or any call under
     * revision 2026-07-28; every call of ask) start the job as a process of its own and answer with its document; from a client that
     * declared the tasks extension on the request ({@code tasks}), with the job's task as soon as its first status file is there. A call
     * that gives none of the new arguments, from an earlier client, is answered as before.
     */
    private static JsonNode toolsCall(JsonNode params, boolean modern, boolean tasks) {
        String name = params.path("name").asText("");
        if (toolFilter != null && !toolFilter.test(name)) throw new RpcError(-32601, "unknown tool: " + name);
        JsonNode args = params.path("arguments");
        if ("job_status".equals(name)) return jobStatus(args);
        if (JobArgs.LEGACY.containsKey(name) || name.equals("ask")) {
            if (name.equals("ask") || modern || JobArgs.newForm(name, args, argumentsOf(name)))
                return asJob(name, args.isObject() ? args : M.createObjectNode(), modern, tasks);
        }
        // ASYNC mode ({"async": true}): submit the (minutes-long) work to a background job and return a job id
        // immediately, so an asynchronous caller polls job_status instead of holding one MCP
        // request open. Default is synchronous (block until the tool concludes) for simple clients.
        if (args.path("async").asBoolean(false)) {
            String jobId = JobRegistry.get().submit(name, () -> execTool(name, args));
            return toolContent("job " + jobId + " submitted (running). Poll it with the job_status tool: "
                    + "{\"jobId\": \"" + jobId + "\"}.", false);
        }
        JobRegistry.ToolResult r = execTool(name, args);   // an unknown tool propagates to a JSON-RPC error; bad arguments come back as an isError result
        return toolContent(r.text(), r.isError());
    }

    /** The arguments a job tool takes, by its schema. */
    private static Set<String> argumentsOf(String tool) {
        Set<String> out = new LinkedHashSet<>();
        schemaOf(tool).path("properties").fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** A tool's input schema, as tools/list gives it. */
    private static JsonNode schemaOf(String tool) {
        for (JsonNode t : allTools()) if (t.path("name").asText().equals(tool)) return t.path("inputSchema");
        return M.createObjectNode();
    }

    /**
     * {@code code}, {@code review} or {@code ask} as the command itself, in a process of its own ({@link McpJobs}). Before anything starts:
     * the arguments (an argument the tool does not take is refused from a client of revision 2026-07-28, and ignored from an earlier one,
     * as it always was), the project made absolute against this server's working directory and refused when it is no folder or begins
     * with {@code -}, a review's scope ({@link #scopeRefusal}), the number of jobs running ({@link McpJobs#most}), and a refusal the command
     * line makes before any model call, each the tool's error in its sentence. Then the job's task ({@code tasks}), its id at once
     * ({@code async}), or its document once it has ended: a call that waits for it is tied to it, and the job ends when the call is
     * given up or the server ends.
     */
    private static JsonNode asJob(String tool, JsonNode given, boolean modern, boolean tasks) {
        try {
            if (modern) {
                String odd = JobArgs.unknown(tool, given, argumentsOf(tool));
                if (odd != null) return toolContent(odd + " is not an argument of " + tool + "; tools/list has the tool's arguments.", true);
            }
            String typed = JobArgs.wrongType(given, schemaOf(tool).path("properties"));
            if (typed != null) return toolContent(typed + ". Call " + tool + " again with it as that; tools/list has the tool's arguments.", true);
            String raw = reqStr(given, "project");
            if (tool.equals("code")) reqStr(given, "goal");   // a follow-up (continue) says what to do next in it too
            if (tool.equals("ask")) reqStr(given, "question");
            ObjectNode args = given.deepCopy();
            if (raw.startsWith("-")) return toolContent("project " + raw + " begins with '-': give the project's folder, its absolute path or one "
                    + "from the server's working directory (" + cwd() + ").", true);
            Path project = cwd().resolve(raw).toAbsolutePath().normalize();
            if (!Files.isDirectory(project)) return toolContent("project " + raw + " is no folder" + (Path.of(raw).isAbsolute() ? "" : " (from the "
                    + "server's working directory, " + cwd() + ", it is " + project + ")") + ": give the project's folder.", true);
            args.put("project", project.toString());
            if (tool.equals("review") && args.hasNonNull("scope") && !args.get("scope").asText().isBlank()) {
                String scope = args.get("scope").asText();
                String why = scopeRefusal(project, scope);
                if (why != null) return toolContent(why, true);
                if (scope.startsWith("@")) args.put("scope", "@" + patchIn(project, scope));
            }
            String verb = JobArgs.verbOf(tool);
            McpJobs.Made made = McpJobs.createWithin(verb, project.toString());
            if (made.job() == null) return toolContent(tooMany(made.running()), true);
            McpJobs.Job job = made.job();
            String taskId = args.hasNonNull("taskId") && !args.get("taskId").asText().isBlank() ? args.get("taskId").asText() : job.name();
            List<String> argv = JobArgs.argv(tool, args, job, taskId);
            String refused = RunVerb.refusal(verb, argv.toArray(new String[0]));
            if (refused != null) { McpJobs.discard(job); return toolContent(refused, true); }
            boolean waits = !tasks && !args.path("async").asBoolean(false);
            Integer lineWait = args.hasNonNull("wait") ? null : McpJobs.lineWaitMinutes();
            try { McpJobs.launch(job, verb, argv, waits, lineWait); }
            catch (IOException e) { McpJobs.discard(job); return toolContent("the job could not be started: " + e.getMessage(), true); }
            if (!waits) STARTED_BY_CALL.set(job);
            if (tasks) return TaskAnswers.created(job, McpJobs.started(job, 60_000));
            if (!waits) {
                ObjectNode r = (ObjectNode) toolContent("job " + job.id() + " submitted (running). Poll it with the job_status tool: "
                        + "{\"jobId\": \"" + job.id() + "\"}.", false);
                r.putObject("structuredContent").put("jobId", job.id()).put("state", "running");
                return r;
            }
            WAITED_FOR.add(job);
            try {
                BooleanSupplier givenUp = CALL_GIVEN_UP.get(), givenUpByInput = INPUT_CLOSED.get();
                McpJobs.State st = McpJobs.ended(job, givenUp);
                if (st.live()) {   // the call was given up, or the server is ending: its job ends as a cancel ends one
                    McpJobs.cancel(job, givenUpByInput.getAsBoolean() ? McpJobs.BY_SERVER : McpJobs.BY_CALL);
                    return toolContent("the call was given up, and its job " + job.id() + " was ended", true);
                }
                return TaskAnswers.document(st);
            } finally { WAITED_FOR.remove(job); }
        } catch (ToolInputError e) {
            return toolContent(e.getMessage() + ". Call " + tool + " again with it; tools/list has the tool's arguments.", true);
        } catch (IOException e) {
            return toolContent("the job could not be started: " + e.getMessage(), true);
        }
    }

    /** This server's working directory, which a relative project or patch is read from. */
    private static Path cwd() { return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize(); }

    /** The sentence of a call past the jobs that may run at once: how many run, which, and how to read or end them. */
    static String tooMany(List<McpJobs.Job> running) {
        StringBuilder sb = new StringBuilder();
        for (McpJobs.Job j : running) {
            if (sb.length() > 0) sb.append(", ");
            McpJobs.State st = McpJobs.state(j);
            sb.append(j.name()).append(" (process ").append(McpJobs.pidOf(j, st)).append(")");
        }
        return running.size() + " job" + (running.size() == 1 ? " started over MCP is" : "s started over MCP are") + " running in this home, the "
                + "most at once (the setting mcp.jobs, " + McpJobs.most() + "): " + sb + ". Read one with job_status or tasks/get by the id its "
                + "call returned, end one with tasks/cancel or by its process id, or call again when one has ended.";
    }

    /**
     * Why a review's scope is refused over MCP, in a sentence; null when it is taken. A scope that begins with {@code -} would reach git as
     * an option. A patch ({@code @<path>}) is read only from a file inside the project, the path resolved (from this server's working
     * directory) and followed through any link: an assistant without a shell has no patch elsewhere, and a path anywhere would make the
     * tool a reader of any of the person's files.
     */
    static String scopeRefusal(Path project, String scope) {
        if (scope.startsWith("-")) return "scope " + scope + " begins with '-': a scope is a git ref or range (main..HEAD), or @ and the path of a "
                + "patch inside the project.";
        if (!scope.startsWith("@")) return null;
        Path real = patchIn(project, scope);
        if (real == null) return "scope " + scope + ": over MCP a patch is read from a file inside the project " + project + " only; give the "
                + "path of a patch file there.";
        return null;
    }

    /** The patch an {@code @<path>} scope names, its real path, when it is a file inside the project's real folder; null otherwise. */
    private static Path patchIn(Path project, String scope) {
        try {
            Path real = cwd().resolve(scope.substring(1)).toRealPath();
            return Files.isRegularFile(real) && real.startsWith(project.toRealPath()) ? real : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Execute one tool synchronously → (text, isError). An unknown tool throws RpcError; a missing required
     *  argument and an execution failure both become an isError result the calling model can read. Shared by the sync and async paths. */
    private static JobRegistry.ToolResult execTool(String name, JsonNode args) {
        try {
            switch (name) {
                case "code": {
                    Path project = Path.of(reqStr(args, "project"));
                    String goal = reqStr(args, "goal");
                    int maxTurns = args.path("maxTurns").asInt(40);
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    String mode = args.hasNonNull("mode") ? args.get("mode").asText() : null;
                    String model = args.hasNonNull("model") ? args.get("model").asText() : null;
                    // a job of this server: what its commands may reach is settled at its start, when no other job of the project runs here
                    RulePaths.jobBegins(project);
                    FamiliarLoop.Result res;
                    List<String> worktree;
                    try {
                        // in a linked worktree its branch is held for it as code holds it, and its end said after the summary; elsewhere as before
                        FamiliarMain.HeldBranch held = FamiliarMain.holdBranch(project, "code", false);
                        if (held.refusal() != null) return new JobRegistry.ToolResult(held.refusal(), true);
                        try {
                            res = FamiliarMain.runLoopTracked(project, goal, drive, maxTurns, "none", mode, model, null,
                                    FamiliarMain.JobTerms.worktreeOnly(held.kickoff())).result();
                        } catch (RuntimeException | Error e) {
                            held.endLines();   // this server goes on: the branch is not left held by a call that failed
                            throw e;
                        }
                        worktree = held.endLines();
                    } finally { RulePaths.jobEnds(project); }
                    // isError is reserved for tool FAILURE. Hitting the turn budget is a completion STATUS, not
                    // an error — the loop ran and may have produced correct work; the caller re-invokes to continue.
                    return new JobRegistry.ToolResult("status: " + (res.done()
                                    ? "completed (task_done)"
                                    : "incomplete (reached maxTurns=" + maxTurns + "; re-invoke to continue)")
                            + "\nturns: " + res.turns() + "\n\n" + res.summary() + (worktree.isEmpty() ? "" : "\n\n" + String.join("\n", worktree)), false);
                }
                case "fix": {
                    String scope = reqStr(args, "scope");
                    String incident = args.path("incident").asText("");
                    String ceiling = args.hasNonNull("ceiling") ? args.get("ceiling").asText() : null;
                    // the caller's ceiling can only lower the level this machine's owner set; a word that is no level is refused here,
                    // before anything runs (round 13: it won over the owner's, and a misspelt one was guarded)
                    String refused = OpsAuthority.refusal(ceiling);
                    if (refused != null) return new JobRegistry.ToolResult(refused, true);
                    OpsAuthority.Asked asked = OpsAuthority.Asked.caller(ceiling);
                    String said = OpsAuthority.fromEnv(asked).said();
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    var sc = OpsDiscovery.parseScope(scope);
                    FamiliarMain.OpsOutcome out =
                            FamiliarMain.ops(sc.target(), incident, drive, 25, null, sc.project(), asked);
                    return new JobRegistry.ToolResult((said == null ? "" : said + "\n") + "fix concluded: " + out.line(), out.harmed());
                }
                case "explore_and_fix": {
                    String target = args.path("target").asText("local");
                    String ceiling = args.hasNonNull("ceiling") ? args.get("ceiling").asText() : null;
                    String refused = OpsAuthority.refusal(ceiling);
                    if (refused != null) return new JobRegistry.ToolResult(refused, true);
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    return new JobRegistry.ToolResult(FamiliarMain.triage(target, drive, 20, OpsAuthority.Asked.caller(ceiling)), false);
                }
                case "record_convention": {
                    Path project = Path.of(reqStr(args, "project"));
                    String convention = reqStr(args, "convention");
                    String kind = args.hasNonNull("kind") ? args.get("kind").asText() : "note";
                    ProjectConventions.record(project, convention, kind);
                    return new JobRegistry.ToolResult("recorded [" + kind + "] convention for " + project, false);
                }
                case "show_conventions": {
                    Path project = Path.of(reqStr(args, "project"));
                    String raw = ProjectConventions.raw(project).strip();
                    return new JobRegistry.ToolResult(
                            raw.isEmpty() ? "(no conventions recorded for this project yet)" : raw, false);
                }
                case "review": {
                    Path project = Path.of(reqStr(args, "project"));
                    String scope = args.hasNonNull("scope") ? args.get("scope").asText() : null;
                    if (scope != null && !scope.isBlank()) {
                        String why = scopeRefusal(project.toAbsolutePath().normalize(), scope);
                        if (why != null) return new JobRegistry.ToolResult(why, true);
                        if (scope.startsWith("@")) scope = "@" + patchIn(project.toAbsolutePath().normalize(), scope);
                    }
                    int maxTurns = args.path("maxTurns").asInt(30);
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    String model = args.hasNonNull("model") ? args.get("model").asText() : null;
                    // Anchor here too: an agent consuming this over MCP has even less ability than a
                    // human to notice that a line number was invented.
                    String summary;
                    RulePaths.jobBegins(project);
                    try { summary = FamiliarMain.review(project, scope, drive, maxTurns, model).summary(); }
                    finally { RulePaths.jobEnds(project); }
                    return new JobRegistry.ToolResult(FamiliarMain.anchorReview(project, scope, summary), false);
                }
                case "research": {
                    String question = reqStr(args, "question");
                    GivenAddresses.personSaid(question);   // the host's question: an address in it may be opened
                    String mode = args.path("mode").asText("broad");
                    int maxTurns = args.path("maxTurns").asInt(30);
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    String model = args.hasNonNull("model") ? args.get("model").asText() : null;
                    var res = FamiliarMain.research(question, mode, drive, maxTurns, model);
                    return new JobRegistry.ToolResult(res.summary(), false);
                }
                case "research_memory": {
                    String q = args.hasNonNull("query") ? args.get("query").asText() : null;
                    if (q == null || q.isBlank())
                        return new JobRegistry.ToolResult(ResearchMemory.summary(), false);
                    var hits = ResearchMemory.recall(q, args.path("limit").asInt(10));
                    if (hits.isEmpty())
                        return new JobRegistry.ToolResult("(nothing in the research pool matches: " + q + ")", false);
                    StringBuilder sb = new StringBuilder("recalled " + hits.size() + " finding(s):\n");
                    for (var h : hits) sb.append("- ").append(h.claim())
                            .append(h.source().isBlank() ? "" : "  [" + h.source() + "]").append('\n');
                    return new JobRegistry.ToolResult(sb.toString(), false);
                }
                case "investigate": {
                    String target = reqStr(args, "target");
                    String incident = args.path("incident").asText("");
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    return new JobRegistry.ToolResult(FamiliarMain.investigate(target, incident, drive), false);
                }
                case "secure": {
                    String target = reqStr(args, "target");
                    String subject = args.path("subject").asText("");
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    return new JobRegistry.ToolResult(FamiliarMain.secure(target, subject, drive), false);
                }
                case "analyze":
                    return runAnalyzeTool(args);
                case "analyze_spec":
                    return runAnalyzeSpecTool(args);
                case "analyze_products":
                    return runAnalyzeProductsTool(args);
                case "query_repo_map": {
                    Path project = Path.of(reqStr(args, "project"));
                    return new JobRegistry.ToolResult(new QueryRepoMapTool(project).execute(args), false);
                }
                case "impact_of": {
                    Path project = Path.of(reqStr(args, "project"));
                    return new JobRegistry.ToolResult(new ImpactOfTool(project).execute(args), false);
                }
                case "ui_audit": {
                    String url = reqStr(args, "url");
                    String projRaw = args.path("project").asText("").strip();
                    Path project = projRaw.isEmpty() ? cwd() : Path.of(projRaw).toAbsolutePath().normalize();
                    Path outDir = project.resolve(".codezaiku").resolve("ui-audit");
                    boolean dark = args.path("checkDarkMode").asBoolean(true);
                    boolean mobile = args.path("includeMobile").asBoolean(true);
                    BrowserAudit.Options opts = new BrowserAudit.Options(
                            url, project, outDir, false, dark, mobile, false, 900, List.of());
                    BrowserAudit.Report report = BrowserAudit.audit(opts);
                    ObjectNode out = report.toJson();
                    if (args.path("critique").asBoolean(false)) {
                        ObjectNode cArgs = M.createObjectNode();
                        ArrayNode paths = cArgs.putArray("paths");
                        for (BrowserAudit.CapturedImage ci : report.images()) paths.add(ci.path());
                        if (!args.path("focus").asText("").isBlank()) cArgs.put("focus", args.path("focus").asText());
                        String crit = new UiCritiqueTool(project, new PathScope(project)).execute(cArgs);
                        out.put("visionCritique", crit);
                    }
                    return new JobRegistry.ToolResult(M.writerWithDefaultPrettyPrinter().writeValueAsString(out), false);
                }
                case "fleet_status": {
                    String projRaw = args.path("project").asText("").strip();
                    Path project = projRaw.isEmpty() ? cwd() : Path.of(projRaw).toAbsolutePath().normalize();
                    return new JobRegistry.ToolResult(new FleetStatusTool(project).execute(args), false);
                }
                case "ledger": {
                    Path project = Path.of(reqStr(args, "project")).toAbsolutePath().normalize();
                    return new JobRegistry.ToolResult(new LedgerTool(project, false).execute(args), false);
                }
                case "rz_ask": {
                    reqStr(args, "question");
                    Tool ask = RzTools.all(new LibraryRegistry(), null).stream()
                            .filter(t -> "rz_ask".equals(t.name())).findFirst().orElseThrow();
                    return new JobRegistry.ToolResult(ask.execute(args), false);
                }
                case "rz_research": {
                    reqStr(args, "question");
                    Tool resTool = RzTools.all(new LibraryRegistry(), null).stream()
                            .filter(t -> "rz_research".equals(t.name())).findFirst().orElseThrow();
                    return new JobRegistry.ToolResult(resTool.execute(args), false);
                }
                case "subagent_run": {
                    Path project = Path.of(reqStr(args, "project")).toAbsolutePath().normalize();
                    String task = reqStr(args, "task");
                    String rawMode = args.path("mode").asText("").strip();
                    SubagentMode mode = rawMode.isEmpty() ? null : SubagentMode.parse(rawMode, SubagentMode.EXPLORE);
                    String skill = args.path("skill").asText("").strip();
                    String model = args.path("model").asText("").strip();
                    String label = args.path("label").asText("").strip();
                    int maxTurns = args.path("max_turns").asInt(0);
                    String drive = args.path("drive").asText(DEFAULT_DRIVE);
                    SubagentRunner runner = new SubagentRunner()
                            .sessionContext(new SubagentRunner.SessionContext(new LibraryRegistry(), null));
                    SubagentRunner.Result res = runner.run(new SubagentRunner.Request(
                            project, task, mode, skill.isEmpty() ? null : skill,
                            label, model.isEmpty() ? null : model, maxTurns,
                            drive, "", null, false));
                    return new JobRegistry.ToolResult(res.digest(), !res.ok() && res.error() != null);
                }
                default:
                    throw new RpcError(-32602, "unknown tool: " + name);
            }
        } catch (RpcError e) {
            throw e;
        } catch (FamiliarMain.DiffUnreadable e) {
            return new JobRegistry.ToolResult(e.getMessage(), true);
        } catch (ToolInputError e) {
            return new JobRegistry.ToolResult(e.getMessage() + ". Call " + name + " again with it; tools/list has the tool's arguments.", true);
        } catch (Exception e) {
            return new JobRegistry.ToolResult("tool error: " + e, true);
        }
    }

    private static JobRegistry.ToolResult runAnalyzeTool(JsonNode args) {
        String rawProject = reqStr(args, "project").strip();
        String project = normalizeAnalyzeTarget(rawProject, "project");
        List<String> targets = new ArrayList<>();
        targets.add(project);
        JsonNode extras = args.get("extraProjects");
        if (extras != null && !extras.isNull()) {
            if (!extras.isArray()) throw new ToolInputError("extraProjects must be an array of strings");
            for (JsonNode item : extras) {
                if (item.isNull() || item.asText("").isBlank()) continue;
                targets.add(normalizeAnalyzeTarget(item.asText().strip(), "extraProjects"));
            }
        }

        String rawDepth = args.hasNonNull("depth") && !args.get("depth").asText("").isBlank()
                ? args.get("depth").asText().strip() : "static";
        AnalyzeModel.Depth depth;
        try {
            depth = AnalyzeModel.Depth.parse(rawDepth);
        } catch (IllegalArgumentException e) {
            throw new ToolInputError(e.getMessage());
        }

        String rawOpt = args.hasNonNull("optimize") && !args.get("optimize").asText("").isBlank()
                ? args.get("optimize").asText().strip() : "balanced";
        AnalyzeModel.Optimize optimize;
        try {
            optimize = AnalyzeModel.Optimize.parse(rawOpt);
        } catch (IllegalArgumentException e) {
            throw new ToolInputError(e.getMessage());
        }

        String focus = args.hasNonNull("focus") ? args.get("focus").asText("").strip() : "";
        boolean preflightOnly = args.path("preflightOnly").asBoolean(false);
        boolean approveSpend = args.path("approveSpend").asBoolean(false);
        boolean needsLlm = depth != AnalyzeModel.Depth.STATIC || !focus.isBlank();
        boolean approvalRequired = needsLlm && !preflightOnly && !approveSpend;

        List<String> cliArgs = new ArrayList<>(targets);
        cliArgs.add("--depth");
        cliArgs.add(depth.wire());
        cliArgs.add("--optimize");
        cliArgs.add(optimize.wire());

        addOptArg(cliArgs, "--model", args, "model");
        addOptArg(cliArgs, "--fast-model", args, "fastModel");
        if (!focus.isBlank()) {
            cliArgs.add("--focus");
            cliArgs.add(focus);
        }
        addOptArg(cliArgs, "--lens-name", args, "lensName");
        addOptArg(cliArgs, "--from-lens", args, "fromLens");

        if (args.hasNonNull("maxUsd")) {
            if (!args.get("maxUsd").isNumber()) throw new ToolInputError("maxUsd must be a positive number");
            double v = args.get("maxUsd").asDouble();
            if (!Double.isFinite(v) || v <= 0.0) throw new ToolInputError("maxUsd must be a positive number");
            cliArgs.add("--max-usd");
            cliArgs.add(String.valueOf(v));
        }

        JsonNode excludes = args.get("excludes");
        if (excludes != null && !excludes.isNull()) {
            if (!excludes.isArray()) throw new ToolInputError("excludes must be an array of strings");
            for (JsonNode ex : excludes) {
                String pat = ex.asText("").strip();
                if (!pat.isBlank()) {
                    cliArgs.add("--exclude");
                    cliArgs.add(pat);
                }
            }
        }

        addOptArg(cliArgs, "--out", args, "out");
        if (args.hasNonNull("format") && !args.get("format").asText("").isBlank()) {
            String fmt = args.get("format").asText().strip().toLowerCase(Locale.ROOT);
            if (!Set.of("html", "md", "markdown", "json", "architecture", "agents", "spec", "spec-json").contains(fmt)) {
                throw new ToolInputError("unknown format '" + fmt + "'; use html, md, json, architecture, agents, spec, or spec-json");
            }
            cliArgs.add("--format");
            cliArgs.add(fmt);
        }
        if (args.path("exportContext").asBoolean(false)) cliArgs.add("--export-context");
        if (args.path("catchUp").asBoolean(false)) cliArgs.add("--catch-up");
        if (args.path("fresh").asBoolean(false)) cliArgs.add("--fresh");
        if (args.path("resume").asBoolean(false)) cliArgs.add("--resume");
        if (args.path("json").asBoolean(false)) cliArgs.add("--json");

        if (preflightOnly || approvalRequired) {
            cliArgs.add("--dry-run");
        } else if (needsLlm) {
            cliArgs.add("--yes");
        }

        CliCapture cap = invokeAnalyzeCli(cliArgs);
        if (approvalRequired) {
            String body = cap.combined();
            String msg = body + (body.endsWith("\n") ? "" : "\n")
                    + "\nApproval required before calling a model ($0 spent). Review the preflight estimate above "
                    + "and re-call analyze with approveSpend: true (and optional maxUsd), or use depth: \"static\" "
                    + "for a $0 deterministic architectural map.";
            return new JobRegistry.ToolResult(msg, true);
        }
        return new JobRegistry.ToolResult(cap.combined(), cap.exitCode() != 0);
    }

    private static JobRegistry.ToolResult runAnalyzeSpecTool(JsonNode args) {
        String primary = normalizeAnalyzeTarget(reqStr(args, "project"), "project");
        List<String> cliArgs = new ArrayList<>();
        cliArgs.add("spec");
        cliArgs.add(primary);
        for (String extra : readStringArray(args, "extraProjects")) {
            cliArgs.add(normalizeAnalyzeTarget(extra, "extraProjects"));
        }

        String depth = args.hasNonNull("depth") && !args.get("depth").asText("").isBlank()
                ? args.get("depth").asText().strip().toLowerCase(Locale.ROOT)
                : "static";
        if (!Set.of("static", "standard").contains(depth)) {
            throw new ToolInputError("unknown depth '" + depth + "'; use static or standard");
        }
        boolean preflightOnly = args.path("preflightOnly").asBoolean(false);
        boolean approveSpend = args.path("approveSpend").asBoolean(false);
        boolean needsLlm = !"static".equals(depth);
        boolean approvalRequired = !preflightOnly && needsLlm && !approveSpend;

        cliArgs.add("--depth");
        cliArgs.add(depth);
        addOptArg(cliArgs, "--target-stack", args, "targetStack");
        addOptArg(cliArgs, "--scope", args, "scope");
        if (args.has("fixFindings") && !args.get("fixFindings").asBoolean(true)) {
            cliArgs.add("--no-fix-findings");
        }
        if (args.hasNonNull("optimize") && !args.get("optimize").asText("").isBlank()) {
            String opt = args.get("optimize").asText().strip().toLowerCase(Locale.ROOT);
            if (!Set.of("local-only", "hybrid", "cost", "balanced", "speed", "quality").contains(opt)) {
                throw new ToolInputError("unknown optimize profile '" + opt + "'");
            }
            cliArgs.add("--optimize");
            cliArgs.add(opt);
        }
        addOptArg(cliArgs, "--model", args, "model");
        if (args.hasNonNull("maxUsd")) {
            if (!args.get("maxUsd").isNumber()) throw new ToolInputError("maxUsd must be a positive number");
            double v = args.get("maxUsd").asDouble();
            if (!Double.isFinite(v) || v <= 0.0) throw new ToolInputError("maxUsd must be a positive number");
            cliArgs.add("--max-usd");
            cliArgs.add(String.valueOf(v));
        }
        addOptArg(cliArgs, "--out", args, "out");
        if (args.hasNonNull("format") && !args.get("format").asText("").isBlank()) {
            String fmt = args.get("format").asText().strip().toLowerCase(Locale.ROOT);
            if (!Set.of("md", "markdown", "json").contains(fmt)) {
                throw new ToolInputError("unknown format '" + fmt + "'; use md or json");
            }
            cliArgs.add("--format");
            cliArgs.add(fmt);
        }
        if (args.path("json").asBoolean(false)) cliArgs.add("--json");

        if (preflightOnly || approvalRequired) {
            cliArgs.add("--dry-run");
        } else if (needsLlm) {
            cliArgs.add("--yes");
        }

        CliCapture cap = invokeAnalyzeCli(cliArgs);
        if (approvalRequired) {
            String body = cap.combined();
            String msg = body + (body.endsWith("\n") ? "" : "\n")
                    + "\nApproval required before calling a model ($0 spent). Review the preflight estimate above "
                    + "and re-call analyze_spec with approveSpend: true (and optional maxUsd), or use depth: \"static\" "
                    + "for a $0 deterministic rebuild specification.";
            return new JobRegistry.ToolResult(msg, true);
        }
        return new JobRegistry.ToolResult(cap.combined(), cap.exitCode() != 0);
    }

    private static JobRegistry.ToolResult runAnalyzeProductsTool(JsonNode args) {
        String action = args.hasNonNull("action") && !args.get("action").asText("").isBlank()
                ? args.get("action").asText().strip().toLowerCase(Locale.ROOT) : "list";
        List<String> cliArgs = new ArrayList<>();
        switch (action) {
            case "list" -> {
                cliArgs.add("products");
                if (args.path("json").asBoolean(false)) cliArgs.add("--json");
            }
            case "stitch" -> {
                cliArgs.add("stitch");
                List<String> repos = readStringArray(args, "repos");
                if (repos.isEmpty() && args.hasNonNull("target") && !args.get("target").asText("").isBlank()) {
                    repos.add(args.get("target").asText().strip());
                }
                if (repos.isEmpty()) {
                    throw new ToolInputError("action 'stitch' requires 'repos' (2+ repo names/paths) or 'target' (a multi-repo productId)");
                }
                for (String r : repos) {
                    if (r.startsWith("-")) throw new ToolInputError("repo token cannot start with '-': " + r);
                    cliArgs.add(r);
                }
                addOptArg(cliArgs, "--name", args, "productName");
                addOptArg(cliArgs, "--out", args, "out");
                if (args.hasNonNull("format") && !args.get("format").asText("").isBlank()) {
                    String fmt = args.get("format").asText().strip().toLowerCase(Locale.ROOT);
                    if (!Set.of("html", "md", "markdown", "json", "architecture", "agents").contains(fmt)) {
                        throw new ToolInputError("unknown format '" + fmt + "'; use html, md, json, architecture, or agents");
                    }
                    cliArgs.add("--format");
                    cliArgs.add(fmt);
                }
                if (args.path("json").asBoolean(false)) cliArgs.add("--json");
            }
            case "link", "unlink" -> {
                List<String> repos = readStringArray(args, "repos");
                if (repos.size() != 2) {
                    throw new ToolInputError("action '" + action + "' requires 'repos' with exactly 2 repo names/paths");
                }
                for (String r : repos) {
                    if (r.startsWith("-")) throw new ToolInputError("repo token cannot start with '-': " + r);
                }
                cliArgs.add("products");
                cliArgs.add(action);
                cliArgs.add(repos.get(0));
                cliArgs.add(repos.get(1));
                if ("link".equals(action)) addOptArg(cliArgs, "--name", args, "productName");
            }
            case "ignore-missing", "ignore" -> {
                String target = reqStr(args, "target").strip();
                if (target.startsWith("-")) throw new ToolInputError("target cannot start with '-': " + target);
                cliArgs.add("products");
                cliArgs.add("ignore-missing");
                cliArgs.add(target);
            }
            default -> throw new ToolInputError(
                    "unknown action '" + action + "'; use list, stitch, link, unlink, or ignore-missing");
        }
        CliCapture cap = invokeAnalyzeCli(cliArgs);
        return new JobRegistry.ToolResult(cap.combined(), cap.exitCode() != 0);
    }

    private record CliCapture(int exitCode, String stdout, String stderr) {
        String combined() {
            String o = stdout == null ? "" : stdout.strip();
            String e = stderr == null ? "" : stderr.strip();
            if (!o.isEmpty() && !e.isEmpty()) return o + "\n\n" + e;
            return !o.isEmpty() ? o : e;
        }
    }

    private static CliCapture invokeAnalyzeCli(List<String> cliArgs) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int rc;
        try (PrintStream outPs = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
             PrintStream errPs = new PrintStream(errBuf, true, StandardCharsets.UTF_8)) {
            rc = AnalyzeCli.run(cliArgs.toArray(new String[0]), new BufferedReader(new StringReader("")),
                    outPs, errPs, false, null);
        }
        return new CliCapture(rc, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private static String normalizeAnalyzeTarget(String raw, String field) {
        if (raw == null || raw.isBlank()) throw new ToolInputError("missing required argument: " + field);
        if (raw.startsWith("-")) throw new ToolInputError(field + " cannot start with '-': " + raw);
        if (AnalyzeGit.isGitUrl(raw)) return raw;
        return cwd().resolve(raw).toAbsolutePath().normalize().toString();
    }

    private static void addOptArg(List<String> cliArgs, String flag, JsonNode args, String key) {
        if (args.hasNonNull(key)) {
            String val = args.get(key).asText("").strip();
            if (!val.isBlank()) {
                cliArgs.add(flag);
                cliArgs.add(val);
            }
        }
    }

    private static List<String> readStringArray(JsonNode args, String key) {
        JsonNode arr = args.get(key);
        if (arr == null || arr.isNull()) return new ArrayList<>();
        if (!arr.isArray()) throw new ToolInputError(key + " must be an array of strings");
        List<String> out = new ArrayList<>();
        for (JsonNode item : arr) {
            String s = item.asText("").strip();
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }

    private static JsonNode jobStatus(JsonNode args) {
        if (args.path("jobId").asText("").isBlank()) return toolContent("missing required argument: jobId. Call job_status again with the id a job submission returned.", true);
        String jobId = reqStr(args, "jobId");
        McpJobs.Job file = McpJobs.open(jobId);   // a job of code, review or ask: read from its folder, by any server process
        if (file != null) return TaskAnswers.status(file);
        JobRegistry.Job j = JobRegistry.get().job(jobId);
        if (j == null) return toolContent("no such job: " + jobId, true);
        long secs = j.elapsedMs() / 1000;
        return switch (j.state()) {
            case RUNNING -> toolContent("status: running (" + secs + "s elapsed)", false);
            case DONE -> toolContent("status: done (" + secs + "s)\n\n" + j.result(), j.isError());
            case FAILED -> toolContent("status: failed (" + secs + "s)\n\n" + j.result(), true);
        };
    }


    private static ObjectNode stringArrayProp(String name, String description) {
        ObjectNode spec = M.createObjectNode();
        spec.put("type", "array");
        spec.putObject("items").put("type", "string");
        spec.put("description", description);
        ObjectNode wrap = M.createObjectNode();
        wrap.set(name, spec);
        return wrap;
    }

    private static ObjectNode arrayProp(String name, String description) {
        ObjectNode spec = M.createObjectNode();
        spec.put("type", "array");
        spec.put("description", description);
        ObjectNode wrap = M.createObjectNode();
        wrap.set(name, spec);
        return wrap;
    }

    private static JsonNode toolContent(String text, boolean isError) {
        ObjectNode content = M.createObjectNode();
        content.put("type", "text");
        content.put("text", text);
        ObjectNode r = M.createObjectNode();
        r.set("content", M.createArrayNode().add(content));
        r.put("isError", isError);
        return r;
    }

    // ---- schema/helper builders ----
    private static ObjectNode tool(String name, String desc, ObjectNode inputSchema) {
        ObjectNode t = M.createObjectNode();
        t.put("name", name);
        Kind k = KINDS.get(name);
        if (k != null) t.put("title", k.title());
        t.put("description", desc);
        t.set("inputSchema", inputSchema);
        if (k != null) {
            ObjectNode a = t.putObject("annotations");
            a.put("title", k.title());
            a.put("readOnlyHint", k.readOnly());
            a.put("destructiveHint", k.destructive());
            a.put("idempotentHint", k.idempotent());
            a.put("openWorldHint", k.openWorld());
        }
        return t;
    }

    /** What a tool is, as its title and annotations say it: whether it only reads, may destroy, may be called again to the same end, reaches past this machine's files. */
    record Kind(String title, boolean readOnly, boolean destructive, boolean idempotent, boolean openWorld) { }

    /** Each tool's kind, true of what it does: review and ask read; code writes in the project; fix acts on a machine. */
    static final Map<String, Kind> KINDS = Map.ofEntries(
            Map.entry("code", new Kind("Code a task in a project", false, true, false, true)),
            Map.entry("fix", new Kind("Fix a stack or a host", false, true, false, true)),
            Map.entry("explore_and_fix", new Kind("Find and fix what is broken on a machine", false, true, false, true)),
            Map.entry("review", new Kind("Review changes or code", true, false, true, true)),
            Map.entry("ask", new Kind("Ask a question about the code", true, false, true, true)),   // no web, but the code goes to the model server
            Map.entry("research", new Kind("Research a question on the web", true, false, false, true)),
            Map.entry("research_memory", new Kind("Recall earlier research", true, false, true, false)),
            Map.entry("investigate", new Kind("Find what is wrong on a stack or host", true, false, true, true)),
            Map.entry("secure", new Kind("Review a machine's security", true, false, true, true)),
            Map.entry("record_convention", new Kind("Record a project's convention", false, false, false, false)),
            Map.entry("show_conventions", new Kind("Show a project's conventions", true, false, true, false)),
            Map.entry("analyze", new Kind("Analyze a repository's architecture, risks, and flows", false, false, false, true)),
            Map.entry("analyze_spec", new Kind("Generate a clean-room rebuild specification and build milestones", false, false, false, true)),
            Map.entry("analyze_products", new Kind("Inspect or stitch cross-repo product topology", false, false, false, false)),
            Map.entry("query_repo_map", new Kind("Query a project's saved architectural map", true, false, true, false)),
            Map.entry("impact_of", new Kind("Check blast radius and hidden couplings before editing", true, false, true, false)),
            Map.entry("ui_audit", new Kind("Audit a local UI in headless Chromium and optional vision critique", false, false, false, true)),
            Map.entry("fleet_status", new Kind("Inspect compute fleet hosts and live GPU or disk telemetry", true, false, true, true)),
            Map.entry("ledger", new Kind("Read, rank, or record entries in the project experiment ledger", false, false, false, false)),
            Map.entry("rz_ask", new Kind("Ask ResearchZosho shelves for existing findings and citations", true, false, true, true)),
            Map.entry("rz_research", new Kind("Launch a ResearchZosho research investigation", false, false, false, true)),
            Map.entry("subagent_run", new Kind("Run a focused CodeZaiku specialist subagent on a project", false, false, false, true)),
            Map.entry("job_status", new Kind("Read a job's state or result", true, false, true, false)));

    /** The schema of a tool that takes the option table: its own arguments, then each of the table's it does not have yet. */
    private static ObjectNode withTable(String tool, ObjectNode schema) {
        ObjectNode props = (ObjectNode) schema.get("properties");
        for (var e : JobArgs.properties(tool).entrySet()) if (!props.has(e.getKey())) props.set(e.getKey(), e.getValue());
        return schema;
    }

    /** Build a JSON-Schema object node from a required-list and (name -> {type,description}) property nodes. */
    private static ObjectNode schema(String[] required, ObjectNode... properties) {
        ObjectNode s = M.createObjectNode();
        s.put("type", "object");
        ObjectNode props = M.createObjectNode();
        for (ObjectNode p : properties) props.setAll(p);
        s.set("properties", props);
        ArrayNode req = M.createArrayNode();
        for (String r : required) req.add(r);
        s.set("required", req);
        return s;
    }

    private static ObjectNode prop(String name, String type, String description) {
        ObjectNode spec = M.createObjectNode();
        spec.put("type", type);
        spec.put("description", description);
        ObjectNode wrap = M.createObjectNode();
        wrap.set(name, spec);
        return wrap;
    }

    /**
     * A tool call whose arguments are wrong. It is answered as a tool RESULT marked isError, not as a JSON-RPC error:
     * the host shows a tool result to the model that made the call, so the model reads "missing required argument:
     * project" and calls again with it. A JSON-RPC error goes to the host's error path, where most hosts stop. The MCP
     * specification asks for this split: a protocol error for an unknown tool or a malformed request, a tool result
     * for input the tool did not accept.
     */
    static final class ToolInputError extends RuntimeException {
        ToolInputError(String message) { super(message); }
    }

    private static String reqStr(JsonNode args, String key) {
        JsonNode v = args.get(key);
        if (v == null || v.isNull() || v.asText().isBlank())
            throw new ToolInputError("missing required argument: " + key);
        return v.asText();
    }

    private static ObjectNode rpcError(int code, String message) { return rpcError(code, message, (String) null); }

    private static ObjectNode rpcError(int code, String message, ObjectNode data) {
        ObjectNode e = M.createObjectNode();
        e.put("code", code);
        e.put("message", message);
        if (data != null) e.set("data", data);
        return e;
    }

    private static ObjectNode rpcError(int code, String message, String dataCode) {
        ObjectNode e = M.createObjectNode();
        e.put("code", code);
        e.put("message", message);
        if (dataCode != null) e.putObject("data").put("code", dataCode);
        return e;
    }

    private static final class RpcError extends RuntimeException {
        final int code;
        final String data;   // the library protocol's stable string code, or null
        RpcError(int code, String msg) { this(code, msg, null); }
        RpcError(int code, String msg, String data) { super(msg); this.code = code; this.data = data; }
    }
}
