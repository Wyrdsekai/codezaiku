package org.codezaiku.analyze;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure-Java Day-1 Behavioral Git Analytics (validated methods from MSR literature):
 * <ul>
 *   <li><strong>Moonen Hidden Change Coupling:</strong> filters commits strictly to {@code 2..8} touched files
 *       within 180d, support &gt;= 3, positive leverage {@code P(A,B) - P(A)*P(B)}, tagged against declared
 *       static edges.</li>
 *   <li><strong>90-Day Churn &amp; 30-Day Nagappan Change Bursts:</strong> consecutive commits within 1 day;
 *       burst length &gt;= 3 flags active instability.</li>
 *   <li><strong>Fritz DOA + Avelino DOA-Greedy Truck Factor + 90d Shannon Ownership Entropy:</strong>
 *       strictly framed as system continuity risk (never developer performance), suppressed cleanly on thin
 *       data (&lt; 3 files or &lt; 3 commits).</li>
 *   <li><strong>14-Day Rework &amp; Revert Trend:</strong> monthly share of commits touching files edited in the
 *       prior 14 days or reverts, tested via Mann-Kendall only when &gt;= 6 active months exist.</li>
 * </ul>
 */
public final class GitBehavior {

    private GitBehavior() { }

    public static final long DAY_MS = 86_400_000L;
    public static final int COUPLING_WINDOW_DAYS = 180;
    public static final int COUPLING_MIN_FILES = 2;
    public static final int COUPLING_MAX_FILES = 8;
    public static final int COUPLING_MIN_SUPPORT = 3;
    public static final int MAX_HIDDEN_COUPLINGS = 50;
    public static final int CHURN_WINDOW_DAYS = 90;
    public static final int BURST_WINDOW_DAYS = 30;
    public static final long BURST_GAP_MS = DAY_MS;
    public static final int BURST_MIN_LEN = 3;
    public static final int DOA_WINDOW_DAYS = 180;
    public static final int ENTROPY_WINDOW_DAYS = 90;
    public static final int DOA_MIN_FILES = 3;
    public static final int DOA_MIN_COMMITS = 3;
    public static final double DOA_THRESHOLD = 3.293;
    public static final double DOA_NORM_THRESHOLD = 0.75;
    public static final int REWORK_LOOKBACK_DAYS = 14;
    public static final int REWORK_HISTORY_DAYS = 365;
    public static final int REWORK_MIN_ACTIVE_MONTHS = 6;

    public record BehaviorResult(
            Map<String, Integer> churn90dCommits,
            Map<String, Integer> churn90dLines,
            Map<String, Integer> activeBurstLen,
            Map<String, Integer> truckFactor,
            Map<String, Double> ownershipEntropy90d,
            Map<String, Double> topAuthorDoaShare,
            List<AnalyzeModel.HiddenCoupling> couplings,
            Double rework14dRatio,
            String reworkTrendDir,
            Double reworkPValue,
            List<String> suppressedReasons
    ) { }

    /**
     * Computes all behavioral git analytics over chronological commit events mapped to component IDs.
     * {@code fileToComponent} maps repo-qualified file path ({@code repoId + ":" + relPath} or {@code relPath})
     * to its owning component ID. Pure.
     */
    public static BehaviorResult compute(
            List<String> componentIds,
            Map<String, String> fileToComponent,
            List<AnalyzeModel.GitCommitEvent> rawEvents,
            Set<String> staticEdgeKeys,
            long windowEndMs) {

        List<String> suppressed = new ArrayList<>();
        Map<String, Integer> churnCommits = new LinkedHashMap<>();
        Map<String, Integer> churnLines = new LinkedHashMap<>();
        Map<String, Integer> burstLen = new LinkedHashMap<>();
        Map<String, Integer> truckFactor = new LinkedHashMap<>();
        Map<String, Double> entropy90 = new LinkedHashMap<>();
        Map<String, Double> topDoaShare = new LinkedHashMap<>();
        for (String c : componentIds) {
            churnCommits.put(c, 0);
            churnLines.put(c, 0);
            burstLen.put(c, 0);
        }

        if (rawEvents == null || rawEvents.isEmpty()) {
            suppressed.add("git_behavior:no_git_history");
            return new BehaviorResult(churnCommits, churnLines, burstLen, truckFactor, entropy90, topDoaShare,
                    List.of(), null, "thin", null, suppressed);
        }

        List<AnalyzeModel.GitCommitEvent> events = new ArrayList<>();
        for (AnalyzeModel.GitCommitEvent ev : rawEvents) {
            if (ev.commitMs() > 0 && ev.commitMs() <= windowEndMs) events.add(ev);
        }
        events.sort(Comparator.comparingLong(AnalyzeModel.GitCommitEvent::commitMs)
                .thenComparing(AnalyzeModel.GitCommitEvent::commitSha));

        if (events.isEmpty()) {
            suppressed.add("git_behavior:no_commits_in_window");
            return new BehaviorResult(churnCommits, churnLines, burstLen, truckFactor, entropy90, topDoaShare,
                    List.of(), null, "thin", null, suppressed);
        }

        // Precompute component set per commit
        List<List<String>> commitComps = new ArrayList<>(events.size());
        for (AnalyzeModel.GitCommitEvent ev : events) {
            LinkedHashSet<String> cs = new LinkedHashSet<>();
            for (String f : ev.files()) {
                String comp = fileToComponent.get(f);
                if (comp != null) cs.add(comp);
            }
            commitComps.add(new ArrayList<>(cs));
        }

        computeChurnAndBursts(componentIds, events, commitComps, windowEndMs, churnCommits, churnLines, burstLen);
        List<AnalyzeModel.HiddenCoupling> couplings = computeChangeCouplings(events, commitComps, staticEdgeKeys, windowEndMs);
        computeContinuityRisk(componentIds, fileToComponent, events, commitComps, windowEndMs, truckFactor, entropy90, topDoaShare);
        ReworkTrend rw = computeReworkTrend(events, windowEndMs);
        if (rw.suppressedReason() != null) suppressed.add(rw.suppressedReason());

        return new BehaviorResult(
                churnCommits, churnLines, burstLen,
                truckFactor, entropy90, topDoaShare,
                couplings,
                rw.ratio(), rw.direction(), rw.pValue(),
                suppressed
        );
    }

    private static void computeChurnAndBursts(
            List<String> componentIds,
            List<AnalyzeModel.GitCommitEvent> events,
            List<List<String>> commitComps,
            long windowEndMs,
            Map<String, Integer> churnCommits,
            Map<String, Integer> churnLines,
            Map<String, Integer> burstLen) {
        long churnStart = windowEndMs - CHURN_WINDOW_DAYS * DAY_MS;
        long burstStart = windowEndMs - BURST_WINDOW_DAYS * DAY_MS;
        Map<String, List<Long>> burstTimes = new HashMap<>();

        for (int idx = 0; idx < events.size(); idx++) {
            AnalyzeModel.GitCommitEvent ev = events.get(idx);
            List<String> comps = commitComps.get(idx);
            if (comps.isEmpty()) continue;
            if (ev.commitMs() >= churnStart) {
                int totalLines = Math.max(0, ev.linesAdded()) + Math.max(0, ev.linesDeleted());
                int perComp = totalLines > 0 ? (int) Math.round((double) totalLines / comps.size()) : 0;
                for (String c : comps) {
                    if (churnCommits.containsKey(c)) {
                        churnCommits.merge(c, 1, Integer::sum);
                        churnLines.merge(c, perComp, Integer::sum);
                    }
                }
            }
            if (ev.commitMs() >= burstStart) {
                for (String c : comps) {
                    if (churnCommits.containsKey(c)) {
                        burstTimes.computeIfAbsent(c, k -> new ArrayList<>()).add(ev.commitMs());
                    }
                }
            }
        }

        for (String c : componentIds) {
            List<Long> times = burstTimes.get(c);
            if (times == null || times.isEmpty()) {
                burstLen.put(c, 0);
                continue;
            }
            Collections.sort(times);
            int maxRun = 1;
            int cur = 1;
            for (int i = 1; i < times.size(); i++) {
                if (times.get(i) - times.get(i - 1) <= BURST_GAP_MS) {
                    cur++;
                    if (cur > maxRun) maxRun = cur;
                } else {
                    cur = 1;
                }
            }
            burstLen.put(c, maxRun);
        }
    }

    /** Moonen et al. 2..8-file commit filter, support >= 3, positive leverage P(A,B)-P(A)P(B). */
    public static List<AnalyzeModel.HiddenCoupling> computeChangeCouplings(
            List<AnalyzeModel.GitCommitEvent> events,
            List<List<String>> commitComps,
            Set<String> staticEdgeKeys,
            long windowEndMs) {
        long startMs = windowEndMs - COUPLING_WINDOW_DAYS * DAY_MS;
        List<List<String>> txns = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            AnalyzeModel.GitCommitEvent ev = events.get(i);
            if (ev.commitMs() < startMs || ev.commitMs() > windowEndMs) continue;
            int touched = ev.files().size();
            if (touched < COUPLING_MIN_FILES || touched > COUPLING_MAX_FILES) continue;
            List<String> comps = commitComps.get(i);
            if (!comps.isEmpty()) {
                List<String> sorted = new ArrayList<>(comps);
                Collections.sort(sorted);
                txns.add(sorted);
            }
        }

        int nTxns = txns.size();
        if (nTxns < COUPLING_MIN_SUPPORT) return List.of();

        Map<String, Integer> compCount = new HashMap<>();
        Map<String, Integer> pairCount = new HashMap<>();
        for (List<String> comps : txns) {
            for (String c : comps) compCount.merge(c, 1, Integer::sum);
            for (int a = 0; a < comps.size(); a++) {
                for (int b = a + 1; b < comps.size(); b++) {
                    String pairKey = comps.get(a) + "\u0000" + comps.get(b);
                    pairCount.merge(pairKey, 1, Integer::sum);
                }
            }
        }

        List<AnalyzeModel.HiddenCoupling> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> e : pairCount.entrySet()) {
            int support = e.getValue();
            if (support < COUPLING_MIN_SUPPORT) continue;
            int sep = e.getKey().indexOf('\u0000');
            String a = e.getKey().substring(0, sep);
            String b = e.getKey().substring(sep + 1);
            int ca = compCount.get(a);
            int cb = compCount.get(b);
            double pa = (double) ca / nTxns;
            double pb = (double) cb / nTxns;
            double pab = (double) support / nTxns;
            double confAB = (double) support / ca;
            double confBA = (double) support / cb;
            double leverage = pab - pa * pb;
            boolean allCochange = support == nTxns && ca == nTxns && cb == nTxns;
            if (leverage <= 0.0 && !allCochange) continue;
            boolean hasEdge = staticEdgeKeys != null && (staticEdgeKeys.contains(GraphAnatomy.edgeKey(a, b))
                    || staticEdgeKeys.contains(GraphAnatomy.edgeKey(b, a)));
            rows.add(new AnalyzeModel.HiddenCoupling(
                    a, b, support,
                    GraphAnatomy.round6(confAB),
                    GraphAnatomy.round6(confBA),
                    GraphAnatomy.round6(leverage),
                    hasEdge,
                    COUPLING_WINDOW_DAYS));
        }

        rows.sort(Comparator.comparingDouble(AnalyzeModel.HiddenCoupling::leverage).reversed()
                .thenComparing(Comparator.comparingDouble((AnalyzeModel.HiddenCoupling r) -> Math.max(r.confidenceAB(), r.confidenceBA())).reversed())
                .thenComparing(Comparator.comparingInt(AnalyzeModel.HiddenCoupling::support).reversed())
                .thenComparing(AnalyzeModel.HiddenCoupling::compA)
                .thenComparing(AnalyzeModel.HiddenCoupling::compB));

        return rows.size() > MAX_HIDDEN_COUPLINGS ? rows.subList(0, MAX_HIDDEN_COUPLINGS) : rows;
    }

    private static void computeContinuityRisk(
            List<String> componentIds,
            Map<String, String> fileToComponent,
            List<AnalyzeModel.GitCommitEvent> events,
            List<List<String>> commitComps,
            long windowEndMs,
            Map<String, Integer> truckFactor,
            Map<String, Double> entropy90,
            Map<String, Double> topDoaShare) {

        Map<String, String> fileCreators = new HashMap<>();
        for (AnalyzeModel.GitCommitEvent ev : events) {
            for (String f : ev.files()) fileCreators.putIfAbsent(f, ev.authorKey());
        }

        long doaStart = windowEndMs - DOA_WINDOW_DAYS * DAY_MS;
        long entStart = windowEndMs - ENTROPY_WINDOW_DAYS * DAY_MS;

        Map<String, Integer> recentCommits = new HashMap<>();
        Map<String, Integer> fullCommits = new HashMap<>();
        Map<String, Map<String, Map<String, Integer>>> recentFileAuthors = new HashMap<>();
        Map<String, Map<String, Map<String, Integer>>> fullFileAuthors = new HashMap<>();
        Map<String, Map<String, Integer>> entAuthors = new HashMap<>();

        Set<String> valid = new LinkedHashSet<>(componentIds);
        for (int i = 0; i < events.size(); i++) {
            AnalyzeModel.GitCommitEvent ev = events.get(i);
            boolean in180 = ev.commitMs() >= doaStart;
            boolean in90 = ev.commitMs() >= entStart;
            for (String cm : commitComps.get(i)) {
                if (!valid.contains(cm)) continue;
                fullCommits.merge(cm, 1, Integer::sum);
                if (in180) recentCommits.merge(cm, 1, Integer::sum);
                if (in90) entAuthors.computeIfAbsent(cm, k -> new HashMap<>()).merge(ev.authorKey(), 1, Integer::sum);
            }
            for (String f : ev.files()) {
                String cm = fileToComponent.get(f);
                if (cm == null || !valid.contains(cm)) continue;
                fullFileAuthors.computeIfAbsent(cm, k -> new HashMap<>())
                        .computeIfAbsent(f, k -> new HashMap<>())
                        .merge(ev.authorKey(), 1, Integer::sum);
                if (in180) {
                    recentFileAuthors.computeIfAbsent(cm, k -> new HashMap<>())
                            .computeIfAbsent(f, k -> new HashMap<>())
                            .merge(ev.authorKey(), 1, Integer::sum);
                }
            }
        }

        for (String cm : componentIds) {
            Map<String, Integer> ec = entAuthors.get(cm);
            if (ec != null) {
                int total90 = ec.values().stream().mapToInt(Integer::intValue).sum();
                if (total90 >= DOA_MIN_COMMITS) {
                    double h = 0.0;
                    for (int cnt : ec.values()) {
                        if (cnt > 0) {
                            double p = (double) cnt / total90;
                            h -= p * (Math.log(p) / Math.log(2.0));
                        }
                    }
                    entropy90.put(cm, GraphAnatomy.round6(Math.max(0.0, h)));
                }
            }

            Map<String, Map<String, Integer>> recFa = recentFileAuthors.getOrDefault(cm, Map.of());
            Map<String, Map<String, Integer>> fullFa = fullFileAuthors.getOrDefault(cm, Map.of());
            if (recentCommits.getOrDefault(cm, 0) >= DOA_MIN_COMMITS && recFa.size() >= DOA_MIN_FILES) {
                double[] res = doaTruckFactorAndShare(recFa, fileCreators);
                truckFactor.put(cm, (int) res[0]);
                topDoaShare.put(cm, res[1]);
            } else if (fullCommits.getOrDefault(cm, 0) >= DOA_MIN_COMMITS && fullFa.size() >= DOA_MIN_FILES) {
                double[] res = doaTruckFactorAndShare(fullFa, fileCreators);
                truckFactor.put(cm, (int) res[0]);
                topDoaShare.put(cm, res[1]);
            }
        }
    }

    /** Fritz DOA + Avelino DOA-greedy Truck Factor. Pure. */
    static double[] doaTruckFactorAndShare(
            Map<String, Map<String, Integer>> fileAuthors,
            Map<String, String> fileCreators) {
        Map<String, Set<String>> authorship = new HashMap<>();
        Map<String, Double> authorDoaSum = new HashMap<>();

        for (Map.Entry<String, Map<String, Integer>> fe : fileAuthors.entrySet()) {
            String f = fe.getKey();
            Map<String, Integer> counts = fe.getValue();
            int totalEdits = counts.values().stream().mapToInt(Integer::intValue).sum();
            String creator = fileCreators.get(f);
            Map<String, Double> scores = new HashMap<>();
            double maxScore = 0.0;
            for (Map.Entry<String, Integer> ae : counts.entrySet()) {
                String author = ae.getKey();
                int own = ae.getValue();
                int created = author.equals(creator) ? 1 : 0;
                int others = Math.max(0, totalEdits - own);
                double score = DOA_THRESHOLD + 1.098 * created + 0.164 * own - 0.321 * Math.log(1.0 + others);
                scores.put(author, score);
                if (score > maxScore) maxScore = score;
                if (score > 0.0) authorDoaSum.merge(author, score, Double::sum);
            }
            for (Map.Entry<String, Double> se : scores.entrySet()) {
                double norm = maxScore > 0.0 ? se.getValue() / maxScore : 0.0;
                if (se.getValue() >= DOA_THRESHOLD && norm >= DOA_NORM_THRESHOLD) {
                    authorship.computeIfAbsent(se.getKey(), k -> new LinkedHashSet<>()).add(f);
                }
            }
        }

        double totalDoa = authorDoaSum.values().stream().mapToDouble(Double::doubleValue).sum();
        double maxDoa = authorDoaSum.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        double topShare = totalDoa > 0.0 ? GraphAnatomy.round6(maxDoa / totalDoa) : 0.0;

        int nFiles = fileAuthors.size();
        List<String> authors = new ArrayList<>(authorship.keySet());
        Collections.sort(authors);
        Set<String> removed = new LinkedHashSet<>();
        int tf = 0;

        while (true) {
            Set<String> covered = new LinkedHashSet<>();
            for (String a : authors) {
                if (!removed.contains(a)) covered.addAll(authorship.getOrDefault(a, Set.of()));
            }
            if (covered.size() < nFiles / 2.0) break;
            String best = null;
            int bestCover = -1;
            double bestDoa = -1.0;
            for (String a : authors) {
                if (removed.contains(a)) continue;
                int c = 0;
                for (String f : authorship.getOrDefault(a, Set.of())) if (covered.contains(f)) c++;
                if (c <= 0) continue;
                double d = authorDoaSum.getOrDefault(a, 0.0);
                if (c > bestCover || (c == bestCover && d > bestDoa)) {
                    best = a;
                    bestCover = c;
                    bestDoa = d;
                }
            }
            if (best == null) break;
            removed.add(best);
            tf++;
        }
        return new double[]{tf, topShare};
    }

    public record ReworkTrend(Double ratio, String direction, Double pValue, String suppressedReason) { }

    /** 14-day rework + revert ratio and monthly Mann-Kendall trend (>= 6 active months required). Pure. */
    public static ReworkTrend computeReworkTrend(List<AnalyzeModel.GitCommitEvent> events, long windowEndMs) {
        long startMs = windowEndMs - REWORK_HISTORY_DAYS * DAY_MS;
        long lookbackMs = REWORK_LOOKBACK_DAYS * DAY_MS;

        Map<String, Long> lastEdit = new HashMap<>();
        TreeMap<YearMonth, Integer> monthlyTotal = new TreeMap<>();
        TreeMap<YearMonth, Integer> monthlyRework = new TreeMap<>();
        int totalCommits = 0;
        int totalRework = 0;

        for (AnalyzeModel.GitCommitEvent ev : events) {
            if (ev.commitMs() > windowEndMs) break;
            boolean isRework = ev.revert();
            if (!isRework) {
                for (String f : ev.files()) {
                    Long prev = lastEdit.get(f);
                    if (prev != null && ev.commitMs() - prev >= 0 && ev.commitMs() - prev <= lookbackMs) {
                        isRework = true;
                        break;
                    }
                }
            }
            for (String f : ev.files()) lastEdit.put(f, ev.commitMs());
            if (ev.commitMs() >= startMs) {
                YearMonth ym = YearMonth.from(Instant.ofEpochMilli(ev.commitMs()).atOffset(ZoneOffset.UTC));
                monthlyTotal.merge(ym, 1, Integer::sum);
                totalCommits++;
                if (isRework) {
                    monthlyRework.merge(ym, 1, Integer::sum);
                    totalRework++;
                }
            }
        }

        if (totalCommits == 0) {
            return new ReworkTrend(null, "thin", null, "rework_trend:no_commits_in_365d");
        }
        double ratio = GraphAnatomy.round6((double) totalRework / totalCommits);
        List<YearMonth> months = new ArrayList<>(monthlyTotal.keySet());
        if (months.size() > 12) months = months.subList(months.size() - 12, months.size());
        if (months.size() < REWORK_MIN_ACTIVE_MONTHS) {
            return new ReworkTrend(ratio, "thin", null, "rework_trend:fewer_than_6_active_months");
        }

        double[] vals = new double[months.size()];
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (int i = 0; i < months.size(); i++) {
            YearMonth m = months.get(i);
            vals[i] = (double) monthlyRework.getOrDefault(m, 0) / monthlyTotal.get(m);
            if (vals[i] < min) min = vals[i];
            if (vals[i] > max) max = vals[i];
        }
        if (max - min == 0.0) {
            return new ReworkTrend(ratio, "steady", 1.0, null);
        }

        double[] mk = mannKendall(vals);
        double s = mk[0];
        double pVal = mk[1];
        String dir = (pVal < 0.05 && s > 0) ? "rising" : (pVal < 0.05 && s < 0) ? "falling" : "steady";
        return new ReworkTrend(ratio, dir, GraphAnatomy.round6(pVal), null);
    }

    /** Exact-variance Mann-Kendall trend test with tie correction and continuity correction. Pure. */
    static double[] mannKendall(double[] x) {
        int n = x.length;
        long s = 0;
        for (int i = 0; i < n - 1; i++) {
            for (int j = i + 1; j < n; j++) {
                if (x[j] > x[i]) s++;
                else if (x[j] < x[i]) s--;
            }
        }
        // Tie adjustment
        Map<Double, Integer> ties = new HashMap<>();
        for (double v : x) ties.merge(v, 1, Integer::sum);
        double tieTerm = 0.0;
        for (int t : ties.values()) {
            if (t > 1) tieTerm += (double) t * (t - 1) * (2.0 * t + 5.0);
        }
        double varS = ((double) n * (n - 1) * (2.0 * n + 5.0) - tieTerm) / 18.0;
        if (varS <= 0.0) return new double[]{s, 1.0};
        double z;
        if (s > 0) z = (s - 1.0) / Math.sqrt(varS);
        else if (s < 0) z = (s + 1.0) / Math.sqrt(varS);
        else z = 0.0;
        double p = erfc(Math.abs(z) / Math.sqrt(2.0));
        return new double[]{s, Math.min(1.0, Math.max(0.0, p))};
    }

    /** Abramowitz & Stegun 7.1.26 complementary error function (max error < 1.5e-7). Pure. */
    private static double erfc(double x) {
        double t = 1.0 / (1.0 + 0.5 * Math.abs(x));
        double tau = t * Math.exp(-x * x - 1.26551223
                + t * (1.00002368
                + t * (0.37409196
                + t * (0.09678418
                + t * (-0.18628806
                + t * (0.27886807
                + t * (-1.13520398
                + t * (1.48851587
                + t * (-0.82215223
                + t * 0.17087277)))))))));
        return x >= 0 ? tau : 2.0 - tau;
    }
}
