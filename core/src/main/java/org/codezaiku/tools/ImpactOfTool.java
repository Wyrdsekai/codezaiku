package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.analyze.AnalysisAwareness;
import org.codezaiku.analyze.AnalysisSearch;

import java.nio.file.Path;

/**
 * Read-only pre-edit impact analysis tool ({@code impact_of}) powered by a saved {@code codezaiku analyze}
 * snapshot: reports transitive upstream blast radius, hidden change-coupling paired-edit alerts,
 * hotspot/cycle/truck-factor flags, related test files, and load-bearing A8 invariants.
 */
public final class ImpactOfTool implements Tool {

    private final Path projectRoot;

    public ImpactOfTool(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
    }

    @Override
    public String name() { return "impact_of"; }

    @Override
    public String description() {
        return "Check the architectural blast radius, hidden co-change couplings (paired edits you might miss), "
                + "hotspot/cycle warnings, related tests, and load-bearing invariants (A8) for a file path or "
                + "module name before editing it ($0, read-only, instant).";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        props.putObject("target").put("type", "string")
                .put("description", "Relative file path (e.g. src/store/Ledger.java) or module/component name.");
        p.putArray("required").add("target");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        String target = args.path("target").asText("").strip();
        if (target.isEmpty()) return "ERROR: target file path or component name is required.";
        AnalysisAwareness.Context ctx = AnalysisAwareness.detect(projectRoot);
        if (ctx == null) {
            return "No saved analysis found for " + projectRoot
                    + ". Run `codezaiku analyze` (or `/analyze static`) first to enable impact_of.";
        }
        return AnalysisSearch.impactOf(ctx.snapshot(), target, ctx.staleFiles());
    }
}
