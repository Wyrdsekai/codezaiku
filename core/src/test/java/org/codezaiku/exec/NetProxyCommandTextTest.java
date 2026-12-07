package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The text of a command as a refused or let try names it: redacted whole, then cut. */
class NetProxyCommandTextTest {

    @Test void aKeyInACommandIsNotPrinted() {
        String said = NetProxy.said("curl -H 'Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345' https://example.com/x");
        assertFalse(said.contains("abcdefghijklmnopqrstuvwxyz012345"), said);
        assertTrue(said.startsWith("curl -H 'Authorization: Bearer "), said);
    }

    @Test void theCutComesAfterTheRedaction() {
        // the password sits across the 300th character: cut first, its beginning would be printed
        String before = "git push " + "x".repeat(270) + " https://deploy:";
        String said = NetProxy.said(before + "hunter2horsebatterystaple" + "@example.com/repo.git");
        assertFalse(said.contains("hunter2"), said);
        assertTrue(said.length() <= 301, said.length() + " characters");
    }

    @Test void aPlainCommandIsAsItWasWritten() {
        assertEquals("git push origin main", NetProxy.said("  git push origin main \n"));
        assertEquals("", NetProxy.said(null));
    }
}
