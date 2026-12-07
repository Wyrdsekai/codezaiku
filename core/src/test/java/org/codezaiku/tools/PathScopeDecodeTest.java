package org.codezaiku.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 6c, 5: the JDK's words for text that is not UTF-8 ("Input length = N", as {@code Files.readString} refuses it) worked out in
 * memory ({@link PathScope#malformedLength}), with no copy of a project's file in a temporary folder: checked against the JDK itself
 * on many byte strings, each written by the test to a scratch file of its own.
 */
class PathScopeDecodeTest {

    static String jdk(Path f, byte[] b) throws Exception {
        Files.write(f, b);
        try { Files.readString(f); return "UTF-8"; } catch (MalformedInputException e) { return e.getMessage(); }
    }

    static String ours(byte[] b) {
        int n = PathScope.malformedLength(b);
        return n < 0 ? "UTF-8" : new MalformedInputException(n).getMessage();
    }

    @Test void theWordsAreTheJdksOwn(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("t.bin");
        byte[][] known = {
                {'c', 'a', 'f', (byte) 0xe9, '\n'}, {(byte) 0xe9}, {(byte) 0xc3}, {(byte) 0xc3, 'a'}, {(byte) 0xe2, (byte) 0x82},
                {(byte) 0xe2, (byte) 0x82, 'a'}, {(byte) 0xe0, (byte) 0x80, (byte) 0x80}, {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                {(byte) 0xf0, (byte) 0x90, (byte) 0x80}, {(byte) 0xf0, (byte) 0x80, (byte) 0x80, (byte) 0x80}, {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                {(byte) 0xf5}, {(byte) 0xff, 'x'}, {(byte) 0x80}, {(byte) 0xc0, (byte) 0x80}, {'o', 'k'}};
        for (byte[] b : known) assertEquals(jdk(f, b), ours(b), HexFormat.of().formatHex(b));
        Random r = new Random(6);
        int checked = 0;
        for (int i = 0; i < 20_000; i++) {
            byte[] b = new byte[1 + r.nextInt(8)];
            for (int k = 0; k < b.length; k++) b[k] = (byte) (r.nextInt(4) == 0 ? r.nextInt(128) : 0x80 + r.nextInt(128));
            assertEquals(jdk(f, b), ours(b), HexFormat.of().formatHex(b));
            checked++;
        }
        assertTrue(checked == 20_000);
    }
}
