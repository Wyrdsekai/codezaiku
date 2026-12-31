package org.codezaiku.analyze;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitBehaviorTest {

    private static final long NOW = 1_767_000_000_000L; // Dec 2025/2026 epoch ms

    @Test
    void parsesGitLogWithRenamesRevertsAndHashedAuthors() {
        String raw = """
                @@@aaa111|1766900000|alice@example.com|feat: update billing
                12\t4\tsrc/billing/calc.java
                5\t1\tsrc/{old => auth}/guard.java
                @@@bbb222|1766950000|bob@example.com|Revert "feat: update billing"
                4\t12\tsrc/billing/calc.java
                """;
        List<AnalyzeModel.GitCommitEvent> evs = AnalyzeGit.parseLogOutput(raw);
        assertEquals(2, evs.size());
        assertFalse(evs.get(0).revert());
        assertTrue(evs.get(0).authorKey().startsWith("a_"));
        assertFalse(evs.get(0).authorKey().contains("alice"));
        assertEquals(List.of("src/billing/calc.java", "src/auth/guard.java"), evs.get(0).files());
        assertTrue(evs.get(1).revert());
    }

    @Test
    void detectsHiddenChangeCouplingOnlyForSmallCommitsAndMarksStaticEdges() {
        Map<String, String> f2c = Map.of(
                "a/1.java", "compA", "a/2.java", "compA",
                "b/1.java", "compB", "b/2.java", "compB",
                "c/1.java", "compC", "c/2.java", "compC",
                "c/3.java", "compC", "c/4.java", "compC", "c/5.java", "compC", "c/6.java", "compC"
        );
        List<AnalyzeModel.GitCommitEvent> evs = new ArrayList<>();
        // 4 small commits co-changing compA and compB (hidden coupling!)
        for (int i = 0; i < 4; i++) {
            evs.add(new AnalyzeModel.GitCommitEvent("s" + i, NOW - (10L + i) * GitBehavior.DAY_MS, "a1", false,
                    List.of("a/1.java", "b/1.java"), 10, 2));
        }
        // 2 small commits changing compC alone so leverage > 0
        for (int i = 0; i < 2; i++) {
            evs.add(new AnalyzeModel.GitCommitEvent("c" + i, NOW - (20L + i) * GitBehavior.DAY_MS, "a2", false,
                    List.of("c/1.java", "c/2.java"), 8, 1));
        }
        // 4 giant 9-file commits touching compA and compC -> MUST be excluded by Moonen 2..8 cutoff!
        for (int i = 0; i < 4; i++) {
            evs.add(new AnalyzeModel.GitCommitEvent("big" + i, NOW - (30L + i) * GitBehavior.DAY_MS, "a1", false,
                    List.of("a/1.java", "a/2.java", "b/1.java", "c/1.java", "c/2.java", "c/3.java", "c/4.java", "c/5.java", "c/6.java"), 100, 50));
        }

        GitBehavior.BehaviorResult res = GitBehavior.compute(List.of("compA", "compB", "compC"), f2c, evs, Set.of(), NOW);
        assertEquals(1, res.couplings().size());
        AnalyzeModel.HiddenCoupling hc = res.couplings().get(0);
        assertEquals("compA", hc.compA());
        assertEquals("compB", hc.compB());
        assertEquals(4, hc.support());
        assertFalse(hc.hasStaticEdge());
        assertTrue(hc.leverage() > 0.0);
    }

    @Test
    void detectsChangeBurstsTruckFactorAndSuppressesThinData() {
        Map<String, String> f2c = Map.of(
                "x/1.py", "modX", "x/2.py", "modX", "x/3.py", "modX",
                "y/1.py", "modY"
        );
        List<AnalyzeModel.GitCommitEvent> evs = List.of(
                // 4 consecutive days by one sole author on modX -> burst 4, TF = 1
                new AnalyzeModel.GitCommitEvent("c1", NOW - 5 * GitBehavior.DAY_MS, "solo", false, List.of("x/1.py"), 20, 0),
                new AnalyzeModel.GitCommitEvent("c2", NOW - 4 * GitBehavior.DAY_MS, "solo", false, List.of("x/2.py"), 20, 0),
                new AnalyzeModel.GitCommitEvent("c3", NOW - 3 * GitBehavior.DAY_MS, "solo", false, List.of("x/3.py"), 20, 0),
                new AnalyzeModel.GitCommitEvent("c4", NOW - 2 * GitBehavior.DAY_MS, "solo", false, List.of("x/1.py"), 5, 2),
                // Only 1 commit & 1 file on modY -> TF suppressed!
                new AnalyzeModel.GitCommitEvent("c5", NOW - 2 * GitBehavior.DAY_MS, "other", false, List.of("y/1.py"), 5, 0)
        );

        GitBehavior.BehaviorResult res = GitBehavior.compute(List.of("modX", "modY"), f2c, evs, Set.of(), NOW);
        assertEquals(4, res.activeBurstLen().get("modX"));
        assertEquals(1, res.truckFactor().get("modX"));
        assertEquals(0.0, res.ownershipEntropy90d().get("modX"));
        assertNull(res.truckFactor().get("modY"));
        // Less than 6 active months -> rework trendDir MUST be thin
        assertEquals("thin", res.reworkTrendDir());
        assertNotNull(res.rework14dRatio());
        assertTrue(res.rework14dRatio() > 0.0);
    }

    @Test
    void detectsRisingReworkTrendWhenAtLeastSixActiveMonthsExist() {
        List<AnalyzeModel.GitCommitEvent> evs = new ArrayList<>();
        // 7 months, rising share of reverts from 0% to 100%
        for (int m = 0; m < 7; m++) {
            long base = NOW - (long) (7 - m) * 32L * GitBehavior.DAY_MS;
            for (int k = 0; k < 6; k++) {
                boolean rev = k < m; // 0/6, 1/6, 2/6, 3/6, 4/6, 5/6, 6/6
                evs.add(new AnalyzeModel.GitCommitEvent("m" + m + "_" + k, base + k * 60_000L, "dev", rev,
                        List.of("f_" + m + "_" + k + ".py"), 5, 1));
            }
        }
        GitBehavior.ReworkTrend trend = GitBehavior.computeReworkTrend(evs, NOW);
        assertEquals("rising", trend.direction());
        assertNotNull(trend.pValue());
        assertTrue(trend.pValue() < 0.05);
        assertNull(trend.suppressedReason());
    }
}
