package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Generates an executable Clean-Room Rebuild Specification ({@link RebuildSpec.SpecDocument}) from an
 * existing {@link AnalyzeModel.AnalysisSnapshot} (reusing Base + saved Focus Lenses at {@code $0} base cost).
 *
 * <p>Supports two modes:
 * <ul>
 *   <li><strong>Deterministic {@code $0} mode ({@code staticOnly=true}):</strong> Combines full-surface
 *       {@link RebuildContractExtractor} output with saved Base &amp; Focus Lens notes to produce a clean
 *       baseline {@code REBUILD_SPEC.md} and milestone skeleton immediately with zero LLM calls.</li>
 *   <li><strong>Grounded 3-pass LLM mode:</strong> Runs Pass 1 (API/CLI/UI wire contracts), Pass 2
 *       (persistence models, runtime templates, external boundaries, and clean-room hardening fixes),
 *       and Pass 3 (phased build milestones with executable acceptance oracles), verifies every legacy
 *       code quote deterministically via {@link QuoteSnapper}, and persists {@code REBUILD_SPEC.md},
 *       {@code rebuild-spec.json}, and per-milestone {@code milestones/M01-*.md ...} files.</li>
 * </ul>
 */
public final class RebuildSpecRunner {

    private static final Logger log = LoggerFactory.getLogger(RebuildSpecRunner.class);
    private static final int HOSTED_ESCALATION_MAX_TOKENS = 114_688;
    private static final int MAX_SINGLE_FILE_CHARS = 18_000;

    private RebuildSpecRunner() { }

    public record SpecOptions(
            String targetStack,
            String scope,
            boolean fixFindings,
            boolean staticOnly,
            boolean persist,
            Consumer<String> progress
    ) {
        public static SpecOptions defaults(boolean staticOnly, Consumer<String> progress) {
            return new SpecOptions(null, null, true, staticOnly, true, progress);
        }
    }

    /** Generates (and optionally persists) a Clean-Room Rebuild Specification for {@code baseSnap}. */
    public static RebuildSpec.SpecDocument generate(
            AnalyzeModel.AnalysisSnapshot baseSnap,
            Map<String, Path> repoRoots,
            ModelRouter router,
            SpecOptions options) throws IOException {

        Consumer<String> logOut = (options != null && options.progress() != null) ? options.progress() : s -> { };
        String targetStack = (options != null && options.targetStack() != null && !options.targetStack().isBlank())
                ? options.targetStack().strip() : "Preserve original stack (modernized)";
        String scope = (options != null && options.scope() != null && !options.scope().isBlank())
                ? options.scope().strip() : "";
        boolean fixFindings = options == null || options.fixFindings();
        boolean staticOnly = (options != null && options.staticOnly()) || router == null;

        long t0 = System.currentTimeMillis();
        logOut.accept("Extracting deterministic $0 wire routes, data schemas, CLI commands, templates, and env vars...");
        RebuildSpec.DeterministicSurface surface = RebuildContractExtractor.extract(baseSnap, repoRoots);
        logOut.accept(String.format(Locale.ROOT,
                "Extracted %d resolved route(s), %d schema(s), %d CLI command(s), %d template/infra artifact(s), %d env var(s).",
                surface.endpoints().size(), surface.schemas().size(), surface.cliCommands().size(),
                surface.templates().size(), surface.envVars().size()));

        List<String> includedLenses = new ArrayList<>();
        if (baseSnap.lenses() != null) {
            for (AnalyzeModel.FocusLens l : baseSnap.lenses()) {
                if (l != null && l.slug() != null) includedLenses.add(l.slug());
            }
        }

        List<String> topologyCaveats = collectTopologyCaveats(baseSnap);

        if (staticOnly) {
            RebuildSpec.SpecDocument doc = buildDeterministicSpec(
                    baseSnap, surface, targetStack, scope, fixFindings, includedLenses, topologyCaveats,
                    Math.max(1L, (System.currentTimeMillis() - t0) / 1000L));
            if (options != null && options.persist()) {
                persistSpec(baseSnap, doc);
            }
            return doc;
        }

        // Grounded 3-pass LLM synthesis reusing Base + saved Focus Lenses at $0 base cost
        double costBefore = router.totalCostUsd();
        String baseDigest = buildBaseDigest(baseSnap);
        int codeBudget = Math.min(260_000, Math.max(24_000,
                AnalysisReader.multiShardCharBudget(router.deepContextTokens(), router.assignment().deepEntry()) - 35_000));

        ObjectNode pass1;
        ObjectNode pass2;
        ObjectNode pass3;
        boolean failed = false;
        try {
            // Pass 1: API, CLI & UI Surface Contracts
            logOut.accept("Spec Pass 1/3: Synthesizing resolved API, CLI & UI wire contracts (" + router.assignment().deepEntry().model() + ")...");
            String p1Surface = formatSurfaceForPass1(surface, baseSnap);
            String p1Code = loadTargetedSource(repoRoots, selectPass1Files(surface, baseSnap, scope), codeBudget);
            String p1Prompt = QuestionCatalog.rebuildSpecContractsPrompt(
                    baseSnap.manifest().workspaceName(), targetStack, scope, baseDigest, p1Surface, p1Code);
            pass1 = callJsonWithEscalation(router, p1Prompt, 6_144, 0.15);

            // Pass 2: Persistence Models, Runtime Templates, External Boundaries & Hardening Fixes
            logOut.accept("Spec Pass 2/3: Synthesizing data schemas, templates & clean-room hardening fixes (" + router.assignment().deepEntry().model() + ")...");
            String p2Schemas = formatSchemasAndTemplatesForPass2(surface);
            String p2Findings = formatFindingsAndLensesForPass2(baseSnap, fixFindings);
            String p2Code = loadTargetedSource(repoRoots, selectPass2Files(surface, baseSnap, scope), codeBudget);
            String p2Prompt = QuestionCatalog.rebuildSpecArchitecturePrompt(
                    baseSnap.manifest().workspaceName(), targetStack, scope, fixFindings, baseDigest, p2Schemas, p2Findings, p2Code);
            pass2 = callJsonWithEscalation(router, p2Prompt, 6_144, 0.15);

            // Pass 3: Phased Build Milestones & Executable Acceptance Oracles
            logOut.accept("Spec Pass 3/3: Designing dependency-ordered milestones & acceptance oracles (" + router.assignment().deepEntry().model() + ")...");
            String p1Digest = buildPass1DigestForPass3(pass1);
            String p2Digest = buildPass2DigestForPass3(pass2);
            String flowsDigest = buildFlowsAndModulesDigest(baseSnap, topologyCaveats);
            String p3Prompt = QuestionCatalog.rebuildSpecMilestonesPrompt(
                    baseSnap.manifest().workspaceName(), targetStack, scope, p1Digest, p2Digest, flowsDigest);
            pass3 = callJsonWithEscalation(router, p3Prompt, 6_144, 0.15);
        } catch (RuntimeException e) {
            failed = true;
            throw e;
        } finally {
            long elapsed = Math.max(1L, (System.currentTimeMillis() - t0) / 1000L);
            Path firstRoot = repoRoots.isEmpty() ? null : repoRoots.values().iterator().next();
            router.recordSpend(firstRoot, elapsed, failed ? "error" : "success");
        }

        double specCost = Math.max(0.0, router.totalCostUsd() - costBefore);
        long durSecs = Math.max(1L, (System.currentTimeMillis() - t0) / 1000L);

        RebuildSpec.ProtocolEnvelope envelope = parseEnvelope(pass1 == null ? null : pass1.path("protocolEnvelope"));
        List<RebuildSpec.ApiContract> apiContracts = parseApiContracts(pass1 == null ? null : pass1.path("apiContracts"));
        List<RebuildSpec.CliContract> cliContracts = parseCliContracts(pass1 == null ? null : pass1.path("cliContracts"));
        List<RebuildSpec.UiSurfaceContract> uiSurfaces = parseUiSurfaces(pass1 == null ? null : pass1.path("uiSurfaces"));

        String execSummary = pass2 != null ? AnalysisReader.extractRichText(pass2.path("executiveSummary")) : "";
        RebuildSpec.TargetArchitecture targetArch = parseTargetArch(pass2 == null ? null : pass2.path("targetArchitecture"), targetStack);
        List<RebuildSpec.PersistenceModel> persistModels = parsePersistenceModels(pass2 == null ? null : pass2.path("persistenceModels"));
        List<RebuildSpec.RuntimeTemplateContract> runtimeTemplates = parseRuntimeTemplates(pass2 == null ? null : pass2.path("runtimeTemplates"));
        List<RebuildSpec.ExternalBoundary> extBounds = parseExternalBoundaries(pass2 == null ? null : pass2.path("externalBoundaries"));
        List<RebuildSpec.HardeningFix> hardeningFixes = parseHardeningFixes(pass2 == null ? null : pass2.path("hardeningFixes"));

        List<RebuildSpec.BuildMilestone> milestones = parseMilestones(pass3 == null ? null : pass3.path("milestones"));
        List<String> caveats = new ArrayList<>(topologyCaveats);
        if (pass3 != null && pass3.path("caveats").isArray()) {
            for (JsonNode cn : pass3.path("caveats")) {
                String t = cn.asText("").strip();
                if (!t.isBlank() && !caveats.contains(t)) caveats.add(t);
            }
        }

        // Fallbacks when a section came back empty
        if (milestones.isEmpty()) {
            milestones = buildBaselineMilestones(baseSnap, surface, hardeningFixes);
        }

        // Deterministically snap & verify all legacy verbatim code quotes
        logOut.accept("Verifying and line-snapping rebuild spec citations...");
        int[] stats = new int[2];
        apiContracts = snapApiContracts(apiContracts, repoRoots, stats);
        cliContracts = snapCliContracts(cliContracts, repoRoots, stats);
        persistModels = snapPersistenceModels(persistModels, repoRoots, stats);
        runtimeTemplates = snapRuntimeTemplates(runtimeTemplates, repoRoots, stats);
        hardeningFixes = snapHardeningFixes(hardeningFixes, repoRoots, stats);

        RebuildSpec.SpecDocument doc = new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION,
                baseSnap.manifest().workspaceId(),
                baseSnap.manifest().workspaceName(),
                baseSnap.manifest().snapshotId(),
                System.currentTimeMillis(),
                "llm-grounded",
                targetStack,
                scope.isBlank() ? null : scope,
                fixFindings,
                router.assignment().deepEntry().model(),
                Math.round(specCost * 10_000.0) / 10_000.0,
                durSecs,
                includedLenses,
                stats[1],
                stats[0],
                execSummary,
                surface,
                envelope,
                apiContracts,
                cliContracts,
                uiSurfaces,
                persistModels,
                runtimeTemplates,
                extBounds,
                hardeningFixes,
                targetArch,
                milestones,
                caveats
        );

        if (options != null && options.persist()) {
            persistSpec(baseSnap, doc);
        }
        return doc;
    }

    /** Instant {@code $0} deterministic spec (used by {@code --depth static} and {@code --format spec} fallback). */
    public static RebuildSpec.SpecDocument buildDeterministicSpec(
            AnalyzeModel.AnalysisSnapshot baseSnap,
            RebuildSpec.DeterministicSurface surface,
            String targetStack,
            String scope,
            boolean fixFindings,
            List<String> includedLenses,
            List<String> topologyCaveats,
            long durSecs) {

        String brief = "";
        List<RebuildSpec.UiSurfaceContract> uis = new ArrayList<>();
        List<RebuildSpec.HardeningFix> fixes = new ArrayList<>();
        List<String> invariants = new ArrayList<>();
        Map<String, List<String>> screenShows = new LinkedHashMap<>();
        Map<String, List<String>> screenControls = new LinkedHashMap<>();

        if (baseSnap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : baseSnap.notes()) {
                if ("brief".equals(n.type()) && brief.isBlank()) {
                    brief = n.field("text");
                } else if ("shows".equals(n.type())) {
                    screenShows.computeIfAbsent(n.field("screen"), k -> new ArrayList<>()).add(n.field("label"));
                } else if ("control".equals(n.type())) {
                    screenControls.computeIfAbsent(n.field("screen"), k -> new ArrayList<>())
                            .add(n.field("label") + " (" + n.field("does") + ")");
                } else if ("answer".equals(n.type()) && "A8".equalsIgnoreCase(n.field("q")) && invariants.size() < 15) {
                    invariants.add("[" + n.field("on") + "] " + n.field("says"));
                }
            }
            for (AnalyzeModel.AnalysisNote n : baseSnap.notes()) {
                if ("screen".equals(n.type())) {
                    String sn = n.field("name");
                    uis.add(new RebuildSpec.UiSurfaceContract(
                            sn, n.field("on"),
                            String.join(", ", screenShows.getOrDefault(sn, List.of())),
                            String.join("; ", screenControls.getOrDefault(sn, List.of())),
                            n.field("plain")));
                }
            }
        }

        if (fixFindings) {
            int fIdx = 1;
            if (baseSnap.lenses() != null) {
                for (AnalyzeModel.FocusLens l : baseSnap.lenses()) {
                    if (l.recommendations() == null) continue;
                    for (AnalyzeModel.LensRecommendation r : l.recommendations()) {
                        fixes.add(new RebuildSpec.HardeningFix(
                                String.format(Locale.ROOT, "FIX-%02d", fIdx++),
                                "high", r.title() + ": " + r.currentState(),
                                r.proposal(),
                                "Add automated regression test covering " + r.title(),
                                r.grounds() == null ? List.of() : r.grounds()));
                    }
                }
            }
            if (baseSnap.notes() != null) {
                for (AnalyzeModel.AnalysisNote n : baseSnap.notes()) {
                    if (!"finding".equals(n.type())) continue;
                    String sev = n.field("severity").toLowerCase(Locale.ROOT);
                    if (!"critical".equals(sev) && !"high".equals(sev)) continue;
                    if (fixes.size() >= 25) break;
                    fixes.add(new RebuildSpec.HardeningFix(
                            String.format(Locale.ROOT, "FIX-%02d", fIdx++),
                            sev, "[" + n.field("on") + "] " + n.field("says"),
                            "Eliminate this defect during clean-room implementation (" + n.field("because") + ")",
                            "Write unit/integration test asserting the defect cannot reproduce.",
                            n.grounds() == null ? List.of() : n.grounds()));
                }
            }
        }

        List<RebuildSpec.ApiContract> apis = new ArrayList<>();
        for (RebuildSpec.ResolvedEndpoint ep : surface.endpoints()) {
            apis.add(new RebuildSpec.ApiContract(
                    ep.method(), ep.fullPath(), ep.authHint(), ep.mountChain(),
                    "See source handler", "See source handler", "",
                    List.of(new AnalyzeModel.Ground(ep.repoId(), ep.file(), ep.line(), ep.line(), ep.detail(), null, null, true, false))));
        }
        List<RebuildSpec.CliContract> clis = new ArrayList<>();
        for (RebuildSpec.CliCommandRecord c : surface.cliCommands()) {
            clis.add(new RebuildSpec.CliContract(
                    c.command(), String.join(", ", c.options()), c.description(), "",
                    List.of(new AnalyzeModel.Ground(c.repoId(), c.file(), c.line(), c.line(), c.command(), null, null, true, false))));
        }
        List<RebuildSpec.PersistenceModel> models = new ArrayList<>();
        for (RebuildSpec.DataSchemaRecord s : surface.schemas()) {
            models.add(new RebuildSpec.PersistenceModel(
                    s.name(), s.kind(), s.storageHint(), String.join("; ", s.fields()), "",
                    List.of(new AnalyzeModel.Ground(s.repoId(), s.file(), s.line(), s.line(), s.name(), null, null, true, false))));
        }

        List<String> modList = new ArrayList<>();
        if (baseSnap.staticModules() != null) {
            for (AnalyzeModel.StaticModule m : baseSnap.staticModules()) {
                if (!m.outside()) modList.add(m.name() + " (" + m.kind() + ", " + m.lines() + " LOC)");
            }
        }

        RebuildSpec.TargetArchitecture ta = new RebuildSpec.TargetArchitecture(
                targetStack,
                "Deterministic clean-room baseline built from static surface extraction and saved analysis notes. Run `codezaiku analyze spec --depth standard` for full LLM-synthesized DTO schemas and tailored acceptance oracles.",
                modList, invariants, List.of());

        List<RebuildSpec.BuildMilestone> milestones = buildBaselineMilestones(baseSnap, surface, fixes);
        List<String> caveats = new ArrayList<>(topologyCaveats);
        caveats.add("Generated in deterministic $0 static mode — run `codezaiku analyze spec` with an LLM model for full field-level request/response schemas and tailored clean-room requirements.");

        return new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION,
                baseSnap.manifest().workspaceId(),
                baseSnap.manifest().workspaceName(),
                baseSnap.manifest().snapshotId(),
                System.currentTimeMillis(),
                "static-deterministic",
                targetStack,
                scope.isBlank() ? null : scope,
                fixFindings,
                null,
                0.0,
                durSecs,
                includedLenses,
                0,
                0,
                brief,
                surface,
                null,
                apis,
                clis,
                uis,
                models,
                List.of(),
                List.of(),
                fixes,
                ta,
                milestones,
                caveats
        );
    }

    private static Path persistSpec(AnalyzeModel.AnalysisSnapshot baseSnap, RebuildSpec.SpecDocument doc) throws IOException {
        String md = RebuildSpec.renderMarkdown(doc);
        Map<String, String> milestoneFiles = RebuildSpec.renderMilestoneFiles(doc);
        return AnalysisStore.saveRebuildSpec(
                baseSnap.manifest().workspaceId(),
                baseSnap.manifest().snapshotId(),
                doc, md, milestoneFiles);
    }

    /** Writes master spec + per-milestone bundle to a user-chosen file or directory (refusing symlinks). */
    public static Path writeUserOutput(Path target, String format, RebuildSpec.SpecDocument doc) throws IOException {
        String md = RebuildSpec.renderMarkdown(doc);
        String json = AnalyzeModel.JSON.writeValueAsString(doc);
        Map<String, String> milestones = RebuildSpec.renderMilestoneFiles(doc);
        String name = target.getFileName() == null ? "" : target.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean isDirTarget = AnalysisStore.isExistingDir(target) || (!name.endsWith(".md") && !name.endsWith(".json"));

        if (isDirTarget) {
            Path mdPath = target.resolve("REBUILD_SPEC.md");
            AnalysisStore.writeUserExport(mdPath, md);
            AnalysisStore.writeUserExport(target.resolve("rebuild-spec.json"), json);
            for (Map.Entry<String, String> e : milestones.entrySet()) {
                AnalysisStore.writeUserExport(target.resolve("milestones").resolve(e.getKey()), e.getValue());
            }
            return mdPath;
        }
        String content = ("json".equals(format) || name.endsWith(".json")) ? json : md;
        AnalysisStore.writeUserExport(target, content);
        if (!milestones.isEmpty() && target.getParent() != null && !"json".equals(format) && !name.endsWith(".json")) {
            Path msDir = target.getParent().resolve("milestones");
            for (Map.Entry<String, String> e : milestones.entrySet()) {
                AnalysisStore.writeUserExport(msDir.resolve(e.getKey()), e.getValue());
            }
        }
        return target;
    }

    // ── Prompt Context Builders & File Selection ─────────────────────────────

    private static String buildBaseDigest(AnalyzeModel.AnalysisSnapshot snap) {
        StringBuilder sb = new StringBuilder(6_000);
        sb.append("Workspace: ").append(snap.manifest().workspaceName())
          .append(" (depth=").append(snap.manifest().depth()).append(", repos=").append(snap.repos().size()).append(")\n");
        for (AnalyzeModel.RepoRef r : snap.repos()) {
            sb.append("  Repo: ").append(r.id()).append(" (").append(r.name()).append(")\n");
        }
        if (snap.staticModules() != null) {
            sb.append("Modules (").append(snap.staticModules().size()).append("):\n");
            for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                if (m.outside()) continue;
                sb.append("  - ").append(m.name()).append(" [").append(m.kind()).append(", ").append(m.lines()).append(" LOC]\n");
            }
        }
        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if ("brief".equals(n.type())) {
                    sb.append("Base Brief: ").append(n.field("text")).append('\n');
                    break;
                }
            }
            int invCount = 0;
            sb.append("Key A8 Invariants & A2 Contracts from Base Reading:\n");
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if (!"answer".equals(n.type())) continue;
                String q = n.field("q").toUpperCase(Locale.ROOT);
                if (("A8".equals(q) || "A2".equals(q) || "A3".equals(q)) && invCount < 30) {
                    String txt = n.field("says");
                    if (txt.length() > 220) txt = txt.substring(0, 219) + "…";
                    sb.append("  - [").append(n.field("on")).append(' ').append(q).append("] ").append(txt).append('\n');
                    invCount++;
                }
            }
        }
        return AnalysisReader.capLines(sb.toString(), 18_000);
    }

    private static String formatSurfaceForPass1(RebuildSpec.DeterministicSurface s, AnalyzeModel.AnalysisSnapshot snap) {
        StringBuilder sb = new StringBuilder(12_000);
        sb.append("Resolved HTTP Endpoints (").append(s.endpoints().size()).append("):\n");
        for (RebuildSpec.ResolvedEndpoint ep : s.endpoints()) {
            sb.append("  ").append(ep.method()).append(' ').append(ep.fullPath())
              .append(" [auth=").append(ep.authHint()).append("] @ ")
              .append(ep.repoId()).append(':').append(ep.file()).append(':').append(ep.line())
              .append(" (").append(ep.mountChain()).append(")\n");
        }
        if (!s.cliCommands().isEmpty()) {
            sb.append("\nCLI Commands (").append(s.cliCommands().size()).append("):\n");
            for (RebuildSpec.CliCommandRecord c : s.cliCommands()) {
                sb.append("  - ").append(c.command()).append(" @ ").append(c.repoId()).append(':').append(c.file()).append(':').append(c.line());
                if (!c.description().isBlank()) sb.append(" — ").append(c.description());
                if (!c.options().isEmpty()) sb.append(" opts=").append(c.options());
                sb.append('\n');
            }
        }
        if (snap.notes() != null) {
            List<AnalyzeModel.AnalysisNote> screens = snap.notes().stream().filter(n -> "screen".equals(n.type())).toList();
            if (!screens.isEmpty()) {
                sb.append("\nUI/API Screens from Base Reading (").append(screens.size()).append("):\n");
                for (int i = 0; i < Math.min(40, screens.size()); i++) {
                    AnalyzeModel.AnalysisNote sc = screens.get(i);
                    sb.append("  - ").append(sc.field("name")).append(" @ ").append(sc.field("on"))
                      .append(": ").append(sc.field("plain")).append('\n');
                }
            }
        }
        return AnalysisReader.capLines(sb.toString(), 28_000);
    }

    private static String formatSchemasAndTemplatesForPass2(RebuildSpec.DeterministicSurface s) {
        StringBuilder sb = new StringBuilder(12_000);
        sb.append("Extracted Data Models, DTOs & Persistence Stores (").append(s.schemas().size()).append("):\n");
        for (int i = 0; i < Math.min(90, s.schemas().size()); i++) {
            RebuildSpec.DataSchemaRecord d = s.schemas().get(i);
            sb.append("  - ").append(d.name()).append(" [").append(d.kind()).append("] @ ")
              .append(d.repoId()).append(':').append(d.file()).append(':').append(d.line());
            if (!d.fields().isEmpty()) sb.append(" { ").append(String.join("; ", d.fields())).append(" }");
            sb.append('\n');
        }
        if (!s.templates().isEmpty()) {
            sb.append("\nTemplates & Infra Configs (").append(s.templates().size()).append("):\n");
            for (RebuildSpec.TemplateArtifact t : s.templates()) {
                sb.append("  - ").append(t.repoId()).append(':').append(t.path()).append(" [").append(t.kind())
                  .append(", ").append(t.lines()).append(" lines]");
                if (!t.placeholders().isEmpty()) sb.append(" vars=").append(t.placeholders());
                sb.append('\n');
            }
        }
        if (!s.envVars().isEmpty()) {
            sb.append("\nEnvironment Variables (").append(s.envVars().size()).append("):\n");
            for (int i = 0; i < Math.min(80, s.envVars().size()); i++) {
                RebuildSpec.EnvVarContract ev = s.envVars().get(i);
                sb.append("  - ").append(ev.name()).append(" @ ").append(ev.repoId()).append(':').append(ev.file())
                  .append(':').append(ev.line()).append(" — ").append(ev.defaultHint()).append('\n');
            }
        }
        return AnalysisReader.capLines(sb.toString(), 28_000);
    }

    private static String formatFindingsAndLensesForPass2(AnalyzeModel.AnalysisSnapshot snap, boolean fixFindings) {
        StringBuilder sb = new StringBuilder(8_000);
        if (snap.lenses() != null && !snap.lenses().isEmpty()) {
            sb.append("Saved Focus Lenses:\n");
            for (AnalyzeModel.FocusLens l : snap.lenses()) {
                sb.append("  Lens [").append(l.slug()).append("] ").append(l.title()).append(": ").append(l.summary()).append('\n');
                if (l.recommendations() != null) {
                    for (AnalyzeModel.LensRecommendation r : l.recommendations()) {
                        sb.append("    REC #").append(r.priority()).append(" ").append(r.title())
                          .append(" -> ").append(r.proposal()).append('\n');
                    }
                }
                if (l.findings() != null) {
                    for (AnalyzeModel.AnalysisNote f : l.findings()) {
                        sb.append("    LENS FINDING [").append(f.field("on")).append("] ").append(f.field("says")).append('\n');
                    }
                }
            }
        }
        if (snap.notes() != null) {
            sb.append("\nTop Confirmed / High-Severity Base Findings (fixFindings=").append(fixFindings).append("):\n");
            List<AnalyzeModel.AnalysisNote> top = snap.notes().stream()
                    .filter(n -> "finding".equals(n.type()))
                    .filter(n -> {
                        String sev = n.field("severity").toLowerCase(Locale.ROOT);
                        boolean confirmed = n.secondLook() != null && "confirmed".equals(n.secondLook().verdict());
                        return confirmed || "critical".equals(sev) || "high".equals(sev);
                    })
                    .sorted(Comparator.comparingInt(n -> n.intField("top") == null ? 999 : n.intField("top")))
                    .limit(28)
                    .toList();
            for (AnalyzeModel.AnalysisNote f : top) {
                String loc = (f.grounds() != null && !f.grounds().isEmpty())
                        ? f.grounds().get(0).file() + ":" + f.grounds().get(0).from() : "";
                sb.append("  - [").append(f.field("severity")).append(" | ").append(f.field("on")).append(" | ").append(loc)
                  .append("] ").append(f.field("says")).append('\n');
            }
        }
        return AnalysisReader.capLines(sb.toString(), 20_000);
    }

    private static String buildFlowsAndModulesDigest(AnalyzeModel.AnalysisSnapshot snap, List<String> topologyCaveats) {
        StringBuilder sb = new StringBuilder(8_000);
        if (snap.notes() != null) {
            List<AnalyzeModel.AnalysisNote> flows = snap.notes().stream().filter(n -> "flow".equals(n.type())).toList();
            if (!flows.isEmpty()) {
                sb.append("End-to-End Product Flows:\n");
                for (AnalyzeModel.AnalysisNote fl : flows) {
                    sb.append("  - ").append(fl.field("name")).append(": ").append(fl.field("plain"))
                      .append(" (ends: ").append(fl.field("ends")).append(")\n");
                }
            }
        }
        if (snap.staticEdges() != null && !snap.staticEdges().isEmpty()) {
            sb.append("\nTop Module Dependencies:\n");
            for (int i = 0; i < Math.min(50, snap.staticEdges().size()); i++) {
                AnalyzeModel.StaticEdge e = snap.staticEdges().get(i);
                sb.append("  - ").append(e.from()).append(" -> ").append(e.to()).append(" (").append(e.kind()).append(")\n");
            }
        }
        if (!topologyCaveats.isEmpty()) {
            sb.append("\nCross-Repo Topology Caveats:\n");
            for (String c : topologyCaveats) sb.append("  - ").append(c).append('\n');
        }
        return AnalysisReader.capLines(sb.toString(), 18_000);
    }

    /**
     * Compact per-section Pass 1 digest for Pass 3 so large route/UI tables never starve downstream sections.
     */
    static String buildPass1DigestForPass3(ObjectNode pass1) {
        if (pass1 == null) return "{}";
        StringBuilder sb = new StringBuilder(16_384);
        JsonNode env = pass1.path("protocolEnvelope");
        if (env.isObject()) {
            sb.append("Protocol Envelope:\n");
            sb.append(AnalysisReader.capLines(env.toPrettyString(), 6_000)).append("\n\n");
        }
        JsonNode apis = pass1.path("apiContracts");
        if (apis.isArray() && !apis.isEmpty()) {
            StringBuilder ab = new StringBuilder();
            ab.append("API Contracts (").append(apis.size()).append("):\n");
            for (JsonNode a : apis) {
                ab.append("- ").append(a.path("method").asText("ANY")).append(' ').append(a.path("path").asText(""))
                  .append(" [").append(a.path("auth").asText("")).append("]: ")
                  .append(truncateOneLine(a.path("summary").asText(""), 140)).append('\n');
            }
            sb.append(AnalysisReader.capLines(ab.toString(), 20_000)).append('\n');
        }
        JsonNode clis = pass1.path("cliContracts");
        if (clis.isArray() && !clis.isEmpty()) {
            StringBuilder cb = new StringBuilder();
            cb.append("CLI Contracts (").append(clis.size()).append("):\n");
            for (JsonNode c : clis) {
                cb.append("- ").append(c.path("command").asText("")).append(" (").append(truncateOneLine(c.path("flags").asText(""), 80))
                  .append("): ").append(truncateOneLine(c.path("behavior").asText(""), 140)).append('\n');
            }
            sb.append(AnalysisReader.capLines(cb.toString(), 4_000)).append('\n');
        }
        JsonNode uis = pass1.path("uiSurfaces");
        if (uis.isArray() && !uis.isEmpty()) {
            StringBuilder ub = new StringBuilder();
            ub.append("UI Surfaces (").append(uis.size()).append("):\n");
            for (JsonNode u : uis) {
                ub.append("- ").append(u.path("name").asText("")).append(" [").append(u.path("routeOrArea").asText(""))
                  .append("]: ").append(truncateOneLine(u.path("summary").asText(""), 140)).append('\n');
            }
            sb.append(AnalysisReader.capLines(ub.toString(), 8_000)).append('\n');
        }
        return sb.toString();
    }

    /**
     * Compact per-section Pass 2 digest for Pass 3 so large persistence/template arrays NEVER truncate
     * {@code hardeningFixes} (which lives at the end of Pass 2 JSON).
     */
    static String buildPass2DigestForPass3(ObjectNode pass2) {
        if (pass2 == null) return "{}";
        StringBuilder sb = new StringBuilder(24_576);
        String exec = AnalysisReader.extractRichText(pass2.path("executiveSummary"));
        if (!exec.isBlank()) {
            sb.append("Executive Summary: ").append(truncateOneLine(exec, 800)).append("\n\n");
        }
        JsonNode arch = pass2.path("targetArchitecture");
        if (arch.isObject()) {
            sb.append("Target Architecture:\n");
            sb.append(AnalysisReader.capLines(arch.toPrettyString(), 10_000)).append("\n\n");
        }
        JsonNode models = pass2.path("persistenceModels");
        if (models.isArray() && !models.isEmpty()) {
            StringBuilder mb = new StringBuilder();
            mb.append("Persistence Models (").append(models.size()).append("):\n");
            for (JsonNode m : models) {
                mb.append("- ").append(m.path("name").asText("")).append(" (").append(m.path("storeType").asText(""))
                  .append("): ").append(truncateOneLine(m.path("purpose").asText(""), 140)).append('\n');
            }
            sb.append(AnalysisReader.capLines(mb.toString(), 10_000)).append('\n');
        }
        JsonNode tmpls = pass2.path("runtimeTemplates");
        if (tmpls.isArray() && !tmpls.isEmpty()) {
            StringBuilder tb = new StringBuilder();
            tb.append("Runtime Templates (").append(tmpls.size()).append("):\n");
            for (JsonNode t : tmpls) {
                tb.append("- ").append(t.path("name").asText("")).append(" [").append(t.path("kind").asText(""))
                  .append("]: ").append(truncateOneLine(t.path("behavior").asText(""), 140)).append('\n');
            }
            sb.append(AnalysisReader.capLines(tb.toString(), 6_000)).append('\n');
        }
        JsonNode fixes = pass2.path("hardeningFixes");
        if (fixes.isArray() && !fixes.isEmpty()) {
            StringBuilder fb = new StringBuilder();
            fb.append("Hardening Fixes to assign across milestones by EXACT ID (").append(fixes.size()).append("):\n");
            for (JsonNode f : fixes) {
                fb.append("- ").append(f.path("id").asText("FIX")).append(" [").append(f.path("severity").asText("high")).append("] ")
                  .append(truncateOneLine(f.path("legacyFlaw").asText(""), 160))
                  .append(" -> ").append(truncateOneLine(f.path("cleanRoomRequirement").asText(""), 180)).append('\n');
            }
            sb.append(AnalysisReader.capLines(fb.toString(), 22_000)).append('\n');
        }
        return sb.toString();
    }

    private static String truncateOneLine(String s, int max) {
        if (s == null || s.isBlank()) return "";
        String clean = s.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, max - 1) + "…";
    }

    private static List<String[]> selectPass1Files(
            RebuildSpec.DeterministicSurface s, AnalyzeModel.AnalysisSnapshot snap, String scope) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<String[]> files = new ArrayList<>();
        // Prioritize route files, app entrypoint, API status/envelope, and CLI command files
        for (RebuildSpec.ResolvedEndpoint ep : s.endpoints()) {
            addIfNew(seen, files, ep.repoId(), ep.file());
        }
        for (RebuildSpec.CliCommandRecord c : s.cliCommands()) {
            addIfNew(seen, files, c.repoId(), c.file());
        }
        addMatchingModuleFiles(snap, seen, files, List.of("app.", "server.", "main.", "router", "route", "api", "status", "cli", "command", "inject", "auth"), scope);
        return files;
    }

    private static List<String[]> selectPass2Files(
            RebuildSpec.DeterministicSurface s, AnalyzeModel.AnalysisSnapshot snap, String scope) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<String[]> files = new ArrayList<>();
        for (RebuildSpec.TemplateArtifact t : s.templates()) {
            addIfNew(seen, files, t.repoId(), t.path());
        }
        for (RebuildSpec.DataSchemaRecord d : s.schemas()) {
            if ("file-store".equals(d.kind()) || "sql-table".equals(d.kind()) || "prisma-model".equals(d.kind())
                    || "ts-interface".equals(d.kind()) || "java-record".equals(d.kind()) || "python-model".equals(d.kind())) {
                addIfNew(seen, files, d.repoId(), d.file());
            }
        }
        addMatchingModuleFiles(snap, seen, files, List.of("datastore", "store", "db", "model", "schema", "auth", "encrypt", "docker", "nginx", "env", "config", "backup", "install"), scope);
        return files;
    }

    private static void addMatchingModuleFiles(
            AnalyzeModel.AnalysisSnapshot snap,
            Set<String> seen,
            List<String[]> out,
            List<String> keywords,
            String scope) {
        if (snap.staticModules() == null) return;
        String scopeLow = scope == null ? "" : scope.toLowerCase(Locale.ROOT);
        for (AnalyzeModel.StaticModule m : snap.staticModules()) {
            if (m.outside() || m.files() == null) continue;
            for (String f : m.files()) {
                String rel = f.startsWith(m.repoId() + ":") ? f.substring(m.repoId().length() + 1) : f;
                String low = rel.toLowerCase(Locale.ROOT);
                boolean hit = !scopeLow.isBlank() && low.contains(scopeLow);
                if (!hit) {
                    for (String kw : keywords) {
                        if (low.contains(kw)) { hit = true; break; }
                    }
                }
                if (hit) addIfNew(seen, out, m.repoId(), rel);
            }
        }
    }

    private static void addIfNew(Set<String> seen, List<String[]> out, String repoId, String rel) {
        if (repoId == null || rel == null || rel.isBlank()) return;
        if (seen.add(repoId + ":" + rel)) out.add(new String[]{repoId, rel});
    }

    private static String loadTargetedSource(Map<String, Path> repoRoots, List<String[]> files, int maxChars) {
        StringBuilder sb = new StringBuilder(Math.min(maxChars, 65_536));
        int included = 0;
        for (String[] pair : files) {
            if (sb.length() >= maxChars) break;
            Path root = repoRoots.get(pair[0]);
            if (root == null) continue;
            String raw;
            try {
                raw = Descent.textIn(root, root.resolve(pair[1]), 128 * 1024L);
            } catch (RuntimeException e) {
                continue;
            }
            if (raw == null || raw.isBlank()) continue;
            String redacted = AnalysisReader.neutralizeFences(Redactor.redact(raw, pair[1]).text());
            int cap = Math.min(MAX_SINGLE_FILE_CHARS, Math.max(2_000, maxChars - sb.length() - 256));
            String numbered = numberLines(redacted, cap);
            String block = "<<<SOURCE_FILE path=\"" + AnalysisReader.sanitizeOneLine(pair[0] + ":" + pair[1]) + "\">\n"
                    + numbered + "\n<<<END_SOURCE_FILE>>>\n\n";
            if (sb.length() + block.length() > maxChars && sb.length() > 0) continue;
            sb.append(block);
            included++;
        }
        if (included < files.size()) {
            sb.append("[... ").append(files.size() - included).append(" additional source file(s) omitted to fit spec prompt budget ...]\n");
        }
        return sb.toString();
    }

    private static String numberLines(String text, int charBudget) {
        String[] lines = text.split("\\R", -1);
        StringBuilder sb = new StringBuilder(Math.min(text.length() + lines.length * 6, charBudget + 128));
        for (int i = 0; i < lines.length; i++) {
            String row = (i + 1) + " | " + lines[i] + "\n";
            if (sb.length() + row.length() > charBudget) {
                sb.append("... [truncated after line ").append(i).append(" of ").append(lines.length).append("]\n");
                break;
            }
            sb.append(row);
        }
        return sb.toString();
    }

    private static ObjectNode callJsonWithEscalation(ModelRouter router, String prompt, int maxOut, double temp) {
        ModelRouter.LlmReply reply = router.call(ModelRouter.Seat.DEEP, QuestionCatalog.SYSTEM_PROMPT, prompt, maxOut, temp);
        ObjectNode parsed = AnalysisReader.parseJsonLenient(reply.text());
        if (parsed == null && reply.truncated() && router.assignment().deepEntry() != null && router.assignment().deepEntry().hosted()) {
            log.info("analyze spec call truncated before valid JSON; escalating once to {} max_tokens", HOSTED_ESCALATION_MAX_TOKENS);
            ModelRouter.LlmReply esc = router.call(ModelRouter.Seat.DEEP, QuestionCatalog.SYSTEM_PROMPT, prompt, HOSTED_ESCALATION_MAX_TOKENS, temp);
            parsed = AnalysisReader.parseJsonLenient(esc.text());
        }
        return parsed;
    }

    private static List<String> collectTopologyCaveats(AnalyzeModel.AnalysisSnapshot snap) {
        List<String> out = new ArrayList<>();
        try {
            ProductTopology.TopologyReport report = AnalysisStore.evaluateTopology();
            if (snap.repos() != null) {
                Set<String> keys = new LinkedHashSet<>();
                for (AnalyzeModel.RepoRef r : snap.repos()) keys.add(ProductTopology.repoKeyFor(r));
                for (AnalyzeModel.ProductCluster pc : report.products()) {
                    boolean overlaps = pc.repoKeys().stream().anyMatch(keys::contains);
                    if (!overlaps || pc.missingRepos() == null) continue;
                    for (AnalyzeModel.MissingRepoCandidate m : pc.missingRepos()) {
                        if (m.ignored()) continue;
                        String hint = m.remoteUrlCandidate() != null ? " (" + m.remoteUrlCandidate() + ")"
                                : (m.localPathCandidate() != null ? " (" + m.localPathCandidate() + ")" : "");
                        out.add("Missing companion repository '" + m.name() + "'" + hint + " referenced by "
                                + String.join(", ", m.referencedBy()) + " was not present in this snapshot.");
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    // ── JSON Parsing Helpers ─────────────────────────────────────────────────

    private static RebuildSpec.ProtocolEnvelope parseEnvelope(JsonNode n) {
        if (n == null || !n.isObject()) return null;
        return new RebuildSpec.ProtocolEnvelope(
                n.path("authMechanism").asText(""),
                n.path("responseEnvelope").asText(""),
                n.path("errorConventions").asText(""),
                n.path("liveEventsProtocol").asText(""),
                n.path("concurrencyRules").asText(""));
    }

    private static List<RebuildSpec.ApiContract> parseApiContracts(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.ApiContract> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String path = n.path("path").asText("").strip();
            if (path.isBlank()) continue;
            out.add(new RebuildSpec.ApiContract(
                    n.path("method").asText("ANY").toUpperCase(Locale.ROOT),
                    path,
                    n.path("auth").asText(""),
                    n.path("summary").asText(""),
                    n.path("requestSchema").asText(""),
                    n.path("responseSchema").asText(""),
                    n.path("errorCases").asText(""),
                    AnalysisReader.parseGrounds(n.path("grounds"))));
        }
        return out;
    }

    private static List<RebuildSpec.CliContract> parseCliContracts(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.CliContract> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String cmd = n.path("command").asText("").strip();
            if (cmd.isBlank()) continue;
            out.add(new RebuildSpec.CliContract(
                    cmd, n.path("flags").asText(""), n.path("behavior").asText(""), n.path("exitCodes").asText(""),
                    AnalysisReader.parseGrounds(n.path("grounds"))));
        }
        return out;
    }

    private static List<RebuildSpec.UiSurfaceContract> parseUiSurfaces(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.UiSurfaceContract> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String sc = n.path("screen").asText("").strip();
            if (sc.isBlank()) continue;
            out.add(new RebuildSpec.UiSurfaceContract(
                    sc, n.path("routeOrEntry").asText(""), n.path("dataDisplayed").asText(""),
                    n.path("actions").asText(""), n.path("stateNotes").asText("")));
        }
        return out;
    }

    private static RebuildSpec.TargetArchitecture parseTargetArch(JsonNode n, String fallbackStack) {
        if (n == null || !n.isObject()) return new RebuildSpec.TargetArchitecture(fallbackStack, "", List.of(), List.of(), List.of());
        return new RebuildSpec.TargetArchitecture(
                n.path("targetStack").asText(fallbackStack),
                n.path("summary").asText(""),
                strList(n.path("targetModules")),
                strList(n.path("coreInvariants")),
                strList(n.path("nonGoals")));
    }

    private static List<RebuildSpec.PersistenceModel> parsePersistenceModels(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.PersistenceModel> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String name = n.path("name").asText("").strip();
            if (name.isBlank()) continue;
            out.add(new RebuildSpec.PersistenceModel(
                    name, n.path("storeType").asText(""), n.path("purpose").asText(""),
                    n.path("fieldsAndTypes").asText(""), n.path("invariants").asText(""),
                    AnalysisReader.parseGrounds(n.path("grounds"))));
        }
        return out;
    }

    private static List<RebuildSpec.RuntimeTemplateContract> parseRuntimeTemplates(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.RuntimeTemplateContract> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String name = n.path("name").asText("").strip();
            if (name.isBlank()) continue;
            out.add(new RebuildSpec.RuntimeTemplateContract(
                    name, n.path("kind").asText(""), n.path("inputs").asText(""), n.path("behavior").asText(""),
                    AnalysisReader.parseGrounds(n.path("grounds"))));
        }
        return out;
    }

    private static List<RebuildSpec.ExternalBoundary> parseExternalBoundaries(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.ExternalBoundary> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String sys = n.path("system").asText("").strip();
            if (sys.isBlank()) continue;
            out.add(new RebuildSpec.ExternalBoundary(
                    sys, n.path("protocol").asText(""), n.path("direction").asText(""),
                    n.path("failurePolicy").asText(""), n.path("securityNotes").asText("")));
        }
        return out;
    }

    private static List<RebuildSpec.HardeningFix> parseHardeningFixes(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.HardeningFix> out = new ArrayList<>();
        int idx = 1;
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String flaw = n.path("legacyFlaw").asText("").strip();
            String req = n.path("cleanRoomRequirement").asText("").strip();
            if (flaw.isBlank() && req.isBlank()) continue;
            out.add(new RebuildSpec.HardeningFix(
                    n.path("id").asText(String.format(Locale.ROOT, "FIX-%02d", idx++)),
                    AnalysisReader.normalizeFindingSeverity(n.path("severity").asText("high")),
                    flaw, req, n.path("verificationTest").asText(""),
                    AnalysisReader.parseGrounds(n.path("grounds"))));
        }
        return out;
    }

    private static List<RebuildSpec.BuildMilestone> parseMilestones(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<RebuildSpec.BuildMilestone> out = new ArrayList<>();
        int idx = 1;
        for (JsonNode n : arr) {
            if (!n.isObject()) continue;
            String title = n.path("title").asText("").strip();
            if (title.isBlank()) continue;
            String id = n.path("id").asText("M" + idx);
            String slug = n.path("slug").asText("");
            if (slug.isBlank()) slug = AnalysisStore.slugify(title);
            out.add(new RebuildSpec.BuildMilestone(
                    id, slug, title,
                    strList(n.path("dependsOn")),
                    n.path("goal").asText(""),
                    strList(n.path("targetModules")),
                    strList(n.path("contractsCovered")),
                    strList(n.path("hardeningIncluded")),
                    strList(n.path("implementationSteps")),
                    strList(n.path("acceptanceTests")),
                    strList(n.path("doneCriteria")),
                    n.path("estimatedEffort").asText("")));
            idx++;
        }
        return out;
    }

    private static List<String> strList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String s = n.asText("").strip();
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }

    private static List<RebuildSpec.BuildMilestone> buildBaselineMilestones(
            AnalyzeModel.AnalysisSnapshot snap,
            RebuildSpec.DeterministicSurface s,
            List<RebuildSpec.HardeningFix> fixes) {
        List<RebuildSpec.BuildMilestone> out = new ArrayList<>();
        List<String> fixIds = fixes.stream().map(RebuildSpec.HardeningFix::id).limit(8).toList();
        out.add(new RebuildSpec.BuildMilestone(
                "M1", "core-models-and-persistence", "Scaffold project, configuration, and persistence models",
                List.of(), "Stand up target build/test harness, typed data models, and atomic state storage.",
                List.of("models", "store", "config"),
                List.of(s.schemas().size() + " extracted schemas", s.envVars().size() + " env var contracts"),
                List.of(),
                List.of("Initialize build & fast test suite", "Implement typed config loader and persistence store", "Add schema round-trip and atomic-write unit tests"),
                List.of("Unit tests verify schema serialization, validation, and atomic persistence rollback"),
                List.of("Project compiles cleanly and M1 persistence tests pass"), "Small (0.5-1d)"));
        out.add(new RebuildSpec.BuildMilestone(
                "M2", "auth-and-security-foundation", "Implement authentication, authorization, and clean-room security guards",
                List.of("M1"), "Enforce identity, token/session handling, and eliminate legacy security defects from day one.",
                List.of("auth", "security"),
                List.of("Auth middleware & credential lifecycle"),
                fixIds,
                List.of("Implement password/token/session primitives", "Enforce strict auth middleware on protected routes", "Implement clean-room hardening fixes"),
                List.of("Security tests verify rejected unauthenticated requests, token expiry/revocation, and fixed legacy flaws"),
                List.of("All auth & security regression tests pass"), "Medium (1-2d)"));
        out.add(new RebuildSpec.BuildMilestone(
                "M3", "core-domain-and-api-surface", "Implement core domain logic, runtime templates, and HTTP/RPC endpoints",
                List.of("M1", "M2"), "Expose the resolved API contracts backed by core domain services and templates.",
                List.of("services", "routes", "templates"),
                List.of(s.endpoints().size() + " resolved HTTP endpoints", s.templates().size() + " template/infra artifacts"),
                List.of(),
                List.of("Implement domain services and external runtime adapters", "Wire resolved HTTP routes and standard response/error envelopes", "Add contract integration tests per route family"),
                List.of("HTTP contract tests verify status codes, auth gates, and response shapes across all route groups"),
                List.of("All API contract tests pass"), "Large (3-5d)"));
        if (!s.cliCommands().isEmpty() || (snap.notes() != null && snap.notes().stream().anyMatch(n -> "screen".equals(n.type())))) {
            out.add(new RebuildSpec.BuildMilestone(
                    "M4", "cli-and-ui-clients", "Implement CLI commands and frontend UI surfaces",
                    List.of("M3"), "Build user-facing CLI and/or browser clients against the verified API contracts.",
                    List.of("cli", "frontend"),
                    List.of(s.cliCommands().size() + " CLI commands"),
                    List.of(),
                    List.of("Implement typed API client", "Build CLI subcommands and/or UI screens", "Add end-to-end smoke tests against live API"),
                    List.of("CLI and/or UI smoke tests complete core end-to-end user flows"),
                    List.of("End-to-end flow tests pass"), "Medium (2-4d)"));
        }
        return out;
    }

    // ── Deterministic QuoteSnapper Helpers ───────────────────────────────────

    private static List<AnalyzeModel.Ground> snapGroundList(
            List<AnalyzeModel.Ground> grounds, Map<String, Path> repoRoots, int[] stats) {
        if (grounds == null || grounds.isEmpty()) return List.of();
        AnalyzeModel.AnalysisNote carrier = new AnalyzeModel.AnalysisNote(
                "spec:g", "finding", null, AnalyzeModel.COMPACT_JSON.createObjectNode(), grounds, "medium", "llm", null);
        List<AnalyzeModel.AnalysisNote> snapped = QuoteSnapper.snapNotes(List.of(carrier), repoRoots, stats);
        return snapped.isEmpty() ? List.of() : snapped.get(0).grounds();
    }

    private static List<RebuildSpec.ApiContract> snapApiContracts(
            List<RebuildSpec.ApiContract> list, Map<String, Path> repoRoots, int[] stats) {
        List<RebuildSpec.ApiContract> out = new ArrayList<>(list.size());
        for (RebuildSpec.ApiContract c : list) {
            out.add(new RebuildSpec.ApiContract(c.method(), c.path(), c.auth(), c.summary(),
                    c.requestSchema(), c.responseSchema(), c.errorCases(), snapGroundList(c.grounds(), repoRoots, stats)));
        }
        return out;
    }

    private static List<RebuildSpec.CliContract> snapCliContracts(
            List<RebuildSpec.CliContract> list, Map<String, Path> repoRoots, int[] stats) {
        List<RebuildSpec.CliContract> out = new ArrayList<>(list.size());
        for (RebuildSpec.CliContract c : list) {
            out.add(new RebuildSpec.CliContract(c.command(), c.flags(), c.behavior(), c.exitCodes(),
                    snapGroundList(c.grounds(), repoRoots, stats)));
        }
        return out;
    }

    private static List<RebuildSpec.PersistenceModel> snapPersistenceModels(
            List<RebuildSpec.PersistenceModel> list, Map<String, Path> repoRoots, int[] stats) {
        List<RebuildSpec.PersistenceModel> out = new ArrayList<>(list.size());
        for (RebuildSpec.PersistenceModel m : list) {
            out.add(new RebuildSpec.PersistenceModel(m.name(), m.storeType(), m.purpose(), m.fieldsAndTypes(), m.invariants(),
                    snapGroundList(m.grounds(), repoRoots, stats)));
        }
        return out;
    }

    private static List<RebuildSpec.RuntimeTemplateContract> snapRuntimeTemplates(
            List<RebuildSpec.RuntimeTemplateContract> list, Map<String, Path> repoRoots, int[] stats) {
        List<RebuildSpec.RuntimeTemplateContract> out = new ArrayList<>(list.size());
        for (RebuildSpec.RuntimeTemplateContract t : list) {
            out.add(new RebuildSpec.RuntimeTemplateContract(t.name(), t.kind(), t.inputs(), t.behavior(),
                    snapGroundList(t.grounds(), repoRoots, stats)));
        }
        return out;
    }

    private static List<RebuildSpec.HardeningFix> snapHardeningFixes(
            List<RebuildSpec.HardeningFix> list, Map<String, Path> repoRoots, int[] stats) {
        List<RebuildSpec.HardeningFix> out = new ArrayList<>(list.size());
        for (RebuildSpec.HardeningFix f : list) {
            out.add(new RebuildSpec.HardeningFix(f.id(), f.severity(), f.legacyFlaw(), f.cleanRoomRequirement(), f.verificationTest(),
                    snapGroundList(f.grounds(), repoRoots, stats)));
        }
        return out;
    }
}
