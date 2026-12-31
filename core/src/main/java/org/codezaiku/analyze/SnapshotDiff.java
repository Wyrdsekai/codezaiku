package org.codezaiku.analyze;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure longitudinal snapshot diffing, finding aging / Kaplan-Meier survival tracking,
 * Focus Lens staleness evaluation, and branch architecture diff checks.
 */
public final class SnapshotDiff {

    private SnapshotDiff() { }

    /** Computes the structural, risk, and Focus Lens delta between two snapshots. Pure. */
    public static AnalyzeModel.SnapshotDiffData compare(
            AnalyzeModel.AnalysisSnapshot previous,
            AnalyzeModel.AnalysisSnapshot current,
            Set<String> changedFilesSincePrev) {
        if (previous == null || current == null) return null;

        Map<String, AnalyzeModel.ComponentMetrics> prevComps = indexComponents(previous);
        Map<String, AnalyzeModel.ComponentMetrics> currComps = indexComponents(current);

        List<String> addedComps = new ArrayList<>();
        List<String> removedComps = new ArrayList<>();
        List<String> changedComps = new ArrayList<>();

        for (String name : currComps.keySet()) {
            if (!prevComps.containsKey(name)) addedComps.add(name);
            else {
                AnalyzeModel.ComponentMetrics p = prevComps.get(name);
                AnalyzeModel.ComponentMetrics c = currComps.get(name);
                if (p.lines() != c.lines() || p.fanIn() != c.fanIn() || p.fanOut() != c.fanOut()
                        || p.openFindingsCount() != c.openFindingsCount()
                        || touchesAny(c.files(), changedFilesSincePrev)) {
                    changedComps.add(name);
                }
            }
        }
        for (String name : prevComps.keySet()) {
            if (!currComps.containsKey(name)) removedComps.add(name);
        }

        Set<String> prevEdges = edgeLabels(previous);
        Set<String> currEdges = edgeLabels(current);
        List<String> addedEdges = new ArrayList<>();
        List<String> removedEdges = new ArrayList<>();
        for (String e : currEdges) if (!prevEdges.contains(e)) addedEdges.add(e);
        for (String e : prevEdges) if (!currEdges.contains(e)) removedEdges.add(e);

        Map<String, String> prevFindings = findingFingerprints(previous);
        Map<String, String> currFindings = findingFingerprints(current);
        List<String> resolvedFindings = new ArrayList<>();
        List<String> newFindings = new ArrayList<>();
        List<String> agingFindings = new ArrayList<>();
        for (Map.Entry<String, String> e : prevFindings.entrySet()) {
            if (!currFindings.containsKey(e.getKey())) resolvedFindings.add(e.getValue());
            else agingFindings.add(e.getValue());
        }
        for (Map.Entry<String, String> e : currFindings.entrySet()) {
            if (!prevFindings.containsKey(e.getKey())) newFindings.add(e.getValue());
        }

        double prevDsm = previous.analytics() == null ? 0.0 : previous.analytics().dsmPropagationCost();
        double currDsm = current.analytics() == null ? 0.0 : current.analytics().dsmPropagationCost();
        int prevCycles = previous.analytics() == null ? 0 : previous.analytics().cycleCount();
        int currCycles = current.analytics() == null ? 0 : current.analytics().cycleCount();
        int prevCross = previous.analytics() == null ? 0 : previous.analytics().crossRepoEdgeCount();
        int currCross = current.analytics() == null ? 0 : current.analytics().crossRepoEdgeCount();

        List<String> staleLenses = new ArrayList<>();
        if (current.lenses() != null && changedFilesSincePrev != null && !changedFilesSincePrev.isEmpty()) {
            for (AnalyzeModel.FocusLens lens : current.lenses()) {
                if (touchesAny(lens.citedFiles(), changedFilesSincePrev)) staleLenses.add(lens.slug());
            }
        }

        Collections.sort(addedComps);
        Collections.sort(removedComps);
        Collections.sort(changedComps);
        Collections.sort(addedEdges);
        Collections.sort(removedEdges);

        return new AnalyzeModel.SnapshotDiffData(
                previous.manifest().snapshotId(),
                current.manifest().snapshotId(),
                addedComps, removedComps, changedComps,
                addedEdges, removedEdges,
                resolvedFindings, newFindings, agingFindings,
                GraphAnatomy.round6(currDsm - prevDsm),
                currCycles - prevCycles,
                currCross - prevCross,
                staleLenses
        );
    }

    /**
     * Computes Kaplan-Meier median finding survival across chronological snapshots (oldest first).
     * Resolved findings contribute observed durations; findings still open in the latest snapshot are
     * right-censored. Pure.
     */
    public static GraphAnatomy.SurvivalMedian findingSurvival(List<AnalyzeModel.AnalysisSnapshot> chronological) {
        if (chronological == null || chronological.size() < 2) {
            return new GraphAnatomy.SurvivalMedian(null, null, null, "finding_survival:single_snapshot");
        }
        Map<String, Long> firstSeen = new LinkedHashMap<>();
        Map<String, Long> resolvedAt = new LinkedHashMap<>();
        Set<String> prevOpen = new LinkedHashSet<>();

        for (AnalyzeModel.AnalysisSnapshot snap : chronological) {
            long t = snap.manifest().createdMs();
            Set<String> currOpen = findingFingerprints(snap).keySet();
            for (String fp : currOpen) {
                firstSeen.putIfAbsent(fp, t);
                resolvedAt.remove(fp); // re-opened
            }
            for (String fp : prevOpen) {
                if (!currOpen.contains(fp)) resolvedAt.putIfAbsent(fp, t);
            }
            prevOpen = new LinkedHashSet<>(currOpen);
        }

        long latestMs = chronological.get(chronological.size() - 1).manifest().createdMs();
        List<double[]> obs = new ArrayList<>();
        for (Map.Entry<String, Long> e : firstSeen.entrySet()) {
            Long res = resolvedAt.get(e.getKey());
            if (res != null) {
                double days = Math.max(0.01, (res - e.getValue()) / (double) GitBehavior.DAY_MS);
                obs.add(new double[]{days, 1.0});
            } else {
                double days = Math.max(0.01, (latestMs - e.getValue()) / (double) GitBehavior.DAY_MS);
                obs.add(new double[]{days, 0.0});
            }
        }
        return GraphAnatomy.kaplanMeierMedian(obs);
    }

    /**
     * Evaluates a branch/working-tree file diff against a saved snapshot to surface architecture-level
     * warnings during {@code codezaiku review} or {@code codezaiku analyze diff}:
     * hotspot edits, missing hidden-coupled partners, and affected high-blast-radius hubs. Pure.
     */
    public record BranchArchCheck(
            List<String> touchedComponents,
            List<String> hotspotWarnings,
            List<String> missedCouplingWarnings,
            List<String> invariantHints
    ) {
        public boolean hasWarnings() {
            return !hotspotWarnings.isEmpty() || !missedCouplingWarnings.isEmpty() || !invariantHints.isEmpty();
        }
    }

    public static BranchArchCheck checkBranchChanges(
            AnalyzeModel.AnalysisSnapshot snapshot,
            Set<String> changedRelPaths) {
        if (snapshot == null || snapshot.analytics() == null || changedRelPaths == null || changedRelPaths.isEmpty()) {
            return new BranchArchCheck(List.of(), List.of(), List.of(), List.of());
        }
        Set<String> touched = new LinkedHashSet<>();
        List<String> hotspots = new ArrayList<>();
        for (AnalyzeModel.ComponentMetrics cm : snapshot.analytics().components()) {
            if (touchesAny(cm.files(), changedRelPaths)) {
                touched.add(cm.name());
                if ("hotspot_high".equals(cm.hotspotQuadrant()) || cm.activeBurstLen() >= 3) {
                    hotspots.add(String.format(Locale.ROOT,
                            "%s is a high-activity hotspot (%d commits/90d, burst %d, blast radius %d, %d open findings)",
                            cm.name(), cm.churn90dCommits(), cm.activeBurstLen(), cm.blastRadiusCount(), cm.openFindingsCount()));
                }
            }
        }

        List<String> missedCouplings = new ArrayList<>();
        if (snapshot.analytics().hiddenCouplings() != null) {
            for (AnalyzeModel.HiddenCoupling hc : snapshot.analytics().hiddenCouplings()) {
                boolean hasA = touched.contains(hc.compA());
                boolean hasB = touched.contains(hc.compB());
                if (hasA ^ hasB) {
                    String edited = hasA ? hc.compA() : hc.compB();
                    String partner = hasA ? hc.compB() : hc.compA();
                    double conf = hasA ? hc.confidenceAB() : hc.confidenceBA();
                    if (conf >= 0.45) {
                        missedCouplings.add(String.format(Locale.ROOT,
                                "Edited %s without touching %s (co-changed in %d small commits, %.0f%% confidence%s)",
                                edited, partner, hc.support(), conf * 100.0,
                                hc.hasStaticEdge() ? "" : ", hidden coupling — no static edge"));
                    }
                }
            }
        }

        List<String> invariants = new ArrayList<>();
        if (snapshot.notes() != null) {
            for (AnalyzeModel.AnalysisNote n : snapshot.notes()) {
                if ("answer".equals(n.type()) && "A8".equalsIgnoreCase(n.field("q")) && touched.contains(n.field("on"))) {
                    String says = n.field("says");
                    if (!says.isBlank()) {
                        invariants.add(n.field("on") + " invariant (A8): " + truncate(says, 220));
                    }
                }
            }
        }
        return new BranchArchCheck(new ArrayList<>(touched), hotspots, missedCouplings, invariants);
    }

    /** Formats a clean terminal summary of a snapshot diff. */
    public static String formatDiff(AnalyzeModel.SnapshotDiffData d) {
        if (d == null) return "No previous snapshot to compare against.";
        StringBuilder sb = new StringBuilder();
        sb.append("Snapshot diff: ").append(d.fromSnapshotId()).append(" -> ").append(d.toSnapshotId()).append('\n');
        sb.append(String.format(Locale.ROOT, "  DSM propagation cost delta: %+.2f%%   Cycles delta: %+d   Cross-repo edges delta: %+d\n",
                d.dsmDelta() * 100.0, d.cycleDelta(), d.crossRepoDelta()));
        sb.append("  Components: +").append(d.addedComponents().size())
          .append(" added, ~").append(d.changedComponents().size())
          .append(" changed, -").append(d.removedComponents().size()).append(" removed\n");
        sb.append("  Edges:      +").append(d.addedEdges().size())
          .append(" added, -").append(d.removedEdges().size()).append(" removed\n");
        sb.append("  Findings:   ").append(d.resolvedFindings().size())
          .append(" resolved, ").append(d.newFindings().size())
          .append(" new, ").append(d.agingFindings().size()).append(" still open (aging)\n");
        if (!d.addedComponents().isEmpty()) sb.append("  + Components: ").append(String.join(", ", d.addedComponents())).append('\n');
        if (!d.removedComponents().isEmpty()) sb.append("  - Components: ").append(String.join(", ", d.removedComponents())).append('\n');
        if (!d.resolvedFindings().isEmpty()) {
            sb.append("  Resolved findings:\n");
            for (String f : d.resolvedFindings()) sb.append("    ✓ ").append(f).append('\n');
        }
        if (!d.newFindings().isEmpty()) {
            sb.append("  New findings:\n");
            for (String f : d.newFindings()) sb.append("    ! ").append(f).append('\n');
        }
        if (!d.staleLenses().isEmpty()) {
            sb.append("  Focus lenses touched by changes (run --focus to refresh): ")
              .append(String.join(", ", d.staleLenses())).append('\n');
        }
        return sb.toString();
    }

    private static Map<String, AnalyzeModel.ComponentMetrics> indexComponents(AnalyzeModel.AnalysisSnapshot snap) {
        Map<String, AnalyzeModel.ComponentMetrics> m = new LinkedHashMap<>();
        if (snap.analytics() != null && snap.analytics().components() != null) {
            for (AnalyzeModel.ComponentMetrics cm : snap.analytics().components()) m.put(cm.name(), cm);
        }
        return m;
    }

    private static Set<String> edgeLabels(AnalyzeModel.AnalysisSnapshot snap) {
        Set<String> out = new LinkedHashSet<>();
        if (snap.staticEdges() != null) {
            for (AnalyzeModel.StaticEdge e : snap.staticEdges()) out.add(e.from() + " -> " + e.to());
        }
        return out;
    }

    static Map<String, String> findingFingerprints(AnalyzeModel.AnalysisSnapshot snap) {
        Map<String, String> out = new LinkedHashMap<>();
        if (snap.notes() == null) return out;
        for (AnalyzeModel.AnalysisNote n : snap.notes()) {
            if (!"finding".equals(n.type())) continue;
            String on = n.field("on").toLowerCase(Locale.ROOT).strip();
            String says = n.field("says").strip();
            String norm = (on + "|" + says.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip());
            String fp = AnalyzeGit.shortSha(norm);
            out.putIfAbsent(fp, (on.isEmpty() ? "" : "[" + n.field("on") + "] ") + truncate(says, 120));
        }
        return out;
    }

    static boolean touchesAny(List<String> files, Set<String> changed) {
        if (files == null || files.isEmpty() || changed == null || changed.isEmpty()) return false;
        for (String f : files) {
            String norm = f.replace('\\', '/');
            if (changed.contains(norm)) return true;
            // Support repo-prefixed "repo:path" matching plain "path"
            int colon = norm.indexOf(':');
            if (colon > 0 && changed.contains(norm.substring(colon + 1))) return true;
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, max - 1) + "…";
    }
}
