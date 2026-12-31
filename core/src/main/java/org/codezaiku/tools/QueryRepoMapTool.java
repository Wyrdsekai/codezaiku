package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.analyze.AnalysisAwareness;
import org.codezaiku.analyze.AnalysisSearch;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Read-only progressive-disclosure tool letting agents query a saved {@code codezaiku analyze}
 * Product Map, module architecture, dependency paths, Focus Lenses, and grounded notes on demand
 * without dumping whole analyses into the model context window.
 */
public final class QueryRepoMapTool implements Tool {

    private final Path projectRoot;

    public QueryRepoMapTool(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
    }

    @Override
    public String name() { return "query_repo_map"; }

    @Override
    public String description() {
        return "Query the saved CodeZaiku architectural map for this repository ($0, read-only, instant). "
                + "Use mode='parts' for an overview of all modules, mode='part' with query='<module>' for one module's "
                + "mechanics/findings/invariants, mode='path' with from='<A>' and to='<B>' for dependency paths, "
                + "mode='lens' with optional query='<slug>' for saved Focus Lenses, or mode='search' with query='<terms>' "
                + "for BM25 search across all findings, Q&A, flows, and lenses.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode mode = props.putObject("mode");
        mode.put("type", "string");
        var em = mode.putArray("enum");
        for (String v : List.of("parts", "part", "path", "lens", "search")) em.add(v);
        mode.put("description", "Query mode: parts, part, path, lens, or search.");
        props.putObject("query").put("type", "string")
                .put("description", "Module name (for part), lens slug (for lens), or search query (for search).");
        props.putObject("from").put("type", "string")
                .put("description", "Source component name when mode='path'.");
        props.putObject("to").put("type", "string")
                .put("description", "Target component name when mode='path'.");
        props.putObject("limit").put("type", "integer")
                .put("description", "Max search hits (default 8, max 20).");
        p.putArray("required").add("mode");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        AnalysisAwareness.Context ctx = AnalysisAwareness.detect(projectRoot);
        if (ctx == null) {
            return "No saved analysis found for " + projectRoot
                    + ". Run `codezaiku analyze` (or `/analyze static` in chat) to build the codebase map first.";
        }
        String mode = args.path("mode").asText("parts").strip().toLowerCase(Locale.ROOT);
        String query = args.path("query").asText("").strip();
        int limit = Math.max(1, Math.min(20, args.path("limit").asInt(8)));

        String header = "[Saved map " + ctx.snapshot().manifest().snapshotId() + " · " + ctx.freshnessBadge() + "]\n";
        String body = switch (mode) {
            case "parts" -> AnalysisSearch.partsSummary(ctx.snapshot());
            case "part" -> AnalysisSearch.partDetail(ctx.snapshot(), query, ctx.staleFiles());
            case "path" -> AnalysisSearch.dependencyPath(ctx.snapshot(), args.path("from").asText(""), args.path("to").asText(""));
            case "lens" -> AnalysisSearch.lensDetail(ctx.snapshot(), query);
            case "search" -> AnalysisSearch.formatHits(
                    AnalysisSearch.search(ctx.snapshot(), query, ctx.staleFiles(), limit), query);
            default -> "Unknown mode '" + mode + "'. Use: parts, part, path, lens, or search.";
        };
        return header + body;
    }
}
