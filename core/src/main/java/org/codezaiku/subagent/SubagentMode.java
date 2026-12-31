package org.codezaiku.subagent;

import java.util.Locale;

/**
 * Execution posture of a CodeZaiku subagent:
 * <ul>
 *   <li>{@link #EXPLORE} — read-only codebase exploration (zero writes, parallel-safe on the workspace).</li>
 *   <li>{@link #RESEARCH} — web + read-only codebase investigation (zero writes, parallel-safe).</li>
 *   <li>{@link #WORKER} — full read/write coding loop isolated in its own {@code git worktree} branch
 *       so multiple workers can build in parallel without clobbering the main working tree.</li>
 *   <li>{@link #CODE} — full read/write coding loop directly in the workspace (serialized per workspace
 *       to prevent concurrent edit collisions).</li>
 * </ul>
 */
public enum SubagentMode {
    EXPLORE("explore", true, 20),
    RESEARCH("research", true, 16),
    WORKER("worker", false, 35),
    CODE("code", false, 25);

    private final String id;
    private final boolean readOnly;
    private final int defaultTurns;

    SubagentMode(String id, boolean readOnly, int defaultTurns) {
        this.id = id;
        this.readOnly = readOnly;
        this.defaultTurns = defaultTurns;
    }

    public String id() { return id; }

    public boolean readOnly() { return readOnly; }

    public int defaultTurns() { return defaultTurns; }

    /** Parses a mode string (accepting common aliases like {@code readonly} or {@code worktree}). */
    public static SubagentMode parse(String raw, SubagentMode fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String v = raw.strip().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "explore", "readonly", "read-only", "audit", "inspect" -> EXPLORE;
            case "research", "web" -> RESEARCH;
            case "worker", "worktree", "isolated", "branch" -> WORKER;
            case "code", "edit", "write" -> CODE;
            default -> fallback;
        };
    }
}
