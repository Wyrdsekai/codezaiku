package org.codezaiku.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextEditTest {

    @Test
    void exactUniqueMatchReplacesLosslessly() {
        TextEdit.Outcome out = TextEdit.apply("app.py", "a = 1\nb = 2\nc = 3\n", "b = 2", "b = 20");
        assertTrue(out.ok());
        assertEquals(TextEdit.Match.EXACT, out.match());
        assertEquals("a = 1\nb = 20\nc = 3\n", out.content());
    }

    @Test
    void rejectsEmptyAndNonUniqueOldString() {
        TextEdit.Outcome empty = TextEdit.apply("app.py", "a = 1\n", "", "x");
        assertFalse(empty.ok());
        assertEquals(TextEdit.Match.EMPTY_OLD, empty.match());

        TextEdit.Outcome dup = TextEdit.apply("app.py", "x = 1\nx = 1\n", "x = 1", "x = 2");
        assertFalse(dup.ok());
        assertEquals(TextEdit.Match.NOT_UNIQUE, dup.match());
        assertTrue(dup.error().contains("not unique"));
    }

    @Test
    void forgivingWhitespaceMatchPreservesFileIndentation() {
        String content = "def run():\n    if ready:\n        return 1\n    return 0\n";
        String oldS = "if ready:\n    return 1";
        String newS = "if ready:\n    return 42";

        TextEdit.Outcome out = TextEdit.apply("run.py", content, oldS, newS);
        assertTrue(out.ok());
        assertEquals(TextEdit.Match.WHITESPACE, out.match());
        assertEquals("def run():\n    if ready:\n        return 42\n    return 0\n", out.content());
    }

    @Test
    void anchoredFallbackReplacesSpanWithParaphrasedMiddle() {
        String content = String.join("\n",
                "void setup() {",
                "    initAlpha();",
                "    initBeta();",
                "    initGamma();",
                "    finishSetup();",
                "}");
        String oldS = String.join("\n",
                "    initAlpha();",
                "    // paraphrased middle",
                "    finishSetup();");
        String newS = String.join("\n",
                "    initAlpha();",
                "    initAll();",
                "    finishSetup();");

        TextEdit.Outcome out = TextEdit.apply("App.java", content, oldS, newS);
        assertTrue(out.ok());
        assertEquals(TextEdit.Match.ANCHOR, out.match());
        assertTrue(out.content().contains("initAll();"));
        assertFalse(out.content().contains("initBeta();"));
    }

    @Test
    void firstLineAnchoredFallbackHandlesMisrememberedTail() {
        String content = String.join("\n",
                "fn main() {",
                "    let port = 8080;",
                "    let host = \"127.0.0.1\";",
                "    serve(host, port);",
                "}");
        String oldS = String.join("\n",
                "    let port = 8080;",
                "    let host = \"wrong\";");
        String newS = String.join("\n",
                "    let port = 9090;",
                "    let host = \"0.0.0.0\";");

        TextEdit.Outcome out = TextEdit.apply("main.rs", content, oldS, newS);
        assertTrue(out.ok());
        assertEquals(TextEdit.Match.FIRST_ANCHOR, out.match());
        assertTrue(out.content().contains("let port = 9090;"));
        assertTrue(out.content().contains("serve(host, port);"));
    }

    @Test
    void refusesFuzzyMatchThatNewlyUnbalancesBrackets() {
        String content = String.join("\n",
                "class Demo {",
                "    void a() {",
                "        int x = 1;",
                "    }",
                "}");
        // Fuzzy first-line match would replace lines 2..4 (eating the closing brace of a()).
        String oldS = String.join("\n",
                "    void a() {",
                "        int wrong = 9;",
                "        int missing = 0;");
        String newS = String.join("\n",
                "    void a() {",
                "        int x = 2;");

        TextEdit.Outcome out = TextEdit.apply("Demo.java", content, oldS, newS);
        assertFalse(out.ok());
        assertEquals(TextEdit.Match.REFUSED_UNBALANCED, out.match());
        assertTrue(out.error().contains("unbalance the braces/brackets"));
        assertTrue(out.error().contains("closest region"));
    }

    @Test
    void preservesCrLfOnWindowsFilesWhenMatchedWithLfSnippets() {
        String content = "line1\r\nline2\r\nline3\r\n";
        TextEdit.Outcome out = TextEdit.apply("win.ini", content, "line1\nline2", "line1\nLINE_TWO\nextra");
        assertTrue(out.ok());
        assertEquals(TextEdit.Match.EXACT, out.match());
        assertEquals("line1\r\nLINE_TWO\r\nextra\r\nline3\r\n", out.content());
        assertTrue(TextEdit.usesCrLf(out.content()));

        // LF-only file remains pure LF.
        TextEdit.Outcome lfOut = TextEdit.apply("unix.ini", "a\nb\n", "b", "B");
        assertTrue(lfOut.ok());
        assertEquals("a\nB\n", lfOut.content());
        assertFalse(lfOut.content().contains("\r"));
    }

    @Test
    void unifiedDiffShowsContextCreationNoChangesAndTruncation() {
        String before = "one\ntwo\nthree\nfour\nfive\n";
        String after = "one\ntwo\nTHREE\nfour\nfive\n";
        String diff = TextEdit.unifiedDiff("srv:/etc/app.conf", before, after, 80);
        assertTrue(diff.contains("--- a/srv:/etc/app.conf"));
        assertTrue(diff.contains("+++ b/srv:/etc/app.conf"));
        assertTrue(diff.contains("@@ -1,5 +1,5 @@"));
        assertTrue(diff.contains("-three"));
        assertTrue(diff.contains("+THREE"));

        String created = TextEdit.unifiedDiff("srv:/etc/new.conf", null, "alpha\nbeta\n", 80);
        assertTrue(created.contains("--- /dev/null"));
        assertTrue(created.contains("+++ b/srv:/etc/new.conf"));
        assertTrue(created.contains("+alpha"));
        assertTrue(created.contains("+beta"));

        assertEquals("(no changes)", TextEdit.unifiedDiff("srv:/etc/same", "x\n", "x\n", 80));

        StringBuilder bigAfter = new StringBuilder();
        for (int i = 1; i <= 50; i++) bigAfter.append("line ").append(i).append('\n');
        String capped = TextEdit.unifiedDiff("srv:/etc/big", null, bigAfter.toString(), 10);
        assertTrue(capped.contains("more diff line(s) omitted"));
    }
}
