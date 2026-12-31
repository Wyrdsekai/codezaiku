package org.codezaiku.analyze;

import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.drive.anthropic.Claude;
import org.codezaiku.drive.aws.Bedrock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Mandatory $0 upfront preflight estimator for {@code codezaiku analyze}.
 *
 * <p>Computes deterministic repo token/shard budgets, estimates wall-clock and dollar ranges across all
 * depths ({@code static}, {@code quick}, {@code standard}, {@code deep}) and optimization profiles
 * ({@code local-only}, {@code hybrid}, {@code cost}, {@code balanced}, {@code speed}, {@code quality}),
 * flags prepaid-credit hosts (e.g. OpenRouter) and huge monorepos, and calibrates from the machine's own
 * {@link Spend} ledger once &gt;= 3 analyze runs are recorded.
 */
public final class PreflightEstimator {

    private PreflightEstimator() { }

    /** Conservative bytes-per-token estimate (safety margin for dense Java/TS/Rust/Go). */
    public static final double BYTES_PER_TOKEN = 3.0;
    /** Whole-view single-prefix ceiling (leaves headroom below Bedrock's 200K pricing cliff). */
    public static final int WHOLE_VIEW_MAX_TOKENS = 160_000;
    /** Shard cap for 200K-cliff hosted providers (Bedrock/Claude). */
    public static final int HOSTED_200K_SHARD_TOKENS = 140_000;
    /** Shard cap for flat-priced 1M-context hosted providers (e.g. Kimi/Gemini/OpenRouter 1M). */
    public static final int HOSTED_1M_SHARD_TOKENS = 340_000;
    /** Default chunk cap for local models when context window is unknown (~32K–64K). */
    public static final int LOCAL_DEFAULT_SHARD_TOKENS = 20_000;

    /** Built-in fallback list prices [in, out, cacheRead] $/M when a saved model has no explicit prices. */
    private static final Map<String, double[]> LIST_PRICES = Map.ofEntries(
            Map.entry("claude-opus", new double[]{4.0, 20.0, 0.20}),
            Map.entry("claude-sonnet", new double[]{2.0, 10.0, 0.10}),
            Map.entry("claude-haiku", new double[]{0.25, 1.25, 0.03}),
            Map.entry("kimi-k3.1", new double[]{0.30, 8.0, 0.15}),
            Map.entry("kimi-k3", new double[]{0.30, 8.0, 0.15}),
            Map.entry("deepseek", new double[]{0.30, 1.20, 0.07}),
            Map.entry("qwen3", new double[]{0.20, 0.80, 0.05}),
            Map.entry("glm-5", new double[]{0.90, 2.40, 0.19}),
            Map.entry("gpt-5", new double[]{2.0, 10.0, 0.20}),
            Map.entry("gpt-4o", new double[]{2.5, 10.0, 1.25}),
            Map.entry("gemini-2.5-pro", new double[]{1.25, 10.0, 0.31}),
            Map.entry("gemini-2.5-flash", new double[]{0.15, 0.60, 0.04})
    );

    public record ModelAssignment(
            SavedModels.Entry deepEntry,
            SavedModels.Entry fastEntry,
            String deepEffort,
            String fastEffort,
            int deepContextTokens,
            int fastContextTokens,
            boolean hybridLocalHosted,
            boolean allLocal
    ) { }

    public record DepthOption(
            AnalyzeModel.Depth depth,
            AnalyzeModel.Optimize optimize,
            int shards,
            int estimatedCalls,
            long estimatedInputTokens,
            long estimatedCachedTokens,
            long estimatedOutputTokens,
            double costLowUsd,
            double costHighUsd,
            double minutesLow,
            double minutesHigh,
            boolean unpricedHosted,
            String summary
    ) { }

    public record PreflightPlan(
            int repoCount,
            int codeFiles,
            int testFiles,
            int docFiles,
            int infraFiles,
            int excludedFiles,
            int totalLines,
            long codeAndDocBytes,
            long estimatedTokens,
            int staticModuleCount,
            int staticEdgeCount,
            int staticCycleCount,
            int staticDoorCount,
            int hiddenCouplingCount,
            int hotspotCount,
            ModelAssignment assignment,
            DepthOption selected,
            List<DepthOption> alternatives,
            List<String> warnings
    ) { }

    /**
     * Resolves deep and fast model assignments from configured {@link SavedModels} and requested profile.
     * Supports hybrid local+hosted routing automatically whenever both a local ($0) and hosted model exist.
     */
    public static ModelAssignment resolveModels(
            Map<String, SavedModels.Entry> saved,
            String requestedDeep,
            String requestedFast,
            AnalyzeModel.Optimize optimize) {
        Map<String, SavedModels.Entry> pool = saved == null || saved.isEmpty()
                ? Map.of(SavedModels.DEFAULT, SavedModels.defaultEntry()) : saved;

        SavedModels.Entry def = pool.getOrDefault(SavedModels.DEFAULT, pool.values().iterator().next());
        SavedModels.Entry explicitDeep = lookup(pool, requestedDeep);
        SavedModels.Entry explicitFast = lookup(pool, requestedFast);

        SavedModels.Entry bestHosted = pickBestHosted(pool);
        SavedModels.Entry cheapestHosted = pickCheapestHosted(pool);
        SavedModels.Entry bestLocal = pickBestLocal(pool);

        SavedModels.Entry deep = def;
        SavedModels.Entry fast = def;
        String deepEffort = "medium";
        String fastEffort = "low";

        switch (optimize) {
            case LOCAL_ONLY -> {
                deep = explicitDeep != null && !explicitDeep.hosted() ? explicitDeep : (bestLocal != null ? bestLocal : def);
                fast = explicitFast != null && !explicitFast.hosted() ? explicitFast : deep;
                deepEffort = "default";
                fastEffort = "default";
            }
            case HYBRID -> {
                deep = explicitDeep != null ? explicitDeep : (bestHosted != null ? bestHosted : def);
                fast = explicitFast != null ? explicitFast : (bestLocal != null ? bestLocal : (cheapestHosted != null ? cheapestHosted : deep));
                deepEffort = deep.hosted() ? "high" : "default";
                fastEffort = fast.hosted() ? "low" : "default";
            }
            case COST -> {
                deep = explicitDeep != null ? explicitDeep : (cheapestHosted != null ? cheapestHosted : (bestLocal != null ? bestLocal : def));
                fast = explicitFast != null ? explicitFast : (bestLocal != null ? bestLocal : deep);
                deepEffort = deep.hosted() ? "medium" : "default";
                fastEffort = fast.hosted() ? "low" : "default";
            }
            case SPEED -> {
                deep = explicitDeep != null ? explicitDeep : (bestHosted != null ? bestHosted : def);
                fast = explicitFast != null ? explicitFast : (cheapestHosted != null ? cheapestHosted : deep);
                deepEffort = deep.hosted() ? "low" : "default";
                fastEffort = fast.hosted() ? "low" : "default";
            }
            case QUALITY -> {
                deep = explicitDeep != null ? explicitDeep : (bestHosted != null ? bestHosted : def);
                fast = explicitFast != null ? explicitFast : deep;
                deepEffort = deep.hosted() ? "high" : "default";
                fastEffort = fast.hosted() ? "medium" : "default";
            }
            case BALANCED -> {
                deep = explicitDeep != null ? explicitDeep : def;
                fast = explicitFast != null ? explicitFast : (cheapestHosted != null && deep.hosted() ? cheapestHosted : deep);
                deepEffort = deep.hosted() ? "medium" : "default";
                fastEffort = fast.hosted() ? "low" : "default";
            }
        }

        if (deep.effort() != null && !deep.effort().isBlank()) deepEffort = deep.effort();
        if (fast.effort() != null && !fast.effort().isBlank()) fastEffort = fast.effort();

        // Anthropic & Bedrock prompt caches key on output_config.effort: when both seats share the same
        // Claude or Bedrock model, keep uniform effort across waves so Wave 2/3/4 hit Wave 1's hot cache.
        // OpenRouter models (e.g. Kimi K3.1 Pro) keep 73-85% prefix cache hits across medium/low handoff.
        boolean sameModel = deep.drive().equalsIgnoreCase(fast.drive()) && deep.model().equals(fast.model());
        if (sameModel && (Claude.is(deep.drive()) || Bedrock.is(deep.drive()))) {
            fastEffort = deepEffort;
        }

        int deepCtx = estimateContextTokens(deep);
        int fastCtx = estimateContextTokens(fast);
        boolean hybrid = (deep.hosted() != fast.hosted());
        boolean allLocal = !deep.hosted() && !fast.hosted();
        return new ModelAssignment(deep, fast, deepEffort, fastEffort, deepCtx, fastCtx, hybrid, allLocal);
    }

    /** Builds the full $0 preflight plan including selected depth and comparison alternatives. Pure. */
    public static PreflightPlan buildPlan(
            List<AnalyzeModel.RepoRef> repos,
            List<AnalyzeModel.ScannedFile> files,
            int staticModules,
            int staticEdges,
            int staticCycles,
            int staticDoors,
            int hiddenCouplings,
            int hotspots,
            AnalyzeModel.Depth selectedDepth,
            AnalyzeModel.Optimize selectedOptimize,
            ModelAssignment assignment,
            Map<String, SavedModels.Entry> savedPool) {

        int codeFiles = 0, testFiles = 0, docFiles = 0, infraFiles = 0, excludedFiles = 0;
        int totalLines = 0;
        long codeAndDocBytes = 0;
        long testBytes = 0;
        for (AnalyzeModel.ScannedFile f : files) {
            switch (f.category()) {
                case CODE -> { codeFiles++; totalLines += f.lines(); codeAndDocBytes += f.bytes(); }
                case TEST -> { testFiles++; totalLines += f.lines(); testBytes += f.bytes(); }
                case DOC -> { docFiles++; totalLines += f.lines(); codeAndDocBytes += f.bytes(); }
                case INFRA, CONFIG -> { infraFiles++; totalLines += f.lines(); codeAndDocBytes += f.bytes(); }
                case LOCKFILE, EXCLUDED -> excludedFiles++;
            }
        }

        // quick & standard exclude tests from Wave-1 whole-view prefix; deep includes tests
        long bytes = codeAndDocBytes + testBytes;
        long codeDocTokens = Math.max(500L, Math.round(codeAndDocBytes / BYTES_PER_TOKEN));
        long deepTokens = Math.max(500L, Math.round(bytes / BYTES_PER_TOKEN));
        long selectedTokens = selectedDepth == AnalyzeModel.Depth.DEEP ? deepTokens : codeDocTokens;
        DepthOption selected = estimateOption(selectedDepth, selectedOptimize, selectedTokens, staticModules, assignment);

        List<DepthOption> alts = new ArrayList<>();
        alts.add(estimateOption(AnalyzeModel.Depth.STATIC, AnalyzeModel.Optimize.LOCAL_ONLY, codeDocTokens, staticModules, assignment));
        alts.add(estimateOption(AnalyzeModel.Depth.QUICK, selectedOptimize, codeDocTokens, staticModules, assignment));
        alts.add(estimateOption(AnalyzeModel.Depth.STANDARD, selectedOptimize, codeDocTokens, staticModules, assignment));
        alts.add(estimateOption(AnalyzeModel.Depth.DEEP, selectedOptimize, deepTokens, staticModules, assignment));

        // Add local-only alternative if user has a local model configured and selected hosted
        SavedModels.Entry local = pickBestLocal(savedPool);
        if (local != null && !assignment.allLocal()) {
            ModelAssignment localAssign = resolveModels(savedPool, local.name(), local.name(), AnalyzeModel.Optimize.LOCAL_ONLY);
            alts.add(estimateOption(AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.LOCAL_ONLY, codeDocTokens, staticModules, localAssign));
        }

        List<String> warnings = new ArrayList<>();
        if (totalLines > 250_000 || selected.costHighUsd() >= 25.0) {
            warnings.add(String.format(Locale.ROOT,
                    "Large codebase detected (%,d LOC, ~%,dK tokens). Consider --exclude for vendor/generated folders, --depth static/quick, or --optimize hybrid.",
                    totalLines, Math.max(1, selectedTokens / 1000)));
        }
        if (selectedDepth != AnalyzeModel.Depth.STATIC) {
            if (isPrepaidHost(assignment.deepEntry()) || isPrepaidHost(assignment.fastEntry())) {
                warnings.add(String.format(Locale.ROOT,
                        "Hosted router/API (%s) requires prepaid credit or billing enabled; estimated need ~$%.2f - $%.2f. Use --max-usd to set a hard cap.",
                        assignment.deepEntry().hosted() ? assignment.deepEntry().host() : assignment.fastEntry().host(),
                        selected.costLowUsd(), selected.costHighUsd()));
            }
            if (selected.unpricedHosted()) {
                warnings.add("Model prices are not configured locally; dollar estimate uses approximate list rates (configure with: codezaiku model set <name> --prices in/out/cache).");
            }
            String deepCap = Spend.capReached(assignment.deepEntry());
            if (deepCap != null) warnings.add(deepCap);
            String fastCap = Spend.capReached(assignment.fastEntry());
            if (fastCap != null && !fastCap.equals(deepCap)) warnings.add(fastCap);
        }

        return new PreflightPlan(
                repos == null ? 1 : Math.max(1, repos.size()),
                codeFiles, testFiles, docFiles, infraFiles, excludedFiles,
                totalLines, codeAndDocBytes, selectedTokens,
                staticModules, staticEdges, staticCycles, staticDoors, hiddenCouplings, hotspots,
                assignment, selected, alts, warnings
        );
    }

    /** Estimates cost/time for a targeted follow-up Focus Lens reusing an existing Base Reading at $0. Pure. */
    public static DepthOption estimateFocusLens(
            long targetFilesBytes,
            int targetComponents,
            ModelAssignment assignment) {
        long tokens = Math.max(2_000L, Math.round(targetFilesBytes / BYTES_PER_TOKEN)) + 4_000L;
        int calls = Math.max(2, Math.min(8, 1 + (targetComponents + 2) / 3));
        long inTok = tokens * calls;
        long cachedTok = calls > 1 ? Math.round(tokens * (calls - 1) * 0.70) : 0L;
        long outTok = calls * 2_800L;
        double[] deepPrices = effectivePrices(assignment.deepEntry());
        double[] fastPrices = effectivePrices(assignment.fastEntry());
        boolean unpriced = (assignment.deepEntry().hosted() && assignment.deepEntry().prices() == null)
                || (assignment.fastEntry().hosted() && assignment.fastEntry().prices() == null);

        double baseCost = 0.0;
        if (assignment.deepEntry().hosted()) {
            baseCost += priceTokens(tokens, 0, 4_000, deepPrices);
        }
        if (assignment.fastEntry().hosted() && calls > 1) {
            baseCost += priceTokens(inTok - tokens, cachedTok, outTok - 4_000, fastPrices);
        }
        double low = round2(baseCost * 0.75);
        double high = round2(baseCost * 1.40);
        double tokPerSec = assignment.allLocal() ? 45.0 : 105.0;
        double mins = Math.max(0.4, (outTok / tokPerSec) / 60.0 * (assignment.allLocal() ? 1.5 : 0.7));
        String summary = String.format(Locale.ROOT,
                "Targeted Focus Lens over %d component(s) (~%,dK tokens, reuses Base at $0)",
                Math.max(1, targetComponents), Math.max(1, tokens / 1000));
        return new DepthOption(AnalyzeModel.Depth.QUICK, AnalyzeModel.Optimize.HYBRID, 1, calls,
                inTok, cachedTok, outTok, low, high, round1(mins * 0.7), round1(mins * 1.5), unpriced, summary);
    }

    /** Estimates cost/time for a 3-pass Clean-Room Rebuild Spec reusing an existing Base snapshot at $0. Pure. */
    public static DepthOption estimateRebuildSpec(
            int endpointCount,
            int schemaCount,
            boolean staticOnly,
            ModelAssignment assignment) {
        if (staticOnly || assignment == null || assignment.deepEntry() == null) {
            return new DepthOption(AnalyzeModel.Depth.STATIC, AnalyzeModel.Optimize.LOCAL_ONLY, 0, 0,
                    0, 0, 0, 0.0, 0.0, 0.05, 0.15, false,
                    String.format(Locale.ROOT,
                            "Deterministic $0 Rebuild Spec (%d resolved routes, %d schemas/models + saved Base/Lens notes)",
                            endpointCount, schemaCount));
        }
        int calls = 3;
        long inTok = 180_000L; // ~75K Pass 1 + ~75K Pass 2 + ~30K Pass 3
        boolean deepReasoning = assignment.deepEntry().hosted() && isReasoningHeavyModel(assignment.deepEntry().model());
        long outTok = calls * (deepReasoning ? 18_000L : (assignment.deepEntry().hosted() ? 8_000L : 4_000L));
        double[] deepPrices = effectivePrices(assignment.deepEntry());
        boolean unpriced = assignment.deepEntry().hosted() && assignment.deepEntry().prices() == null;
        double baseCost = assignment.deepEntry().hosted() ? priceTokens(inTok, 0L, outTok, deepPrices) : 0.0;
        double low = round2(baseCost * 0.55);
        double high = round2(baseCost * 1.25);
        double tokPerSec = assignment.allLocal() ? 45.0 : 105.0;
        double mins = Math.max(0.8, (outTok / tokPerSec) / 60.0 * (assignment.allLocal() ? 1.6 : 0.9));
        String summary = String.format(Locale.ROOT,
                "3-pass Clean-Room Rebuild Spec (%d routes, %d schemas, reuses Base & Lenses at $0)",
                endpointCount, schemaCount);
        return new DepthOption(AnalyzeModel.Depth.STANDARD, AnalyzeModel.Optimize.BALANCED, 1, calls,
                inTok, 0L, outTok, low, high, round1(mins * 0.7), round1(mins * 1.5), unpriced, summary);
    }

    public static DepthOption estimateOption(
            AnalyzeModel.Depth depth,
            AnalyzeModel.Optimize optimize,
            long totalTokens,
            int staticModules,
            ModelAssignment assignment) {
        if (depth == AnalyzeModel.Depth.STATIC) {
            return new DepthOption(depth, AnalyzeModel.Optimize.LOCAL_ONLY, 0, 0, 0, 0, 0,
                    0.0, 0.0, 0.05, 0.15, false,
                    "Deterministic static graph, git behavior, hotspots, HTML/SVG visuals ($0)");
        }

        int shardCap = shardCapFor(assignment.deepEntry(), assignment.deepContextTokens());
        int shards = Math.max(1, (int) Math.ceil((double) totalTokens / shardCap));
        int components = Math.max(2, Math.min(80, staticModules > 0 ? staticModules : (int) Math.max(4, totalTokens / 8_000)));

        // Output token estimates include thinking/reasoning overhead on hosted reasoning models
        // (calibrated from live multi-repo Kimi K3.1 Pro telemetry: avg 26K-36K out/call on thinking models
        // vs 6K-10K on standard non-reasoning hosted models).
        boolean deepHosted = assignment.deepEntry() != null && assignment.deepEntry().hosted();
        boolean fastHosted = assignment.fastEntry() != null && assignment.fastEntry().hosted();
        boolean deepReasoning = deepHosted && isReasoningHeavyModel(assignment.deepEntry().model());
        boolean fastReasoning = fastHosted && isReasoningHeavyModel(assignment.fastEntry().model());

        int deepCalls;
        int fastCalls;
        long outPerDeep;
        long outPerFast;
        String desc;
        switch (depth) {
            case QUICK -> {
                deepCalls = shards > 1 ? 2 : 1;
                fastCalls = shards > 1 ? shards : 0;
                outPerDeep = deepReasoning ? 20_000L : (deepHosted ? 6_000L : 3_000L);
                outPerFast = fastReasoning ? 14_000L : (fastHosted ? 4_000L : 2_000L);
                desc = "Whole-view/sharded structural map + top verified findings";
            }
            case STANDARD -> {
                // Wave 1 (whole-view or reduce) + size-aware Wave 2 + Wave 3 (second look) + Wave 4 (flows)
                deepCalls = 1 + 2;
                int wave2Batches = Math.max(1, Math.min(24, (int) Math.ceil(components * 0.45)));
                fastCalls = (shards > 1 ? shards : 0) + wave2Batches;
                outPerDeep = deepReasoning ? 26_000L : (deepHosted ? 8_500L : 4_500L);
                outPerFast = fastReasoning ? 18_000L : (fastHosted ? 5_500L : 3_000L);
                desc = "Whole-view map, size-aware A1-A10 Q&A, adversarial second look, key flows";
            }
            case DEEP -> {
                // Wave 1 + solo large/hot + packed small Wave 2 + parallel top-25 Wave 3 + parallel per-path Wave 4
                int wave3Chunks = Math.min(3, Math.max(1, (components + 7) / 8));
                int wave4Flows = Math.min(6, Math.max(2, components / 3));
                deepCalls = 1 + wave3Chunks + wave4Flows;
                int wave2Batches = components <= 5 ? components : Math.max(4, Math.min(45, (int) Math.ceil(components * 0.70)));
                fastCalls = (shards > 1 ? shards : 0) + wave2Batches;
                outPerDeep = deepReasoning ? 32_000L : (deepHosted ? 10_000L : 6_000L);
                outPerFast = fastReasoning ? 24_000L : (fastHosted ? 7_500L : 4_000L);
                desc = "Solo major-module Staff-Engineer audit (A1-A10 + E1-E3 + tests), top-25 verification, parallel per-path flows";
            }
            default -> {
                deepCalls = 0; fastCalls = 0; outPerDeep = 0; outPerFast = 0; desc = "";
            }
        }

        long perCallInput = Math.min(totalTokens, shardCap) + 4_500L;
        long deepIn = perCallInput * deepCalls;
        long fastIn = Math.min(perCallInput, Math.max(8_000L, assignment.fastContextTokens() * 3L / 4L)) * fastCalls;
        // Shared whole-view prefix achieves ~70-75% cache reads across Waves 1-4 when single-shard hosted
        double cacheHitRate = (shards == 1 && deepHosted && fastHosted) ? 0.72 : 0.55;
        long deepCached = deepCalls > 1 ? Math.round(deepIn * cacheHitRate) : 0L;
        long fastCached = fastCalls > 1 ? Math.round(fastIn * cacheHitRate) : 0L;
        long deepOut = outPerDeep * deepCalls;
        long fastOut = outPerFast * fastCalls;

        double[] deepPrices = effectivePrices(assignment.deepEntry());
        double[] fastPrices = effectivePrices(assignment.fastEntry());
        boolean unpriced = (assignment.deepEntry().hosted() && assignment.deepEntry().prices() == null)
                || (assignment.fastEntry().hosted() && assignment.fastEntry().prices() == null);

        double cost = 0.0;
        if (assignment.deepEntry().hosted()) cost += priceTokens(deepIn, deepCached, deepOut, deepPrices);
        if (assignment.fastEntry().hosted()) cost += priceTokens(fastIn, fastCached, fastOut, fastPrices);

        // Calibrate slightly from machine's own spend ledger when >= 3 runs exist
        double[] hist = Spend.average(assignment.deepEntry().model(), "analyze");
        double deepTokSec = assignment.deepEntry().hosted() ? 105.0 : 40.0;
        double fastTokSec = assignment.fastEntry().hosted() ? 130.0 : 45.0;
        int parallel = assignment.allLocal() ? 2 : (optimize == AnalyzeModel.Optimize.SPEED ? 8 : 5);
        double mins = (((double) deepOut / deepTokSec) / Math.max(1, Math.min(deepCalls, parallel / 2 + 1))
                + ((double) fastOut / fastTokSec) / Math.max(1, Math.min(fastCalls, parallel))) / 60.0;
        double timeScale = 1.0;
        if (hist != null && hist[0] > 0 && mins > 0.1) {
            timeScale = Math.max(0.5, Math.min(2.5, hist[0] / mins));
        }
        mins = Math.max(0.5, mins * timeScale);

        double costLow = round2(cost * 0.75);
        double costHigh = round2(cost * 1.35);
        return new DepthOption(depth, optimize, shards, deepCalls + fastCalls,
                deepIn + fastIn, deepCached + fastCached, deepOut + fastOut,
                costLow, costHigh, round1(mins * 0.7), round1(mins * 1.4), unpriced, desc);
    }

    /** Formats a clean terminal summary table of the preflight pass. */
    public static String formatTerminalSummary(PreflightPlan plan, String workspaceName, String focusPrompt, double maxUsd) {
        StringBuilder sb = new StringBuilder();
        sb.append("\nPreflight: ").append(workspaceName)
          .append(" (").append(plan.repoCount()).append(plan.repoCount() == 1 ? " repo" : " repos")
          .append(", ").append(plan.codeFiles()).append(" code, ").append(plan.testFiles()).append(" test, ")
          .append(plan.docFiles()).append(" doc, ").append(plan.infraFiles()).append(" infra")
          .append(plan.excludedFiles() > 0 ? ", " + plan.excludedFiles() + " excluded" : "")
          .append(String.format(Locale.ROOT, " · %,d LOC · ~%,dK tokens)", plan.totalLines(), Math.max(1, plan.estimatedTokens() / 1000)))
          .append('\n');
        sb.append(String.format(Locale.ROOT,
                "Static facts ($0 ready): %d modules, %d edges, %d cycles, %d entry doors, %d hidden couplings, %d hotspots\n",
                plan.staticModuleCount(), plan.staticEdgeCount(), plan.staticCycleCount(),
                plan.staticDoorCount(), plan.hiddenCouplingCount(), plan.hotspotCount()));

        ModelAssignment a = plan.assignment();
        DepthOption sel = plan.selected();
        sb.append("\nActive plan:\n");
        sb.append("  Depth:      ").append(sel.depth().wire())
          .append("    Optimize: ").append(sel.optimize().wire())
          .append("    Shards: ").append(sel.shards()).append('\n');
        if (sel.depth() != AnalyzeModel.Depth.STATIC) {
            sb.append("  Deep seat:  ").append(a.deepEntry().describe())
              .append(a.deepEntry().hosted() ? " [hosted]" : " [local $0]").append('\n');
            sb.append("  Fast seat:  ").append(a.fastEntry().describe())
              .append(a.fastEntry().hosted() ? " [hosted]" : " [local $0]").append('\n');
        }
        sb.append("  Focus:      ").append(focusPrompt == null || focusPrompt.isBlank() ? "(general engineering deep dive)" : focusPrompt).append('\n');
        sb.append(String.format(Locale.ROOT, "  Est. cost:  %s    Est. time: ~%.1f - %.1f min%s\n",
                formatCostRange(sel.costLowUsd(), sel.costHighUsd()),
                sel.minutesLow(), sel.minutesHigh(),
                maxUsd > 0 ? String.format(Locale.ROOT, "    Cap: $%.2f", maxUsd) : ""));

        if (!plan.warnings().isEmpty()) {
            sb.append("\nHeads up:\n");
            for (String w : plan.warnings()) sb.append("  ! ").append(w).append('\n');
        }

        sb.append("\nOptions on your configured models:\n");
        int idx = 1;
        for (DepthOption opt : plan.alternatives()) {
            boolean isSel = opt.depth() == sel.depth() && opt.optimize() == sel.optimize();
            sb.append(String.format(Locale.ROOT, "  %d) %-9s %-10s  %-16s  ~%4.1f-%4.1fm  %s%s\n",
                    idx++, opt.depth().wire(), "(" + opt.optimize().wire() + ")",
                    formatCostRange(opt.costLowUsd(), opt.costHighUsd()),
                    opt.minutesLow(), opt.minutesHigh(),
                    opt.summary(), isSel ? "  [selected]" : ""));
        }
        return sb.toString();
    }

    public static String formatCostRange(double low, double high) {
        if (high <= 0.001) return "$0.00";
        if (Math.abs(high - low) < 0.02) return String.format(Locale.ROOT, "~$%.2f", high);
        return String.format(Locale.ROOT, "~$%.2f-$%.2f", low, high);
    }

    public static int shardCapFor(SavedModels.Entry entry, int contextTokens) {
        if (entry == null || !entry.hosted()) {
            return Math.max(8_000, Math.min(LOCAL_DEFAULT_SHARD_TOKENS, (int) (contextTokens * 0.55)));
        }
        if (Bedrock.is(entry.drive()) || entry.model().toLowerCase(Locale.ROOT).contains("claude")) {
            return Math.min(HOSTED_200K_SHARD_TOKENS, (int) (contextTokens * 0.70));
        }
        if (contextTokens >= 500_000) return HOSTED_1M_SHARD_TOKENS;
        return Math.min(HOSTED_200K_SHARD_TOKENS, (int) (contextTokens * 0.70));
    }

    static double[] effectivePrices(SavedModels.Entry e) {
        if (e == null || !e.hosted()) return new double[]{0.0, 0.0, 0.0};
        if (e.prices() != null && e.prices().length >= 2) return e.prices();
        String m = e.model() == null ? "" : e.model().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, double[]> lp : LIST_PRICES.entrySet()) {
            if (m.contains(lp.getKey())) return lp.getValue();
        }
        return new double[]{1.0, 4.0, 0.25};
    }

    static double priceTokens(long inTokens, long cachedTokens, long outTokens, double[] prices) {
        if (prices == null || prices.length < 2) return 0.0;
        long cached = Math.min(inTokens, Math.max(0L, cachedTokens));
        long uncached = Math.max(0L, inTokens - cached);
        double cacheRead = prices.length > 2 ? prices[2] : prices[0];
        return (uncached * prices[0] + cached * cacheRead + Math.max(0L, outTokens) * prices[1]) / 1_000_000.0;
    }

    /** True for reasoning/thinking-heavy hosted models whose hidden chain-of-thought counts inside output tokens. */
    public static boolean isReasoningHeavyModel(String model) {
        if (model == null || model.isBlank()) return false;
        String m = model.toLowerCase(Locale.ROOT);
        return m.contains("kimi-k3") || m.contains("kimi-k2")
                || m.contains("deepseek-r1") || m.contains("reasoner") || m.contains("thinking")
                || m.contains("glm-5") || m.contains("claude-opus") || m.contains("claude-sonnet")
                || m.contains("gemini-2.5-pro") || m.contains("gpt-5")
                || m.matches(".*(?:^|[-/])o[134](?:$|[-]).*");
    }

    static int estimateContextTokens(SavedModels.Entry e) {
        if (e == null) return 32_768;
        if (!e.hosted()) return 32_768;
        String m = e.model() == null ? "" : e.model().toLowerCase(Locale.ROOT);
        if (m.contains("kimi-k3") || m.contains("gemini") || m.contains("glm-5") || m.contains("claude-opus-5") || m.contains("claude-sonnet-5")) {
            return 1_000_000;
        }
        if (m.contains("claude")) return 200_000;
        if (m.contains("deepseek") || m.contains("qwen3") || m.contains("gpt-5")) return 256_000;
        return 128_000;
    }

    private static boolean isPrepaidHost(SavedModels.Entry e) {
        if (e == null || !e.hosted()) return false;
        String h = e.host().toLowerCase(Locale.ROOT);
        return h.contains("openrouter") || h.contains("anthropic") || h.contains("openai")
                || h.contains("deepseek") || h.contains("moonshot") || h.contains("nebius");
    }

    private static SavedModels.Entry lookup(Map<String, SavedModels.Entry> pool, String name) {
        if (name == null || name.isBlank()) return null;
        SavedModels.Entry exact = pool.get(name.strip().toLowerCase(Locale.ROOT));
        if (exact != null) return exact;
        return SavedModels.get(name);
    }

    private static SavedModels.Entry pickBestHosted(Map<String, SavedModels.Entry> pool) {
        SavedModels.Entry best = null;
        int bestScore = -1;
        for (SavedModels.Entry e : pool.values()) {
            if (!e.hosted()) continue;
            int sc = tierRank(e.tier()) * 10 + (e.name().equals(SavedModels.DEFAULT) ? 1 : 0);
            if (sc > bestScore) { bestScore = sc; best = e; }
        }
        return best;
    }

    private static SavedModels.Entry pickCheapestHosted(Map<String, SavedModels.Entry> pool) {
        SavedModels.Entry best = null;
        double bestPrice = Double.MAX_VALUE;
        for (SavedModels.Entry e : pool.values()) {
            if (!e.hosted()) continue;
            double[] p = effectivePrices(e);
            double metric = p[0] + p[1] * 0.25;
            if (metric < bestPrice) { bestPrice = metric; best = e; }
        }
        return best;
    }

    private static SavedModels.Entry pickBestLocal(Map<String, SavedModels.Entry> pool) {
        SavedModels.Entry best = null;
        for (SavedModels.Entry e : pool.values()) {
            if (e.hosted()) continue;
            if (best == null || e.name().equals(SavedModels.DEFAULT)) best = e;
        }
        return best;
    }

    private static int tierRank(String t) {
        if ("A".equalsIgnoreCase(t)) return 3;
        if ("B".equalsIgnoreCase(t)) return 2;
        return 1;
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
}
