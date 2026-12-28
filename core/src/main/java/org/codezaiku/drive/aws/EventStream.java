package org.codezaiku.drive.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * AWS EventStream binary framing ({@code application/vnd.amazon.eventstream}) in plain Java so Bedrock streaming needs no AWS SDK.
 * Each frame carries a big-endian 12-byte prelude (total length, headers length, IEEE CRC32), typed headers, payload bytes, and a
 * trailing 4-byte IEEE CRC32 over the entire frame preceding it.
 */
public final class EventStream {

    private EventStream() { }

    /** Upper bound on one frame so a corrupted length field cannot trigger unbounded heap allocation. */
    static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;

    private static final int HEADER_BOOL_TRUE = 0;
    private static final int HEADER_BOOL_FALSE = 1;
    private static final int HEADER_BYTE = 2;
    private static final int HEADER_SHORT = 3;
    private static final int HEADER_INT = 4;
    private static final int HEADER_LONG = 5;
    private static final int HEADER_BYTES = 6;
    private static final int HEADER_STRING = 7;
    private static final int HEADER_TIMESTAMP = 8;
    private static final int HEADER_UUID = 9;

    /** One decoded EventStream frame: string headers (types other than string are skipped cleanly) and raw payload bytes. */
    public record Frame(Map<String, String> headers, byte[] payload) {
        public String messageType() { return headers.getOrDefault(":message-type", ""); }
        public String eventType() { return headers.getOrDefault(":event-type", ""); }
        public String exceptionType() { return headers.getOrDefault(":exception-type", ""); }
        public JsonNode json(ObjectMapper mapper) throws IOException {
            if (payload == null || payload.length == 0) return mapper.createObjectNode();
            return mapper.readTree(payload);
        }
    }

    /**
     * Reads every frame from {@code in} until clean EOF between frames, validating both CRC32 checksums on every frame.
     * Truncated preludes, truncated payloads, invalid lengths, unknown header types, or checksum mismatches throw {@link IOException}.
     */
    public static void readAll(InputStream in, Consumer<Frame> onFrame) throws IOException {
        DataInputStream data = new DataInputStream(in);
        byte[] prelude = new byte[12];
        CRC32 crc = new CRC32();
        while (true) {
            int first = data.read();
            if (first < 0) return;   // clean EOF at frame boundary
            prelude[0] = (byte) first;
            data.readFully(prelude, 1, 11);

            crc.reset();
            crc.update(prelude, 0, 8);
            int expectedPreludeCrc = ByteBuffer.wrap(prelude, 8, 4).getInt();
            if ((int) crc.getValue() != expectedPreludeCrc) {
                throw new IOException("eventstream prelude CRC mismatch");
            }

            int totalLen = ByteBuffer.wrap(prelude, 0, 4).getInt();
            int headersLen = ByteBuffer.wrap(prelude, 4, 4).getInt();
            if (totalLen < 16 || totalLen > MAX_FRAME_BYTES) {
                throw new IOException("eventstream invalid total length: " + totalLen);
            }
            if (headersLen < 0 || headersLen > totalLen - 16) {
                throw new IOException("eventstream invalid headers length: " + headersLen);
            }

            byte[] rest = new byte[totalLen - 12];
            data.readFully(rest);

            int bodyLen = rest.length - 4;
            crc.reset();
            crc.update(prelude, 0, 12);
            crc.update(rest, 0, bodyLen);
            int expectedMessageCrc = ByteBuffer.wrap(rest, bodyLen, 4).getInt();
            if ((int) crc.getValue() != expectedMessageCrc) {
                throw new IOException("eventstream message CRC mismatch");
            }

            Map<String, String> headers = parseHeaders(rest, headersLen);
            int payloadLen = totalLen - 16 - headersLen;
            byte[] payload = Arrays.copyOfRange(rest, headersLen, headersLen + payloadLen);
            onFrame.accept(new Frame(Collections.unmodifiableMap(headers), payload));
        }
    }

    private static Map<String, String> parseHeaders(byte[] buf, int headersLen) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, headersLen);
        while (bb.hasRemaining()) {
            int nameLen = bb.get() & 0xFF;
            if (bb.remaining() < nameLen + 1) throw new EOFException("eventstream truncated header name");
            byte[] nameBytes = new byte[nameLen];
            bb.get(nameBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            int valueType = bb.get() & 0xFF;
            switch (valueType) {
                case HEADER_BOOL_TRUE, HEADER_BOOL_FALSE -> { }
                case HEADER_BYTE -> skip(bb, 1);
                case HEADER_SHORT -> skip(bb, 2);
                case HEADER_INT -> skip(bb, 4);
                case HEADER_LONG, HEADER_TIMESTAMP -> skip(bb, 8);
                case HEADER_UUID -> skip(bb, 16);
                case HEADER_BYTES -> {
                    if (bb.remaining() < 2) throw new EOFException("eventstream truncated bytes header length");
                    skip(bb, bb.getShort() & 0xFFFF);
                }
                case HEADER_STRING -> {
                    if (bb.remaining() < 2) throw new EOFException("eventstream truncated string header length");
                    int len = bb.getShort() & 0xFFFF;
                    if (bb.remaining() < len) throw new EOFException("eventstream truncated string header value");
                    byte[] valBytes = new byte[len];
                    bb.get(valBytes);
                    headers.put(name, new String(valBytes, StandardCharsets.UTF_8));
                }
                default -> throw new IOException("eventstream unknown header value type: " + valueType);
            }
        }
        return headers;
    }

    private static void skip(ByteBuffer bb, int count) throws IOException {
        if (bb.remaining() < count) throw new EOFException("eventstream truncated header value");
        bb.position(bb.position() + count);
    }

    /** Encodes one frame with string headers, raw payload, and both IEEE CRC32 checksums. */
    public static byte[] encode(Map<String, String> headers, byte[] payload) {
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        if (headers != null) {
            for (var entry : headers.entrySet()) {
                byte[] nameBytes = entry.getKey().getBytes(StandardCharsets.UTF_8);
                byte[] valBytes = entry.getValue().getBytes(StandardCharsets.UTF_8);
                if (nameBytes.length > 255) throw new IllegalArgumentException("header name exceeds 255 bytes");
                if (valBytes.length > 65535) throw new IllegalArgumentException("header value exceeds 65535 bytes");
                hb.write(nameBytes.length);
                hb.writeBytes(nameBytes);
                hb.write(HEADER_STRING);
                hb.write((valBytes.length >>> 8) & 0xFF);
                hb.write(valBytes.length & 0xFF);
                hb.writeBytes(valBytes);
            }
        }
        byte[] headerBytes = hb.toByteArray();
        byte[] body = payload == null ? new byte[0] : payload;
        int totalLen = 12 + headerBytes.length + body.length + 4;
        byte[] out = new byte[totalLen];
        ByteBuffer bb = ByteBuffer.wrap(out);
        bb.putInt(totalLen);
        bb.putInt(headerBytes.length);
        CRC32 crc = new CRC32();
        crc.update(out, 0, 8);
        bb.putInt((int) crc.getValue());
        bb.put(headerBytes);
        bb.put(body);
        crc.reset();
        crc.update(out, 0, totalLen - 4);
        bb.putInt((int) crc.getValue());
        return out;
    }
}
