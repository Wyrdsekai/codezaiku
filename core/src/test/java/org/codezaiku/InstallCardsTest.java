package org.codezaiku;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 6c, 5: the program's own ops cards and knowledge packs come from its install, or from its own source tree when it runs from
 * one, never from the working folder (which may be a project a job writes). The tests run from the source tree's classes.
 */
class InstallCardsTest {

    @Test void theCardsComeFromTheProgramsOwnSourceTreeNeverTheWorkingFolder() {
        Path tree = Install.sourceTree();
        assertNotNull(tree, "the tests run from the program's own source tree (core/build/classes, beside settings.gradle.kts)");
        String cards = Install.opsKnowledgeDir();
        assertNotNull(cards);
        assertTrue(Path.of(cards).isAbsolute() && Path.of(cards).startsWith(tree), "from the tree, by its absolute path: " + cards);
        assertTrue(!cards.equals("ops-knowledge"), "never the working folder's ops-knowledge");
    }
}
