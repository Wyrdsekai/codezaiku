package org.codezaiku.drive.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

/** Binary framing of AWS EventStream: round-trips, multi-frame streams, all header value types, CRC checks, and truncation. */
class EventStreamTest {

    private static final ObjectMapper J = new ObjectMapper();

    @Test
    void encodeAndDecodeRoundTripAndMultiFrameStream() throws Exception {
        Map<String, String> h1 = new LinkedHashMap<>();
        h1.put(":message-type", "event");
        h1.put(":event-type", "contentBlockDelta");
        h1.put(":content-type", "application/json");
        byte[] p1 = "{\"delta\":{\"text\":\"hello\"}}".getBytes(StandardCharsets.UTF_8);

        Map<String, String> h2 = Map.of(":message-type", "event", ":event-type", "messageStop");
        byte[] p2 = "{\"stopReason\":\"end_turn\"}".getBytes(StandardCharsets.UTF_8);

        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.writeBytes(EventStream.encode(h1, p1));
        wire.writeBytes(EventStream.encode(h2, p2));
        wire.writeBytes(EventStream.encode(Map.of(), new byte[0]));

        List<EventStream.Frame> frames = new ArrayList<>();
        EventStream.readAll(new ByteArrayInputStream(wire.toByteArray()), frames::add);

        assertEquals(3, frames.size());
        assertEquals("event", frames.get(0).messageType());
        assertEquals("contentBlockDelta", frames.get(0).eventType());
        assertEquals("application/json", frames.get(0).headers().get(":content-type"));
        assertEquals("hello", frames.get(0).json(J).path("delta").path("text").asText());
        assertEquals("messageStop", frames.get(1).eventType());
        assertEquals("end_turn", frames.get(1).json(J).path("stopReason").asText());
        assertTrue(frames.get(2).headers().isEmpty());
        assertEquals(0, frames.get(2).payload().length);
        assertTrue(frames.get(2).json(J).isObject());
    }

    @Test
    void allTenHeaderValueTypesAreParsedWithoutLosingStringHeaders() throws Exception {
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        writeHeader(hb, "h_true", 0, new byte[0]);
        writeHeader(hb, "h_false", 1, new byte[0]);
        writeHeader(hb, "h_byte", 2, new byte[]{0x7F});
        writeHeader(hb, "h_short", 3, new byte[]{0x01, 0x02});
        writeHeader(hb, "h_int", 4, new byte[]{0, 0, 0, 42});
        writeHeader(hb, "h_long", 5, new byte[8]);
        writeHeader(hb, "h_bytes", 6, new byte[]{0x00, 0x03, 0x0A, 0x0B, 0x0C});
        writeHeader(hb, ":message-type", 7, new byte[]{0x00, 0x05, 'e', 'v', 'e', 'n', 't'});
        writeHeader(hb, "h_ts", 8, new byte[8]);
        writeHeader(hb, "h_uuid", 9, new byte[16]);
        writeHeader(hb, ":event-type", 7, new byte[]{0x00, 0x08, 'm', 'e', 't', 'a', 'd', 'a', 't', 'a'});

        byte[] frame = buildRawFrame(hb.toByteArray(), "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        List<EventStream.Frame> out = new ArrayList<>();
        EventStream.readAll(new ByteArrayInputStream(frame), out::add);

        assertEquals(1, out.size());
        assertEquals("event", out.get(0).messageType());
        assertEquals("metadata", out.get(0).eventType());
        assertEquals(2, out.get(0).headers().size(), "only type-7 STRING headers are kept in the map");
        assertTrue(out.get(0).json(J).path("ok").asBoolean());
    }

    @Test
    void badCrcsTruncatedFramesAndInvalidLengthsAreRejected() {
        byte[] valid = EventStream.encode(Map.of(":message-type", "event"), "{\"a\":1}".getBytes(StandardCharsets.UTF_8));

        byte[] badPrelude = Arrays.copyOf(valid, valid.length);
        badPrelude[9] ^= 0x01;
        IOException preludeErr = assertThrows(IOException.class, () -> EventStream.readAll(new ByteArrayInputStream(badPrelude), f -> { }));
        assertTrue(preludeErr.getMessage().contains("prelude CRC"), preludeErr.getMessage());

        byte[] badMessage = Arrays.copyOf(valid, valid.length);
        badMessage[valid.length - 5] ^= 0x01;   // flip a payload byte without recomputing message CRC
        IOException msgErr = assertThrows(IOException.class, () -> EventStream.readAll(new ByteArrayInputStream(badMessage), f -> { }));
        assertTrue(msgErr.getMessage().contains("message CRC"), msgErr.getMessage());

        byte[] truncatedPrelude = Arrays.copyOf(valid, 5);
        assertThrows(EOFException.class, () -> EventStream.readAll(new ByteArrayInputStream(truncatedPrelude), f -> { }));

        byte[] truncatedBody = Arrays.copyOf(valid, valid.length - 3);
        assertThrows(EOFException.class, () -> EventStream.readAll(new ByteArrayInputStream(truncatedBody), f -> { }));

        // Valid prelude CRC with impossible total length (< 16)
        byte[] tooSmall = new byte[12];
        ByteBuffer.wrap(tooSmall).putInt(12).putInt(0);
        CRC32 crc = new CRC32();
        crc.update(tooSmall, 0, 8);
        ByteBuffer.wrap(tooSmall, 8, 4).putInt((int) crc.getValue());
        assertThrows(IOException.class, () -> EventStream.readAll(new ByteArrayInputStream(tooSmall), f -> { }));

        // Valid prelude CRC with headersLen > totalLen - 16
        byte[] badHdrLen = new byte[20];
        ByteBuffer.wrap(badHdrLen).putInt(20).putInt(10);
        crc.reset();
        crc.update(badHdrLen, 0, 8);
        ByteBuffer.wrap(badHdrLen, 8, 4).putInt((int) crc.getValue());
        assertThrows(IOException.class, () -> EventStream.readAll(new ByteArrayInputStream(badHdrLen), f -> { }));

        // Unknown header value type (10) with valid CRCs
        ByteArrayOutputStream unknownHdr = new ByteArrayOutputStream();
        writeHeader(unknownHdr, "x", 10, new byte[0]);
        byte[] unknownFrame = buildRawFrame(unknownHdr.toByteArray(), new byte[0]);
        assertThrows(IOException.class, () -> EventStream.readAll(new ByteArrayInputStream(unknownFrame), f -> { }));
    }

    @Test
    void exceptionAndErrorFramesExposeTheirHeadersAndPayload() throws Exception {
        byte[] exc = EventStream.encode(
                Map.of(":message-type", "exception", ":exception-type", "throttlingException"),
                "{\"message\":\"Slow down\"}".getBytes(StandardCharsets.UTF_8));
        byte[] err = EventStream.encode(
                Map.of(":message-type", "error", ":error-code", "InternalFailure", ":error-message", "backend fault"),
                new byte[0]);

        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.writeBytes(exc);
        wire.writeBytes(err);

        List<EventStream.Frame> frames = new ArrayList<>();
        EventStream.readAll(new ByteArrayInputStream(wire.toByteArray()), frames::add);

        assertEquals(2, frames.size());
        assertEquals("exception", frames.get(0).messageType());
        assertEquals("throttlingException", frames.get(0).exceptionType());
        assertEquals("Slow down", frames.get(0).json(J).path("message").asText());
        assertEquals("error", frames.get(1).messageType());
        assertEquals("InternalFailure", frames.get(1).headers().get(":error-code"));
        assertEquals("backend fault", frames.get(1).headers().get(":error-message"));
    }

    private static void writeHeader(ByteArrayOutputStream out, String name, int type, byte[] valueBytes) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        out.write(nameBytes.length);
        out.writeBytes(nameBytes);
        out.write(type);
        out.writeBytes(valueBytes);
    }

    private static byte[] buildRawFrame(byte[] headers, byte[] payload) {
        int totalLen = 12 + headers.length + payload.length + 4;
        byte[] out = new byte[totalLen];
        ByteBuffer bb = ByteBuffer.wrap(out);
        bb.putInt(totalLen);
        bb.putInt(headers.length);
        CRC32 crc = new CRC32();
        crc.update(out, 0, 8);
        bb.putInt((int) crc.getValue());
        bb.put(headers);
        bb.put(payload);
        crc.reset();
        crc.update(out, 0, totalLen - 4);
        bb.putInt((int) crc.getValue());
        return out;
    }
}
