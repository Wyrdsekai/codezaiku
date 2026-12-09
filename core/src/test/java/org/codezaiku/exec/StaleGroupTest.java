package org.codezaiku.exec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * CodeZaiku takes a process as a job's by its namespace only while it holds that namespace itself, so that the number cannot have been
 * given to anyone else; and where it cannot hold it, only between two readings that find the group's own first process there, known by
 * its number and its start time. A group whose holder or first process is gone is looked for nothing: the kernel has already ended
 * everything in it.
 *
 * <p>The independent reader's cases (round 11b, section A): a job's group whose holder is ended from outside frees its PID namespace's
 * number, the system gives it to the next namespace made, and until 0.3.23 the job's next command or its end ended every process of that
 * other namespace and counted them as the job's. Each case runs in a program of the test's own (GroupInside) inside a user and PID
 * namespace of the test's own with its own /proc, so that the only processes a look by a freed number can see, or end, are the test's:
 * this machine runs the person's own containers and services under the same account.
 */
class StaleGroupTest {

    @TempDir Path tmp;

    static Map<String, String> inside(Path tmp, String which) throws Exception { return Inside.run(tmp, GroupInside.class, which); }

    /** The reader's case 1: another job's group in the same program, made after A's holder was ended. */
    @Test void anotherJobsGroupMadeAfterAHolderWasEndedLivesThroughThatJobsNextCommandAndItsEnd() throws Exception {
        Map<String, String> r = inside(tmp, "another");
        String out = r.get("_out");
        assertEquals("true", r.get("held"), out);
        assertEquals("false", r.get("sameNumber"), "while A's namespace is held, B's cannot be given its number: " + out);
        assertEquals("true", r.get("bInitAlive"), out);
        assertEquals("true", r.get("bGroupAlive"), out);
        assertEquals(r.get("bBefore"), r.get("bAfter"), "B's processes all there after A's next command: " + out);
        assertTrue(Long.parseLong(r.get("aNextMillis")) < 2500, "A's next command in its usual time: " + out);
        assertEquals("a-again", r.get("aNextSaid"), out);
        assertTrue(Long.parseLong(r.get("aEndMillis")) < 2500, "A's end in its usual time: " + out);
        assertEquals("0", r.get("aEndedCount"), "A's end ended nothing of B's: " + out);
        assertEquals("[]", r.get("aEndedNames"), out);
        assertEquals("true", r.get("bGroupAliveAfterAEnd"), out);
        assertEquals(r.get("bBefore"), r.get("bAfterAEnd"), out);
    }

    /** The reader's case 2: a program outside CodeZaiku, of the same account, in a PID namespace of its own. */
    @Test void anOutsideProgramsNamespaceIsNeverGivenTheGroupsNumberWhileHeldAndTheJobsEndNamesAndEndsNothingOfIt() throws Exception {
        Map<String, String> r = inside(tmp, "outside");
        String out = r.get("_out");
        assertEquals("true", r.get("held"), out);
        assertEquals("0", r.get("inItsNamespaceAfter"), "the kernel ended everything in the group with its holder: " + out);
        assertEquals("0", r.get("gotNumber"), "while the namespace is held its number is given to none of ten namespaces made after: " + out);
        assertEquals("0", r.get("aEndedCount"), "the job's end counts nothing of the outsider's: " + out);
        assertEquals("[]", r.get("aEndedNames"), out);
        assertEquals("true", r.get("outsiderSleepAlive"), "the outsider's processes live: " + out);
        assertEquals("true", r.get("outsiderAlive"), out);
        assertTrue(Long.parseLong(r.get("aEndMillis")) < 2500, "the job's end in its usual time: " + out);
        assertTrue(r.get("aEndedLine").contains("the job's group was ended from outside CodeZaiku before the job's end, so the end did not look in it"), out);
    }

    /** Where the namespace cannot be held: a look counts only between two readings that find the group's first process there. */
    @Test void whereTheNamespaceCannotBeHeldALookFindsNothingOnceTheFirstProcessIsGone() throws Exception {
        Map<String, String> r = inside(tmp, "fallback");
        String out = r.get("_out");
        assertEquals("false", r.get("held"), out);
        assumeTrue("true".equals(r.get("gotNumber")), "skipped: no outside namespace was given the freed number in forty tries");
        assertFalse("0".equals(r.get("outsiderInIt")), "the instrument: the outsider is in the namespace with the group's number: " + out);
        assertEquals("0", r.get("lookFound"), "a look by the number finds nothing once the group's first process is gone: " + out);
        assertEquals("0", r.get("aEndedCount"), out);
        assertEquals("true", r.get("outsiderSleepAlive"), out);
        assertEquals("true", r.get("outsiderAlive"), out);
    }

    /** The holder ended from outside in the middle of a job: SIGKILL, then SIGTERM. */
    @Test void aHolderEndedFromOutsideGivesTheNextCommandANewGroupAndNoLookByTheOldNumber() throws Exception {
        for (String which : List.of("killed", "termed")) {
            Map<String, String> r = inside(tmp, which);
            String out = r.get("_out");
            assertEquals("true", r.get("oldGroupEmpty"), which + ": " + out);
            assertEquals("again", r.get("nextSaid"), which + ": " + out);
            assertEquals("0", r.get("looksByTheOldNumber"), which + ": no look by the old group's number: " + out);
            assertEquals("true", r.get("newGroup"), which + ": " + out);
            assertEquals("true", r.get("bystanderAlive"), which + ": " + out);
            assertEquals("true", r.get("bystanderAliveAfterEnd"), which + ": " + out);
            assertEquals("true", r.get("grouped"), which + ": " + out);
            assertTrue(r.get("line").startsWith("sandbox: the job's group was ended from outside CodeZaiku before the job's end, so the end did not look "
                    + "in it for what the job's commands left running; the system ends every process of a group when the group's first process goes."), which + ": " + out);
            assertTrue(r.get("note").startsWith("The job's group was ended from outside CodeZaiku"), which + ": " + out);
        }
    }

    /**
     * Round 12, B5 and D3: a prompt's end says what its own end ended and what its own cancel had ended, never an earlier prompt's. What
     * the cancel ended is said in its own words: it was not "still running at the job's end".
     */
    @Test void aJobsEndSaysWhatItsOwnEndAndItsCancelEndedAndNeverAnEarlierJobs() throws Exception {
        Map<String, String> r = inside(tmp, "stopLast");
        String out = r.get("_out");
        assertEquals("2 [sleep (2)]", r.get("first"), out);
        assertEquals("1 [sleep]", r.get("cancel"), out);
        assertEquals("0 []", r.get("second"), "the cancelled prompt's end itself ended nothing: " + out);
        assertEquals("1 [sleep]", r.get("secondByCancel"), "and says what its cancel had ended: " + out);
        assertEquals("sandbox: 1 process was ended before the job's end, when a prompt working in this folder was cancelled: sleep.",
                r.get("secondLine"), out);
        assertEquals("none", r.get("third"), "a prompt that ran nothing says nothing, not an earlier prompt's: " + out);
        assertEquals("1 [sleep]", r.get("fourth"), "what the end ended: " + out);
        assertEquals("1 [sleep]", r.get("fourthByCancel"), "and, apart from it, what the cancel had ended: " + out);
        assertEquals("sandbox: 1 process still running at the job's end was ended with it: sleep. 1 process was ended before the job's end, "
                + "when a prompt working in this folder was cancelled: sleep.", r.get("fourthLine"), out);
    }
}
