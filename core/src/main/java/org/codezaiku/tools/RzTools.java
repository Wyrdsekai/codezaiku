package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ChatTasks;
import org.codezaiku.research.LibraryBridge;
import org.codezaiku.research.LibraryRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * First-class model-callable ResearchZosho tool suite backed by {@link LibraryRegistry}.
 *
 * <p>Provides zero-cost shelf tools ({@code rz_status}, {@code rz_ask}, {@code rz_search},
 * {@code rz_get}, {@code rz_read}, {@code rz_established}), reactive async research execution
 * ({@code rz_research}, {@code rz_job}) wired directly into {@link ChatTasks} so long-running
 * investigations emit a wakeup event when done, and patent prior-art tools ({@code rz_patents})
 * routed over any attached ResearchZosho MCP server.
 */
public final class RzTools {

    private static final ObjectMapper J = new ObjectMapper();
    private static final int MAX_OUTPUT_CHARS = 24_000;

    /** Poll interval for async RZ job watchers (shortened in unit tests; zero Thread.sleep). */
    static volatile long pollIntervalMillis = 10_000L;
    static volatile int maxPolls = 360; // ~1 hour at 10s intervals

    /** Test seam for deterministic Tier-1 polling without real waits. */
    public static void pollIntervalForTests(long millis) {
        pollIntervalMillis = millis <= 0 ? 10_000L : millis;
    }

    private static final ScheduledExecutorService POLLER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cz-rz-poller");
        t.setDaemon(true);
        return t;
    });

    private RzTools() { }

    /** Returns the complete 9-tool ResearchZosho toolset bound to {@code registry} and optional {@code tasks}. */
    public static List<Tool> all(LibraryRegistry registry, ChatTasks tasks) {
        LibraryRegistry reg = registry != null ? registry : new LibraryRegistry();
        return List.of(
                new StatusTool(reg),
                new AskTool(reg),
                new SearchTool(reg),
                new GetTool(reg),
                new ReadTool(reg),
                new EstablishedTool(reg),
                new ResearchTool(reg, tasks),
                new JobTool(reg),
                new PatentsTool(reg)
        );
    }

    /** Returns the read-only $0 shelf + job-inspection subset (without launching new research runs). */
    public static List<Tool> shelfOnly(LibraryRegistry registry) {
        LibraryRegistry reg = registry != null ? registry : new LibraryRegistry();
        return List.of(
                new StatusTool(reg),
                new AskTool(reg),
                new SearchTool(reg),
                new GetTool(reg),
                new ReadTool(reg),
                new EstablishedTool(reg),
                new JobTool(reg),
                new PatentsTool(reg)
        );
    }

    static String renderJson(JsonNode node) {
        if (node == null || node.isNull()) return "(empty response)";
        if (node.isObject() && node.has("rendered") && node.size() == 1) {
            return clamp(node.path("rendered").asText(""));
        }
        try {
            return clamp(J.writerWithDefaultPrettyPrinter().writeValueAsString(node));
        } catch (Exception e) {
            return clamp(node.toString());
        }
    }

    static String clamp(String s) {
        if (s == null) return "";
        if (s.length() <= MAX_OUTPUT_CHARS) return s;
        return s.substring(0, MAX_OUTPUT_CHARS) + "\n...[truncated " + (s.length() - MAX_OUTPUT_CHARS) + " chars]...";
    }

    private static String unavailableMessage(LibraryRegistry reg, String requested) {
        if (requested != null && !requested.isBlank()) {
            List<String> avail = reg.backends().stream().map(LibraryRegistry.Backend::name).toList();
            return "ERROR: ResearchZosho instance '" + requested + "' not found. Available: "
                    + (avail.isEmpty() ? "(none)" : String.join(", ", avail));
        }
        return "ResearchZosho is currently unavailable (" + LibraryBridge.noneLine()
                + "). Fall back to web_search/web_fetch or configure CODEZAIKU_LIBRARIAN_URL / ~/.codezaiku/libraries.json.";
    }

    // ---------- 1. rz_status ----------

    static final class StatusTool implements Tool {
        private final LibraryRegistry reg;
        StatusTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_status"; }
        @Override public String description() {
            return "Check health, transport (HTTP or MCP), patent capability, and status of all configured ResearchZosho library instances.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            root.putObject("properties").putObject("instance").put("type", "string")
                    .put("description", "Optional named instance to check (omit to check all).");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String want = args.path("instance").asText("").strip();
            List<LibraryRegistry.Backend> targets = want.isEmpty()
                    ? reg.backends()
                    : reg.resolve(want).map(List::of).orElse(List.of());
            if (targets.isEmpty()) return unavailableMessage(reg, want);
            ObjectNode out = J.createObjectNode();
            ArrayNode arr = out.putArray("instances");
            for (LibraryRegistry.Backend b : targets) {
                ObjectNode item = arr.addObject()
                        .put("name", b.name())
                        .put("transport", b.transport())
                        .put("role", b.role())
                        .put("endpoint", b.endpoint())
                        .put("patents", b.supportsPatents());
                try {
                    JsonNode st = b.status();
                    item.put("reachable", true);
                    item.set("status", st);
                } catch (Exception e) {
                    item.put("reachable", false);
                    item.put("error", String.valueOf(e.getMessage()));
                }
            }
            return renderJson(out);
        }
    }

    // ---------- 2. rz_ask ----------

    static final class AskTool implements Tool {
        private final LibraryRegistry reg;
        AskTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_ask"; }
        @Override public String description() {
            return "Ask ResearchZosho's existing shelves ($0, fast, no web search) for synthesized findings, citations, and open threads on a question. Always check shelves before starting a deep research run.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("question").put("type", "string").put("description", "Question to ask the library shelves.");
            props.putObject("k").put("type", "integer").put("description", "Number of findings to retrieve (default 6, max 20).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("question");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String q = args.path("question").asText("").strip();
            if (q.isEmpty()) return "ERROR: question is required.";
            int k = Math.max(1, Math.min(20, args.path("k").asInt(6)));
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> b = reg.resolve(inst);
            if (b.isEmpty()) return unavailableMessage(reg, inst);
            try {
                JsonNode r = b.get().ask(q, k);
                if (r.path("holds_nothing").asBoolean(false)) {
                    return "[rz:" + b.get().name() + "] Shelf holds nothing on: " + q;
                }
                String rendered = r.path("rendered").asText("");
                if (!rendered.isBlank()) return clamp("[rz:" + b.get().name() + "]\n" + rendered);
                return renderJson(r);
            } catch (Exception e) {
                return "ERROR [rz:" + b.get().name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 3. rz_search ----------

    static final class SearchTool implements Tool {
        private final LibraryRegistry reg;
        SearchTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_search"; }
        @Override public String description() {
            return "Full-text and faceted search across ResearchZosho shelves ($0, fast). Filter optionally by subject or kind (finding, investigation, source).";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("query").put("type", "string").put("description", "Search query.");
            props.putObject("limit").put("type", "integer").put("description", "Max results (default 10, max 50).");
            props.putObject("subject").put("type", "string").put("description", "Optional subject filter.");
            props.putObject("kind").put("type", "string").put("description", "Optional kind filter (e.g. finding, investigation, source).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("query");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String q = args.path("query").asText("").strip();
            if (q.isEmpty()) return "ERROR: query is required.";
            int limit = Math.max(1, Math.min(50, args.path("limit").asInt(10)));
            String subject = args.path("subject").asText("").strip();
            String kind = args.path("kind").asText("").strip();
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> b = reg.resolve(inst);
            if (b.isEmpty()) return unavailableMessage(reg, inst);
            try {
                return renderJson(b.get().search(q, limit, subject, kind));
            } catch (Exception e) {
                return "ERROR [rz:" + b.get().name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 4. rz_get ----------

    static final class GetTool implements Tool {
        private final LibraryRegistry reg;
        GetTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_get"; }
        @Override public String description() {
            return "Fetch a specific ResearchZosho item by ID (finding F-..., investigation I-..., source S-...).";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("id").put("type", "string").put("description", "Item ID (e.g. I-2026-001, F-123, S-45).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("id");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String id = args.path("id").asText("").strip();
            if (id.isEmpty()) return "ERROR: id is required.";
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> b = reg.resolve(inst);
            if (b.isEmpty()) return unavailableMessage(reg, inst);
            try {
                return renderJson(b.get().get(id));
            } catch (Exception e) {
                return "ERROR [rz:" + b.get().name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 5. rz_read ----------

    static final class ReadTool implements Tool {
        private final LibraryRegistry reg;
        ReadTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_read"; }
        @Override public String description() {
            return "Read the full extracted text of a ResearchZosho source or item (bounded by max_chars).";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("id").put("type", "string").put("description", "Source or item ID to read.");
            props.putObject("max_chars").put("type", "integer").put("description", "Maximum characters to return (default 12000).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("id");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String id = args.path("id").asText("").strip();
            if (id.isEmpty()) return "ERROR: id is required.";
            int maxChars = Math.max(500, Math.min(MAX_OUTPUT_CHARS, args.path("max_chars").asInt(12_000)));
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> b = reg.resolve(inst);
            if (b.isEmpty()) return unavailableMessage(reg, inst);
            try {
                return renderJson(b.get().read(id, maxChars));
            } catch (Exception e) {
                return "ERROR [rz:" + b.get().name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 6. rz_established ----------

    static final class EstablishedTool implements Tool {
        private final LibraryRegistry reg;
        EstablishedTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_established"; }
        @Override public String description() {
            return "Retrieve settled, established knowledge from ResearchZosho on a topic ($0 shelf lookup).";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("topic").put("type", "string").put("description", "Topic or domain name.");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("topic");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String topic = args.path("topic").asText("").strip();
            if (topic.isEmpty()) return "ERROR: topic is required.";
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> b = reg.resolve(inst);
            if (b.isEmpty()) return unavailableMessage(reg, inst);
            try {
                return renderJson(b.get().established(topic));
            } catch (Exception e) {
                return "ERROR [rz:" + b.get().name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 7. rz_research ----------

    static final class ResearchTool implements Tool {
        private final LibraryRegistry reg;
        private final ChatTasks tasks;

        ResearchTool(LibraryRegistry reg, ChatTasks tasks) {
            this.reg = reg;
            this.tasks = tasks;
        }

        @Override public String name() { return "rz_research"; }

        @Override public String description() {
            return "Launch a ResearchZosho research investigation ('quick', 'broad', or 'depth') to search literature, code, and the web when shelves do not hold the answer. Runs asynchronously as a managed background task and wakes you automatically when finished.";
        }

        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("question").put("type", "string").put("description", "Clear, problem-framed research question.");
            ObjectNode mode = props.putObject("mode").put("type", "string")
                    .put("description", "Investigation mode: quick (fast lookup), broad (wide survey), or depth (multi-turn deep dive). Default: quick.");
            ArrayNode e = mode.putArray("enum");
            e.add("quick").add("broad").add("depth");
            ObjectNode sq = props.putObject("sub_questions").put("type", "array")
                    .put("description", "Optional focused sub-questions guiding the investigation.");
            sq.putObject("items").put("type", "string");
            props.putObject("turns").put("type", "integer").put("description", "Optional turn limit (0 = daemon default).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            root.putArray("required").add("question");
            return root;
        }

        @Override public String execute(JsonNode args) {
            String question = args.path("question").asText("").strip();
            if (question.isEmpty()) return "ERROR: question is required.";
            String mode = args.path("mode").asText("quick").strip().toLowerCase(Locale.ROOT);
            if (!mode.equals("quick") && !mode.equals("broad") && !mode.equals("depth")) mode = "quick";
            int turns = Math.max(0, Math.min(50, args.path("turns").asInt(0)));
            List<String> subQuestions = new ArrayList<>();
            if (args.path("sub_questions").isArray()) {
                for (JsonNode n : args.path("sub_questions")) {
                    String s = n.asText("").strip();
                    if (!s.isEmpty()) subQuestions.add(s);
                }
            }
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> opt = reg.resolve(inst);
            if (opt.isEmpty()) return unavailableMessage(reg, inst);
            LibraryRegistry.Backend backend = opt.get();

            try {
                JsonNode res = backend.research(question, mode, turns, subQuestions);
                String jobId = res.path("job_id").asText(res.path("id").asText("")).strip();
                ObjectNode out = J.createObjectNode()
                        .put("instance", backend.name())
                        .put("mode", mode)
                        .put("question", LibraryBridge.compress(question, 160));
                if (jobId.isEmpty()) {
                    // Immediate synchronous result (e.g. quick MCP tool returned inline)
                    out.put("status", "done");
                    out.set("result", res);
                    return renderJson(out);
                }
                out.put("job_id", jobId);
                out.put("status", "running");

                if (tasks != null) {
                    String label = "rz:" + backend.name() + " " + jobId + " (" + mode + ") " + LibraryBridge.compress(question, 60);
                    ScheduledFuture<?>[] futureRef = new ScheduledFuture<?>[1];
                    ChatTasks.Job[] jobRef = new ChatTasks.Job[1];
                    AtomicInteger polls = new AtomicInteger(0);

                    ChatTasks.Job managed = tasks.startManaged(
                            ChatTasks.Kind.RZ_JOB,
                            label,
                            null,
                            null,
                            () -> { if (futureRef[0] != null) futureRef[0].cancel(false); },
                            () -> fetchLiveStatus(backend, jobId)
                    );
                    jobRef[0] = managed;
                    long intervalMs = Math.max(10L, pollIntervalMillis);
                    futureRef[0] = POLLER.scheduleWithFixedDelay(() -> {
                        if (managed.state() != ChatTasks.State.RUNNING) {
                            if (futureRef[0] != null) futureRef[0].cancel(false);
                            return;
                        }
                        if (polls.incrementAndGet() > maxPolls) {
                            if (futureRef[0] != null) futureRef[0].cancel(false);
                            tasks.complete(managed, false, "RZ job " + jobId + " still running after watch window; inspect with rz_job.");
                            return;
                        }
                        try {
                            JsonNode j = backend.job(jobId);
                            String st = j.path("state").asText("").strip().toLowerCase(Locale.ROOT);
                            if (st.equals("done") || st.equals("completed")) {
                                if (futureRef[0] != null) futureRef[0].cancel(false);
                                String invId = j.path("investigation").asText("").strip();
                                String summary = "RZ job " + jobId + " completed"
                                        + (invId.isEmpty() ? "" : " -> " + invId)
                                        + ". Call rz_job(job_id=\"" + jobId + "\") to read the full report.";
                                tasks.complete(managed, true, summary);
                            } else if (st.equals("failed") || st.equals("error") || st.equals("cancelled")) {
                                if (futureRef[0] != null) futureRef[0].cancel(false);
                                String err = j.path("result").asText(j.path("error").asText(st));
                                tasks.complete(managed, false, "RZ job " + jobId + " " + st + ": " + LibraryBridge.compress(err, 240));
                            }
                        } catch (Exception ignored) {
                            // Transient network error while daemon is busy; retry on next poll tick.
                        }
                    }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
                    out.put("task_id", "task-" + managed.id);
                    out.put("note", "Tracked as background task-" + managed.id + "; you will receive a reactive wakeup when it finishes. Do not poll in a loop.");
                } else {
                    out.put("note", "Filed on ResearchZosho. Inspect progress with rz_job(job_id=\"" + jobId + "\").");
                }
                return renderJson(out);
            } catch (Exception e) {
                return "ERROR [rz:" + backend.name() + "]: " + e.getMessage();
            }
        }

        private static String fetchLiveStatus(LibraryRegistry.Backend backend, String jobId) {
            try {
                JsonNode j = backend.job(jobId);
                return "job=" + jobId + " state=" + j.path("state").asText("unknown")
                        + " elapsed=" + j.path("elapsed_s").asLong(0) + "s";
            } catch (Exception e) {
                return "job=" + jobId + " status_error=" + e.getMessage();
            }
        }
    }

    // ---------- 8. rz_job ----------

    static final class JobTool implements Tool {
        private final LibraryRegistry reg;
        JobTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_job"; }
        @Override public String description() {
            return "Inspect a ResearchZosho job by job_id (and automatically include the finished investigation report when done), or list recent jobs if job_id is omitted.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            props.putObject("job_id").put("type", "string").put("description", "Optional job ID (e.g. J-2026-001). Omit to list recent jobs.");
            props.putObject("read_report").put("type", "boolean").put("description", "When true (default) and the job is done, also fetch and include the investigation body.");
            props.putObject("limit").put("type", "integer").put("description", "When listing jobs, max rows (default 10).");
            props.putObject("instance").put("type", "string").put("description", "Optional named RZ instance or role.");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String jobId = args.path("job_id").asText("").strip();
            boolean readReport = args.path("read_report").asBoolean(true);
            int limit = Math.max(1, Math.min(50, args.path("limit").asInt(10)));
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> opt = reg.resolve(inst);
            if (opt.isEmpty()) return unavailableMessage(reg, inst);
            LibraryRegistry.Backend b = opt.get();
            try {
                if (jobId.isEmpty()) {
                    return renderJson(b.jobs(limit, null));
                }
                JsonNode job = b.job(jobId);
                ObjectNode out = J.createObjectNode();
                out.put("instance", b.name());
                out.set("job", job);
                String st = job.path("state").asText("").strip().toLowerCase(Locale.ROOT);
                String invId = job.path("investigation").asText("").strip();
                if (readReport && (st.equals("done") || st.equals("completed")) && !invId.isEmpty()) {
                    try {
                        out.set("investigation", b.get(invId));
                    } catch (Exception e) {
                        out.put("investigation_error", String.valueOf(e.getMessage()));
                    }
                }
                return renderJson(out);
            } catch (Exception e) {
                return "ERROR [rz:" + b.name() + "]: " + e.getMessage();
            }
        }
    }

    // ---------- 9. rz_patents ----------

    static final class PatentsTool implements Tool {
        private final LibraryRegistry reg;
        PatentsTool(LibraryRegistry reg) { this.reg = reg; }
        @Override public String name() { return "rz_patents"; }
        @Override public String description() {
            return "Search patents, inspect patent abstracts, or read full patent claims through an attached ResearchZosho MCP server (for prior-art and freedom-to-operate analysis).";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode root = j.createObjectNode().put("type", "object");
            ObjectNode props = root.putObject("properties");
            ObjectNode action = props.putObject("action").put("type", "string")
                    .put("description", "Operation: 'search' (find publications), 'abstracts' (fetch abstracts for ids), or 'claims' (read claims for first id). Default: search.");
            ArrayNode e = action.putArray("enum");
            e.add("search").add("abstracts").add("claims");
            props.putObject("query").put("type", "string").put("description", "Search query (for action=search).");
            ObjectNode ids = props.putObject("ids").put("type", "array").put("description", "Patent publication IDs (for action=abstracts or action=claims).");
            ids.putObject("items").put("type", "string");
            props.putObject("limit").put("type", "integer").put("description", "Max search hits (default 10).");
            props.putObject("instance").put("type", "string").put("description", "Optional named patent-capable RZ MCP instance.");
            return root;
        }
        @Override public String execute(JsonNode args) {
            String action = args.path("action").asText("search").strip().toLowerCase(Locale.ROOT);
            String query = args.path("query").asText("").strip();
            List<String> ids = new ArrayList<>();
            if (args.path("ids").isArray()) {
                for (JsonNode n : args.path("ids")) {
                    String s = n.asText("").strip();
                    if (!s.isEmpty()) ids.add(s);
                }
            } else if (!args.path("id").asText("").isBlank()) {
                ids.add(args.path("id").asText("").strip());
            }
            int limit = Math.max(1, Math.min(50, args.path("limit").asInt(10)));
            String inst = args.path("instance").asText("").strip();
            Optional<LibraryRegistry.Backend> opt = reg.resolvePatentBackend(inst);
            if (opt.isEmpty()) {
                return "Patent tools are unavailable on the active HTTP-only ResearchZosho connection. "
                        + "Attach a ResearchZosho MCP server via CODEZAIKU_MCP_SERVERS (exposing library_patents / library_patent_abstracts / library_patent_claims) "
                        + "or fall back to web_search for public patent records.";
            }
            try {
                return renderJson(opt.get().patents(action, query, ids, limit));
            } catch (Exception e) {
                return "ERROR [rz-patents:" + opt.get().name() + "]: " + e.getMessage();
            }
        }
    }
}
