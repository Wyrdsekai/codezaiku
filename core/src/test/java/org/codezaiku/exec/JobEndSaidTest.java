package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a job's end says of what a cancel of a prompt in its folder had ended before it: apart from what the end itself ended, and in
 * its own words. Until 0.3.24 the two were added together and said as "still running at the job's end", which a process a cancel had
 * ended earlier was not; a later session's end in the folder so named a process it never ran.
 */
class JobEndSaidTest {
    private static final String BY_A_CANCEL = " ended before the job's end, when a prompt working in this folder was cancelled: ";

    private static JobGroup.Ended ended(int count, String... names) { return new JobGroup.Ended(count, List.of(names), true, null); }

    @Test void whatACancelEndedIsSaidApartFromWhatTheEndEnded() {
        JobGroup.Ended e = JobGroup.withCancel(ended(1, "node"), ended(2, "sleep (2)"));
        assertEquals(1, e.count(), "the end's count is what was still running at the end");
        assertEquals(List.of("node"), e.names());
        assertEquals(2, e.byCancel().count());
        assertEquals(List.of("sleep (2)"), e.byCancel().names());
        assertEquals("sandbox: 1 process still running at the job's end was ended with it: node. 2 processes were" + BY_A_CANCEL + "sleep (2).",
                JobGroup.line(e));
    }

    @Test void aCancelAloneIsSaidWithoutTheEndsWords() {
        JobGroup.Ended e = JobGroup.withCancel(ended(0), ended(1, "sleep"));
        assertFalse(e.any(), "the end itself ended nothing");
        assertTrue(e.anyByCancel());
        assertEquals("sandbox: 1 process was" + BY_A_CANCEL + "sleep.", JobGroup.line(e));
    }

    @Test void aCancelThatEndedNothingAddsNothing() {
        JobGroup.Ended e = JobGroup.withCancel(ended(0), ended(0));
        assertNull(e.byCancel());
        assertFalse(e.anyByCancel());
        assertNull(JobGroup.line(e), "an ordinary end says nothing");
        assertNull(JobGroup.cancelled(ended(3, "sleep (3)")), "an end with no cancel has no such sentence");
    }

    @Test void whatOnlyTheCancelMetIsStillSaid() {
        // a look that failed at the cancel is said at the end, as the cancel's
        JobGroup.Ended failed = new JobGroup.Ended(0, List.of(), true, null, JobGroup.unreadSentence(1));
        assertEquals("sandbox: a cancel of a prompt in this folder found 1 process of the job's commands still running but could not read its start "
                + "time, so it ended none of them; it may still be running.", JobGroup.line(JobGroup.withCancel(ended(0), failed)));
        String outside = "the job's group was ended from outside before the job's end.";
        JobGroup.Ended gone = new JobGroup.Ended(1, List.of("sleep"), true, null, null, false, outside);
        JobGroup.Ended e = JobGroup.withCancel(ended(0), gone);
        assertEquals(outside, e.gone());
        assertNull(e.byCancel().gone(), "the cancel's part holds its count and names only");
        assertEquals("sandbox: " + outside + " 1 process was" + BY_A_CANCEL + "sleep.", JobGroup.line(e));
    }

    /** A cancel's failed look neither hides what the end itself ended nor is said as the end's. */
    @Test void aCancelsFailedLookIsSaidAsTheCancelsBesideWhatTheEndEnded() {
        JobGroup.Ended failed = new JobGroup.Ended(0, List.of(), false, "macOS's sandbox makes none", JobGroup.unreadSentence(3));
        JobGroup.Ended end = new JobGroup.Ended(2, List.of("node (2)"), true, null);
        JobGroup.Ended e = JobGroup.withCancel(end, failed);
        assertEquals(2, e.count());
        assertNull(e.failed(), "the end's own look did not fail");
        assertEquals("sandbox: 2 processes still running at the job's end were ended with it: node (2). A cancel of a prompt in this folder found 3 "
                + "processes of the job's commands still running but could not read their start times, so it ended none of them; they may still be "
                + "running.", JobGroup.line(e));
        // the end's own failed look stays the end's, in its words
        JobGroup.Ended endFailed = new JobGroup.Ended(0, List.of(), true, null, JobGroup.unreadSentence(2));
        assertEquals("sandbox: " + JobGroup.unreadSentence(2) + " 1 process was" + BY_A_CANCEL + "sleep.", JobGroup.line(JobGroup.withCancel(endFailed, ended(1, "sleep"))));
        assertEquals("the job's end found 2 processes of its commands still running but could not read their start times, so it ended none of them; "
                + "they may still be running.", JobGroup.unreadSentence(2), "the end's sentence is as it was");
    }

    @Test void twoCancelsOfOneJobAreSaidAsOne() {
        JobGroup.Ended both = JobGroup.merged(ended(1, "sleep"), ended(2, "sleep", "node"));
        JobGroup.Ended e = JobGroup.withCancel(ended(0), both);
        assertEquals(3, e.byCancel().count());
        assertTrue(JobGroup.line(e).startsWith("sandbox: 3 processes were" + BY_A_CANCEL), JobGroup.line(e));
    }
}
