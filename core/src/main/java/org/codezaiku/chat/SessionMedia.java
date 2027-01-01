package org.codezaiku.chat;

import org.codezaiku.tools.VisionAttachments;
import org.codezaiku.ui.VisualTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Per-session in-memory media gallery for Web UI image uploads and inline visual previews
 * (UI screenshots, contact sheets, before/after diffs, and PDF page renders).
 *
 * <p>Bounded to {@link #MAX_ITEMS} items per session and {@link VisionAttachments#MAX_BYTES} per
 * image, keyed by unguessable session-scoped tokens served over authenticated {@code /media/<token>}.
 */
public final class SessionMedia {

    public static final int MAX_ITEMS = 48;
    private static final SecureRandom RNG = new SecureRandom();

    public record Item(String token, String label, String mediaType, byte[] bytes) { }

    private final Map<String, Item> byToken = new ConcurrentHashMap<>();
    private final Deque<String> order = new ArrayDeque<>();
    private volatile Consumer<Item> onAdded = item -> { };

    public void onAdded(Consumer<Item> listener) {
        this.onAdded = listener == null ? item -> { } : listener;
    }

    /** Registers validated image bytes and returns the stored {@link Item}, or {@code null} if rejected. */
    public Item put(String label, String mediaType, byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > VisionAttachments.MAX_BYTES) return null;
        String sniffed = VisualTools.sniffImageMime(bytes);
        String mime = sniffed != null ? sniffed : mediaType;
        if (mime == null || !mime.startsWith("image/")) return null;
        byte[] raw = new byte[12];
        RNG.nextBytes(raw);
        String token = "m-" + HexFormat.of().formatHex(raw);
        String cleanLabel = (label == null || label.isBlank()) ? "image" : label.strip();
        Item item = new Item(token, cleanLabel, mime, bytes.clone());
        synchronized (order) {
            byToken.put(token, item);
            order.addLast(token);
            while (order.size() > MAX_ITEMS) {
                String old = order.removeFirst();
                byToken.remove(old);
            }
        }
        try {
            onAdded.accept(item);
        } catch (RuntimeException ignored) { }
        return item;
    }

    public Item get(String token) {
        if (token == null || token.isBlank()) return null;
        return byToken.get(token.strip());
    }

    /**
     * Reads a user-named local image file (for the explicit CLI {@code /image <path>} slash command,
     * never callable by model tools) and registers it into this session's media gallery.
     */
    public Item loadUserFile(Path file, String label) throws IOException {
        if (file == null) throw new IllegalArgumentException("image path is required");
        Path norm = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(norm)) throw new IllegalArgumentException("image file not found: " + file);
        long size = Files.size(norm);
        if (size <= 0 || size > VisionAttachments.MAX_BYTES) {
            throw new IllegalArgumentException("image must be between 1 byte and " + (VisionAttachments.MAX_BYTES / (1024 * 1024)) + " MiB");
        }
        byte[] bytes = Files.readAllBytes(norm);
        String mime = VisualTools.sniffImageMime(bytes);
        if (mime == null) throw new IllegalArgumentException("unsupported image format (expected PNG, JPEG, WebP, or GIF): " + file);
        String name = (label == null || label.isBlank()) ? norm.getFileName().toString() : label;
        return put(name, mime, bytes);
    }

    public List<Item> recent() {
        List<Item> out = new ArrayList<>();
        synchronized (order) {
            for (String tok : order) {
                Item i = byToken.get(tok);
                if (i != null) out.add(i);
            }
        }
        return out;
    }
}
