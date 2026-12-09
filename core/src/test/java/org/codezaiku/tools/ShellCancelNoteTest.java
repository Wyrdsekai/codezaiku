package org.codezaiku.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The note a cancelled command's result carries. It is for a command the cancel marked while it still ran, and never stands beside
 * exit 0: a command that ended by itself in the moment before the cancel reached it was not ended by the cancel, and until 0.3.24 its
 * result could read "exit=0" followed by "this command was ended because …".
 */
class ShellCancelNoteTest {
    @Test void theNoteIsForACommandTheCancelMarkedAndNeverBesideExitZero() {
        assertEquals(ShellTool.CANCELLED_NOTE, ShellTool.cancelledNote(true, 137), "ended by a kill signal");
        assertEquals(ShellTool.CANCELLED_NOTE, ShellTool.cancelledNote(true, 143), "ended by a terminate signal");
        assertEquals(ShellTool.CANCELLED_NOTE, ShellTool.cancelledNote(true, 1), "where an ended process shows exit 1");
        assertEquals("", ShellTool.cancelledNote(true, 0), "a command that ended by itself with exit 0 was not ended by the cancel");
        assertEquals("", ShellTool.cancelledNote(false, 137), "a command no cancel marked");
        assertEquals("", ShellTool.cancelledNote(false, 0));
    }
}
