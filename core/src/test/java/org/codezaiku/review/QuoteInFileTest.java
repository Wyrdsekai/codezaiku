package org.codezaiku.review;

import org.codezaiku.redact.Redactor;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 9: where a quote lives in a whole file, for an ask's citations and a review's finding placed in its file.
 *
 * <p>oss-scan: synthetic-credentials: the key block in it is made up for this test and opens nothing.
 */
class QuoteInFileTest {

    static final String FILE = String.join("\n",
            "def one():",                                                            // 1
            "    total = compute(a, b)",                                             // 2
            "    return total",                                                      // 3
            "",                                                                      // 4
            "def two():",                                                            // 5
            "    note = 'x'",                                                        // 6
            "    total = compute(a, b)",                                             // 7
            "    return total",                                                      // 8
            "",                                                                      // 9
            "result = compute_the_total(first_value, second_value, third_value)",    // 10
            "names = [first,",                                                       // 11
            "         second]",                                                      // 12
            "max = 10",                                                              // 13
            "");

    static List<QuoteInFile.Place> at(String quote) { return QuoteInFile.places(FILE, quote); }

    @Test void onceTwiceAndNowhere() {
        assertEquals(List.of(new QuoteInFile.Place(6, 6)), at("note = 'x'"));
        assertEquals(List.of(new QuoteInFile.Place(2, 3), new QuoteInFile.Place(7, 8)), at("total = compute(a, b)\nreturn total"));
        assertEquals(List.of(), at("total = compute(b, a)"));
    }

    @Test void indentationIsNotTheCode() {
        assertEquals(List.of(new QuoteInFile.Place(6, 6)), at("            note   =   'x'"));
        assertEquals(List.of(new QuoteInFile.Place(2, 3), new QuoteInFile.Place(7, 8)), at("total = compute(a, b)\n        return total"));
    }

    @Test void aLineTheModelWrappedOtherwise() {
        assertEquals(List.of(new QuoteInFile.Place(10, 10)), at("result = compute_the_total(first_value,\n    second_value, third_value)"), "one line quoted as two");
        assertEquals(List.of(new QuoteInFile.Place(11, 12)), at("names = [first, second]"), "two lines quoted as one");
    }

    @Test void aQuoteMatchesWholeWordsAndIsLongEnough() {
        assertEquals(List.of(), at("x = 10"), "not inside max = 10");
        assertEquals(List.of(new QuoteInFile.Place(13, 13)), at("max = 10"));
        assertEquals(List.of(), at("x"), "too short to say where");
    }

    @Test void ofSeveralPlacesTheOneNearestTheOthers() {
        List<QuoteInFile.Place> two = at("total = compute(a, b)\nreturn total");
        assertEquals(new QuoteInFile.Place(7, 8), QuoteInFile.nearest(two, List.of(6)), "near the other citation in the file");
        assertEquals(new QuoteInFile.Place(2, 3), QuoteInFile.nearest(two, List.of()), "with none, the first");
    }

    /** A quote from a file is placed as it was written: a line that begins with + or - is code there, not a diff's mark. */
    @Test void aLineThatBeginsWithAPlusOrAMinusIsCode() {
        String java = String.join("\n",
                "class Greeting {",                          // 1
                "    String text() {",                       // 2
                "        String s = \"hello, \"",             // 3
                "            + name",                        // 4
                "            + \"!\";",                       // 5
                "        return s;",                         // 6
                "    }",                                     // 7
                "}");
        assertEquals(List.of(new QuoteInFile.Place(3, 5)), QuoteInFile.places(java, "String s = \"hello, \"\n+ name\n+ \"!\";"),
                "a continued expression quoted with its lines dedented");
        String markdown = String.join("\n", "# Steps", "", "- build the image", "- run the tests", "- tag the release", "");
        assertEquals(List.of(new QuoteInFile.Place(3, 4)), QuoteInFile.places(markdown, "- build the image\n- run the tests"), "a Markdown list");
        String yaml = String.join("\n", "steps:", "- name: build", "  run: make", "- name: test", "  run: make check", "");
        assertEquals(List.of(new QuoteInFile.Place(2, 4)), QuoteInFile.places(yaml, "- name: build\n  run: make\n- name: test"), "a YAML list at column 0");
        assertEquals(List.of(new QuoteInFile.Place(6, 6)), at("+    note = 'x'"), "a diff's mark is taken off only where the quote as written is nowhere");
    }

    static final String PEM = String.join("\n",
            "KEY = \"\"\"",                                // 1
            "-----BEGIN RSA PRIVATE KEY-----",             // 2
            "MIIEowIBAAKCAQEAx7Zt9k2mQabcdefgh",           // 3
            "ijklmnopqrstuvwxyz0123456789ABCD",            // 4
            "EFGHIJKLMNOPQRSTUVWXYZabcdefghij",            // 5
            "-----END RSA PRIVATE KEY-----",               // 6
            "\"\"\"",                                       // 7
            "",                                            // 8
            "def check(user):",                            // 9
            "    return user in ALLOWED",                  // 10
            "");

    /**
     * A key block is masked and keeps its lines: placed on the redacted text, a quote above it, inside it and below it is at the file's
     * own lines, and the mask is a word of that text like any other.
     */
    @Test void aKeyBlockKeepsItsLines() {
        String seen = Redactor.scrub(PEM);
        assertEquals(PEM.split("\n", -1).length, seen.split("\n", -1).length, "as many lines as the file: " + seen);
        assertFalse(seen.contains("MIIEow") || seen.contains("ijklmno"), seen);
        assertEquals(List.of("-----BEGIN RSA PRIVATE KEY-----", Redactor.MASK, "", "", "-----END RSA PRIVATE KEY-----"),
                Arrays.asList(seen.split("\n", -1)).subList(1, 6), "the mask on the body's first line, its other lines kept empty");
        assertEquals(List.of(new QuoteInFile.Place(1, 1)), QuoteInFile.places(seen, "KEY = \"\"\""), "above");
        assertEquals(List.of(new QuoteInFile.Place(2, 3)), QuoteInFile.places(seen, "-----BEGIN RSA PRIVATE KEY-----\n" + Redactor.MASK), "inside");
        assertEquals(List.of(new QuoteInFile.Place(9, 10)), QuoteInFile.places(seen, "def check(user):\n    return user in ALLOWED"), "below");
        assertEquals(List.of(new QuoteInFile.Place(6, 7)), QuoteInFile.places(seen, "-----END RSA PRIVATE KEY-----\n\"\"\""), "its last line");
    }

    /** A quote that leads with a mask is placed where it is, once: the mask stands for nothing but itself. */
    @Test void aQuoteThatLeadsWithAMask() {
        String yaml = String.join("\n", "database:", "  password:", "    hunter2-correct-horse", "  host: db.internal", "  port: 5432", "");
        String seen = Redactor.scrub(yaml);
        assertFalse(seen.contains("hunter2"), seen);
        assertEquals(List.of(new QuoteInFile.Place(3, 4)), QuoteInFile.places(seen, Redactor.MASK + "\nhost: db.internal"));
        assertEquals(List.of(), QuoteInFile.places(seen, Redactor.MASK + "\nport: 9999"), "not anything after a mask");
        assertEquals(List.of(), QuoteInFile.places(seen, "database:\n" + Redactor.MASK + "\nport: 5432"), "never across what the mask is not");
    }

    /** One place per line at most: a quote found twice on one line is one place. */
    @Test void onePlacePerLine() {
        assertEquals(List.of(new QuoteInFile.Place(1, 1)), QuoteInFile.places("total = total + total + total\n", "total + total"));
    }

    /** A file of 4 MB with the quote far down: placed within the limit of placing. */
    @Test void aLargeFileIsPlacedWithinTheLimit() {
        StringBuilder big = new StringBuilder();
        int n = 0;
        while (big.length() < 4 * 1024 * 1024 - 200) { big.append("    value_").append(n).append(" = compute(value_").append(n).append(")\n"); n++; }
        big.append("def the_last_function(x):\n    return x\n");
        long t0 = System.nanoTime();
        QuoteInFile.Index in = QuoteInFile.index(big.toString(), System.nanoTime() + 10_000_000_000L);
        List<QuoteInFile.Place> at = QuoteInFile.places(in, "def the_last_function(x):\n    return x", System.nanoTime() + 10_000_000_000L);
        assertEquals(List.of(new QuoteInFile.Place(n + 1, n + 2)), at);
        assertTrue((System.nanoTime() - t0) / 1e9 < 10, "within the limit");
        assertThrows(QuoteInFile.OutOfTime.class, () -> QuoteInFile.index(big.toString(), System.nanoTime() - 1), "past its limit, placing stops");
    }
}
