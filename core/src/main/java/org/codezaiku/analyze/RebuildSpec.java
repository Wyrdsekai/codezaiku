package org.codezaiku.analyze;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable data contracts and Markdown renderers for CodeZaiku's Clean-Room Rebuild Specification
 * ({@code codezaiku analyze spec}, {@code --format spec}, and {@code --focus rebuild}).
 *
 * <p>Combines deterministic {@code $0} contract extraction ({@link RebuildContractExtractor}) with
 * grounded LLM synthesis over an existing {@link AnalyzeModel.AnalysisSnapshot} (plus any saved
 * Focus Lenses) to produce:
 * <ul>
 *   <li>A master {@code REBUILD_SPEC.md} + {@code rebuild-spec.json} suitable for clean-room rewrites,
 *       language/stack ports, or subsystem extractions.</li>
 *   <li>Self-contained dependency-ordered milestone prompts ({@code milestones/M01-*.md ...}) ready to
 *       feed directly into {@code codezaiku decompose <dir> @milestones/M01-*.md} or {@code codezaiku chat}.</li>
 * </ul>
 */
public final class RebuildSpec {

    private RebuildSpec() { }

    public static final String SPEC_VERSION = "0.5.0-spec-v1";
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    // ── Deterministic $0 Extracted Surface ───────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResolvedEndpoint(
            String repoId,
            String method,
            String fullPath,
            String rawPath,
            String authHint,
            String file,
            int line,
            String mountChain,
            String detail
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DataSchemaRecord(
            String repoId,
            String name,
            String kind,
            String file,
            int line,
            List<String> fields,
            String storageHint
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CliCommandRecord(
            String repoId,
            String command,
            String description,
            List<String> options,
            String file,
            int line
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TemplateArtifact(
            String repoId,
            String path,
            String kind,
            int lines,
            List<String> placeholders
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EnvVarContract(
            String repoId,
            String name,
            String defaultHint,
            String file,
            int line
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeterministicSurface(
            List<ResolvedEndpoint> endpoints,
            List<DataSchemaRecord> schemas,
            List<CliCommandRecord> cliCommands,
            List<TemplateArtifact> templates,
            List<EnvVarContract> envVars
    ) {
        public static DeterministicSurface empty() {
            return new DeterministicSurface(List.of(), List.of(), List.of(), List.of(), List.of());
        }
    }

    // ── Grounded LLM Rebuild Spec Contracts ──────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProtocolEnvelope(
            String authMechanism,
            String responseEnvelope,
            String errorConventions,
            String liveEventsProtocol,
            String concurrencyRules
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApiContract(
            String method,
            String path,
            String auth,
            String summary,
            String requestSchema,
            String responseSchema,
            String errorCases,
            List<AnalyzeModel.Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CliContract(
            String command,
            String flags,
            String behavior,
            String exitCodes,
            List<AnalyzeModel.Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UiSurfaceContract(
            String screen,
            String routeOrEntry,
            String dataDisplayed,
            String actions,
            String stateNotes
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PersistenceModel(
            String name,
            String storeType,
            String purpose,
            String fieldsAndTypes,
            String invariants,
            List<AnalyzeModel.Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuntimeTemplateContract(
            String name,
            String kind,
            String inputs,
            String behavior,
            List<AnalyzeModel.Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExternalBoundary(
            String system,
            String protocol,
            String direction,
            String failurePolicy,
            String securityNotes
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HardeningFix(
            String id,
            String severity,
            String legacyFlaw,
            String cleanRoomRequirement,
            String verificationTest,
            List<AnalyzeModel.Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TargetArchitecture(
            String targetStack,
            String summary,
            List<String> targetModules,
            List<String> coreInvariants,
            List<String> nonGoals
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BuildMilestone(
            String id,
            String slug,
            String title,
            List<String> dependsOn,
            String goal,
            List<String> targetModules,
            List<String> contractsCovered,
            List<String> hardeningIncluded,
            List<String> implementationSteps,
            List<String> acceptanceTests,
            List<String> doneCriteria,
            String estimatedEffort
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SpecDocument(
            String specVersion,
            String workspaceId,
            String workspaceName,
            String baseSnapshotId,
            long createdMs,
            String mode,
            String targetStack,
            String scope,
            boolean fixFindings,
            String modelUsed,
            double costUsd,
            long durationSecs,
            List<String> sourceLensesIncluded,
            int verifiedGrounds,
            int totalGrounds,
            String executiveSummary,
            DeterministicSurface extractedSurface,
            ProtocolEnvelope protocolEnvelope,
            List<ApiContract> apiContracts,
            List<CliContract> cliContracts,
            List<UiSurfaceContract> uiSurfaces,
            List<PersistenceModel> persistenceModels,
            List<RuntimeTemplateContract> runtimeTemplates,
            List<ExternalBoundary> externalBoundaries,
            List<HardeningFix> hardeningFixes,
            TargetArchitecture targetArchitecture,
            List<BuildMilestone> milestones,
            List<String> caveats
    ) { }

    // ── Markdown Renderers (Master REBUILD_SPEC.md + Per-Milestone @files) ───

    public static String milestoneFilename(int index1Based, BuildMilestone m) {
        String slug = AnalysisStore.slugify(m.slug() != null && !m.slug().isBlank() ? m.slug() : m.title());
        return String.format(Locale.ROOT, "M%02d-%s.md", index1Based, slug);
    }

    /** Renders the complete self-contained per-milestone files keyed by safe filename ({@code M01-*.md}). Pure. */
    public static Map<String, String> renderMilestoneFiles(SpecDocument spec) {
        Map<String, String> out = new LinkedHashMap<>();
        if (spec == null || spec.milestones() == null) return out;
        for (int i = 0; i < spec.milestones().size(); i++) {
            BuildMilestone m = spec.milestones().get(i);
            out.put(milestoneFilename(i + 1, m), renderMilestoneMarkdown(spec, m, i + 1, spec.milestones().size()));
        }
        return out;
    }

    /** Renders the master {@code REBUILD_SPEC.md} document ready for engineers or coding agents. Pure. */
    public static String renderMarkdown(SpecDocument spec) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("# Clean-Room Rebuild Specification — ").append(nz(spec.workspaceName(), "Product")).append("\n\n");
        sb.append("> Generated by `codezaiku analyze spec` on ").append(TS_FMT.format(Instant.ofEpochMilli(spec.createdMs())))
          .append(" from base snapshot `").append(nz(spec.baseSnapshotId(), "unknown")).append("`")
          .append(" · mode: **").append(nz(spec.mode(), "static")).append("**");
        if (spec.modelUsed() != null && !spec.modelUsed().isBlank()) {
            sb.append(" · model: `").append(spec.modelUsed()).append("`");
        }
        if (spec.costUsd() > 0.0001) {
            sb.append(String.format(Locale.ROOT, " · cost: $%.2f", spec.costUsd()));
        }
        if (spec.totalGrounds() > 0) {
            sb.append(" · verified citations: ").append(spec.verifiedGrounds()).append('/').append(spec.totalGrounds());
        }
        sb.append("\n\n");

        sb.append("- **Target stack:** ").append(nz(spec.targetStack(), "Preserve original stack (modernized)")).append('\n');
        if (spec.scope() != null && !spec.scope().isBlank()) {
            sb.append("- **Scope:** ").append(spec.scope()).append('\n');
        }
        sb.append("- **Bake in security/reliability fixes:** ").append(spec.fixFindings() ? "yes" : "no").append('\n');
        if (spec.sourceLensesIncluded() != null && !spec.sourceLensesIncluded().isEmpty()) {
            sb.append("- **Focus Lenses folded in:** ").append(String.join(", ", spec.sourceLensesIncluded())).append('\n');
        }
        sb.append('\n');

        if (spec.executiveSummary() != null && !spec.executiveSummary().isBlank()) {
            sb.append("## 1. Executive Summary\n\n").append(spec.executiveSummary().strip()).append("\n\n");
        }

        if (spec.targetArchitecture() != null) {
            TargetArchitecture ta = spec.targetArchitecture();
            sb.append("## 2. Target Architecture & Core Invariants\n\n");
            if (ta.summary() != null && !ta.summary().isBlank()) sb.append(ta.summary().strip()).append("\n\n");
            if (ta.targetModules() != null && !ta.targetModules().isEmpty()) {
                sb.append("### Target Module Layout\n\n");
                for (String mod : ta.targetModules()) sb.append("- ").append(mod).append('\n');
                sb.append('\n');
            }
            if (ta.coreInvariants() != null && !ta.coreInvariants().isEmpty()) {
                sb.append("### Non-Negotiable Invariants\n\n");
                for (String inv : ta.coreInvariants()) sb.append("- ").append(inv).append('\n');
                sb.append('\n');
            }
            if (ta.nonGoals() != null && !ta.nonGoals().isEmpty()) {
                sb.append("### Explicit Non-Goals\n\n");
                for (String ng : ta.nonGoals()) sb.append("- ").append(ng).append('\n');
                sb.append('\n');
            }
        }

        if (spec.protocolEnvelope() != null) {
            ProtocolEnvelope pe = spec.protocolEnvelope();
            sb.append("## 3. Protocol, Auth & Concurrency Envelope\n\n");
            appendKv(sb, "Authentication", pe.authMechanism());
            appendKv(sb, "Response envelope", pe.responseEnvelope());
            appendKv(sb, "Error conventions", pe.errorConventions());
            appendKv(sb, "Live events / streaming", pe.liveEventsProtocol());
            appendKv(sb, "Concurrency & locking", pe.concurrencyRules());
            sb.append('\n');
        }

        // API contracts (LLM enriched + deterministic resolved route table)
        sb.append("## 4. API, CLI & UI Surface Contracts\n\n");
        if (spec.apiContracts() != null && !spec.apiContracts().isEmpty()) {
            sb.append("### HTTP / RPC API Contracts (").append(spec.apiContracts().size()).append(")\n\n");
            sb.append("| Method | Path | Auth | Summary | Request | Response | Errors |\n");
            sb.append("|---|---|---|---|---|---|---|\n");
            for (ApiContract c : spec.apiContracts()) {
                sb.append("| `").append(cell(c.method())).append("` | `").append(cell(c.path())).append("` | ")
                  .append(cell(c.auth())).append(" | ").append(cell(c.summary())).append(" | ")
                  .append(cell(c.requestSchema())).append(" | ").append(cell(c.responseSchema())).append(" | ")
                  .append(cell(c.errorCases())).append(" |\n");
            }
            sb.append('\n');
        }
        DeterministicSurface ds = spec.extractedSurface();
        if (ds != null && ds.endpoints() != null && !ds.endpoints().isEmpty()) {
            sb.append("### Deterministic Resolved Route Inventory (").append(ds.endpoints().size()).append(")\n\n");
            sb.append("| Method | Full Path | Auth / Middleware | Source | Mount Chain |\n");
            sb.append("|---|---|---|---|---|\n");
            int cap = Math.min(200, ds.endpoints().size());
            for (int i = 0; i < cap; i++) {
                ResolvedEndpoint ep = ds.endpoints().get(i);
                sb.append("| `").append(cell(ep.method())).append("` | `").append(cell(ep.fullPath())).append("` | ")
                  .append(cell(ep.authHint())).append(" | `").append(cell(ep.repoId() + ":" + ep.file() + ":" + ep.line()))
                  .append("` | ").append(cell(ep.mountChain())).append(" |\n");
            }
            if (ds.endpoints().size() > cap) {
                sb.append("\n_... plus ").append(ds.endpoints().size() - cap).append(" additional routes in `rebuild-spec.json`._\n");
            }
            sb.append('\n');
        }

        if (spec.cliContracts() != null && !spec.cliContracts().isEmpty()) {
            sb.append("### CLI Command Contracts (").append(spec.cliContracts().size()).append(")\n\n");
            for (CliContract cc : spec.cliContracts()) {
                sb.append("- **`").append(nz(cc.command(), "cmd")).append("`**");
                if (cc.flags() != null && !cc.flags().isBlank()) sb.append(" — flags: `").append(cc.flags()).append("`");
                sb.append('\n');
                if (cc.behavior() != null && !cc.behavior().isBlank()) sb.append("  - Behavior: ").append(cc.behavior()).append('\n');
                if (cc.exitCodes() != null && !cc.exitCodes().isBlank()) sb.append("  - Exit codes: ").append(cc.exitCodes()).append('\n');
            }
            sb.append('\n');
        } else if (ds != null && ds.cliCommands() != null && !ds.cliCommands().isEmpty()) {
            sb.append("### CLI Commands Detected (").append(ds.cliCommands().size()).append(")\n\n");
            for (CliCommandRecord cc : ds.cliCommands()) {
                sb.append("- `").append(cc.command()).append("` (").append(cc.repoId()).append(':').append(cc.file()).append(':').append(cc.line()).append(")");
                if (cc.description() != null && !cc.description().isBlank()) sb.append(" — ").append(cc.description());
                if (cc.options() != null && !cc.options().isEmpty()) sb.append(" · options: `").append(String.join(", ", cc.options())).append("`");
                sb.append('\n');
            }
            sb.append('\n');
        }

        if (spec.uiSurfaces() != null && !spec.uiSurfaces().isEmpty()) {
            sb.append("### UI Screens & User Flows (").append(spec.uiSurfaces().size()).append(")\n\n");
            for (UiSurfaceContract ui : spec.uiSurfaces()) {
                sb.append("- **").append(nz(ui.screen(), "Screen")).append("**");
                if (ui.routeOrEntry() != null && !ui.routeOrEntry().isBlank()) sb.append(" (`").append(ui.routeOrEntry()).append("`)");
                sb.append('\n');
                if (ui.dataDisplayed() != null && !ui.dataDisplayed().isBlank()) sb.append("  - Displays: ").append(ui.dataDisplayed()).append('\n');
                if (ui.actions() != null && !ui.actions().isBlank()) sb.append("  - Actions: ").append(ui.actions()).append('\n');
                if (ui.stateNotes() != null && !ui.stateNotes().isBlank()) sb.append("  - State: ").append(ui.stateNotes()).append('\n');
            }
            sb.append('\n');
        }

        // Data models & persistence
        sb.append("## 5. Data Models, Persistence & Runtime Templates\n\n");
        if (spec.persistenceModels() != null && !spec.persistenceModels().isEmpty()) {
            sb.append("### Persistence & State Schemas (").append(spec.persistenceModels().size()).append(")\n\n");
            for (PersistenceModel pm : spec.persistenceModels()) {
                sb.append("#### ").append(nz(pm.name(), "Model")).append(" (`").append(nz(pm.storeType(), "store")).append("`)\n");
                if (pm.purpose() != null && !pm.purpose().isBlank()) sb.append("- **Purpose:** ").append(pm.purpose()).append('\n');
                if (pm.fieldsAndTypes() != null && !pm.fieldsAndTypes().isBlank()) sb.append("- **Schema:** `").append(pm.fieldsAndTypes()).append("`\n");
                if (pm.invariants() != null && !pm.invariants().isBlank()) sb.append("- **Invariants:** ").append(pm.invariants()).append('\n');
                appendGroundRefs(sb, pm.grounds());
                sb.append('\n');
            }
        }
        if (ds != null && ds.schemas() != null && !ds.schemas().isEmpty()) {
            sb.append("### Deterministic Extracted DTOs / Interfaces / Tables (").append(ds.schemas().size()).append(")\n\n");
            int cap = Math.min(80, ds.schemas().size());
            for (int i = 0; i < cap; i++) {
                DataSchemaRecord sr = ds.schemas().get(i);
                sb.append("- **").append(sr.name()).append("** [`").append(sr.kind()).append("`] (`")
                  .append(sr.repoId()).append(':').append(sr.file()).append(':').append(sr.line()).append("`)");
                if (sr.storageHint() != null && !sr.storageHint().isBlank()) sb.append(" — ").append(sr.storageHint());
                if (sr.fields() != null && !sr.fields().isEmpty()) {
                    sb.append("\n  - Fields: `").append(String.join("; ", sr.fields())).append("`");
                }
                sb.append('\n');
            }
            if (ds.schemas().size() > cap) {
                sb.append("\n_... plus ").append(ds.schemas().size() - cap).append(" additional schemas in `rebuild-spec.json`._\n");
            }
            sb.append('\n');
        }

        if (spec.runtimeTemplates() != null && !spec.runtimeTemplates().isEmpty()) {
            sb.append("### Runtime Templates & Infrastructure Choreography\n\n");
            for (RuntimeTemplateContract rt : spec.runtimeTemplates()) {
                sb.append("- **").append(nz(rt.name(), "Template")).append("** [`").append(nz(rt.kind(), "template")).append("`]\n");
                if (rt.inputs() != null && !rt.inputs().isBlank()) sb.append("  - Inputs: ").append(rt.inputs()).append('\n');
                if (rt.behavior() != null && !rt.behavior().isBlank()) sb.append("  - Behavior: ").append(rt.behavior()).append('\n');
                appendGroundRefs(sb, rt.grounds());
            }
            sb.append('\n');
        }
        if (ds != null && ds.templates() != null && !ds.templates().isEmpty()) {
            sb.append("### Template & Config Files Inventory (").append(ds.templates().size()).append(")\n\n");
            for (TemplateArtifact ta : ds.templates()) {
                sb.append("- `").append(ta.repoId()).append(':').append(ta.path()).append("` [`").append(ta.kind()).append("`, ").append(ta.lines()).append(" lines]");
                if (ta.placeholders() != null && !ta.placeholders().isEmpty()) {
                    sb.append(" — placeholders: `").append(String.join(", ", ta.placeholders())).append("`");
                }
                sb.append('\n');
            }
            sb.append('\n');
        }
        if (ds != null && ds.envVars() != null && !ds.envVars().isEmpty()) {
            sb.append("### Environment & Configuration Variables (").append(ds.envVars().size()).append(")\n\n");
            int cap = Math.min(80, ds.envVars().size());
            for (int i = 0; i < cap; i++) {
                EnvVarContract ev = ds.envVars().get(i);
                sb.append("- `").append(ev.name()).append("`");
                if (ev.defaultHint() != null && !ev.defaultHint().isBlank()) sb.append(" (default/context: `").append(ev.defaultHint()).append("`)");
                sb.append(" — `").append(ev.repoId()).append(':').append(ev.file()).append(':').append(ev.line()).append("`\n");
            }
            sb.append('\n');
        }

        if (spec.externalBoundaries() != null && !spec.externalBoundaries().isEmpty()) {
            sb.append("### External Runtime Boundaries\n\n");
            sb.append("| System | Protocol | Direction | Failure Policy | Security Notes |\n");
            sb.append("|---|---|---|---|---|\n");
            for (ExternalBoundary eb : spec.externalBoundaries()) {
                sb.append("| ").append(cell(eb.system())).append(" | ").append(cell(eb.protocol())).append(" | ")
                  .append(cell(eb.direction())).append(" | ").append(cell(eb.failurePolicy())).append(" | ")
                  .append(cell(eb.securityNotes())).append(" |\n");
            }
            sb.append('\n');
        }

        // Hardening & Modernization fixes baked into clean-room build
        if (spec.hardeningFixes() != null && !spec.hardeningFixes().isEmpty()) {
            sb.append("## 6. Security & Reliability Fixes Baked Into Rebuild (").append(spec.hardeningFixes().size()).append(")\n\n");
            sb.append("Do **not** reproduce these legacy defects in the new implementation:\n\n");
            for (HardeningFix hf : spec.hardeningFixes()) {
                sb.append("- **[`").append(nz(hf.id(), "FIX")).append("` · ").append(nz(hf.severity(), "high").toUpperCase(Locale.ROOT)).append("]** ")
                  .append(nz(hf.legacyFlaw(), "")).append('\n');
                if (hf.cleanRoomRequirement() != null && !hf.cleanRoomRequirement().isBlank()) {
                    sb.append("  - **Clean-room requirement:** ").append(hf.cleanRoomRequirement()).append('\n');
                }
                if (hf.verificationTest() != null && !hf.verificationTest().isBlank()) {
                    sb.append("  - **Verification oracle:** ").append(hf.verificationTest()).append('\n');
                }
                appendGroundRefs(sb, hf.grounds());
            }
            sb.append('\n');
        }

        // Phased build milestones + Mermaid DAG
        if (spec.milestones() != null && !spec.milestones().isEmpty()) {
            sb.append("## 7. Phased Build Milestones & Acceptance Oracles (").append(spec.milestones().size()).append(")\n\n");
            sb.append("Execute each milestone sequentially in a new repository using `codezaiku decompose <project> @milestones/<file>` or `codezaiku chat <project>`.\n\n");
            sb.append("```mermaid\nflowchart LR\n");
            for (BuildMilestone m : spec.milestones()) {
                String id = safeMermaidId(m.id());
                String label = (m.id() + ": " + nz(m.title(), "")).replace('"', '\'');
                sb.append("  ").append(id).append("[\"").append(label).append("\"]\n");
            }
            for (BuildMilestone m : spec.milestones()) {
                if (m.dependsOn() == null) continue;
                String toId = safeMermaidId(m.id());
                for (String dep : m.dependsOn()) {
                    if (dep != null && !dep.isBlank()) {
                        sb.append("  ").append(safeMermaidId(dep)).append(" --> ").append(toId).append('\n');
                    }
                }
            }
            sb.append("```\n\n");

            for (int i = 0; i < spec.milestones().size(); i++) {
                BuildMilestone m = spec.milestones().get(i);
                String fname = milestoneFilename(i + 1, m);
                sb.append("### ").append(nz(m.id(), "M" + (i + 1))).append(": ").append(nz(m.title(), "Milestone")).append('\n');
                sb.append("- **Milestone file:** `milestones/").append(fname).append("`");
                if (m.estimatedEffort() != null && !m.estimatedEffort().isBlank()) sb.append(" · **Effort:** ").append(m.estimatedEffort());
                if (m.dependsOn() != null && !m.dependsOn().isEmpty()) sb.append(" · **Depends on:** ").append(String.join(", ", m.dependsOn()));
                sb.append('\n');
                if (m.goal() != null && !m.goal().isBlank()) sb.append("- **Goal:** ").append(m.goal()).append('\n');
                if (m.targetModules() != null && !m.targetModules().isEmpty()) {
                    sb.append("- **Target modules:** ").append(String.join(", ", m.targetModules())).append('\n');
                }
                if (m.contractsCovered() != null && !m.contractsCovered().isEmpty()) {
                    sb.append("- **Contracts covered:** ").append(String.join("; ", m.contractsCovered())).append('\n');
                }
                if (m.hardeningIncluded() != null && !m.hardeningIncluded().isEmpty()) {
                    sb.append("- **Hardening fixes included:** ").append(String.join(", ", m.hardeningIncluded())).append('\n');
                }
                if (m.implementationSteps() != null && !m.implementationSteps().isEmpty()) {
                    sb.append("- **Implementation checklist:**\n");
                    for (String st : m.implementationSteps()) sb.append("  - [ ] ").append(st).append('\n');
                }
                if (m.acceptanceTests() != null && !m.acceptanceTests().isEmpty()) {
                    sb.append("- **Acceptance tests (executable oracle):**\n");
                    for (String t : m.acceptanceTests()) sb.append("  - ").append(t).append('\n');
                }
                if (m.doneCriteria() != null && !m.doneCriteria().isEmpty()) {
                    sb.append("- **Done criteria:** ").append(String.join("; ", m.doneCriteria())).append('\n');
                }
                sb.append("- **Run with CodeZaiku:** `codezaiku decompose <target-dir> @milestones/").append(fname).append("`\n\n");
            }
        }

        if (spec.caveats() != null && !spec.caveats().isEmpty()) {
            sb.append("## 8. Caveats & Missing Inputs\n\n");
            for (String c : spec.caveats()) sb.append("- ").append(c).append('\n');
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Renders a self-contained single-milestone task prompt consumable directly by {@code codezaiku decompose <dir> @file}. Pure. */
    public static String renderMilestoneMarkdown(SpecDocument spec, BuildMilestone m, int idx, int total) {
        StringBuilder sb = new StringBuilder(4_096);
        sb.append("# Milestone ").append(nz(m.id(), "M" + idx)).append(" (").append(idx).append('/').append(total).append("): ")
          .append(nz(m.title(), "Build Milestone")).append("\n\n");
        sb.append("You are implementing milestone **").append(nz(m.id(), "M" + idx)).append("** of a clean-room rebuild of **")
          .append(nz(spec.workspaceName(), "the target product")).append("**.\n\n");
        sb.append("- **Target stack:** ").append(nz(spec.targetStack(), "Preserve original stack (modernized)")).append('\n');
        if (m.dependsOn() != null && !m.dependsOn().isEmpty()) {
            sb.append("- **Prerequisites:** ").append(String.join(", ", m.dependsOn())).append('\n');
        }
        if (m.goal() != null && !m.goal().isBlank()) {
            sb.append("- **Goal:** ").append(m.goal()).append('\n');
        }
        sb.append('\n');

        if (spec.protocolEnvelope() != null) {
            ProtocolEnvelope pe = spec.protocolEnvelope();
            sb.append("## Shared Protocol & Auth Rules\n\n");
            appendKv(sb, "Auth", pe.authMechanism());
            appendKv(sb, "Envelope", pe.responseEnvelope());
            appendKv(sb, "Errors", pe.errorConventions());
            appendKv(sb, "Concurrency", pe.concurrencyRules());
            sb.append('\n');
        }

        if (spec.targetArchitecture() != null && spec.targetArchitecture().coreInvariants() != null
                && !spec.targetArchitecture().coreInvariants().isEmpty()) {
            sb.append("## Core Invariants\n\n");
            for (String inv : spec.targetArchitecture().coreInvariants()) sb.append("- ").append(inv).append('\n');
            sb.append('\n');
        }

        if (m.targetModules() != null && !m.targetModules().isEmpty()) {
            sb.append("## Modules to Create / Update\n\n");
            for (String mod : m.targetModules()) sb.append("- ").append(mod).append('\n');
            sb.append('\n');
        }

        if (m.contractsCovered() != null && !m.contractsCovered().isEmpty()) {
            sb.append("## Contracts Covered by This Milestone\n\n");
            for (String c : m.contractsCovered()) sb.append("- ").append(c).append('\n');
            sb.append('\n');
        }

        // Inline matching persistence models, DTO schemas, API/CLI contracts, templates, and hardening fixes
        // so the coding agent has exact field-level definitions on turn 1 without digging through rebuild-spec.json.
        Set<String> productTokens = workspaceNameTokens(spec.workspaceName());
        String milestoneSearchBlob = milestoneSearchBlob(m);
        List<PersistenceModel> matchedModels = matchPersistenceModels(spec.persistenceModels(), milestoneSearchBlob, productTokens);
        if (!matchedModels.isEmpty()) {
            sb.append("## Data & Persistence Schemas for This Milestone\n\n");
            for (PersistenceModel pm : matchedModels) {
                sb.append("- **").append(nz(pm.name(), "Model")).append("** (`").append(nz(pm.storeType(), "store")).append("`)");
                if (pm.purpose() != null && !pm.purpose().isBlank()) sb.append(" — ").append(pm.purpose());
                sb.append('\n');
                if (pm.fieldsAndTypes() != null && !pm.fieldsAndTypes().isBlank()) {
                    sb.append("  - Schema: `").append(pm.fieldsAndTypes()).append("`\n");
                }
                if (pm.invariants() != null && !pm.invariants().isBlank()) {
                    sb.append("  - Invariants: ").append(pm.invariants()).append('\n');
                }
            }
            sb.append('\n');
        }

        // Expand DTO search blob with matched persistence-model schema text so nested types (e.g. IAppVolume,
        // NetDataInfo, ProAlertConfig) referenced inside persistence models are inlined automatically.
        StringBuilder dtoBlob = new StringBuilder(milestoneSearchBlob);
        for (PersistenceModel pm : matchedModels) {
            if (pm.name() != null) dtoBlob.append(' ').append(pm.name().toLowerCase(Locale.ROOT));
            if (pm.fieldsAndTypes() != null) dtoBlob.append(' ').append(pm.fieldsAndTypes().toLowerCase(Locale.ROOT));
        }
        List<DataSchemaRecord> matchedDtos = matchExtractedSchemas(
                spec.extractedSurface() == null ? List.of() : spec.extractedSurface().schemas(), dtoBlob.toString());
        if (!matchedDtos.isEmpty()) {
            sb.append("## Reference DTO & Interface Field Definitions\n\n");
            for (DataSchemaRecord sr : matchedDtos) {
                sb.append("- **").append(sr.name()).append("** [`").append(sr.kind()).append("`] (`")
                  .append(sr.repoId()).append(':').append(sr.file()).append(':').append(sr.line()).append("`)");
                if (sr.fields() != null && !sr.fields().isEmpty()) {
                    sb.append(": `").append(String.join("; ", sr.fields())).append("`");
                }
                sb.append('\n');
            }
            sb.append('\n');
        }

        List<ApiContract> matchedApis = matchApiContracts(spec.apiContracts(), milestoneSearchBlob);
        if (!matchedApis.isEmpty()) {
            sb.append("## API Contracts for This Milestone\n\n");
            for (ApiContract c : matchedApis) {
                sb.append("- **`").append(nz(c.method(), "ANY")).append(' ').append(nz(c.path(), "")).append("`** [auth: ")
                  .append(nz(c.auth(), "check")).append("] — ").append(nz(c.summary(), "")).append('\n');
                if (c.requestSchema() != null && !c.requestSchema().isBlank()) sb.append("  - Request: ").append(c.requestSchema()).append('\n');
                if (c.responseSchema() != null && !c.responseSchema().isBlank()) sb.append("  - Response: ").append(c.responseSchema()).append('\n');
                if (c.errorCases() != null && !c.errorCases().isBlank()) sb.append("  - Errors: ").append(c.errorCases()).append('\n');
            }
            sb.append('\n');
        }

        List<CliContract> matchedClis = matchCliContracts(spec.cliContracts(), milestoneSearchBlob);
        if (!matchedClis.isEmpty()) {
            sb.append("## CLI Contracts for This Milestone\n\n");
            for (CliContract cc : matchedClis) {
                sb.append("- **`").append(nz(cc.command(), "cmd")).append("`**");
                if (cc.flags() != null && !cc.flags().isBlank()) sb.append(" (`").append(cc.flags()).append("`)");
                sb.append(": ").append(nz(cc.behavior(), "")).append('\n');
            }
            sb.append('\n');
        }

        List<RuntimeTemplateContract> matchedTemplates = matchRuntimeTemplates(spec.runtimeTemplates(), milestoneSearchBlob, productTokens);
        if (!matchedTemplates.isEmpty()) {
            sb.append("## Runtime Templates & Config Contracts for This Milestone\n\n");
            for (RuntimeTemplateContract rt : matchedTemplates) {
                sb.append("- **").append(nz(rt.name(), "Template")).append("** [`").append(nz(rt.kind(), "template")).append("`]\n");
                if (rt.inputs() != null && !rt.inputs().isBlank()) sb.append("  - Inputs: ").append(rt.inputs()).append('\n');
                if (rt.behavior() != null && !rt.behavior().isBlank()) sb.append("  - Behavior: ").append(rt.behavior()).append('\n');
            }
            sb.append('\n');
        }

        // Inline matching hardening fixes referenced by ID/label, or best-owner semantic match if hardeningIncluded is empty
        List<HardeningFix> relevantFixes = matchHardeningFixes(spec.hardeningFixes(), m.hardeningIncluded(), milestoneSearchBlob, spec.milestones(), m);
        if (!relevantFixes.isEmpty()) {
            sb.append("## Security & Reliability Fixes Required in This Milestone\n\n");
            for (HardeningFix hf : relevantFixes) {
                sb.append("- **[`").append(nz(hf.id(), "FIX")).append("` · ").append(nz(hf.severity(), "high").toUpperCase(Locale.ROOT)).append("]** ")
                  .append(nz(hf.cleanRoomRequirement(), hf.legacyFlaw())).append('\n');
                if (hf.verificationTest() != null && !hf.verificationTest().isBlank()) {
                    sb.append("  - Test: ").append(hf.verificationTest()).append('\n');
                }
            }
            sb.append('\n');
        }

        if (m.implementationSteps() != null && !m.implementationSteps().isEmpty()) {
            sb.append("## Implementation Checklist\n\n");
            for (String st : m.implementationSteps()) sb.append("- [ ] ").append(st).append('\n');
            sb.append('\n');
        }

        if (m.acceptanceTests() != null && !m.acceptanceTests().isEmpty()) {
            sb.append("## Required Acceptance Tests (Must Pass Before Finishing)\n\n");
            for (String t : m.acceptanceTests()) sb.append("- ").append(t).append('\n');
            sb.append('\n');
        }

        if (m.doneCriteria() != null && !m.doneCriteria().isEmpty()) {
            sb.append("## Done Criteria\n\n");
            for (String d : m.doneCriteria()) sb.append("- ").append(d).append('\n');
            sb.append('\n');
        }
        sb.append("Note: any JSON/config/database filenames mentioned above (such as runtime store files) are created by your code at runtime in temporary test directories, not static files to check into the repository root.\n");
        sb.append("Everything needed for this milestone is included above; consult the master rebuild specification only if you need cross-milestone context.\n");
        return sb.toString();
    }

    private static String milestoneSearchBlob(BuildMilestone m) {
        StringBuilder b = new StringBuilder();
        if (m.title() != null) b.append(m.title()).append(' ');
        if (m.goal() != null) b.append(m.goal()).append(' ');
        if (m.targetModules() != null) for (String s : m.targetModules()) b.append(s).append(' ');
        if (m.contractsCovered() != null) for (String s : m.contractsCovered()) b.append(s).append(' ');
        if (m.implementationSteps() != null) for (String s : m.implementationSteps()) b.append(s).append(' ');
        if (m.acceptanceTests() != null) for (String s : m.acceptanceTests()) b.append(s).append(' ');
        return b.toString().toLowerCase(Locale.ROOT);
    }

    private static Set<String> workspaceNameTokens(String workspaceName) {
        Set<String> out = new HashSet<>();
        if (workspaceName == null) return out;
        for (String tok : workspaceName.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (tok.length() >= 4 && !tok.equals("more")) out.add(tok);
        }
        return out;
    }

    private static List<PersistenceModel> matchPersistenceModels(List<PersistenceModel> all, String blob, Set<String> productTokens) {
        if (all == null || all.isEmpty()) return List.of();
        List<PersistenceModel> out = new ArrayList<>();
        for (PersistenceModel pm : all) {
            if (nameMatchesBlob(nz(pm.name(), ""), blob, productTokens)) out.add(pm);
            if (out.size() >= 10) break;
        }
        return out;
    }

    private static List<DataSchemaRecord> matchExtractedSchemas(List<DataSchemaRecord> all, String blob) {
        if (all == null || all.isEmpty()) return List.of();
        List<DataSchemaRecord> out = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        for (DataSchemaRecord sr : all) {
            if ("file-store".equals(sr.kind()) || "kv-store-key".equals(sr.kind())) continue;
            if (sr.fields() == null || sr.fields().isEmpty()) continue;
            String n = nz(sr.name(), "").toLowerCase(Locale.ROOT);
            if (n.length() < 4) continue;
            boolean match = blob.contains(n) || (n.startsWith("i") && n.length() >= 5 && blob.contains(n.substring(1)));
            if (match && seenNames.add(sr.kind() + "|" + n)) {
                out.add(sr);
                if (out.size() >= 32) break;
            }
        }
        return out;
    }

    private static List<ApiContract> matchApiContracts(List<ApiContract> all, String blob) {
        if (all == null || all.isEmpty()) return List.of();
        List<ApiContract> out = new ArrayList<>();
        for (ApiContract c : all) {
            String p = nz(c.path(), "").toLowerCase(Locale.ROOT);
            if (p.length() >= 4 && blob.contains(p)) {
                out.add(c);
                if (out.size() >= 25) break;
            } else {
                String[] segs = p.split("/");
                for (int i = segs.length - 1; i >= 0; i--) {
                    String seg = segs[i];
                    if (seg.length() >= 5 && !seg.startsWith(":") && !seg.equals("user") && !seg.equals("apps")
                            && !seg.equals("system") && blob.contains("/" + seg)) {
                        out.add(c);
                        break;
                    }
                }
                if (out.size() >= 25) break;
            }
        }
        return out;
    }

    private static List<CliContract> matchCliContracts(List<CliContract> all, String blob) {
        if (all == null || all.isEmpty()) return List.of();
        if (!blob.contains("cli")) return List.of();
        return all.size() <= 12 ? all : all.subList(0, 12);
    }

    private static List<RuntimeTemplateContract> matchRuntimeTemplates(List<RuntimeTemplateContract> all, String blob, Set<String> productTokens) {
        if (all == null || all.isEmpty()) return List.of();
        List<RuntimeTemplateContract> out = new ArrayList<>();
        for (RuntimeTemplateContract rt : all) {
            if (templateMatchesBlob(nz(rt.name(), ""), blob, productTokens)) out.add(rt);
        }
        return out;
    }

    private static final Set<String> GENERIC_NAME_TOKENS = Set.of(
            "json", "model", "models", "config", "configs", "configuration", "configurations",
            "template", "templates", "service", "runtime", "initialization", "default", "common",
            "shared", "orchestration", "handler", "manager", "helper", "driver", "server", "client",
            "application", "module", "settings", "platform"
    );

    private static List<String> distinctiveTokens(String rawName, Set<String> productTokens) {
        String splitCamel = rawName.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String tok : splitCamel.split("[^a-z0-9]+")) {
            if (tok.length() < 4 || GENERIC_NAME_TOKENS.contains(tok) || productTokens.contains(tok)) continue;
            if (seen.add(tok)) out.add(tok);
        }
        return out;
    }

    private static boolean nameMatchesBlob(String rawName, String blob, Set<String> productTokens) {
        if (rawName == null || rawName.isBlank()) return false;
        String nameLow = rawName.toLowerCase(Locale.ROOT);
        if (blob.contains(nameLow)) return true;
        List<String> sig = distinctiveTokens(rawName, productTokens);
        if (sig.isEmpty()) return false;
        int hits = 0;
        for (String tok : sig) {
            if (blob.contains(tok)) hits++;
        }
        // Single distinctive identifier (e.g. CaptainEncryptor -> encryptor): exact hit matches.
        // Multi-token descriptive names require >= 2 hits (and at least half when 4+ tokens) so a single
        // incidental word never pulls an unrelated contract into an earlier milestone.
        if (sig.size() == 1) return hits == 1;
        int needed = sig.size() >= 4 ? Math.min(3, (sig.size() + 1) / 2) : 2;
        return hits >= needed;
    }

    private static boolean templateMatchesBlob(String rawName, String blob, Set<String> productTokens) {
        if (rawName == null || rawName.isBlank()) return false;
        String nameLow = rawName.toLowerCase(Locale.ROOT);
        if (blob.contains(nameLow)) return true;
        List<String> sig = distinctiveTokens(rawName, productTokens);
        if (sig.isEmpty()) return false;
        // For multi-word template titles (e.g. "Nginx SPA and API proxy configuration" or
        // "docker-compose API, worker, UI, MySQL, and Redis orchestration"), require the primary
        // subject token (first distinctive token) to appear so deployment templates never bleed into
        // unrelated earlier milestones that happen to mention worker/mysql/redis.
        if (!blob.contains(sig.get(0))) return false;
        if (sig.size() == 1) return true;
        int hits = 0;
        for (String tok : sig) if (blob.contains(tok)) hits++;
        return hits >= Math.min(2, sig.size());
    }

    private static final Pattern FIX_ID_PATTERN = Pattern.compile("\\bfix[-_]?0*(\\d+)\\b");

    private static Set<String> extractFixIds(String text) {
        Set<String> ids = new HashSet<>();
        if (text == null || text.isBlank()) return ids;
        Matcher m = FIX_ID_PATTERN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) ids.add(m.group(1));
        return ids;
    }

    private static final Set<String> FIX_STOPWORDS = Set.of(
            "should", "must", "before", "after", "assert", "verify", "where", "their", "through",
            "without", "ensure", "never", "every", "other", "return", "returns", "value", "values",
            "error", "errors", "request", "response", "invalid", "valid", "state", "check", "checks",
            "using", "based", "table", "field", "fields", "model", "models", "clean", "rebuild",
            "project", "system", "module", "modules", "allow", "allows", "update", "updates", "create",
            "delete", "write", "writes", "store", "stored", "storage", "default", "explicit", "single"
    );

    private static List<HardeningFix> matchHardeningFixes(
            List<HardeningFix> all, List<String> refs, String milestoneBlob,
            List<BuildMilestone> allMilestones, BuildMilestone currentMilestone) {
        if (all == null || all.isEmpty()) return List.of();
        List<HardeningFix> out = new ArrayList<>();
        if (refs != null && !refs.isEmpty()) {
            // Collect all explicit FIX-NN IDs named in refs first; when refs name explicit IDs, never let
            // fuzzy word overlap drag unrelated fixes into this milestone (e.g. FIX-01 matching FIX-03/05).
            Set<String> explicitRefIds = new HashSet<>();
            List<String> proseRefs = new ArrayList<>();
            for (String ref : refs) {
                if (ref == null || ref.isBlank()) continue;
                Set<String> foundIds = extractFixIds(ref);
                if (!foundIds.isEmpty()) explicitRefIds.addAll(foundIds);
                else proseRefs.add(ref.strip().toLowerCase(Locale.ROOT));
            }
            for (HardeningFix hf : all) {
                Set<String> fixIds = extractFixIds(nz(hf.id(), ""));
                boolean matched = false;
                if (!explicitRefIds.isEmpty() && !fixIds.isEmpty()) {
                    for (String fid : fixIds) {
                        if (explicitRefIds.contains(fid)) { matched = true; break; }
                    }
                }
                if (!matched && !proseRefs.isEmpty()) {
                    String idLow = nz(hf.id(), "").toLowerCase(Locale.ROOT);
                    String hay = (nz(hf.legacyFlaw(), "") + " " + nz(hf.cleanRoomRequirement(), "")).toLowerCase(Locale.ROOT);
                    for (String r : proseRefs) {
                        if ((!idLow.isEmpty() && r.equals(idLow)) || hay.contains(r)) {
                            matched = true;
                            break;
                        }
                        int tokenHits = 0;
                        int sigTokens = 0;
                        for (String tok : r.split("[^a-z0-9]+")) {
                            if (tok.length() < 4 || FIX_STOPWORDS.contains(tok)
                                    || tok.equals("with") || tok.equals("from") || tok.equals("that")) continue;
                            sigTokens++;
                            if (hay.contains(tok)) tokenHits++;
                        }
                        if (sigTokens >= 2 && tokenHits >= 2 && (tokenHits * 2 >= sigTokens)) {
                            matched = true;
                            break;
                        }
                    }
                }
                if (matched) {
                    out.add(hf);
                    if (out.size() >= 12) break;
                }
            }
        }
        if (!out.isEmpty() || milestoneBlob == null || milestoneBlob.isBlank()) return out;

        // Fallback when hardeningIncluded is empty (e.g. older spec JSON): assign each fix to its best-matching
        // milestone across the full roadmap so later subsystems' fixes never bleed into earlier milestones.
        List<String> peerBlobs = new ArrayList<>();
        if (allMilestones != null) {
            for (BuildMilestone peer : allMilestones) {
                if (peer != null && peer != currentMilestone) peerBlobs.add(milestoneSearchBlob(peer));
            }
        }
        record ScoredFix(HardeningFix fix, int score) { }
        List<ScoredFix> scored = new ArrayList<>();
        for (HardeningFix hf : all) {
            String hay = (nz(hf.legacyFlaw(), "") + " " + nz(hf.cleanRoomRequirement(), "")).toLowerCase(Locale.ROOT);
            int myScore = scoreFixAgainstBlob(hay, milestoneBlob);
            if (myScore < 3) continue;
            int bestPeerScore = 0;
            for (String peerBlob : peerBlobs) {
                int ps = scoreFixAgainstBlob(hay, peerBlob);
                if (ps > bestPeerScore) bestPeerScore = ps;
            }
            if (myScore >= bestPeerScore) scored.add(new ScoredFix(hf, myScore));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));
        for (int i = 0; i < Math.min(8, scored.size()); i++) out.add(scored.get(i).fix());
        return out;
    }

    private static int scoreFixAgainstBlob(String fixHaystack, String blob) {
        HashSet<String> seenToks = new HashSet<>();
        int hits = 0;
        for (String tok : fixHaystack.split("[^a-z0-9_]+")) {
            if (tok.length() < 5 || FIX_STOPWORDS.contains(tok)) continue;
            if (seenToks.add(tok) && blob.contains(tok)) hits++;
        }
        return hits;
    }

    private static void appendKv(StringBuilder sb, String label, String val) {
        if (val != null && !val.isBlank()) sb.append("- **").append(label).append(":** ").append(val.strip()).append('\n');
    }

    private static void appendGroundRefs(StringBuilder sb, List<AnalyzeModel.Ground> grounds) {
        if (grounds == null || grounds.isEmpty()) return;
        List<String> refs = new ArrayList<>();
        for (AnalyzeModel.Ground g : grounds) {
            if (g == null || g.file() == null || g.file().isBlank()) continue;
            String loc = g.file() + (g.from() != null ? ":" + g.from() : "") + (g.verified() ? " [verified]" : "");
            refs.add("`" + loc + "`");
        }
        if (!refs.isEmpty()) {
            sb.append("  - Legacy refs: ").append(String.join(", ", refs)).append('\n');
        }
    }

    private static String safeMermaidId(String raw) {
        String s = raw == null ? "M" : raw.replaceAll("[^a-zA-Z0-9_]", "_");
        return s.isEmpty() ? "M" : s;
    }

    private static String cell(String raw) {
        if (raw == null || raw.isBlank()) return "—";
        String s = raw.replace('\n', ' ').replace('\r', ' ').replace("|", "\\|").strip();
        return s.length() > 160 ? s.substring(0, 159) + "…" : s;
    }

    private static String nz(String val, String fallback) {
        return (val == null || val.isBlank()) ? fallback : val.strip();
    }
}
