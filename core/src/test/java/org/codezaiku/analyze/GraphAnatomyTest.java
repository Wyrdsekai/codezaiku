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

class GraphAnatomyTest {

    @Test
    void computesDsmCyclesBlastRadiusAndBetweenness() {
        List<String> nodes = List.of("api", "auth", "billing", "db", "audit");
        List<AnalyzeModel.StaticEdge> edges = List.of(
                new AnalyzeModel.StaticEdge("api", "auth", "import", 2, false, null),
                new AnalyzeModel.StaticEdge("api", "billing", "import", 3, false, null),
                new AnalyzeModel.StaticEdge("billing", "db", "import", 4, false, null),
                new AnalyzeModel.StaticEdge("auth", "db", "import", 2, false, null),
                // Create a 2-node cycle between billing and audit
                new AnalyzeModel.StaticEdge("billing", "audit", "import", 1, false, null),
                new AnalyzeModel.StaticEdge("audit", "billing", "import", 1, true, null)
        );

        GraphAnatomy.AnatomyResult res = GraphAnatomy.compute(nodes, edges);
        assertEquals(1, res.cycleCount());
        assertTrue(res.inCycleNodes().contains("billing"));
        assertTrue(res.inCycleNodes().contains("audit"));
        assertFalse(res.inCycleNodes().contains("api"));
        assertEquals(1, res.crossRepoEdgeCount());
        // db is depended on transitively by api, auth, billing, audit -> blast radius = 4
        assertEquals(4, res.blastCount().get("db"));
        assertEquals(1.0, res.blastShare().get("db"));
        // api has no upstream callers -> blast radius = 0
        assertEquals(0, res.blastCount().get("api"));
        assertTrue(res.dsmPropagationCost() > 0.4 && res.dsmPropagationCost() < 0.7);
        assertTrue(res.betweenness().get("billing") > 0.0);
        assertTrue(res.pageRank().get("db") > res.pageRank().get("api"));
    }

    @Test
    void classifiesHotspotsStrictlyAgainstOwnMedianInternalChurn() {
        List<String> ids = List.of("hot", "clean", "dormant", "stable", "ext");
        Map<String, Integer> commits = Map.of("hot", 20, "clean", 15, "dormant", 2, "stable", 1, "ext", 50);
        Map<String, Integer> lines = Map.of("hot", 500, "clean", 400, "dormant", 40, "stable", 10, "ext", 900);
        Map<String, Integer> findings = Map.of("hot", 3, "clean", 0, "dormant", 2, "stable", 0, "ext", 5);

        Map<String, String> q = GraphAnatomy.classifyHotspots(ids, Set.of("ext"), commits, lines, findings);
        assertEquals("hotspot_high", q.get("hot"));
        assertEquals("active_clean", q.get("clean"));
        assertEquals("dormant_risk", q.get("dormant"));
        assertEquals("stable_low", q.get("stable"));
        // Outside nodes never become high churn
        assertEquals("dormant_risk", q.get("ext"));
    }

    @Test
    void kaplanMeierSuppressesSmallSamplesAndComputesMedianWithCi() {
        GraphAnatomy.SurvivalMedian thin = GraphAnatomy.kaplanMeierMedian(List.of(
                new double[]{10.0, 1.0}, new double[]{20.0, 1.0}));
        assertNull(thin.medianDays());
        assertNotNull(thin.suppressedReason());

        List<double[]> obs = new ArrayList<>();
        obs.add(new double[]{5.0, 1.0});
        obs.add(new double[]{10.0, 1.0});
        obs.add(new double[]{15.0, 1.0});
        obs.add(new double[]{20.0, 1.0});
        obs.add(new double[]{30.0, 0.0});
        obs.add(new double[]{40.0, 0.0});
        GraphAnatomy.SurvivalMedian km = GraphAnatomy.kaplanMeierMedian(obs);
        assertNotNull(km.medianDays());
        assertEquals(15.0, km.medianDays());
        assertNull(km.suppressedReason());
    }
}
