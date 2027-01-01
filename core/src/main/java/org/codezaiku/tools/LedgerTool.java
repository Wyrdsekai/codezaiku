package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.ExperimentLedger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Tool for recording and querying the repo-local experiment &amp; decision ledger
 * ({@code .codezaiku/ledger.jsonl} + {@code .codezaiku/LEDGER.md}).
 */
public final class LedgerTool implements Tool {

    public static final String NAME = "ledger";
    private static final ObjectMapper J = new ObjectMapper();

    private final Path projectRoot;
    private final boolean readOnly;

    public LedgerTool(Path projectRoot, boolean readOnly) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.readOnly = readOnly;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Record or query the persistent repo-local experiment & decision ledger (.codezaiku/ledger.jsonl "
                + "and .codezaiku/LEDGER.md). Use 'record' after ML training runs, ablations, architectural decisions, "
                + "discarded hypotheses, or peer handoffs (with optional parent_id, metric_key, metric_direction, git_head) "
                + "so quantitative findings survive compactions and sessions. Use 'best', 'list', 'search', or 'summary' "
                + "before trying an approach to avoid repeating discarded ideas.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode act = props.putObject("action");
        act.put("type", "string");
        ArrayNode vals = act.putArray("enum");
        vals.add("list").add("search").add("summary").add("best");
        if (!readOnly) vals.add("record");
        props.putObject("query").put("type", "string").put("description", "Search query (for search).");
        props.putObject("metric_key").put("type", "string").put("description", "Primary metric key (for best or record, e.g. 'mae', 'val_f1').");
        ObjectNode dir = props.putObject("metric_direction");
        dir.put("type", "string").put("description", "Metric optimization direction: 'max' or 'min' (auto-inferred if omitted).");
        dir.putArray("enum").add("max").add("min");
        props.putObject("limit").put("type", "integer").put("description", "Max entries to return (default 20).");
        if (!readOnly) {
            ObjectNode kind = props.putObject("kind");
            kind.put("type", "string");
            kind.putArray("enum").add("experiment").add("decision").add("discard").add("handoff").add("metric");
            props.putObject("title").put("type", "string").put("description", "Short title of the experiment, decision, or discarded idea.");
            props.putObject("parent_id").put("type", "string").put("description", "Optional parent entry ID (e.g. 'exp-001') this ablation builds on.");
            props.putObject("git_head").put("type", "string").put("description", "Optional git branch/commit SHA (auto-captured from .git/HEAD when omitted).");
            props.putObject("hypothesis").put("type", "string").put("description", "What was tested or decided and why.");
            props.putObject("metrics").put("type", "object").put("description", "Key-value quantitative metrics (e.g. {\"mae\": \"2.03\", \"acc\": \"87.9%\"}).");
            ObjectNode arts = props.putObject("artifacts");
            arts.put("type", "array").put("description", "Relative paths or URLs of produced models, plots, contact sheets, or reports.");
            arts.putObject("items").put("type", "string");
            ObjectNode verd = props.putObject("verdict");
            verd.put("type", "string");
            verd.putArray("enum").add("keep").add("discard").add("inconclusive").add("open").add("done");
            props.putObject("notes").put("type", "string").put("description", "Key takeaway, failure mode, or next step.");
        }
        p.putArray("required").add("action");
        return p;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String action = args.path("action").asText("").strip().toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(100, args.path("limit").asInt(20)));
        return switch (action) {
            case "list" -> formatEntries(ExperimentLedger.list(projectRoot), limit);
            case "search" -> formatEntries(ExperimentLedger.search(projectRoot, args.path("query").asText("")), limit);
            case "summary" -> {
                String d = ExperimentLedger.promptDigest(projectRoot, limit);
                yield d.isEmpty() ? "Ledger is empty (.codezaiku/ledger.jsonl)." : d.strip();
            }
            case "best" -> {
                String mk = args.path("metric_key").asText("").strip();
                String md = args.path("metric_direction").asText("").strip();
                Optional<ExperimentLedger.BestMatch> hit = ExperimentLedger.best(projectRoot, mk, md);
                if (hit.isEmpty()) {
                    yield "No non-discarded ledger entry with a numeric metric"
                            + (mk.isEmpty() ? "." : " for '" + mk + "'.");
                }
                ExperimentLedger.BestMatch b = hit.get();
                ObjectNode out = J.createObjectNode();
                out.put("metric_key", b.metricKey());
                out.put("direction", b.direction());
                out.put("value", b.numericValue());
                out.set("entry", b.entry().toJson());
                yield J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
            }
            case "record" -> {
                if (readOnly) yield "ERROR: ledger record is disabled in read-only mode.";
                String title = args.path("title").asText("").strip();
                if (title.isEmpty()) yield "ERROR: title is required for ledger record.";
                Map<String, String> metrics = new LinkedHashMap<>();
                JsonNode mn = args.path("metrics");
                if (mn.isObject()) {
                    var it = mn.fields();
                    while (it.hasNext()) {
                        var e = it.next();
                        metrics.put(e.getKey(), e.getValue().asText(""));
                    }
                }
                List<String> arts = new ArrayList<>();
                JsonNode an = args.path("artifacts");
                if (an.isArray()) {
                    for (JsonNode a : an) {
                        String s = a.asText("").strip();
                        if (!s.isEmpty()) arts.add(s);
                    }
                }
                ExperimentLedger.Entry saved = ExperimentLedger.record(
                        projectRoot,
                        args.path("kind").asText("experiment"),
                        title,
                        args.path("hypothesis").asText(""),
                        metrics,
                        arts,
                        args.path("verdict").asText("open"),
                        args.path("notes").asText(""),
                        args.path("parent_id").asText(""),
                        args.path("metric_key").asText(""),
                        args.path("metric_direction").asText(""),
                        args.path("git_head").asText("")
                );
                ObjectNode out = J.createObjectNode();
                out.put("recorded", saved.id());
                out.put("file", ExperimentLedger.JSONL_REL);
                out.put("markdown", ExperimentLedger.MARKDOWN_REL);
                out.set("entry", saved.toJson());
                yield J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
            }
            default -> "ERROR: unknown action '" + action + "'. Use list, search, summary, best, or record.";
        };
    }

    private static String formatEntries(List<ExperimentLedger.Entry> entries, int limit) {
        if (entries.isEmpty()) return "No matching ledger entries.";
        int start = Math.max(0, entries.size() - limit);
        StringBuilder sb = new StringBuilder();
        sb.append("Showing ").append(entries.size() - start).append(" of ").append(entries.size()).append(" ledger entries:\n");
        for (int i = entries.size() - 1; i >= start; i--) {
            sb.append("  ").append(ExperimentLedger.formatOneLine(entries.get(i))).append('\n');
        }
        return sb.toString().stripTrailing();
    }
}
