package org.codezaiku.ops;

import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.codezaiku.ops.OpsAuthority.Rung.GUARDED;
import static org.codezaiku.ops.OpsAuthority.Rung.LOCALIZE;
import static org.codezaiku.ops.OpsAuthority.Rung.OBSERVE;
import static org.codezaiku.ops.OpsAuthority.Rung.PROPOSE;
import static org.codezaiku.ops.OpsAuthority.Rung.UNATTENDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 13: who may set the ops tools' authority. Over MCP (and a POST to {@code serve}) the caller's ceiling won over the owner's
 * {@code CODEZAIKU_OPS_AUTHORITY}, and a word that named no level meant guarded, a level that acts (found 2026-12-15; a run of the
 * old classes gave UNATTENDED for a caller's "unattended" under an owner's "observe", and GUARDED for "gaurded"). A caller's word can
 * only lower the owner's level; a word that is none of the five is refused from a caller and is propose, which acts on nothing, in the
 * owner's setting; the person's own command line is the owner speaking and keeps what it did.
 */
class OpsAuthorityCallerTest {

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void home() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
    }

    @AfterEach void back() {
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static OpsAuthority caller(String word) { return OpsAuthority.fromEnv(OpsAuthority.Asked.caller(word)); }

    @Test void aCallersCeilingCanOnlyLowerTheOwners() throws Exception {
        Config.set("CODEZAIKU_OPS_AUTHORITY", "propose");
        assertEquals(PROPOSE, caller("unattended").ceiling(), "above the owner's: the owner's holds");
        assertEquals(PROPOSE, caller("guarded").ceiling());
        assertEquals("the ceiling asked, unattended, is above the level this machine's owner set, propose, so propose holds.", caller("unattended").said());
        assertEquals(LOCALIZE, caller("localize").ceiling(), "below it: the caller's");
        assertNull(caller("localize").said());
        assertEquals(PROPOSE, caller(null).ceiling(), "none given: the owner's");
        assertEquals(PROPOSE, caller("  ").ceiling());
        Config.set("CODEZAIKU_OPS_AUTHORITY", "observe");
        assertEquals(OBSERVE, caller("unattended").ceiling());
        assertFalse(caller("unattended").mayAct(), "a caller never makes an owner's observe act");
        Config.set("CODEZAIKU_OPS_AUTHORITY", "Guarded");
        assertEquals(GUARDED, caller("unattended").ceiling(), "a level in any case");
        assertEquals(GUARDED, caller("GUARDED").ceiling());
    }

    @Test void withNoSettingTheOwnersLevelIsTheLegacyRule() throws Exception {
        assertEquals(PROPOSE, caller(null).ceiling(), "no setting: propose, which names a fix and applies none");
        assertEquals(PROPOSE, caller("unattended").ceiling(), "and the caller cannot go above it");
        assertEquals(LOCALIZE, caller("localize").ceiling(), "but may go below it");
        assertEquals(OBSERVE, caller("observe").ceiling());
        Config.set("CODEZAIKU_OPS_REMEDIATE", "on");
        assertEquals(GUARDED, caller(null).ceiling(), "the legacy switch: guarded");
        assertEquals(GUARDED, caller("unattended").ceiling());
        assertEquals(PROPOSE, caller("propose").ceiling());
    }

    @Test void theOwnersCommandLineKeepsWhatItDid() throws Exception {
        Config.set("CODEZAIKU_OPS_AUTHORITY", "propose");
        assertEquals(UNATTENDED, OpsAuthority.fromEnv("unattended").ceiling(), "fix <scope> unattended: the owner speaking");
        assertEquals(OBSERVE, OpsAuthority.fromEnv(OpsAuthority.Asked.owner("observe")).ceiling());
        assertEquals(PROPOSE, OpsAuthority.fromEnv().ceiling());
    }

    @Test void aWordThatIsNoLevelIsRefusedAndNeverActs() throws Exception {
        String why = "ceiling 'gaurded' is not a level: give one of observe, localize, propose, guarded, unattended.";
        assertEquals(why, OpsAuthority.refusal("gaurded"));
        assertNull(OpsAuthority.refusal("guarded"));
        assertNull(OpsAuthority.refusal(null));
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> caller("gaurded")).getMessage(), "from a caller: refused");
        assertEquals(why, assertThrows(IllegalArgumentException.class, () -> OpsAuthority.fromEnv("gaurded")).getMessage(), "and from the command line");
        // in the owner's own setting: propose, which names a fix and applies none, and a plain warning
        Config.set("CODEZAIKU_OPS_AUTHORITY", "gaurded");
        OpsAuthority a = OpsAuthority.fromEnv();
        assertEquals(PROPOSE, a.ceiling());
        assertFalse(a.mayAct());
        assertEquals("CODEZAIKU_OPS_AUTHORITY is 'gaurded', which is not a level (observe, localize, propose, guarded, unattended), so propose is "
                + "used: it names a fix and applies none. Set it to one of the five.", a.said());
        assertEquals(PROPOSE, caller("unattended").ceiling(), "and a caller is held to it");
        assertTrue(caller("unattended").said().startsWith("CODEZAIKU_OPS_AUTHORITY is 'gaurded'"), caller("unattended").said());
    }

    @Test void theKillSwitchStopsEveryAct() throws Exception {
        Config.set("CODEZAIKU_OPS_AUTHORITY", "unattended");
        assertTrue(caller("guarded").mayAct());
        Config.set("CODEZAIKU_OPS_HALT", "on");
        assertFalse(caller("guarded").mayAct());
        assertFalse(OpsAuthority.fromEnv("unattended").mayAct());
    }
}
