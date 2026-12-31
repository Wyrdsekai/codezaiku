package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Layered persistent Focus Lens runner for {@code codezaiku analyze --focus "..."}.
 *
 * <p>Reuses an existing immutable Base Reading at {@code $0} base cost:
 * <ol>
 *   <li>Resolves preset packs ({@code scaling}, {@code security}, {@code reliability}, {@code onboarding},
 *       {@code migration}, {@code performance}, {@code ai-readiness}) or arbitrary user focus prompts.</li>
 *   <li>Selects the highest-relevance components using keyword/metric/graph-neighbor scoring.</li>
 *   <li>Loads actual redacted source files of those targeted components via {@link Descent#textIn} + {@link Redactor}.</li>
 *   <li>Optionally chains prior lens findings/recommendations via {@code --from-lens <slug>}.</li>
 *   <li>Runs a focused Deep-seat analysis, snaps all verbatim code quotes via {@link QuoteSnapper}, and returns a
 *       {@link AnalyzeModel.FocusLens} ready to persist under {@code lenses/<slug>.json}.</li>
 * </ol>
 */
public final class FocusLensRunner {

    private FocusLensRunner() { }

    private static final int MAX_TARGET_COMPONENTS = 8;

    /** Runs one targeted Focus Lens against an existing Base Snapshot (and saves it when {@code persist == true}). */
    public static AnalyzeModel.FocusLens run(
            AnalyzeModel.AnalysisSnapshot baseSnapshot,
            Map<String, Path> repoRoots,
            String rawFocus,
            String explicitSlug,
            String fromLensSlug,
            ModelRouter router,
            boolean persist,
            Consumer<String> progress) throws IOException {

        Consumer<String> logOut = progress != null ? progress : s -> { };
        QuestionCatalog.ResolvedFocus focus = QuestionCatalog.resolveFocus(rawFocus, explicitSlug);

        // Optional chained prior lens (--from-lens)
        AnalyzeModel.FocusLens priorLens = null;
        if (fromLensSlug != null && !fromLensSlug.isBlank() && baseSnapshot.lenses() != null) {
            for (AnalyzeModel.FocusLens l : baseSnapshot.lenses()) {
                if (l.slug().equalsIgnoreCase(fromLensSlug.strip())) {
                    priorLens = l;
                    break;
                }
            }
            if (priorLens == null) {
                throw new IllegalArgumentException("Prior lens '" + fromLensSlug + "' not found on snapshot " + baseSnapshot.manifest().snapshotId());
            }
        }

        logOut.accept("Selecting target components for Focus Lens '" + focus.slug() + "'...");
        List<AnalyzeModel.StaticModule> targets = selectTargetModules(baseSnapshot, focus, priorLens);
        List<String> targetNames = targets.stream().map(AnalyzeModel.StaticModule::name).toList();

        // Build compact base map digest + optional prior lens digest + actual redacted code of targeted components
        String baseDigest = buildBaseDigestForLens(baseSnapshot);
        String priorDigest = priorLens == null ? "" : formatPriorLensDigest(priorLens);
        int codeBudgetChars = Math.max(16_000,
                AnalysisReader.promptCharBudget(router.deepContextTokens(), router.assignment().deepEntry()) - baseDigest.length() - priorDigest.length());
        String targetCode = loadTargetCode(targets, repoRoots, codeBudgetChars);

        long t0 = System.currentTimeMillis();
        double costBefore = router.totalCostUsd();

        logOut.accept("Running Focus Lens '" + focus.title() + "' on " + targetNames.size()
                + " component(s) via " + router.assignment().deepEntry().model() + "...");
        String prompt = QuestionCatalog.focusLensPrompt(
                baseSnapshot.manifest().workspaceName(), focus, baseDigest, priorDigest, targetCode);
        ModelRouter.LlmReply reply;
        boolean failed = false;
        try {
            reply = router.call(ModelRouter.Seat.DEEP, QuestionCatalog.SYSTEM_PROMPT, prompt, 6_144, 0.15);
        } catch (RuntimeException e) {
            failed = true;
            throw e;
        } finally {
            long durSecsFinally = Math.max(1L, (System.currentTimeMillis() - t0) / 1000L);
            Path firstRoot = repoRoots.isEmpty() ? null : repoRoots.values().iterator().next();
            router.recordSpend(firstRoot, durSecsFinally, failed ? "error" : "success");
        }
        ObjectNode parsed = AnalysisReader.parseJsonLenient(reply.text());
        if (parsed == null) {
            parsed = AnalyzeModel.COMPACT_JSON.createObjectNode();
            parsed.put("summary", reply.text().strip());
        }

        double lensCost = Math.max(0.0, router.totalCostUsd() - costBefore);

        // Parse structured findings, recommendations, highlights
        List<AnalyzeModel.AnalysisNote> findings = new ArrayList<>();
        AnalysisReader.collectFindings(parsed.path("findings"), findings, "lens_" + focus.slug());

        List<AnalyzeModel.LensRecommendation> recs = new ArrayList<>();
        int rIdx = 1;
        if (parsed.path("recommendations").isArray()) {
            for (JsonNode rn : parsed.path("recommendations")) {
                if (!rn.isObject()) continue;
                int prio = rn.path("priority").asInt(rIdx);
                List<String> comps = new ArrayList<>();
                if (rn.path("components").isArray()) {
                    for (JsonNode cn : rn.path("components")) comps.add(cn.asText());
                }
                recs.add(new AnalyzeModel.LensRecommendation(
                        "rec:" + focus.slug() + "_" + rIdx++,
                        prio,
                        rn.path("title").asText("Recommendation " + prio),
                        rn.path("currentState").asText(""),
                        rn.path("proposal").asText(""),
                        rn.path("tradeOffs").asText(""),
                        rn.path("migrationEffort").asText(""),
                        comps,
                        AnalysisReader.parseGrounds(rn.path("grounds"))
                ));
            }
        }

        List<AnalyzeModel.LensHighlight> highlights = new ArrayList<>();
        if (parsed.path("highlights").isArray()) {
            for (JsonNode hn : parsed.path("highlights")) {
                if (!hn.isObject()) continue;
                String comp = hn.path("component").asText("");
                if (comp.isBlank()) continue;
                highlights.add(new AnalyzeModel.LensHighlight(
                        comp,
                        hn.path("level").asText("medium").toLowerCase(Locale.ROOT),
                        hn.path("badge").asText("")));
            }
        }

        AnalyzeModel.FocusLens rawLens = new AnalyzeModel.FocusLens(
                focus.slug(),
                focus.title(),
                focus.prompt(),
                focus.matchedPresets(),
                priorLens == null ? null : priorLens.slug(),
                System.currentTimeMillis(),
                baseSnapshot.manifest().snapshotId(),
                router.assignment().deepEntry().model(),
                Math.round(lensCost * 10_000.0) / 10_000.0,
                targetNames,
                focus.questions(),
                parsed.path("summary").asText(""),
                findings,
                recs,
                highlights,
                List.of(),
                false,
                List.of()
        );

        // Verify & line-snap all verbatim quotes deterministically
        AnalyzeModel.FocusLens snapped = QuoteSnapper.snapLens(rawLens, repoRoots);

        if (persist) {
            AnalysisStore.saveLens(baseSnapshot.manifest().workspaceId(), baseSnapshot.manifest().snapshotId(), snapped);
        }
        return snapped;
    }

    /**
     * Scores static modules by relevance to the focus keywords, preset keywords, prior lens targets,
     * existing note mentions, blast radius / hotspot status, and 1-hop graph neighbors. Pure.
     */
    public static List<AnalyzeModel.StaticModule> selectTargetModules(
            AnalyzeModel.AnalysisSnapshot snap,
            QuestionCatalog.ResolvedFocus focus,
            AnalyzeModel.FocusLens priorLens) {

        List<AnalyzeModel.StaticModule> mods = snap.staticModules() == null ? List.of() : snap.staticModules();
        List<AnalyzeModel.StaticModule> internal = mods.stream().filter(m -> !m.outside()).toList();
        if (internal.size() <= MAX_TARGET_COMPONENTS) return internal;

        Set<String> terms = extractTerms(focus.prompt());
        for (String pSlug : focus.matchedPresets()) {
            QuestionCatalog.FocusPreset fp = QuestionCatalog.preset(pSlug);
            if (fp != null) terms.addAll(fp.keywords());
        }
        if (priorLens != null && priorLens.targetComponents() != null) {
            for (String tc : priorLens.targetComponents()) terms.addAll(extractTerms(tc));
        }

        Map<String, AnalyzeModel.ComponentMetrics> metricsById = new HashMap<>();
        if (snap.analytics() != null && snap.analytics().components() != null) {
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) metricsById.put(cm.id(), cm);
        }

        // Index component text from base notes
        Map<String, String> noteTextByComp = new HashMap<>();
        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                String comp = n.field("name").isEmpty() ? n.field("on") : n.field("name");
                if (!comp.isBlank()) {
                    String prev = noteTextByComp.getOrDefault(comp, "");
                    noteTextByComp.put(comp, prev + " " + n.field("plain") + " " + n.field("for") + " " + n.field("how") + " " + n.field("says"));
                }
            }
        }

        Map<String, Double> scores = new LinkedHashMap<>();
        for (AnalyzeModel.StaticModule m : internal) {
            double s = 0.0;
            String hay = (m.name() + " " + m.kind() + " " + String.join(" ", m.files()) + " "
                    + noteTextByComp.getOrDefault(m.name(), "")).toLowerCase(Locale.ROOT);
            for (String t : terms) {
                if (t.length() >= 3 && hay.contains(t)) s += 3.0;
            }
            if (priorLens != null && priorLens.targetComponents() != null && priorLens.targetComponents().contains(m.name())) {
                s += 5.0;
            }
            AnalyzeModel.ComponentMetrics cm = metricsById.get(m.id());
            if (cm != null) {
                s += cm.blastRadiusShare() * 4.0;
                if ("hotspot_high".equals(cm.hotspotQuadrant())) s += 2.5;
                if (cm.inCycle()) s += 1.5;
                s += Math.min(2.0, cm.openFindingsCount() * 0.4);
            }
            scores.put(m.id(), s);
        }

        List<AnalyzeModel.StaticModule> sorted = new ArrayList<>(internal);
        sorted.sort(Comparator.comparingDouble((AnalyzeModel.StaticModule m) -> scores.getOrDefault(m.id(), 0.0)).reversed()
                .thenComparingInt(AnalyzeModel.StaticModule::lines).reversed());

        // Take top candidates + 1-hop neighbors of top-2 matches up to MAX_TARGET_COMPONENTS
        LinkedHashSet<String> chosenIds = new LinkedHashSet<>();
        int primaryCount = Math.min(5, sorted.size());
        for (int i = 0; i < primaryCount; i++) chosenIds.add(sorted.get(i).id());

        if (snap.staticEdges() != null && !sorted.isEmpty()) {
            Set<String> seed = Set.of(sorted.get(0).id(), sorted.size() > 1 ? sorted.get(1).id() : sorted.get(0).id());
            for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
                if (chosenIds.size() >= MAX_TARGET_COMPONENTS) break;
                if (seed.contains(e.from())) chosenIds.add(e.to());
                if (seed.contains(e.to())) chosenIds.add(e.from());
            }
        }
        for (AnalyzeModel.StaticModule m : sorted) {
            if (chosenIds.size() >= MAX_TARGET_COMPONENTS) break;
            chosenIds.add(m.id());
        }

        List<AnalyzeModel.StaticModule> out = new ArrayList<>();
        for (AnalyzeModel.StaticModule m : internal) {
            if (chosenIds.contains(m.id())) out.add(m);
        }
        return out;
    }

    private static String loadTargetCode(
            List<AnalyzeModel.StaticModule> targets,
            Map<String, Path> repoRoots,
            int charBudget) {

        StringBuilder sb = new StringBuilder();
        int perModBudget = Math.max(4_000, charBudget / Math.max(1, targets.size()));

        for (AnalyzeModel.StaticModule m : targets) {
            int used = 0;
            for (String qualifiedOrRel : m.files()) {
                if (sb.length() >= charBudget || used >= perModBudget) break;
                String repoId = m.repoId();
                String rel = qualifiedOrRel;
                int colon = qualifiedOrRel.indexOf(':');
                if (colon > 0 && repoRoots.containsKey(qualifiedOrRel.substring(0, colon))) {
                    repoId = qualifiedOrRel.substring(0, colon);
                    rel = qualifiedOrRel.substring(colon + 1);
                }
                Path root = repoRoots.get(repoId);
                if (root == null && !repoRoots.isEmpty()) {
                    Map.Entry<String, Path> first = repoRoots.entrySet().iterator().next();
                    repoId = first.getKey();
                    root = first.getValue();
                }
                if (root == null) continue;
                try {
                    String raw = Descent.textIn(root, root.resolve(rel), SourceWindow.MAX_MONOLITH_FILE_BYTES);
                    if (raw == null) continue;
                    String redacted = AnalysisReader.neutralizeFences(Redactor.redact(raw, rel).text());
                    String[] lines = redacted.split("\\R", -1);
                    StringBuilder fileBuf = new StringBuilder();
                    fileBuf.append("<<<SOURCE_FILE path=\"").append(AnalysisReader.sanitizeOneLine(repoId + ":" + rel))
                           .append("\" module=\"").append(AnalysisReader.sanitizeOneLine(m.name())).append("\" lines=\"1..").append(lines.length).append("\">\n");
                    int maxHere = Math.min(18_000, Math.min(perModBudget - used, charBudget - sb.length()));
                    for (int i = 0; i < lines.length; i++) {
                        String row = (i + 1) + " | " + lines[i] + "\n";
                        if (fileBuf.length() + row.length() > maxHere) {
                            fileBuf.append("... [truncated after line ").append(i).append("]\n");
                            break;
                        }
                        fileBuf.append(row);
                    }
                    fileBuf.append("<<<END_SOURCE_FILE>>>\n\n");
                    sb.append(fileBuf);
                    used += fileBuf.length();
                } catch (RuntimeException ignored) { }
            }
        }
        return sb.toString();
    }

    private static String buildBaseDigestForLens(AnalyzeModel.AnalysisSnapshot snap) {
        StringBuilder sb = new StringBuilder(AnalysisReader.buildStaticDigest(snap));
        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if ("brief".equals(n.type())) {
                    sb.append("Base Executive Brief: ").append(n.field("text")).append('\n');
                }
            }
            int fCount = 0;
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if ("finding".equals(n.type()) && fCount < 10) {
                    if (fCount == 0) sb.append("Top Base Findings:\n");
                    sb.append("  - [").append(n.field("on")).append("] ").append(n.field("says")).append('\n');
                    fCount++;
                }
            }
        }
        return sb.toString();
    }

    private static String formatPriorLensDigest(AnalyzeModel.FocusLens prior) {
        StringBuilder sb = new StringBuilder();
        sb.append("Prior Lens: ").append(prior.title()).append(" (slug=").append(prior.slug()).append(")\n");
        sb.append("Prompt: ").append(prior.prompt()).append('\n');
        sb.append("Summary: ").append(prior.summary()).append('\n');
        if (prior.recommendations() != null && !prior.recommendations().isEmpty()) {
            sb.append("Prior Recommendations:\n");
            for (AnalyzeModel.LensRecommendation r : prior.recommendations()) {
                sb.append("  #").append(r.priority()).append(" ").append(r.title()).append(": ").append(r.proposal()).append('\n');
            }
        }
        return sb.toString();
    }

    private static Set<String> extractTerms(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) return out;
        // Split camelCase, snake_case, kebab-case, and whitespace
        String split = text.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
        for (String tok : split.split("[^a-z0-9]+")) {
            if (tok.length() >= 3 && !STOPWORDS.contains(tok)) out.add(tok);
        }
        return out;
    }

    private static final Set<String> STOPWORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "how", "what", "when", "where",
            "could", "would", "should", "into", "about", "there", "their", "have", "been", "does",
            "make", "better", "done", "based", "want", "looking", "through", "analysis", "codebase");
}
