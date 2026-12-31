package org.codezaiku.analyze;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Pure-Java progressive-disclosure query and search engine over a saved {@link AnalyzeModel.AnalysisSnapshot}.
 *
 * <p>Implements camelCase/snake_case/CJK tokenization, BM25 ranking + Reciprocal Rank Fusion over all base
 * notes and saved Focus Lenses, plus structured O(1)/O(V+E) lookups ({@code parts}, {@code part},
 * {@code path}, {@code file}, {@code impact_of}, {@code lens}, {@code search}) so coding agents and CLI
 * users get surgical architectural context without dumping entire analyses into context windows.
 */
public final class AnalysisSearch {

    private AnalysisSearch() { }

    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;
    private static final int RRF_K = 60;

    public record SearchHit(
            String id,
            String source,
            String type,
            String title,
            String snippet,
            List<String> files,
            double score,
            boolean stale
    ) { }

    /** Compact architectural overview of all components/modules in the snapshot. Pure. */
    public static String partsSummary(AnalyzeModel.AnalysisSnapshot snap) {
        if (snap == null) return "No analysis snapshot available.";
        StringBuilder sb = new StringBuilder();
        sb.append("Workspace: ").append(snap.manifest().workspaceName())
          .append(" (snapshot ").append(snap.manifest().snapshotId())
          .append(", depth=").append(snap.manifest().depth());
        if (snap.analytics() != null) {
            sb.append(String.format(Locale.ROOT, ", DSM=%.1f%%, cycles=%d, hiddenCouplings=%d",
                    snap.analytics().dsmPropagationCost() * 100.0,
                    snap.analytics().cycleCount(),
                    snap.analytics().hiddenCouplingCount()));
        }
        sb.append(")\n");

        Map<String, AnalyzeModel.AnalysisNote> compNotes = new HashMap<>();
        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if ("component".equals(n.type())) compNotes.put(n.field("name"), n);
            }
        }
        if (snap.analytics() != null && snap.analytics().components() != null) {
            sb.append("\nComponents:\n");
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
                if (cm.outside()) continue;
                AnalyzeModel.AnalysisNote cn = compNotes.get(cm.name());
                sb.append(String.format(Locale.ROOT,
                        "  - %s (%d files, %,d LOC | fanIn=%d fanOut=%d blast=%d | churn90d=%d | %s",
                        cm.name(), cm.files().size(), cm.lines(), cm.fanIn(), cm.fanOut(),
                        cm.blastRadiusCount(), cm.churn90dCommits(), cm.hotspotQuadrant()));
                if (cm.inCycle()) sb.append(" CYCLE");
                if (cm.truckFactor() != null && cm.truckFactor() == 1) sb.append(" TF=1");
                if (cm.openFindingsCount() > 0) sb.append(" findings=").append(cm.openFindingsCount());
                sb.append(")");
                if (cn != null && !cn.field("plain").isBlank()) {
                    sb.append(" — ").append(truncate(cn.field("plain"), 120));
                }
                sb.append('\n');
            }
        }
        if (snap.lenses() != null && !snap.lenses().isEmpty()) {
            sb.append("\nSaved Focus Lenses: ");
            for (int i = 0; i < snap.lenses().size(); i++) {
                AnalyzeModel.FocusLens l = snap.lenses().get(i);
                if (i > 0) sb.append(", ");
                sb.append(l.slug()).append(l.stale() ? " [stale]" : "");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Detailed progressive-disclosure report for one component (fuzzy-matched by id or name). Pure. */
    public static String partDetail(AnalyzeModel.AnalysisSnapshot snap, String query, Set<String> staleFiles) {
        if (snap == null || query == null || query.isBlank()) return "Specify a component name.";
        AnalyzeModel.ComponentMetrics cm = findComponent(snap, query);
        if (cm == null) return "Component '" + query + "' not found. Available: "
                + (snap.staticModules() == null ? "none" : snap.staticModules().stream().map(AnalyzeModel.StaticModule::name).toList());

        StringBuilder sb = new StringBuilder();
        sb.append("Component: ").append(cm.name()).append(" (repo=").append(cm.repoId()).append(")\n");
        sb.append(String.format(Locale.ROOT,
                "Metrics: %d files, %,d LOC, %d tests | fan-in=%d, fan-out=%d, blast=%d (%.0f%%), churn90d=%d commits, burst=%d, hotspot=%s%s%s\n",
                cm.files().size(), cm.lines(), cm.testFiles().size(),
                cm.fanIn(), cm.fanOut(), cm.blastRadiusCount(), cm.blastRadiusShare() * 100.0,
                cm.churn90dCommits(), cm.activeBurstLen(), cm.hotspotQuadrant(),
                cm.inCycle() ? ", IN_CYCLE" : "",
                cm.truckFactor() != null ? ", truckFactor=" + cm.truckFactor() : ""));

        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if ("component".equals(n.type()) && cm.name().equalsIgnoreCase(n.field("name"))) {
                    if (!n.field("plain").isBlank()) sb.append("Summary: ").append(n.field("plain")).append('\n');
                    if (!n.field("for").isBlank()) sb.append("Purpose: ").append(n.field("for")).append('\n');
                    if (!n.field("how").isBlank()) sb.append("Mechanics: ").append(n.field("how")).append('\n');
                }
            }
        }

        // Static dependencies
        List<String> depsOut = new ArrayList<>();
        List<String> depsIn = new ArrayList<>();
        if (snap.staticEdges() != null) {
            for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
                if (e.from().equals(cm.id())) depsOut.add(e.to() + (e.crossRepo() ? " [cross-repo]" : ""));
                if (e.to().equals(cm.id())) depsIn.add(e.from() + (e.crossRepo() ? " [cross-repo]" : ""));
            }
        }
        if (!depsIn.isEmpty()) sb.append("Depended on by (upstream): ").append(String.join(", ", depsIn)).append('\n');
        if (!depsOut.isEmpty()) sb.append("Depends on (downstream): ").append(String.join(", ", depsOut)).append('\n');

        // Hidden couplings
        if (snap.analytics() != null && snap.analytics().hiddenCouplings() != null) {
            List<String> hcs = new ArrayList<>();
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                if (!hc.hasStaticEdge() && (hc.compA().equals(cm.id()) || hc.compB().equals(cm.id()))) {
                    String other = hc.compA().equals(cm.id()) ? hc.compB() : hc.compA();
                    hcs.add(other + " (" + hc.support() + " co-commits)");
                }
            }
            if (!hcs.isEmpty()) sb.append("Hidden couplings (NO static edge): ").append(String.join(", ", hcs)).append('\n');
        }

        // Findings & Staff-Engineer Answers on this component
        if (snap.notes() != null) {
            List<String> findings = new ArrayList<>();
            List<String> answers = new ArrayList<>();
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if (!matchesComponent(n.field("on"), cm.name(), cm.id())) continue;
                boolean stale = isNoteStale(n, staleFiles);
                String tag = stale ? " [stale]" : "";
                if ("finding".equals(n.type())) {
                    findings.add("  - " + n.field("says") + tag + formatFirstGround(n.grounds()));
                } else if ("answer".equals(n.type())) {
                    answers.add("  - [" + n.field("q") + "] " + n.field("says") + tag + formatFirstGround(n.grounds()));
                }
            }
            if (!findings.isEmpty()) {
                sb.append("Findings:\n");
                for (String f : findings) sb.append(f).append('\n');
            }
            if (!answers.isEmpty()) {
                sb.append("Invariants & Q&A:\n");
                for (int i = 0; i < Math.min(8, answers.size()); i++) sb.append(answers.get(i)).append('\n');
            }
        }

        // Files sample
        if (!cm.files().isEmpty()) {
            sb.append("Files (").append(cm.files().size()).append("): ");
            int cap = Math.min(20, cm.files().size());
            sb.append(String.join(", ", cm.files().subList(0, cap)));
            if (cm.files().size() > cap) sb.append(" ... (+").append(cm.files().size() - cap).append(")");
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Shortest dependency path(s) between two components. Pure. */
    public static String dependencyPath(AnalyzeModel.AnalysisSnapshot snap, String fromQuery, String toQuery) {
        if (snap == null) return "No analysis snapshot available.";
        AnalyzeModel.ComponentMetrics from = findComponent(snap, fromQuery);
        AnalyzeModel.ComponentMetrics to = findComponent(snap, toQuery);
        if (from == null) return "Source component '" + fromQuery + "' not found.";
        if (to == null) return "Target component '" + toQuery + "' not found.";
        if (from.id().equals(to.id())) return "Same component: " + from.name();

        Map<String, List<String>> adj = new HashMap<>();
        if (snap.staticEdges() != null) {
            for (AnalyzeModel.StaticEdge e : snap.staticEdges()) {
                adj.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            }
        }
        List<String> fwd = bfsPath(from.id(), to.id(), adj);
        List<String> rev = bfsPath(to.id(), from.id(), adj);

        StringBuilder sb = new StringBuilder();
        if (fwd != null) sb.append("Static path: ").append(String.join(" -> ", fwd)).append('\n');
        if (rev != null) sb.append("Reverse path: ").append(String.join(" -> ", rev)).append('\n');
        if (fwd == null && rev == null) {
            sb.append("No direct or transitive static dependency path between ")
              .append(from.name()).append(" and ").append(to.name()).append(".\n");
        }
        if (snap.analytics() != null && snap.analytics().hiddenCouplings() != null) {
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                if ((hc.compA().equals(from.id()) && hc.compB().equals(to.id()))
                        || (hc.compA().equals(to.id()) && hc.compB().equals(from.id()))) {
                    sb.append("Empirical co-change coupling: ").append(hc.support())
                      .append(" shared small commits (leverage ").append(String.format(Locale.ROOT, "%.3f", hc.leverage())).append(")\n");
                }
            }
        }
        return sb.toString();
    }

    /** Progressive-disclosure impact analysis for a file path OR component name before editing. Pure. */
    public static String impactOf(AnalyzeModel.AnalysisSnapshot snap, String fileOrComponent, Set<String> staleFiles) {
        if (snap == null || fileOrComponent == null || fileOrComponent.isBlank()) {
            return "Specify a file path or component name.";
        }
        String target = fileOrComponent.strip().replace('\\', '/');
        AnalyzeModel.ComponentMetrics cm = findComponentByFile(snap, target);
        if (cm == null) cm = findComponent(snap, target);
        if (cm == null) {
            return "No component or file matching '" + fileOrComponent + "' found in the saved analysis.";
        }

        // Compute transitive upstream blast radius via reverse BFS
        GraphAnatomy.BlastNeighborhood nb = GraphAnatomy.neighborhood(cm.id(), snap.staticEdges());

        StringBuilder sb = new StringBuilder();
        sb.append("Impact Analysis for: ").append(fileOrComponent)
          .append(" (module: ").append(cm.name()).append(")\n");
        if (staleFiles != null && matchesAnyPath(target, staleFiles)) {
            sb.append("NOTE: This file has local changes since snapshot ").append(snap.manifest().snapshotId()).append(" [stale].\n");
        }
        sb.append(String.format(Locale.ROOT,
                "Blast radius: %d upstream module(s) (%.0f%% of codebase) | Direct callers: %d | Downstream deps: %d\n",
                nb.upstreamCallers().size(), cm.blastRadiusShare() * 100.0, cm.fanIn(), cm.fanOut()));
        if (!nb.upstreamCallers().isEmpty()) {
            sb.append("Upstream impacted modules: ").append(String.join(", ", nb.upstreamCallers())).append('\n');
        }
        if (!nb.downstreamDeps().isEmpty()) {
            sb.append("Downstream dependencies: ").append(String.join(", ", nb.downstreamDeps())).append('\n');
        }
        if ("hotspot_high".equals(cm.hotspotQuadrant())) {
            sb.append("WARNING [Hotspot]: High recent churn (").append(cm.churn90dCommits())
              .append(" commits/90d) + elevated findings.\n");
        }
        if (cm.inCycle()) {
            sb.append("WARNING [Cycle]: This module participates in a circular dependency loop.\n");
        }
        if (cm.truckFactor() != null && cm.truckFactor() == 1) {
            sb.append("NOTE [Continuity]: Truck factor = 1 (single dominant recent maintainer).\n");
        }

        // Hidden couplings — critical paired-edit warnings!
        if (snap.analytics() != null && snap.analytics().hiddenCouplings() != null) {
            List<String> peers = new ArrayList<>();
            for (AnalyzeModel.HiddenCoupling hc : snap.analytics().hiddenCouplings()) {
                if (!hc.hasStaticEdge() && (hc.compA().equals(cm.id()) || hc.compB().equals(cm.id()))) {
                    String other = hc.compA().equals(cm.id()) ? hc.compB() : hc.compA();
                    peers.add(other + " (co-changed " + hc.support() + "x without static import)");
                }
            }
            if (!peers.isEmpty()) {
                sb.append("Paired-edit alert (hidden coupling): check ").append(String.join("; ", peers)).append('\n');
            }
        }

        // Related tests
        if (!cm.testFiles().isEmpty()) {
            sb.append("Related tests (").append(cm.testFiles().size()).append("): ")
              .append(String.join(", ", cm.testFiles().subList(0, Math.min(10, cm.testFiles().size())))).append('\n');
        }

        // Relevant invariants (A8) and top findings on this module
        if (snap.notes() != null) {
            List<String> invariants = new ArrayList<>();
            List<String> risks = new ArrayList<>();
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                if (!matchesComponent(n.field("on"), cm.name(), cm.id())) continue;
                String staleTag = isNoteStale(n, staleFiles) ? " [stale]" : "";
                if ("answer".equals(n.type()) && ("A8".equalsIgnoreCase(n.field("q")) || "A5".equalsIgnoreCase(n.field("q")) || "A3".equalsIgnoreCase(n.field("q")))) {
                    invariants.add("  - [" + n.field("q") + "] " + n.field("says") + staleTag);
                } else if ("finding".equals(n.type()) && risks.size() < 5) {
                    risks.add("  - " + n.field("says") + staleTag);
                }
            }
            if (!invariants.isEmpty()) {
                sb.append("Load-bearing invariants:\n");
                for (String inv : invariants) sb.append(inv).append('\n');
            }
            if (!risks.isEmpty()) {
                sb.append("Known risks on this module:\n");
                for (String r : risks) sb.append(r).append('\n');
            }
        }

        // Cross-repo product topology impact (linked sibling repos & missing unanalyzed boundaries)
        if (snap.repos() != null && !snap.repos().isEmpty()) {
            ProductTopology.TopologyReport topo = AnalysisStore.evaluateTopology();
            if (!topo.products().isEmpty()) {
                String repoKey = ProductTopology.repoKeyFor(snap.repos().get(0));
                AnalyzeModel.ProductCluster pc = topo.productForRepo(repoKey);
                if (pc != null) {
                    List<String> sibs = new ArrayList<>();
                    for (AnalyzeModel.RepoLink lk : pc.links()) {
                        if (lk.fromRepoKey().equals(repoKey) || lk.toRepoKey().equals(repoKey)) {
                            String otherKey = lk.fromRepoKey().equals(repoKey) ? lk.toRepoKey() : lk.fromRepoKey();
                            String otherName = topo.repos().containsKey(otherKey) ? topo.repos().get(otherKey).name() : otherKey;
                            String reason = lk.evidence().isEmpty() ? lk.confidence() : lk.evidence().get(0).detail();
                            sibs.add(otherName + " (" + reason + ")");
                        }
                    }
                    if (!sibs.isEmpty()) {
                        sb.append("Product-wide sibling repo(s): ").append(String.join("; ", sibs)).append('\n');
                    }
                    List<AnalyzeModel.MissingRepoCandidate> miss = pc.missingRepos().stream().filter(m -> !m.ignored()).toList();
                    if (!miss.isEmpty()) {
                        sb.append("Boundary alert (missing unanalyzed repo): ")
                          .append(String.join(", ", miss.stream().map(AnalyzeModel.MissingRepoCandidate::name).toList()))
                          .append(" — verify cross-repo contracts before breaking interfaces.\n");
                    }
                }
            }
        }
        return sb.toString();
    }

    /** Formats a saved Focus Lens (or lists all lenses when {@code slug} is blank). Pure. */
    public static String lensDetail(AnalyzeModel.AnalysisSnapshot snap, String slug) {
        if (snap == null || snap.lenses() == null || snap.lenses().isEmpty()) {
            return "No Focus Lenses saved on this snapshot. Create one with: codezaiku analyze --focus \"<topic or preset>\"";
        }
        if (slug == null || slug.isBlank()) {
            StringBuilder sb = new StringBuilder("Saved Focus Lenses (" + snap.lenses().size() + "):\n");
            for (AnalyzeModel.FocusLens l : snap.lenses()) {
                sb.append("  - ").append(l.slug()).append(": ").append(l.title())
                  .append(" (").append(l.findings().size()).append(" findings, ")
                  .append(l.recommendations().size()).append(" recommendations)")
                  .append(l.stale() ? " [STALE]" : " [current]").append('\n');
            }
            return sb.toString();
        }
        for (AnalyzeModel.FocusLens l : snap.lenses()) {
            if (l.slug().equalsIgnoreCase(slug.strip())) {
                StringBuilder sb = new StringBuilder();
                sb.append("Focus Lens: ").append(l.title()).append(" (").append(l.slug()).append(")")
                  .append(l.stale() ? " [STALE — cited files changed]" : "").append('\n');
                sb.append("Prompt: ").append(l.prompt()).append('\n');
                if (l.fromLens() != null) sb.append("Chained from: ").append(l.fromLens()).append('\n');
                if (l.summary() != null && !l.summary().isBlank()) sb.append("\nSummary:\n").append(l.summary()).append('\n');
                if (l.recommendations() != null && !l.recommendations().isEmpty()) {
                    sb.append("\nRecommendations:\n");
                    for (AnalyzeModel.LensRecommendation r : l.recommendations()) {
                        sb.append("  #").append(r.priority()).append(" ").append(r.title())
                          .append(" (effort: ").append(r.migrationEffort()).append(")\n")
                          .append("     Proposal: ").append(r.proposal()).append('\n');
                    }
                }
                if (l.findings() != null && !l.findings().isEmpty()) {
                    sb.append("\nFindings:\n");
                    for (AnalyzeModel.AnalysisNote f : l.findings()) {
                        sb.append("  - [").append(f.field("on")).append("] ").append(f.field("says"))
                          .append(formatFirstGround(f.grounds())).append('\n');
                    }
                }
                return sb.toString();
            }
        }
        return "Lens '" + slug + "' not found. Available: " + snap.lenses().stream().map(AnalyzeModel.FocusLens::slug).toList();
    }

    /**
     * BM25 + Reciprocal Rank Fusion search over all Base notes and saved Focus Lenses. Pure.
     * Supports camelCase, snake_case, kebab-case, and CJK tokens.
     */
    public static List<SearchHit> search(
            AnalyzeModel.AnalysisSnapshot snap,
            String query,
            Set<String> staleFiles,
            int limit) {
        if (snap == null || query == null || query.isBlank()) return List.of();
        List<String> qTokens = tokenize(query);
        if (qTokens.isEmpty()) return List.of();

        List<Doc> docs = buildIndex(snap, staleFiles);
        if (docs.isEmpty()) return List.of();

        // Compute document frequencies and average lengths for BM25
        Map<String, Integer> df = new HashMap<>();
        double totalLen = 0.0;
        for (Doc d : docs) {
            totalLen += d.tokens().size();
            Set<String> uniq = new HashSet<>(d.tokens());
            for (String t : uniq) df.merge(t, 1, Integer::sum);
        }
        double avgDl = Math.max(1.0, totalLen / docs.size());
        int N = docs.size();

        // Rank 1: BM25 over full text
        List<ScoredDoc> bm25Ranked = new ArrayList<>();
        // Rank 2: exact title/component/phrase match boost
        List<ScoredDoc> titleRanked = new ArrayList<>();
        String qLower = query.strip().toLowerCase(Locale.ROOT);

        for (Doc d : docs) {
            Map<String, Integer> tf = new HashMap<>();
            for (String t : d.tokens()) tf.merge(t, 1, Integer::sum);
            double bm25 = 0.0;
            int dl = Math.max(1, d.tokens().size());
            for (String qt : qTokens) {
                int f = tf.getOrDefault(qt, 0);
                if (f == 0) continue;
                int docFreq = df.getOrDefault(qt, 0);
                double idf = Math.log(1.0 + (N - docFreq + 0.5) / (docFreq + 0.5));
                bm25 += idf * (f * (BM25_K1 + 1.0)) / (f + BM25_K1 * (1.0 - BM25_B + BM25_B * (dl / avgDl)));
            }
            if (bm25 > 0.0) bm25Ranked.add(new ScoredDoc(d, bm25));

            double titleScore = 0.0;
            String tl = d.title().toLowerCase(Locale.ROOT);
            if (tl.contains(qLower)) titleScore += 5.0;
            for (String qt : qTokens) if (tl.contains(qt)) titleScore += 1.5;
            if (titleScore > 0.0) titleRanked.add(new ScoredDoc(d, titleScore));
        }

        bm25Ranked.sort(Comparator.comparingDouble(ScoredDoc::score).reversed());
        titleRanked.sort(Comparator.comparingDouble(ScoredDoc::score).reversed());

        // Reciprocal Rank Fusion
        Map<String, Double> rrf = new LinkedHashMap<>();
        Map<String, Doc> byId = new HashMap<>();
        for (int i = 0; i < bm25Ranked.size(); i++) {
            Doc d = bm25Ranked.get(i).doc();
            byId.put(d.id(), d);
            rrf.merge(d.id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < titleRanked.size(); i++) {
            Doc d = titleRanked.get(i).doc();
            byId.put(d.id(), d);
            rrf.merge(d.id(), 0.75 / (RRF_K + i + 1), Double::sum);
        }

        List<SearchHit> out = new ArrayList<>();
        for (Map.Entry<String, Double> e : rrf.entrySet()) {
            Doc d = byId.get(e.getKey());
            out.add(new SearchHit(d.id(), d.source(), d.type(), d.title(), d.snippet(), d.files(), e.getValue(), d.stale()));
        }
        out.sort(Comparator.comparingDouble(SearchHit::score).reversed());
        if (out.isEmpty()) return List.of();
        int cap = Math.min(Math.max(1, limit), out.size());
        return out.subList(0, cap);
    }

    /** Formats search results compactly for CLI / tool consumption. Pure. */
    public static String formatHits(List<SearchHit> hits, String query) {
        if (hits == null || hits.isEmpty()) return "No analysis notes matched \"" + query + "\".";
        StringBuilder sb = new StringBuilder("Matches for \"" + query + "\" (" + hits.size() + "):\n");
        for (int i = 0; i < hits.size(); i++) {
            SearchHit h = hits.get(i);
            sb.append(i + 1).append(". [").append(h.type());
            if (!"base".equals(h.source())) sb.append(" · lens:").append(h.source());
            sb.append("] ").append(h.title()).append(h.stale() ? " [stale]" : "").append('\n');
            if (!h.snippet().isBlank()) sb.append("   ").append(truncate(h.snippet(), 240)).append('\n');
            if (!h.files().isEmpty()) {
                sb.append("   files: ").append(String.join(", ", h.files().subList(0, Math.min(4, h.files().size())))).append('\n');
            }
        }
        return sb.toString();
    }

    /** Tokenizes ASCII identifiers (splitting camelCase/snake_case/kebab) and CJK bigrams/unigrams. Pure. */
    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) return List.of();
        String splitCamel = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        List<String> out = new ArrayList<>();
        StringBuilder ascii = new StringBuilder();
        StringBuilder cjk = new StringBuilder();

        for (int i = 0; i < splitCamel.length(); ) {
            int cp = splitCamel.codePointAt(i);
            i += Character.charCount(cp);
            if (isCjk(cp)) {
                flushAscii(ascii, out);
                cjk.appendCodePoint(cp);
            } else if (Character.isLetterOrDigit(cp)) {
                flushCjk(cjk, out);
                ascii.appendCodePoint(Character.toLowerCase(cp));
            } else {
                flushAscii(ascii, out);
                flushCjk(cjk, out);
            }
        }
        flushAscii(ascii, out);
        flushCjk(cjk, out);
        return out;
    }

    private static void flushAscii(StringBuilder sb, List<String> out) {
        if (sb.length() >= 2) out.add(sb.toString());
        sb.setLength(0);
    }

    private static void flushCjk(StringBuilder sb, List<String> out) {
        if (sb.isEmpty()) return;
        String s = sb.toString();
        for (int i = 0; i < s.length(); i++) out.add(s.substring(i, i + 1));
        for (int i = 0; i + 1 < s.length(); i++) out.add(s.substring(i, i + 2));
        sb.setLength(0);
    }

    private static boolean isCjk(int cp) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(cp);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.HIRAGANA
                || b == Character.UnicodeBlock.KATAKANA
                || b == Character.UnicodeBlock.HANGUL_SYLLABLES;
    }

    // ── Internal Index Helpers ────────────────────────────────────────────────

    private record Doc(String id, String source, String type, String title, String snippet, List<String> files, List<String> tokens, boolean stale) { }
    private record ScoredDoc(Doc doc, double score) { }

    private static List<Doc> buildIndex(AnalyzeModel.AnalysisSnapshot snap, Set<String> staleFiles) {
        List<Doc> docs = new ArrayList<>();
        if (snap.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snap.notes()) {
                String title = noteTitle(n);
                String body = noteText(n);
                List<String> files = groundFiles(n.grounds());
                boolean stale = isNoteStale(n, staleFiles);
                docs.add(new Doc(n.id(), "base", n.type(), title, body, files, tokenize(title + " " + body + " " + String.join(" ", files)), stale));
            }
        }
        if (snap.staticModules() != null) {
            for (AnalyzeModel.StaticModule m : snap.staticModules()) {
                List<String> files = new ArrayList<>();
                if (m.files() != null) files.addAll(m.files());
                if (m.testFiles() != null) files.addAll(m.testFiles());
                String title = "module " + m.name() + " (" + m.kind() + ")";
                String fileSummary = files.isEmpty() ? "" : String.join(", ", files.subList(0, Math.min(12, files.size())));
                boolean stale = files.stream().anyMatch(f -> matchesAnyPath(f, staleFiles));
                docs.add(new Doc("module:" + m.id(), "base", "module", title, fileSummary, files,
                        tokenize(m.name() + " " + m.kind() + " " + String.join(" ", files)), stale));
            }
        }
        if (snap.doors() != null) {
            for (int i = 0; i < snap.doors().size(); i++) {
                AnalyzeModel.StaticDoor d = snap.doors().get(i);
                String title = "[" + d.kind() + "] " + d.name();
                String body = (d.detail() == null ? "" : d.detail()) + (d.file() == null ? "" : " @ " + d.file() + ":" + d.line());
                List<String> files = d.file() == null || d.file().isBlank() ? List.of() : List.of(d.file());
                docs.add(new Doc("door:" + i, "base", "door", title, body.strip(), files,
                        tokenize(d.kind() + " " + d.name() + " " + body), matchesAnyPath(d.file(), staleFiles)));
            }
        }
        if (snap.tables() != null) {
            for (int i = 0; i < snap.tables().size(); i++) {
                AnalyzeModel.StaticTable t = snap.tables().get(i);
                String title = "table " + t.name() + " (" + t.storeKind() + ")";
                String body = t.file() == null ? "" : t.file() + ":" + t.line();
                List<String> files = t.file() == null || t.file().isBlank() ? List.of() : List.of(t.file());
                docs.add(new Doc("table:" + i, "base", "table", title, body, files,
                        tokenize(t.name() + " " + t.storeKind() + " " + body), matchesAnyPath(t.file(), staleFiles)));
            }
        }
        if (snap.opsSignals() != null) {
            for (int i = 0; i < snap.opsSignals().size(); i++) {
                AnalyzeModel.OpsSignal s = snap.opsSignals().get(i);
                String title = "[" + s.kind() + "] " + s.name();
                String body = (s.detail() == null ? "" : s.detail()) + (s.file() == null ? "" : " @ " + s.file());
                List<String> files = s.file() == null || s.file().isBlank() ? List.of() : List.of(s.file());
                docs.add(new Doc("ops:" + i, "base", "ops", title, body.strip(), files,
                        tokenize(s.kind() + " " + s.name() + " " + body), matchesAnyPath(s.file(), staleFiles)));
            }
        }
        if (snap.lenses() != null) {
            for (AnalyzeModel.FocusLens l : snap.lenses()) {
                String lSrc = l.slug();
                if (l.summary() != null && !l.summary().isBlank()) {
                    docs.add(new Doc("lens:" + lSrc + ":summary", lSrc, "lens_summary",
                            l.title(), l.summary(), l.citedFiles() == null ? List.of() : l.citedFiles(),
                            tokenize(l.title() + " " + l.prompt() + " " + l.summary()), l.stale()));
                }
                if (l.findings() != null) {
                    for (AnalyzeModel.AnalysisNote fn : l.findings()) {
                        String title = noteTitle(fn);
                        String body = noteText(fn);
                        List<String> files = groundFiles(fn.grounds());
                        docs.add(new Doc("lens:" + lSrc + ":" + fn.id(), lSrc, "lens_finding",
                                title, body, files, tokenize(title + " " + body), l.stale() || isNoteStale(fn, staleFiles)));
                    }
                }
                if (l.recommendations() != null) {
                    for (AnalyzeModel.LensRecommendation r : l.recommendations()) {
                        String text = r.currentState() + " " + r.proposal() + " " + r.tradeOffs();
                        List<String> files = groundFiles(r.grounds());
                        docs.add(new Doc("lens:" + lSrc + ":" + r.id(), lSrc, "lens_recommendation",
                                r.title(), r.proposal(), files, tokenize(r.title() + " " + text), l.stale()));
                    }
                }
            }
        }
        return docs;
    }

    private static String noteTitle(AnalyzeModel.AnalysisNote n) {
        for (String k : List.of("name", "title", "says", "what", "q")) {
            String v = n.field(k);
            if (!v.isBlank()) {
                String on = n.field("on");
                return (!on.isBlank() && !v.contains(on)) ? "[" + on + "] " + v : v;
            }
        }
        return n.type() + " " + n.id();
    }

    private static String noteText(AnalyzeModel.AnalysisNote n) {
        StringBuilder sb = new StringBuilder();
        for (String k : List.of("plain", "text", "for", "how", "says", "because", "does", "why", "passes", "fails", "ends")) {
            String v = n.field(k);
            if (!v.isBlank()) {
                if (!sb.isEmpty()) sb.append(" · ");
                sb.append(v);
            }
        }
        return sb.toString();
    }

    private static List<String> groundFiles(List<AnalyzeModel.Ground> gs) {
        if (gs == null || gs.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (AnalyzeModel.Ground g : gs) {
            if (g.file() != null && !g.file().isBlank()) out.add(g.file());
        }
        return new ArrayList<>(out);
    }

    static boolean isNoteStale(AnalyzeModel.AnalysisNote n, Set<String> staleFiles) {
        if (staleFiles == null || staleFiles.isEmpty() || n.grounds() == null) return false;
        for (AnalyzeModel.Ground g : n.grounds()) {
            if (g.file() != null && matchesAnyPath(g.file(), staleFiles)) return true;
        }
        return false;
    }

    static boolean matchesAnyPath(String file, Set<String> set) {
        if (file == null || set == null || set.isEmpty()) return false;
        if (set.contains(file)) return true;
        int colon = file.indexOf(':');
        if (colon > 0 && set.contains(file.substring(colon + 1))) return true;
        for (String s : set) {
            if (s.endsWith("/" + file) || file.endsWith("/" + s) || s.endsWith(":" + file)) return true;
        }
        return false;
    }

    public static AnalyzeModel.ComponentMetrics findComponent(AnalyzeModel.AnalysisSnapshot snap, String query) {
        if (snap == null || snap.analytics() == null || snap.analytics().components() == null || query == null) return null;
        String q = query.strip().toLowerCase(Locale.ROOT);
        for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
            if (cm.id().equalsIgnoreCase(q) || cm.name().equalsIgnoreCase(q)) return cm;
        }
        for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
            if (cm.name().toLowerCase(Locale.ROOT).contains(q) || cm.id().toLowerCase(Locale.ROOT).contains(q)) return cm;
        }
        return null;
    }

    public static AnalyzeModel.ComponentMetrics findComponentByFile(AnalyzeModel.AnalysisSnapshot snap, String relPath) {
        if (snap == null || snap.analytics() == null || snap.analytics().components() == null || relPath == null) return null;
        String q = relPath.strip().replace('\\', '/');
        while (q.startsWith("./")) q = q.substring(2);
        for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) {
            for (String f : cm.files()) {
                if (f.equals(q) || f.endsWith(":" + q) || f.endsWith("/" + q)) return cm;
            }
            for (String tf : cm.testFiles()) {
                if (tf.equals(q) || tf.endsWith(":" + q) || tf.endsWith("/" + q)) return cm;
            }
        }
        return null;
    }

    private static boolean matchesComponent(String fieldOn, String name, String id) {
        if (fieldOn == null || fieldOn.isBlank()) return false;
        return fieldOn.equalsIgnoreCase(name) || fieldOn.equalsIgnoreCase(id)
                || fieldOn.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT));
    }

    private static List<String> bfsPath(String start, String goal, Map<String, List<String>> adj) {
        Queue<String> q = new ArrayDeque<>();
        Map<String, String> prev = new HashMap<>();
        q.add(start);
        prev.put(start, null);
        while (!q.isEmpty()) {
            String u = q.poll();
            if (u.equals(goal)) {
                List<String> path = new ArrayList<>();
                for (String cur = goal; cur != null; cur = prev.get(cur)) path.add(cur);
                Collections.reverse(path);
                return path;
            }
            for (String v : adj.getOrDefault(u, List.of())) {
                if (!prev.containsKey(v)) {
                    prev.put(v, u);
                    q.add(v);
                }
            }
        }
        return null;
    }

    private static String formatFirstGround(List<AnalyzeModel.Ground> gs) {
        if (gs == null || gs.isEmpty()) return "";
        AnalyzeModel.Ground g = gs.get(0);
        if (g.file() == null || g.file().isBlank()) return "";
        return " (" + g.file() + (g.from() != null ? ":" + g.from() : "") + ")";
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, max - 1).strip() + "…";
    }
}
