package org.codezaiku.analyze;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java structural graph analytics and Kaplan-Meier survival estimation (zero external graph/ML libs).
 *
 * <ul>
 *   <li><strong>DSM Propagation Cost</strong> (MacCormack et al.): density of transitive reachability across
 *       ordered pairs {@code (i, j), i != j}.</li>
 *   <li><strong>Blast Radius</strong>: upstream callers transitively affected when a node changes, plus
 *       outbound transitive reach.</li>
 *   <li><strong>Tarjan Strongly Connected Components</strong>: exact circular dependency cycles (size &gt;= 2).</li>
 *   <li><strong>Link Overload</strong> (Garcia et al.): total degree strictly above {@code mean + sd} when
 *       {@code N >= 4} and {@code sd > 0}.</li>
 *   <li><strong>Brandes Normalized Betweenness Centrality</strong> &amp; <strong>PageRank</strong> (for
 *       prioritizing key architectural hubs in tight context budgets).</li>
 *   <li><strong>Own-Median Hotspot Quadrants</strong>: classifies internal components against the repository's
 *       own median 90-day churn (no hardcoded LOC thresholds, no 0-100 health scores).</li>
 *   <li><strong>Kaplan-Meier Median Survival</strong>: median finding age with log-log Brookmeyer-Crowley CI
 *       when {@code N >= 5} and survival crosses 0.5.</li>
 * </ul>
 */
public final class GraphAnatomy {

    private GraphAnatomy() { }

    public record AnatomyResult(
            double dsmPropagationCost,
            int cycleCount,
            List<List<String>> cycles,
            int crossRepoEdgeCount,
            Set<String> inCycleNodes,
            Set<String> linkOverloadNodes,
            Map<String, Integer> blastCount,
            Map<String, Double> blastShare,
            Map<String, Integer> outboundReach,
            Map<String, Integer> fanIn,
            Map<String, Integer> fanOut,
            Map<String, Double> betweenness,
            String betweennessMode,
            Map<String, Double> pageRank,
            Set<String> staticEdgeKeys
    ) { }

    public record SurvivalMedian(
            Double medianDays,
            Double ciLowDays,
            Double ciHighDays,
            String suppressedReason
    ) { }

    /** Computes full Day-1 structural graph anatomy over component IDs and directed edges. Pure. */
    public static AnatomyResult compute(List<String> nodeIds, List<AnalyzeModel.StaticEdge> edges) {
        LinkedHashSet<String> nodes = new LinkedHashSet<>();
        if (nodeIds != null) {
            for (String n : nodeIds) if (n != null && !n.isBlank()) nodes.add(n);
        }
        Map<String, LinkedHashSet<String>> outAdj = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> inAdj = new LinkedHashMap<>();
        for (String n : nodes) {
            outAdj.put(n, new LinkedHashSet<>());
            inAdj.put(n, new LinkedHashSet<>());
        }
        Set<String> staticEdgeKeys = new LinkedHashSet<>();
        Set<String> crossRepoKeys = new LinkedHashSet<>();
        if (edges != null) {
            for (AnalyzeModel.StaticEdge e : edges) {
                if (e == null || e.from() == null || e.to() == null || e.from().equals(e.to())) continue;
                nodes.add(e.from());
                nodes.add(e.to());
                outAdj.computeIfAbsent(e.from(), k -> new LinkedHashSet<>()).add(e.to());
                outAdj.computeIfAbsent(e.to(), k -> new LinkedHashSet<>());
                inAdj.computeIfAbsent(e.to(), k -> new LinkedHashSet<>()).add(e.from());
                inAdj.computeIfAbsent(e.from(), k -> new LinkedHashSet<>());
                String key = edgeKey(e.from(), e.to());
                staticEdgeKeys.add(key);
                if (e.crossRepo()) crossRepoKeys.add(key);
            }
        }

        List<String> ordered = new ArrayList<>(nodes);
        int n = ordered.size();
        Map<String, Integer> blastCount = new LinkedHashMap<>();
        Map<String, Double> blastShare = new LinkedHashMap<>();
        Map<String, Integer> outboundReach = new LinkedHashMap<>();
        Map<String, Integer> fanIn = new LinkedHashMap<>();
        Map<String, Integer> fanOut = new LinkedHashMap<>();

        long totalReachable = 0;
        for (String u : ordered) {
            int upstream = bfsCount(u, inAdj);
            int downstream = bfsCount(u, outAdj);
            blastCount.put(u, upstream);
            blastShare.put(u, n > 1 ? round6((double) upstream / (n - 1)) : 0.0);
            outboundReach.put(u, downstream);
            totalReachable += downstream;
            fanIn.put(u, inAdj.getOrDefault(u, new LinkedHashSet<>()).size());
            fanOut.put(u, outAdj.getOrDefault(u, new LinkedHashSet<>()).size());
        }

        double dsmPc = n >= 2 ? round6((double) totalReachable / ((double) n * (n - 1))) : 0.0;

        List<List<String>> cycles = tarjanCycles(ordered, outAdj);
        Set<String> inCycleNodes = new LinkedHashSet<>();
        for (List<String> scc : cycles) inCycleNodes.addAll(scc);

        Set<String> linkOverload = computeLinkOverload(ordered, fanIn, fanOut);
        String betweennessMode = n > BETWEENNESS_SAMPLE_THRESHOLD ? "sampled_200" : "exact";
        Map<String, Double> betweenness = brandesBetweenness(ordered, outAdj);
        Map<String, Double> pageRank = computePageRank(ordered, outAdj, inAdj);

        return new AnatomyResult(
                dsmPc,
                cycles.size(),
                cycles,
                crossRepoKeys.size(),
                inCycleNodes,
                linkOverload,
                blastCount,
                blastShare,
                outboundReach,
                fanIn,
                fanOut,
                betweenness,
                betweennessMode,
                pageRank,
                staticEdgeKeys
        );
    }

    /** Reverse-BFS upstream callers and forward-BFS downstream dependents of one node. Pure. */
    public record BlastNeighborhood(Set<String> upstreamCallers, Set<String> downstreamDeps) { }

    public static BlastNeighborhood neighborhood(String targetId, List<AnalyzeModel.StaticEdge> edges) {
        Map<String, LinkedHashSet<String>> outAdj = new HashMap<>();
        Map<String, LinkedHashSet<String>> inAdj = new HashMap<>();
        if (edges != null) {
            for (AnalyzeModel.StaticEdge e : edges) {
                if (e == null || e.from() == null || e.to() == null || e.from().equals(e.to())) continue;
                outAdj.computeIfAbsent(e.from(), k -> new LinkedHashSet<>()).add(e.to());
                inAdj.computeIfAbsent(e.to(), k -> new LinkedHashSet<>()).add(e.from());
            }
        }
        return new BlastNeighborhood(bfsSet(targetId, inAdj), bfsSet(targetId, outAdj));
    }

    public static String edgeKey(String from, String to) {
        return from + "->" + to;
    }

    private static int bfsCount(String start, Map<String, LinkedHashSet<String>> adj) {
        return bfsSet(start, adj).size();
    }

    private static Set<String> bfsSet(String start, Map<String, LinkedHashSet<String>> adj) {
        Set<String> visited = new LinkedHashSet<>();
        if (start == null) return visited;
        Deque<String> q = new ArrayDeque<>();
        q.add(start);
        while (!q.isEmpty()) {
            String cur = q.poll();
            Set<String> nexts = adj.get(cur);
            if (nexts == null) continue;
            for (String nx : nexts) {
                if (!nx.equals(start) && visited.add(nx)) q.add(nx);
            }
        }
        return visited;
    }

    /** Iterative-safe Tarjan SCC finding all cycles of size &gt;= 2 in deterministic order. */
    private static List<List<String>> tarjanCycles(List<String> nodes, Map<String, LinkedHashSet<String>> outAdj) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> low = new HashMap<>();
        Set<String> onStack = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        List<List<String>> cycles = new ArrayList<>();
        int[] nextIdx = {0};

        for (String v : nodes) {
            if (!index.containsKey(v)) {
                strongConnect(v, outAdj, index, low, onStack, stack, nextIdx, cycles);
            }
        }
        cycles.sort(Comparator.comparing((List<String> c) -> c.isEmpty() ? "" : c.get(0)));
        return cycles;
    }

    private static void strongConnect(
            String v,
            Map<String, LinkedHashSet<String>> outAdj,
            Map<String, Integer> index,
            Map<String, Integer> low,
            Set<String> onStack,
            Deque<String> stack,
            int[] nextIdx,
            List<List<String>> cycles) {
        int vIdx = nextIdx[0]++;
        index.put(v, vIdx);
        low.put(v, vIdx);
        stack.push(v);
        onStack.add(v);

        for (String w : outAdj.getOrDefault(v, new LinkedHashSet<>())) {
            if (!index.containsKey(w)) {
                strongConnect(w, outAdj, index, low, onStack, stack, nextIdx, cycles);
                low.put(v, Math.min(low.get(v), low.get(w)));
            } else if (onStack.contains(w)) {
                low.put(v, Math.min(low.get(v), index.get(w)));
            }
        }

        if (low.get(v).equals(index.get(v))) {
            List<String> scc = new ArrayList<>();
            while (true) {
                String w = stack.pop();
                onStack.remove(w);
                scc.add(w);
                if (w.equals(v)) break;
            }
            if (scc.size() >= 2) {
                Collections.sort(scc);
                cycles.add(scc);
            }
        }
    }

    private static Set<String> computeLinkOverload(List<String> nodes, Map<String, Integer> fanIn, Map<String, Integer> fanOut) {
        Set<String> out = new LinkedHashSet<>();
        int n = nodes.size();
        if (n < 4) return out;
        double[] deg = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) {
            String u = nodes.get(i);
            deg[i] = fanIn.getOrDefault(u, 0) + fanOut.getOrDefault(u, 0);
            sum += deg[i];
        }
        double mean = sum / n;
        double sq = 0;
        for (double d : deg) sq += (d - mean) * (d - mean);
        double sd = Math.sqrt(sq / n);
        if (sd <= 0.0) return out;
        double threshold = mean + sd;
        for (int i = 0; i < n; i++) {
            if (deg[i] > threshold && deg[i] >= 3) out.add(nodes.get(i));
        }
        return out;
    }

    /** Above this node count, Brandes centrality uses deterministic strided source sampling for sub-second speed. */
    static final int BETWEENNESS_SAMPLE_THRESHOLD = 500;
    static final int BETWEENNESS_SAMPLE_SOURCES = 200;

    /** Brandes' O(VE) normalized directed betweenness centrality (deterministic strided sampling when {@code n > 500}). */
    private static Map<String, Double> brandesBetweenness(List<String> nodes, Map<String, LinkedHashSet<String>> outAdj) {
        Map<String, Double> cb = new LinkedHashMap<>();
        for (String v : nodes) cb.put(v, 0.0);
        int n = nodes.size();
        if (n < 3) return cb;

        List<String> sources;
        double sampleScale = 1.0;
        if (n > BETWEENNESS_SAMPLE_THRESHOLD) {
            int k = Math.min(n, BETWEENNESS_SAMPLE_SOURCES);
            sources = new ArrayList<>(k);
            for (int i = 0; i < k; i++) {
                sources.add(nodes.get((int) ((long) i * n / k)));
            }
            sampleScale = (double) n / k;
        } else {
            sources = nodes;
        }

        for (String s : sources) {
            Deque<String> stack = new ArrayDeque<>();
            Map<String, List<String>> pred = new HashMap<>();
            Map<String, Double> sigma = new HashMap<>();
            Map<String, Integer> dist = new HashMap<>();
            for (String v : nodes) {
                pred.put(v, new ArrayList<>());
                sigma.put(v, 0.0);
                dist.put(v, -1);
            }
            sigma.put(s, 1.0);
            dist.put(s, 0);
            Deque<String> q = new ArrayDeque<>();
            q.add(s);

            while (!q.isEmpty()) {
                String v = q.poll();
                stack.push(v);
                int dv = dist.get(v);
                for (String w : outAdj.getOrDefault(v, new LinkedHashSet<>())) {
                    if (dist.get(w) < 0) {
                        q.add(w);
                        dist.put(w, dv + 1);
                    }
                    if (dist.get(w) == dv + 1) {
                        sigma.put(w, sigma.get(w) + sigma.get(v));
                        pred.get(w).add(v);
                    }
                }
            }

            Map<String, Double> delta = new HashMap<>();
            for (String v : nodes) delta.put(v, 0.0);
            while (!stack.isEmpty()) {
                String w = stack.pop();
                double sw = sigma.get(w);
                if (sw <= 0.0) continue;
                for (String v : pred.get(w)) {
                    double coeff = (sigma.get(v) / sw) * (1.0 + delta.get(w));
                    delta.put(v, delta.get(v) + coeff);
                }
                if (!w.equals(s)) {
                    cb.put(w, cb.get(w) + delta.get(w));
                }
            }
        }

        double norm = sampleScale / ((double) (n - 1) * (n - 2));
        for (String v : nodes) cb.put(v, round6(cb.get(v) * norm));
        return cb;
    }

    /** Power-iteration PageRank (d=0.85, 30 iterations) over directed dependency graph. */
    private static Map<String, Double> computePageRank(
            List<String> nodes,
            Map<String, LinkedHashSet<String>> outAdj,
            Map<String, LinkedHashSet<String>> inAdj) {
        Map<String, Double> pr = new LinkedHashMap<>();
        int n = nodes.size();
        if (n == 0) return pr;
        double init = 1.0 / n;
        for (String v : nodes) pr.put(v, init);
        double d = 0.85;
        for (int iter = 0; iter < 30; iter++) {
            double danglingSum = 0.0;
            for (String v : nodes) {
                if (outAdj.getOrDefault(v, new LinkedHashSet<>()).isEmpty()) danglingSum += pr.get(v);
            }
            Map<String, Double> next = new LinkedHashMap<>(n * 2);
            double base = (1.0 - d) / n + d * danglingSum / n;
            for (String v : nodes) {
                double sum = 0.0;
                for (String u : inAdj.getOrDefault(v, new LinkedHashSet<>())) {
                    int deg = outAdj.getOrDefault(u, new LinkedHashSet<>()).size();
                    if (deg > 0) sum += pr.get(u) / deg;
                }
                next.put(v, base + d * sum);
            }
            pr = next;
        }
        for (String v : nodes) pr.put(v, round6(pr.get(v)));
        return pr;
    }

    /**
     * Classifies each component into {@code hotspot_high | active_clean | dormant_risk | stable_low}
     * strictly against the repository's own median internal 90-day churn. Pure.
     */
    public static Map<String, String> classifyHotspots(
            List<String> componentIds,
            Set<String> outsideIds,
            Map<String, Integer> churnCommits,
            Map<String, Integer> churnLines,
            Map<String, Integer> openFindings) {
        Map<String, String> out = new LinkedHashMap<>();
        if (componentIds == null || componentIds.isEmpty()) return out;
        List<String> internal = new ArrayList<>();
        for (String id : componentIds) {
            if (outsideIds == null || !outsideIds.contains(id)) internal.add(id);
        }
        double medianCommits = medianInt(internal, churnCommits);
        double medianLines = medianInt(internal, churnLines);

        for (String id : componentIds) {
            boolean isOutside = outsideIds != null && outsideIds.contains(id);
            int cc = churnCommits.getOrDefault(id, 0);
            int cl = churnLines.getOrDefault(id, 0);
            boolean highChurn;
            if (isOutside || cc <= 0) {
                highChurn = false;
            } else if (internal.size() == 1) {
                highChurn = true;
            } else if (cc > medianCommits) {
                highChurn = true;
            } else {
                highChurn = cc == medianCommits && medianCommits > 0 && cl > medianLines;
            }
            boolean hasRisk = openFindings.getOrDefault(id, 0) > 0;
            if (highChurn && hasRisk) out.put(id, "hotspot_high");
            else if (highChurn) out.put(id, "active_clean");
            else if (hasRisk) out.put(id, "dormant_risk");
            else out.put(id, "stable_low");
        }
        return out;
    }

    private static double medianInt(List<String> ids, Map<String, Integer> vals) {
        if (ids.isEmpty()) return 0.0;
        int[] a = new int[ids.size()];
        for (int i = 0; i < ids.size(); i++) a[i] = vals.getOrDefault(ids.get(i), 0);
        Arrays.sort(a);
        int m = a.length / 2;
        return (a.length % 2 == 1) ? a[m] : (a[m - 1] + a[m]) / 2.0;
    }

    /**
     * Kaplan-Meier median survival time (days) with Greenwood variance + log-log 95% CI.
     * Each entry is {@code [durationDays, eventObserved (1.0 = resolved, 0.0 = right-censored)]}.
     * Suppresses cleanly when fewer than 5 observations exist or survival never crosses 0.5. Pure.
     */
    public static SurvivalMedian kaplanMeierMedian(List<double[]> observations) {
        if (observations == null || observations.size() < 5) {
            return new SurvivalMedian(null, null, null, "finding_survival:fewer_than_5_findings");
        }
        List<double[]> sorted = new ArrayList<>(observations);
        sorted.sort(Comparator.comparingDouble(o -> o[0]));

        int atRisk = sorted.size();
        double surv = 1.0;
        double greenwoodSum = 0.0;
        List<double[]> curve = new ArrayList<>(); // [time, surv, ciLow, ciHigh]

        int i = 0;
        while (i < sorted.size()) {
            double t = sorted.get(i)[0];
            int events = 0;
            int censored = 0;
            while (i < sorted.size() && sorted.get(i)[0] == t) {
                if (sorted.get(i)[1] > 0.5) events++;
                else censored++;
                i++;
            }
            if (events > 0 && atRisk > 0) {
                surv *= (1.0 - (double) events / atRisk);
                if (atRisk > events) {
                    greenwoodSum += (double) events / ((double) atRisk * (atRisk - events));
                }
                double lo = surv;
                double hi = surv;
                if (surv > 0.0 && surv < 1.0 && greenwoodSum > 0.0) {
                    double logS = Math.log(surv);
                    double seLogLog = Math.sqrt(greenwoodSum) / Math.abs(logS);
                    double z = 1.959964;
                    double c1 = Math.pow(surv, Math.exp(z * seLogLog));
                    double c2 = Math.pow(surv, Math.exp(-z * seLogLog));
                    lo = Math.min(c1, c2);
                    hi = Math.max(c1, c2);
                }
                curve.add(new double[]{t, surv, lo, hi});
            }
            atRisk -= (events + censored);
        }

        Double median = null;
        Double ciLow = null;
        Double ciHigh = null;
        for (double[] pt : curve) {
            if (median == null && pt[1] <= 0.5) median = round2(pt[0]);
            if (ciLow == null && pt[2] <= 0.5) ciLow = round2(pt[0]);
            if (ciHigh == null && pt[3] <= 0.5) ciHigh = round2(pt[0]);
        }
        if (median == null) {
            return new SurvivalMedian(null, null, null, "finding_survival:median_not_reached");
        }
        return new SurvivalMedian(median, ciLow, ciHigh, null);
    }

    static double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
