package org.codezaiku.drive;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interactive budget changes ({@link Ceiling#limit}): raising a spent ceiling clears its stopped
 * state while preserving cumulative spend, and invalid values are rejected without altering state.
 */
class CeilingLimitTest {

    @Test
    void raisingBudgetClearsStoppedPreservesSpentAndResetsFirstLowering() {
        Ceiling c = new Ceiling(0.50);
        double[] prices = {100, 200};   // $100/M in, $200/M out

        c.spend(0.45);
        assertEquals(0.45, c.spent(), 1e-12);
        assertEquals(1, c.calls());
        assertTrue(c.firstLowering());
        assertFalse(c.firstLowering());

        // Exceeds $0.50: marks ceiling stopped.
        assertThrows(Ceiling.Reached.class, () -> c.allow(prices, 1000, 1000, 500));
        assertTrue(c.stopped());
        assertThrows(Ceiling.Reached.class, () -> c.allow(prices, 1, 1, 1));

        // Raising budget to $2.00 clears stopped/loweredSaid and keeps prior spend + call count.
        c.limit(2.00);
        assertEquals(2.00, c.amount(), 1e-12);
        assertFalse(c.stopped());
        assertEquals(0.45, c.spent(), 1e-12);
        assertEquals(1, c.calls());
        assertTrue(c.firstLowering(), "lowering notice resets after a budget change");

        assertEquals(1000, c.allow(prices, 1000, 1000, 500));
        Ceiling.Entry e = c.open(prices, 1000, 1000, 500);
        c.settle(e, Ceiling.Ended.COUNTED, 0.25);
        assertEquals(0.70, c.spent(), 1e-12);
        assertEquals(2, c.calls());
    }

    @Test
    void loweringBudgetBelowSpentBlocksNextCallWhilePreservingSpent() {
        Ceiling c = new Ceiling(5.00);
        double[] prices = {100, 200};
        c.spend(1.50);

        c.limit(1.00);
        assertEquals(1.00, c.amount(), 1e-12);
        assertEquals(1.50, c.spent(), 1e-12);
        assertFalse(c.stopped());

        assertThrows(Ceiling.Reached.class, () -> c.allow(prices, 100, 500, 100));
        assertTrue(c.stopped());
    }

    @Test
    void rejectsNonPositiveOrNonFiniteLimitsWithoutChangingState() {
        Ceiling c = new Ceiling(1.00);
        double[] prices = {100, 200};
        c.spend(0.95);
        assertThrows(Ceiling.Reached.class, () -> c.allow(prices, 1000, 1000, 500));
        assertTrue(c.stopped());

        for (double bad : new double[]{0.0, -0.0, -1.5, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> c.limit(bad),
                    "must reject " + bad);
            assertEquals("budget must be a positive number", ex.getMessage());
        }

        assertEquals(1.00, c.amount(), 1e-12);
        assertEquals(0.95, c.spent(), 1e-12);
        assertTrue(c.stopped());
    }

    @Test
    void driveClientExposesCeilingAndPrices() {
        Ceiling c = new Ceiling(3.25);
        double[] prices = {1.5, 6.0};
        DriveClient client = new DriveClient("http://127.0.0.1:9", "stub").ceiling(c, prices);
        assertSame(c, client.ceiling());
        assertArrayEquals(prices, client.ceilingPrices());
    }
}
