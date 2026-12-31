package org.codezaiku.analyze;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared immutable data contracts for {@code codezaiku analyze} across deterministic static/git analysis,
 * grounded LLM reading, layered Focus Lenses, snapshot diffs, offline HTML/MD/JSON briefings, and the
 * interactive browser explorer.
 */
public final class AnalyzeModel {

    private AnalyzeModel() { }

    public static final String PROMPT_VERSION = "0.5.0-v1";
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    public static final ObjectMapper COMPACT_JSON = new ObjectMapper();

    /** Analysis depth level chosen by the user (or preflight menu). */
    public enum Depth {
        STATIC("static"),
        QUICK("quick"),
        STANDARD("standard"),
        DEEP("deep");

        private final String wire;
        Depth(String wire) { this.wire = wire; }
        public String wire() { return wire; }

        public static Depth parse(String raw) {
            if (raw == null || raw.isBlank()) return STANDARD;
            String s = raw.strip().toLowerCase(Locale.ROOT);
            for (Depth d : values()) if (d.wire.equals(s)) return d;
            throw new IllegalArgumentException("Unknown depth '" + raw + "'. Use: static, quick, standard, or deep.");
        }
    }

    /** Routing / cost-speed-quality optimization profile. */
    public enum Optimize {
        LOCAL_ONLY("local-only"),
        HYBRID("hybrid"),
        COST("cost"),
        BALANCED("balanced"),
        SPEED("speed"),
        QUALITY("quality");

        private final String wire;
        Optimize(String wire) { this.wire = wire; }
        public String wire() { return wire; }

        public static Optimize parse(String raw) {
            if (raw == null || raw.isBlank()) return BALANCED;
            String s = raw.strip().toLowerCase(Locale.ROOT).replace('_', '-');
            for (Optimize o : values()) if (o.wire.equals(s)) return o;
            throw new IllegalArgumentException("Unknown --optimize '" + raw + "'. Use: local-only, hybrid, cost, balanced, speed, or quality.");
        }
    }

    public enum FileCategory {
        CODE, TEST, DOC, INFRA, CONFIG, LOCKFILE, EXCLUDED
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepoRef(
            String id,
            String name,
            String rootPath,
            String remoteUrl,
            String commitSha,
            String rootCommitSha,
            boolean cloned
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScannedFile(
            String repoId,
            String relPath,
            FileCategory category,
            String language,
            long bytes,
            int lines
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PinnedDep(
            String repoId,
            String name,
            String version,
            String sourceFile,
            String ecosystem
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StaticDoor(
            String repoId,
            String kind,
            String name,
            String file,
            int line,
            String detail
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StaticTable(
            String repoId,
            String name,
            String file,
            int line,
            String storeKind
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OpsSignal(
            String repoId,
            String kind,
            String name,
            String file,
            int line,
            String detail,
            String severity
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SatdEntry(
            String repoId,
            String file,
            int line,
            String tag,
            int ageDays,
            String bucket
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StaticModule(
            String id,
            String name,
            String repoId,
            String kind,
            boolean outside,
            List<String> files,
            List<String> testFiles,
            int lines
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StaticEdge(
            String from,
            String to,
            String kind,
            int weight,
            boolean crossRepo,
            String detail
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ComponentMetrics(
            String id,
            String name,
            String repoId,
            boolean outside,
            List<String> files,
            List<String> testFiles,
            int lines,
            int blastRadiusCount,
            double blastRadiusShare,
            int outboundReach,
            int flowReachCount,
            int fanIn,
            int fanOut,
            double betweenness,
            double pageRank,
            Double centralityDelta,
            boolean inCycle,
            boolean linkOverload,
            int churn90dCommits,
            int churn90dLines,
            int activeBurstLen,
            Integer truckFactor,
            Double ownershipEntropy90d,
            Double topAuthorDoaShare,
            String hotspotQuadrant,
            int openFindingsCount,
            int agingFindingsCount,
            Map<String, Integer> satdBuckets,
            int satdFossilCount
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HiddenCoupling(
            String compA,
            String compB,
            int support,
            double confidenceAB,
            double confidenceBA,
            double leverage,
            boolean hasStaticEdge,
            int windowDays
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProductAnalytics(
            double dsmPropagationCost,
            int cycleCount,
            List<List<String>> cycles,
            int crossRepoEdgeCount,
            int truckFactorAtRiskCount,
            int hiddenCouplingCount,
            int activeBurstCount,
            Double rework14dRatio,
            String reworkTrendDir,
            Double reworkPValue,
            Double findingMedianAgeDays,
            Double findingMedianCiLow,
            Double findingMedianCiHigh,
            int satdTotal,
            double satdFossilShare,
            List<String> suppressedReasons,
            List<ComponentMetrics> components,
            List<HiddenCoupling> hiddenCouplings,
            int gitCommitCount,
            boolean gitAvailable,
            String betweennessMode
    ) {
        public ProductAnalytics {
            if (betweennessMode == null || betweennessMode.isBlank()) betweennessMode = "exact";
        }

        public ProductAnalytics(
                double dsmPropagationCost, int cycleCount, List<List<String>> cycles, int crossRepoEdgeCount,
                int truckFactorAtRiskCount, int hiddenCouplingCount, int activeBurstCount,
                Double rework14dRatio, String reworkTrendDir, Double reworkPValue,
                Double findingMedianAgeDays, Double findingMedianCiLow, Double findingMedianCiHigh,
                int satdTotal, double satdFossilShare, List<String> suppressedReasons,
                List<ComponentMetrics> components, List<HiddenCoupling> hiddenCouplings,
                int gitCommitCount, boolean gitAvailable) {
            this(dsmPropagationCost, cycleCount, cycles, crossRepoEdgeCount,
                    truckFactorAtRiskCount, hiddenCouplingCount, activeBurstCount,
                    rework14dRatio, reworkTrendDir, reworkPValue,
                    findingMedianAgeDays, findingMedianCiLow, findingMedianCiHigh,
                    satdTotal, satdFossilShare, suppressedReasons,
                    components, hiddenCouplings, gitCommitCount, gitAvailable, "exact");
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Ground(
            String repoId,
            String file,
            Integer from,
            Integer to,
            String quote,
            String changeRef,
            String date,
            boolean verified,
            boolean stale
    ) {
        public Ground withStale(boolean s) {
            return new Ground(repoId, file, from, to, quote, changeRef, date, verified, s);
        }

        public Ground withSnapped(int newFrom, int newTo, boolean newVerified) {
            return new Ground(repoId, file, newFrom, newTo, quote, changeRef, date, newVerified, stale);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SecondLook(
            String verdict,
            String model,
            String note
    ) { }

    /**
     * One grounded knowledge note (any of the 20 core + visual kinds: component, connection, path, answer,
     * finding, tech, table, change, place, person, look, line, feature, base, whatif, band, brief, story,
     * decision, moment, since, waiting, promise, state, choice, data, door, setting, screen, shows, control,
     * flow, stage, card, ask, limit).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AnalysisNote(
            String id,
            String type,
            String repoId,
            ObjectNode body,
            List<Ground> grounds,
            String sure,
            String how,
            SecondLook secondLook
    ) {
        public String field(String key) {
            if (body == null || !body.has(key) || body.get(key).isNull()) return "";
            return body.get(key).asText("");
        }

        public Integer intField(String key) {
            if (body == null || !body.has(key) || !body.get(key).isNumber()) return null;
            return body.get(key).asInt();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LensRecommendation(
            String id,
            int priority,
            String title,
            String currentState,
            String proposal,
            String tradeOffs,
            String migrationEffort,
            List<String> components,
            List<Ground> grounds
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LensHighlight(
            String component,
            String level,
            String badge
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FocusLens(
            String slug,
            String title,
            String prompt,
            List<String> presets,
            String fromLens,
            long createdMs,
            String baseSnapshotId,
            String model,
            double costUsd,
            List<String> targetComponents,
            List<String> focusQuestions,
            String summary,
            List<AnalysisNote> findings,
            List<LensRecommendation> recommendations,
            List<LensHighlight> highlights,
            List<String> citedFiles,
            boolean stale,
            List<String> staleFiles
    ) {
        public FocusLens withStaleness(boolean isStale, List<String> changedFiles) {
            return new FocusLens(slug, title, prompt, presets, fromLens, createdMs, baseSnapshotId, model,
                    costUsd, targetComponents, focusQuestions, summary, findings, recommendations, highlights,
                    citedFiles, isStale, changedFiles);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SnapshotDiffData(
            String fromSnapshotId,
            String toSnapshotId,
            List<String> addedComponents,
            List<String> removedComponents,
            List<String> changedComponents,
            List<String> addedEdges,
            List<String> removedEdges,
            List<String> resolvedFindings,
            List<String> newFindings,
            List<String> agingFindings,
            double dsmDelta,
            int cycleDelta,
            int crossRepoDelta,
            List<String> staleLenses
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SnapshotManifest(
            String snapshotId,
            String workspaceId,
            String workspaceName,
            long createdMs,
            String depth,
            String optimize,
            String deepModel,
            String fastModel,
            double costUsd,
            long durationSecs,
            List<RepoRef> repos,
            int noteCount,
            int findingCount,
            List<String> lensSlugs,
            String promptVersion
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AnalysisSnapshot(
            SnapshotManifest manifest,
            List<RepoRef> repos,
            List<PinnedDep> pinnedDeps,
            List<StaticDoor> doors,
            List<StaticTable> tables,
            List<OpsSignal> opsSignals,
            List<StaticModule> staticModules,
            List<StaticEdge> staticEdges,
            ProductAnalytics analytics,
            List<AnalysisNote> notes,
            List<FocusLens> lenses,
            SnapshotDiffData diff,
            List<String> limits
    ) {
        public AnalysisSnapshot withLenses(List<FocusLens> updatedLenses) {
            List<String> slugs = updatedLenses.stream().map(FocusLens::slug).toList();
            SnapshotManifest m = new SnapshotManifest(
                    manifest.snapshotId(), manifest.workspaceId(), manifest.workspaceName(),
                    manifest.createdMs(), manifest.depth(), manifest.optimize(), manifest.deepModel(),
                    manifest.fastModel(), manifest.costUsd(), manifest.durationSecs(), manifest.repos(),
                    manifest.noteCount(), manifest.findingCount(), slugs, manifest.promptVersion());
            return new AnalysisSnapshot(m, repos, pinnedDeps, doors, tables, opsSignals, staticModules,
                    staticEdges, analytics, notes, updatedLenses, diff, limits);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WorkspaceConfig(
            String workspaceId,
            String name,
            List<RepoRef> repos,
            List<String> excludes,
            String latestSnapshotId,
            long updatedMs
    ) { }

    /** One git commit event parsed strictly from local git history (used by GitBehavior). */
    public record GitCommitEvent(
            String commitSha,
            long commitMs,
            String authorKey,
            boolean revert,
            List<String> files,
            int linesAdded,
            int linesDeleted
    ) { }

    /** Related local repository discovered from manifests/compose files for interactive multi-repo prompt. */
    public record DiscoveredRepo(
            String name,
            String path,
            String reason
    ) { }

    // ── Cross-Repo Product Topology & Missing-Repo Detection ─────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OutboundRef(
            String kind,
            String target,
            String file,
            int line,
            String detail,
            boolean internalHint
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepoFingerprint(
            String repoKey,
            String repoId,
            String workspaceId,
            String snapshotId,
            String name,
            String rootPath,
            String remoteUrl,
            String gitOrg,
            String rootCommitSha,
            String headCommitSha,
            long analyzedMs,
            String depth,
            List<String> packageNames,
            List<String> exposedRoutes,
            List<String> calledRoutes,
            List<String> tables,
            List<String> topics,
            List<String> envVars,
            List<String> authorKeys,
            List<OutboundRef> outboundRefs,
            List<String> publishedTopics,
            List<String> subscribedTopics,
            boolean hasInfraFiles,
            boolean usesLiveEvents,
            boolean hasLiveEventsServer
    ) {
        public RepoFingerprint {
            if (publishedTopics == null) publishedTopics = List.of();
            if (subscribedTopics == null) subscribedTopics = List.of();
        }

        public RepoFingerprint(
                String repoKey, String repoId, String workspaceId, String snapshotId,
                String name, String rootPath, String remoteUrl, String gitOrg,
                String rootCommitSha, String headCommitSha, long analyzedMs, String depth,
                List<String> packageNames, List<String> exposedRoutes, List<String> calledRoutes,
                List<String> tables, List<String> topics, List<String> envVars,
                List<String> authorKeys, List<OutboundRef> outboundRefs,
                List<String> publishedTopics, List<String> subscribedTopics, boolean hasInfraFiles) {
            this(repoKey, repoId, workspaceId, snapshotId, name, rootPath, remoteUrl, gitOrg,
                    rootCommitSha, headCommitSha, analyzedMs, depth, packageNames, exposedRoutes,
                    calledRoutes, tables, topics, envVars, authorKeys, outboundRefs,
                    publishedTopics, subscribedTopics, hasInfraFiles, false, false);
        }

        public RepoFingerprint(
                String repoKey, String repoId, String workspaceId, String snapshotId,
                String name, String rootPath, String remoteUrl, String gitOrg,
                String rootCommitSha, String headCommitSha, long analyzedMs, String depth,
                List<String> packageNames, List<String> exposedRoutes, List<String> calledRoutes,
                List<String> tables, List<String> topics, List<String> envVars,
                List<String> authorKeys, List<OutboundRef> outboundRefs) {
            this(repoKey, repoId, workspaceId, snapshotId, name, rootPath, remoteUrl, gitOrg,
                    rootCommitSha, headCommitSha, analyzedMs, depth, packageNames, exposedRoutes,
                    calledRoutes, tables, topics, envVars, authorKeys, outboundRefs,
                    List.of(), List.of(), false, false, false);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepoLinkEvidence(
            String kind,
            String detail,
            double weight
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepoLink(
            String fromRepoKey,
            String toRepoKey,
            double score,
            String confidence,
            List<RepoLinkEvidence> evidence
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MissingRepoCandidate(
            String name,
            String confidence,
            List<String> referencedBy,
            List<String> reasons,
            String localPathCandidate,
            String remoteUrlCandidate,
            boolean ignored
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProductCluster(
            String productId,
            String name,
            List<String> repoKeys,
            List<String> workspaceIds,
            List<RepoLink> links,
            List<MissingRepoCandidate> missingRepos,
            boolean userDefined,
            String stitchedWorkspaceId,
            long updatedMs
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProductOverride(
            String kind,
            String repoA,
            String repoB,
            String productName
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TopologyRegistry(
            int version,
            long updatedMs,
            Map<String, RepoFingerprint> repos,
            List<ProductOverride> overrides,
            List<String> ignoredMissing
    ) {
        public static TopologyRegistry empty() {
            return new TopologyRegistry(1, 0L, Map.of(), List.of(), List.of());
        }
    }
}
