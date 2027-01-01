package org.codezaiku.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Thread-safe live progress checklist updated by the {@code update_steps} tool and rendered in
 * both CLI chat and the Web UI.
 */
public final class LiveSteps {

    public static final int MAX_STEPS = 12;

    public enum Status {
        PENDING, IN_PROGRESS, DONE, SKIPPED, FAILED;

        public static Status parse(String raw) {
            if (raw == null || raw.isBlank()) return PENDING;
            String k = raw.strip().toLowerCase(Locale.ROOT).replace('-', '_');
            return switch (k) {
                case "in_progress", "running", "active" -> IN_PROGRESS;
                case "done", "complete", "completed" -> DONE;
                case "skipped", "skip" -> SKIPPED;
                case "failed", "fail", "error" -> FAILED;
                default -> PENDING;
            };
        }

        public String wire() { return name().toLowerCase(Locale.ROOT); }

        public String glyph() {
            return switch (this) {
                case DONE -> "[x]";
                case IN_PROGRESS -> "[>]";
                case FAILED -> "[!]";
                case SKIPPED -> "[-]";
                case PENDING -> "[ ]";
            };
        }
    }

    public record Step(String title, Status status) { }

    private volatile List<Step> current = List.of();
    private volatile Consumer<List<Step>> listener = steps -> { };

    public void listener(Consumer<List<Step>> sink) {
        this.listener = sink == null ? steps -> { } : sink;
    }

    public List<Step> update(List<Step> steps) {
        if (steps == null) {
            current = List.of();
        } else {
            List<Step> clean = new ArrayList<>();
            for (Step s : steps) {
                if (s == null || s.title() == null || s.title().isBlank()) continue;
                String t = s.title().strip().replaceAll("\\s+", " ");
                if (t.length() > 120) t = t.substring(0, 117) + "...";
                clean.add(new Step(t, s.status() == null ? Status.PENDING : s.status()));
                if (clean.size() >= MAX_STEPS) break;
            }
            current = List.copyOf(clean);
        }
        listener.accept(current);
        return current;
    }

    public List<Step> snapshot() { return current; }

    public boolean isEmpty() { return current.isEmpty(); }

    public void clear() { update(List.of()); }

    public String renderTerminal() {
        List<Step> steps = current;
        if (steps.isEmpty()) return "  (no active checklist steps)";
        int done = 0;
        for (Step s : steps) if (s.status() == Status.DONE) done++;
        StringBuilder sb = new StringBuilder();
        sb.append("  steps (").append(done).append('/').append(steps.size()).append("):\n");
        for (Step s : steps) {
            sb.append("    ").append(s.status().glyph()).append(' ').append(s.title()).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    public ObjectNode toJson(ObjectMapper j) {
        List<Step> steps = current;
        ObjectNode root = j.createObjectNode();
        int done = 0;
        ArrayNode arr = root.putArray("steps");
        for (Step s : steps) {
            if (s.status() == Status.DONE) done++;
            arr.addObject()
                    .put("title", s.title())
                    .put("status", s.status().wire());
        }
        root.put("done", done);
        root.put("total", steps.size());
        return root;
    }
}
