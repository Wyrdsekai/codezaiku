package org.codezaiku.drive;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ceiling's arithmetic, and how "this model's calls cost nothing" is known. No name is looked up: every address is a literal. */
class CeilingTest {

    @Test void aCallIsMadeAtItsLimitWhenItFitsLoweredWhenOnlyThatFitsAndHeldBackBelowTheFloor() {
        Ceiling c = new Ceiling(1.0);
        double[] p = {100, 200};   // dollars per million tokens
        assertEquals(1000, c.allow(p, 2000, 1000, 500));   // at most 0.2 + 0.2 = 0.4: as asked
        c.spend(0.35);
        assertEquals(1000, c.allow(p, 2000, 1000, 500));   // 0.35 + 0.4 = 0.75
        c.spend(0.35);
        assertEquals(1000, c.allow(p, 1000, 1000, 500));   // 0.7 + 0.3 = 1.0: up to the amount is allowed
        assertEquals(500, c.allow(p, 2000, 1000, 500), "0.7 + 0.2 for the prompt leaves 0.1: 500 completion tokens, the floor");
        assertFalse(c.stopped());
        Ceiling.Reached r = assertThrows(Ceiling.Reached.class, () -> c.allow(p, 2000, 1000, 600));   // 500 left, the floor is 600
        assertTrue(r.getMessage().contains("could cost up to $0.4000 (2,000 prompt tokens as counted, 1,000 at the completion limit) and $0.7000 of the $1.0000 "
                + "ceiling is spent; what is left does not cover the prompt and 600 completion tokens, the least a call is made with, so it was not made"), r.getMessage());
        assertTrue(c.stopped());
        assertThrows(Ceiling.Reached.class, () -> c.allow(p, 1, 1, 1), "once stopped, every later call is held back");
        c.lastCall();
        assertEquals(500, c.allow(p, 1000, 500, 500));   // the hand-back: made, since 0.1 + 0.1 fits what is left
        assertEquals(2, c.calls(), "two answers were counted");
    }

    @Test void aLimitAtOrUnderTheFloorIsNeverLowered() {
        Ceiling c = new Ceiling(0.5);
        c.spend(0.45);
        assertThrows(Ceiling.Reached.class, () -> c.allow(new double[]{0, 100}, 10, 1000, 4096), "1,000 tokens is under the floor: made whole or not at all");
    }

    @Test void aFreeModelNeverBinds() {
        Ceiling c = new Ceiling(0.000001);
        for (int i = 0; i < 5; i++) { assertEquals(100_000, c.allow(Ceiling.FREE, 100_000, 100_000, 4096)); c.spend(0); }
        assertFalse(c.stopped());
    }

    @Test void howCostsNothingIsKnown() {
        SavedModels.Entry priced = new SavedModels.Entry("x", "https://openrouter.ai/api/v1", "m", new double[]{0.1, 0.4}, null, 0, "");
        assertArrayEquals(new double[]{0.1, 0.4}, Ceiling.pricesFor(priced, "m", priced.drive()));
        assertSame(Ceiling.FREE, Ceiling.pricesFor(null, "some/model:free", "https://openrouter.ai/api/v1"), "a free twin");
        for (String own : new String[]{"http://127.0.0.1:8210", "http://localhost:8200", "http://10.1.2.3:8080", "http://192.168.1.20:8080",
                "http://100.101.102.103:8080", "http://[::1]:8080"}) {
            assertSame(Ceiling.FREE, Ceiling.pricesFor(null, "local", own), own);
        }
        for (String other : new String[]{"http://203.0.113.7:8080", "https://openrouter.ai/api/v1", "https://api.anthropic.com"}) {
            Ceiling.Unpriced u = assertThrows(Ceiling.Unpriced.class, () -> Ceiling.pricesFor(null, "m", other), other);
            assertTrue(u.getMessage().contains("codezaiku model set"), u.getMessage());
        }
    }

    /** A hand-back that does not fit what is left says so in the report; the job's own work was not stopped by it. */
    @Test void aRefusedHandBackDoesNotMarkTheJobStopped() {
        Ceiling c = new Ceiling(0.001);
        c.lastCall();
        assertThrows(Ceiling.Reached.class, () -> c.allow(new double[]{0, 1000}, 0, 4096, 4096));
        assertFalse(c.stopped());
        assertEquals(4096, c.allow(new double[]{0, 0.001}, 0, 4096, 4096), "and a later call is judged on its own");
    }

    /** A request in flight holds its most against the amount until it is settled, so two calls at once cannot both take what is left. */
    @Test void aRequestInFlightIsHeldAgainstTheAmount() {
        Ceiling c = new Ceiling(1.0);
        double[] p = {0, 1000};   // $0.001 a completion token
        Ceiling.Entry first = c.open(p, 0, 600, 100);
        assertEquals(600, first.allowed());
        Ceiling.Entry second = c.open(p, 0, 600, 100);
        assertEquals(400, second.allowed(), "$0.6 is held for the first: 400 tokens are left for the second");
        assertThrows(Ceiling.Reached.class, () -> c.open(p, 0, 600, 100), "nothing is left for a third while both are in flight");
        Ceiling d = new Ceiling(1.0);
        Ceiling.Entry a = d.open(p, 0, 600, 100), b = d.open(p, 0, 400, 100);
        d.settle(a, Ceiling.Ended.COUNTED, 0.05);
        d.settle(b, Ceiling.Ended.NOTHING_GENERATED, 0);
        d.settle(b, Ceiling.Ended.UNKNOWN, 0);
        assertEquals(0.05, d.spent(), 1e-12, "a settled once, at what it cost; b generated nothing, and a second settling changes nothing");
        assertEquals(0.0, d.pending(), 1e-12);
        assertEquals(1, d.calls());
        Ceiling.Entry e = d.open(p, 0, 600, 100);
        d.settle(e, Ceiling.Ended.UNKNOWN, 0);
        assertEquals(0.65, d.spent(), 1e-12, "a request whose cost never came back: its most");
        assertEquals(0.6, d.assumed(), 1e-12);
    }

    /** 1d, 4: the hand-back's own resend that does not fit is not sent, and stops nothing, as its first request does not. */
    @Test void theHandBacksResendThatDoesNotFitStopsNothing() {
        Ceiling c = new Ceiling(1.0);
        double[] p = {0, 1000};
        c.lastCall();
        Ceiling.Entry first = c.open(p, 0, 600, 600);
        c.settle(first, Ceiling.Ended.COUNTED, 0.6);
        assertThrows(Ceiling.Reached.class, () -> c.again(first), "0.6 spent and 0.6 more does not fit 1.0");
        assertFalse(c.stopped(), "the job's own work was not stopped by the hand-back");
        c.lastCallOver();
        Ceiling d = new Ceiling(1.0);
        Ceiling.Entry e = d.open(p, 0, 600, 600);
        d.settle(e, Ceiling.Ended.COUNTED, 0.6);
        assertThrows(Ceiling.Reached.class, () -> d.again(e));
        assertTrue(d.stopped(), "a resend of the job's own work that does not fit stops the run");
    }

    /** Transient contention from another concurrent in-flight call must refuse that call without poisoning the shared ceiling. */
    @Test void transientInFlightContentionDoesNotPermanentlyStopSharedCeiling() {
        Ceiling c = new Ceiling(1.0);
        double[] p = {0, 1000};   // $0.001 per completion token
        Ceiling.Entry mainCall = c.open(p, 0, 950, 100);   // holds $0.95 pending while spent is still $0.00
        Ceiling.Reached contention = assertThrows(Ceiling.Reached.class, () -> c.open(p, 0, 200, 100));
        assertTrue(contention.getMessage().contains("held for calls still in flight"), contention.getMessage());
        assertFalse(c.stopped(), "transient pending contention must not permanently poison the shared ceiling");

        // Once the in-flight call settles at its real modest cost, later calls proceed normally.
        c.settle(mainCall, Ceiling.Ended.COUNTED, 0.05);
        Ceiling.Entry next = c.open(p, 0, 200, 100);
        assertEquals(200, next.allowed());
    }
}
