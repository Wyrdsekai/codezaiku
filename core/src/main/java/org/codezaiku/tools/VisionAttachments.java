package org.codezaiku.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Thread-local queue of rendered images produced by tools during a single turn (for example,
 * {@code ui_inspect} or {@code read_image}).
 *
 * <p>Model APIs differ on whether {@code role: "tool"} messages may carry inline images (OpenAI
 * Chat Completions and several routers reject non-text tool results). Following the decoupled
 * attachment pattern, tools return compact text/JSON as their tool observation and enqueue images
 * here; {@code FamiliarLoop} drains this queue after the tool batch completes and appends one
 * follow-up {@code role: "user"} message carrying standard {@code image_url} content blocks, which
 * every CodeZaiku drive adapter (OpenAI, OpenRouter, Anthropic, Bedrock, llama.cpp) supports.
 */
public final class VisionAttachments {

    /** Maximum images attached from a single tool batch (protects context and latency). */
    public static final int MAX_PER_TURN = 6;

    /** Maximum raw byte size of one attached image (4 MiB). */
    public static final int MAX_BYTES = 4 * 1024 * 1024;

    public record Attachment(String label, String mediaType, byte[] bytes) { }

    private static final ThreadLocal<List<Attachment>> PENDING = ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<Consumer<Attachment>> LISTENER = new ThreadLocal<>();

    private VisionAttachments() { }

    /** Registers a thread-local observer notified whenever a tool enqueues an image (e.g. WebChat gallery). */
    public static void listener(Consumer<Attachment> sink) {
        if (sink == null) LISTENER.remove();
        else LISTENER.set(sink);
    }

    /**
     * Enqueues one image to be attached on the follow-up user turn. Returns true if accepted,
     * false if empty, oversized, unsupported media type, or the per-turn cap was reached.
     */
    public static boolean attach(String label, String mediaType, byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) return false;
        String mime = normalizeMime(mediaType);
        if (mime == null) return false;
        List<Attachment> list = PENDING.get();
        if (list.size() >= MAX_PER_TURN) return false;
        String cleanLabel = (label == null || label.isBlank()) ? "image-" + (list.size() + 1) : label.strip();
        Attachment att = new Attachment(cleanLabel, mime, bytes.clone());
        list.add(att);
        Consumer<Attachment> sink = LISTENER.get();
        if (sink != null) {
            try { sink.accept(att); } catch (RuntimeException ignored) { }
        }
        return true;
    }

    /** Drains and returns all images queued during the current turn. */
    public static List<Attachment> drain() {
        List<Attachment> list = PENDING.get();
        if (list.isEmpty()) return List.of();
        List<Attachment> out = List.copyOf(list);
        list.clear();
        return out;
    }

    /** Clears any unconsumed attachments (called in {@code finally} when a loop exits). */
    public static void clear() {
        PENDING.remove();
    }

    static String normalizeMime(String raw) {
        if (raw == null) return null;
        String m = raw.strip().toLowerCase(Locale.ROOT);
        if (m.equals("image/jpg")) m = "image/jpeg";
        return switch (m) {
            case "image/png", "image/jpeg", "image/webp", "image/gif" -> m;
            default -> null;
        };
    }
}
