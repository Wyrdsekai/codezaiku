package org.codezaiku.chat;

import org.codezaiku.Config;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.SavedModels;

import java.util.Locale;

/**
 * Environment-aware policy governing autonomous reactive wakeups (background task completion,
 * async subagent / ResearchZosho completion, and scheduled timers).
 *
 * <p>On local / own-network models ({@link Ceiling#ownNetwork}), token cost is zero so wakeups run
 * freely up to a generous safety ceiling. On hosted / paid APIs, wakeups enforce unattended count
 * and spend-delta ceilings, and can route routine timer heartbeats to a free local watchdog model
 * (escalating to the director model only on completion, error, or decision).
 */
public final class WakeupPolicy {

    public static final int DEFAULT_LOCAL_MAX_WAKEUPS = 60;
    public static final int DEFAULT_HOSTED_MAX_WAKEUPS = 15;
    public static final double DEFAULT_HOSTED_UNATTENDED_USD = 5.00;

    public enum Mode {
        AUTO, ON, OFF;

        public static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) return AUTO;
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "on", "true", "1", "yes" -> ON;
                case "off", "false", "0", "no" -> OFF;
                default -> AUTO;
            };
        }

        @Override public String toString() { return name().toLowerCase(Locale.ROOT); }
    }

    public enum Action {
        /** Wake the primary session director model with the event. */
        WAKE_DIRECTOR,
        /** Route routine check-in to a free/cheap watchdog model first; escalate only if needed. */
        WAKE_WATCHDOG,
        /** Policy is off — leave passive (notification printed + digested on next user turn). */
        SUPPRESS,
        /** Safety cap reached — pause autonomous wakeups and notify the user. */
        PAUSE_FOR_USER
    }

    public record Decision(Action action, String reason, SavedModels.Entry watchdogEntry) { }

    private volatile Mode mode;
    private int unattendedWakeups = 0;
    private int totalWakeups = 0;
    private double spendAtLastUserTurn = 0.0;
    private int maxLocalWakeups = DEFAULT_LOCAL_MAX_WAKEUPS;
    private int maxHostedWakeups = DEFAULT_HOSTED_MAX_WAKEUPS;
    private double maxHostedUnattendedUsd = DEFAULT_HOSTED_UNATTENDED_USD;

    public WakeupPolicy() {
        this(Mode.parse(Config.get("CODEZAIKU_WAKEUP", "auto")));
    }

    public WakeupPolicy(Mode mode) {
        this.mode = mode == null ? Mode.AUTO : mode;
    }

    public Mode mode() { return mode; }
    public void mode(Mode m) { this.mode = m == null ? Mode.AUTO : m; }

    public int unattendedWakeups() { return unattendedWakeups; }
    public int totalWakeups() { return totalWakeups; }

    public WakeupPolicy limits(int localMax, int hostedMax, double hostedUnattendedUsd) {
        this.maxLocalWakeups = Math.max(1, localMax);
        this.maxHostedWakeups = Math.max(1, hostedMax);
        this.maxHostedUnattendedUsd = Math.max(0.05, hostedUnattendedUsd);
        return this;
    }

    /** Called whenever the human submits a turn: resets consecutive unattended limits. */
    public synchronized void noteUserTurn(double currentSessionSpendUsd) {
        this.unattendedWakeups = 0;
        this.spendAtLastUserTurn = Math.max(0.0, currentSessionSpendUsd);
    }

    /** Evaluates whether {@code ev} should trigger an autonomous turn right now. */
    public synchronized Decision evaluate(
            ChatTasks.WakeEvent ev,
            String driveUrl,
            double currentSessionSpendUsd,
            Ceiling sessionBudget,
            SavedModels.Entry watchdogCandidate
    ) {
        if (ev == null) return new Decision(Action.SUPPRESS, "no event", null);
        if (mode == Mode.OFF) {
            return new Decision(Action.SUPPRESS, "wakeup mode is off", null);
        }
        boolean local = driveUrl == null || driveUrl.isBlank() || Ceiling.ownNetwork(driveUrl);

        if (local) {
            if (unattendedWakeups >= maxLocalWakeups) {
                return new Decision(Action.PAUSE_FOR_USER,
                        "reached " + maxLocalWakeups + " consecutive autonomous wakeups (local); type anything or `/wakeup on` to continue",
                        null);
            }
            unattendedWakeups++;
            totalWakeups++;
            return new Decision(Action.WAKE_DIRECTOR, "local model ($0)", null);
        }

        // Hosted model: prefer a free local watchdog for routine timer heartbeats before burning hosted tokens.
        if (ev.routineHeartbeat()
                && watchdogCandidate != null
                && watchdogCandidate.drive() != null
                && Ceiling.ownNetwork(watchdogCandidate.drive())) {
            if (unattendedWakeups >= maxLocalWakeups) {
                return new Decision(Action.PAUSE_FOR_USER,
                        "reached " + maxLocalWakeups + " consecutive autonomous wakeups; type anything to continue",
                        null);
            }
            unattendedWakeups++;
            totalWakeups++;
            return new Decision(Action.WAKE_WATCHDOG,
                    "routine heartbeat routed to free local watchdog (" + watchdogCandidate.name() + ")",
                    watchdogCandidate);
        }

        // Hosted director wakeup: enforce unattended count and spend-delta guardrails (unless explicitly forced ON with budget).
        if (sessionBudget != null && sessionBudget.spent() >= sessionBudget.amount()) {
            return new Decision(Action.PAUSE_FOR_USER,
                    String.format(Locale.ROOT, "session budget ceiling reached ($%.2f / $%.2f)",
                            sessionBudget.spent(), sessionBudget.amount()),
                    null);
        }
        double unattendedDelta = Math.max(0.0, currentSessionSpendUsd - spendAtLastUserTurn);
        double usdCap = sessionBudget != null
                ? Math.max(maxHostedUnattendedUsd, sessionBudget.amount() - spendAtLastUserTurn)
                : maxHostedUnattendedUsd;
        if (mode == Mode.AUTO && unattendedWakeups >= maxHostedWakeups) {
            return new Decision(Action.PAUSE_FOR_USER,
                    "paused after " + maxHostedWakeups + " consecutive hosted wakeups; type anything or `/wakeup on` to resume",
                    null);
        }
        if (mode == Mode.AUTO && unattendedDelta >= usdCap) {
            return new Decision(Action.PAUSE_FOR_USER,
                    String.format(Locale.ROOT, "paused after $%.2f unattended hosted spend (cap $%.2f); set `/budget` or `/wakeup on` to resume",
                            unattendedDelta, usdCap),
                    null);
        }

        unattendedWakeups++;
        totalWakeups++;
        return new Decision(Action.WAKE_DIRECTOR, "hosted director within guardrails", null);
    }

    public synchronized String statusLine(String driveUrl, SavedModels.Entry watchdogCandidate) {
        boolean local = driveUrl == null || driveUrl.isBlank() || Ceiling.ownNetwork(driveUrl);
        StringBuilder sb = new StringBuilder();
        sb.append("mode=").append(mode)
          .append(" · drive=").append(local ? "local (up to " + maxLocalWakeups + " consecutive)" : "hosted (cap " + maxHostedWakeups + " wakeups / $" + String.format(Locale.ROOT, "%.2f", maxHostedUnattendedUsd) + " unattended)")
          .append(" · wakeups=").append(unattendedWakeups).append(" unattended (").append(totalWakeups).append(" total)");
        if (!local && watchdogCandidate != null && Ceiling.ownNetwork(watchdogCandidate.drive())) {
            sb.append(" · watchdog=").append(watchdogCandidate.name());
        }
        return sb.toString();
    }
}
