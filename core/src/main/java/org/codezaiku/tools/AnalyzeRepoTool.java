package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.analyze.AnalyzeCli;
import org.codezaiku.drive.Ceiling;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Tool allowing an agent in chat to run {@code codezaiku analyze} (preflight estimate, {@code $0} static
 * analysis, incremental catch-up, or a user-consented LLM analysis / Focus Lens).
 *
 * <p>Registered as a consented action in {@code ChatRepl} whenever {@code depth != static} and
 * {@code dry_run != true}, so the user always sees the {@code $0} preflight estimate and explicitly approves
 * before any tokens are spent!
 */
public final class AnalyzeRepoTool implements Tool {

    private final Path projectRoot;
    private final Supplier<Ceiling> ceilingSupplier;

    public AnalyzeRepoTool(Path projectRoot) {
        this(projectRoot, () -> null);
    }

    public AnalyzeRepoTool(Path projectRoot, Supplier<Ceiling> ceilingSupplier) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.ceilingSupplier = ceilingSupplier == null ? () -> null : ceilingSupplier;
    }

    @Override
    public String name() { return "analyze_repo"; }

    @Override
    public String description() {
        return "Run CodeZaiku repository analysis to build or update the persistent codebase map, "
                + "compute $0 static/git hotspots & hidden couplings, preview cost (dry_run=true), "
                + "run incremental catch-up (catch_up=true), or layer a targeted Focus Lens (focus='...'). "
                + "Always pass dry_run=true first before requesting a paid depth (quick/standard/deep) so the user can see the cost estimate.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode depth = props.putObject("depth");
        depth.put("type", "string");
        var dArr = depth.putArray("enum");
        for (String v : List.of("static", "quick", "standard", "deep")) dArr.add(v);
        depth.put("description", "Analysis depth: static ($0, deterministic), quick, standard, or deep (default: static).");

        ObjectNode opt = props.putObject("optimize");
        opt.put("type", "string");
        var oArr = opt.putArray("enum");
        for (String v : List.of("local-only", "hybrid", "cost", "balanced", "speed", "quality")) oArr.add(v);
        opt.put("description", "Model routing profile (default: balanced).");

        props.putObject("focus").put("type", "string")
                .put("description", "Optional Focus Lens prompt or preset (scaling, security, reliability, onboarding, migration, performance, ai-readiness).");
        props.putObject("from_lens").put("type", "string")
                .put("description", "Optional prior lens slug to chain from.");
        props.putObject("catch_up").put("type", "boolean")
                .put("description", "Incrementally update only changed modules since the previous snapshot.");
        props.putObject("dry_run").put("type", "boolean")
                .put("description", "If true, compute and return the $0 preflight cost/time estimate without calling any model.");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        String depth = args.path("depth").asText("static").strip().toLowerCase(Locale.ROOT);
        String optimize = args.path("optimize").asText("balanced").strip().toLowerCase(Locale.ROOT);
        String focus = args.path("focus").asText("").strip();
        String fromLens = args.path("from_lens").asText("").strip();
        boolean catchUp = args.path("catch_up").asBoolean(false);
        boolean dryRun = args.path("dry_run").asBoolean(false);

        List<String> argv = new ArrayList<>();
        argv.add(projectRoot.toString());
        argv.add("--depth");
        argv.add(depth);
        argv.add("--optimize");
        argv.add(optimize);
        if (!focus.isEmpty()) {
            argv.add("--focus");
            argv.add(focus);
        }
        if (!fromLens.isEmpty()) {
            argv.add("--from-lens");
            argv.add(fromLens);
        }
        if (catchUp) argv.add("--catch-up");
        if (dryRun) argv.add("--dry-run");
        else argv.add("--yes"); // consent is enforced by ChatRepl before invoking non-static/non-dry-run runs

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code = AnalyzeCli.run(
                argv.toArray(new String[0]),
                new BufferedReader(new StringReader("")),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                false,
                null,
                ceilingSupplier.get());
        String outStr = outBuf.toString(StandardCharsets.UTF_8).strip();
        String errStr = errBuf.toString(StandardCharsets.UTF_8).strip();
        if (code != 0) {
            return "analyze_repo exited with code " + code + ":\n" + (errStr.isEmpty() ? outStr : errStr);
        }
        return outStr.isEmpty() ? errStr : outStr;
    }
}
