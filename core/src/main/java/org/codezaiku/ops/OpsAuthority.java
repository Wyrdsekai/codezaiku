package org.codezaiku.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import org.codezaiku.redact.Redactor;
import org.codezaiku.Config;

/**
 * The AUTHORITY LADDER runtime (DESIGN.md R0–R4) — decides HOW MUCH the loop may do for a given incident,
 * instead of always auto-remediating. A fault-class earns its rung per the R4 gate; the runtime then operates
 * it at that rung, capped by a global ceiling and a kill-switch, with every action written to an audit log.
 *
 * <ul>
 *   <li><b>OBSERVE</b> — sense the stack, report. No localization decision, no action.</li>
 *   <li><b>LOCALIZE</b> — name the root-cause service, report. No action.</li>
 *   <li><b>PROPOSE</b> — localize + match a fix card + surface the exact fix COMMAND for a human to approve.
 *       No mutation. This is where an un-validated (candidate) card, or a low-confidence localization, stops.</li>
 *   <li><b>GUARDED</b> — auto-remediate WITH the full guard stack (blast-radius, closed-loop verify, R3
 *       rollback, harm check). A human is expected to review the audit trail.</li>
 *   <li><b>UNATTENDED</b> — auto-remediate, no human in the loop. Same mechanics as GUARDED; the difference is
 *       policy: the class has earned trust, so it is not flagged for review.</li>
 * </ul>
 *
 * <p>The effective rung = min(global ceiling, what this incident has EARNED). A validated card can reach
 * UNATTENDED; an unvalidated (candidate) card is capped at PROPOSE (an unproven fix must never auto-apply —
 * the same do-no-harm rule as {@code OpsKnowledge}'s candidate→rescue); no card at all caps at LOCALIZE (we
 * can name the root but have no vetted fix to propose). The kill-switch forces OBSERVE regardless.
 */
public final class OpsAuthority {
    private static final Logger log = LoggerFactory.getLogger(OpsAuthority.class);

    public enum Rung { OBSERVE, LOCALIZE, PROPOSE, GUARDED, UNATTENDED }

    private final Rung ceiling;
    private final boolean halted;
    private final boolean trial;    // measurement lane: auto-apply a CANDIDATE card (under full guards) to A/B it
    private final Path auditPath;   // nullable
    private final String alertUrl;  // nullable — webhook for high-priority events (harm/rollback)
    private final String said;      // nullable — what the person is told of how the ceiling was settled (a misspelt setting, a caller's word lowered)

    private OpsAuthority(Rung ceiling, boolean halted, boolean trial, Path auditPath, String alertUrl) {
        this(ceiling, halted, trial, auditPath, alertUrl, null);
    }

    private OpsAuthority(Rung ceiling, boolean halted, boolean trial, Path auditPath, String alertUrl, String said) {
        this.ceiling = ceiling;
        this.halted = halted;
        this.trial = trial;
        this.auditPath = auditPath;
        this.alertUrl = alertUrl;
        this.said = said;
    }

    /** The five levels, in their order, as a person writes them. */
    public static final String LEVELS = "observe, localize, propose, guarded, unattended";

    /**
     * Who gives a ceiling. The person at this machine's command line ({@code fix <scope> <ceiling>}, {@code watch}, {@code triage}) is the
     * owner speaking, and the word is the ceiling. Anyone else (an MCP caller, a POST to {@code serve}) is a caller, whose word can only
     * lower the owner's level, the one {@code CODEZAIKU_OPS_AUTHORITY} sets (round 13: a caller's word won over it).
     */
    public record Asked(String word, boolean caller) {
        public static Asked owner(String word) { return new Asked(word, false); }
        public static Asked caller(String word) { return new Asked(word, true); }
        boolean given() { return word != null && !word.isBlank(); }
    }

    /** The level a word names, in any case and with spaces around it; null when it names none of the five. */
    public static Rung level(String word) {
        if (word == null) return null;
        for (Rung r : Rung.values()) if (r.name().equalsIgnoreCase(word.strip())) return r;
        return null;
    }

    /** Why a ceiling word is refused, in a sentence that names the five levels; null when it names one, or none is given. */
    public static String refusal(String word) {
        if (word == null || word.isBlank() || level(word) != null) return null;
        return "ceiling '" + word.strip() + "' is not a level: give one of " + LEVELS + ".";
    }

    /**
     * Build from the environment:
     * <ul>
     *   <li>{@code CODEZAIKU_OPS_AUTHORITY} = observe|localize|propose|guarded|unattended — the global ceiling.
     *       Absent: the legacy {@code CODEZAIKU_OPS_REMEDIATE=on} → GUARDED, else PROPOSE, which names a fix and applies none. A word that is none of the
     *       five is PROPOSE, the most that does not act, with a warning.</li>
     *   <li>{@code CODEZAIKU_OPS_HALT=on} OR a {@code CODEZAIKU_OPS_HALT_FILE} that exists → kill-switch.</li>
     *   <li>{@code CODEZAIKU_OPS_AUDIT} = path → append a JSON-line audit record per action.</li>
     * </ul>
     */
    public static OpsAuthority fromEnv() { return fromEnv(Asked.owner(null)); }

    /** As {@link #fromEnv()}, with the owner's own word from the command line ({@code fix <scope> <ceiling>}), which wins when given. */
    public static OpsAuthority fromEnv(String ceilingOverride) { return fromEnv(Asked.owner(ceilingOverride)); }

    /**
     * As {@link #fromEnv()}, with a ceiling {@code asked}: the owner's word wins when given; a caller's is the lower of it and the owner's
     * level. A word that names no level throws, with {@link #refusal}'s sentence: a caller and the command line are told before anything
     * runs, never given a level that acts.
     */
    public static OpsAuthority fromEnv(Asked asked) {
        Rung named = asked != null && asked.given() ? level(asked.word()) : null;
        if (asked != null && asked.given() && named == null) throw new IllegalArgumentException(refusal(asked.word()));
        String setting = Config.get("CODEZAIKU_OPS_AUTHORITY");
        Rung owners;
        String said = null;
        if (setting != null && !setting.isBlank()) {
            owners = level(setting);
            if (owners == null) {
                owners = Rung.PROPOSE;
                said = "CODEZAIKU_OPS_AUTHORITY is '" + setting.strip() + "', which is not a level (" + LEVELS + "), so propose is used: it "
                        + "names a fix and applies none. Set it to one of the five.";
                log.warn(said);
            }
        } else {
            owners = "on".equalsIgnoreCase(Config.get("CODEZAIKU_OPS_REMEDIATE")) ? Rung.GUARDED : Rung.PROPOSE;   // nothing set: the most that does not act (it was LOCALIZE until 2026-12-15, where the documents and the tools' own words said propose)
        }
        Rung ceiling = named == null ? owners : !asked.caller() ? named : min(named, owners);
        if (named != null && asked.caller() && named.ordinal() > owners.ordinal()) {
            String lowered = "the ceiling asked, " + named.name().toLowerCase(Locale.ROOT) + ", is above the level this machine's owner set, "
                    + owners.name().toLowerCase(Locale.ROOT) + ", so " + owners.name().toLowerCase(Locale.ROOT) + " holds.";
            said = said == null ? lowered : said + " " + lowered;
        }
        boolean halted = "on".equalsIgnoreCase(Config.get("CODEZAIKU_OPS_HALT"));
        String hf = Config.get("CODEZAIKU_OPS_HALT_FILE");
        if (!halted && hf != null && !hf.isBlank() && Files.exists(Path.of(hf))) halted = true;
        boolean trial = "on".equalsIgnoreCase(Config.get("CODEZAIKU_OPS_TRIAL"));
        String au = Config.get("CODEZAIKU_OPS_AUDIT");
        Path audit = (au == null || au.isBlank()) ? null : Path.of(au);
        String alert = Config.get("CODEZAIKU_OPS_ALERT_WEBHOOK");
        return new OpsAuthority(ceiling, halted, trial, audit, (alert == null || alert.isBlank()) ? null : alert, said);
    }

    public Rung ceiling() { return ceiling; }
    public boolean halted() { return halted; }

    /** What the person is told of how the ceiling was settled: a setting that names no level, a caller's word that was lowered; null when nothing. */
    public String said() { return said; }

    /** Whether a fix may be applied at all here: the ceiling is one that acts, and the kill-switch is off. */
    public boolean mayAct() { return !halted && autoRemediates(ceiling); }

    /**
     * The rung this incident may operate at: {@code min(ceiling, earned)}, forced to OBSERVE by the kill-switch.
     * {@code earned} = UNATTENDED if a VALIDATED fix card matched, PROPOSE if only a candidate card matched,
     * LOCALIZE if no card matched. {@code confident} gates auto-action: a low-confidence localization is
     * capped at PROPOSE so a shaky root never triggers a mutation.
     */
    public Rung effective(boolean haveCard, boolean cardValidated, boolean confident) {
        if (halted) return Rung.OBSERVE;
        // A validated card earns auto-remediation; a candidate only PROPOSES — UNLESS we're in the trial lane,
        // where a candidate auto-applies (still under the full guard stack) so a controlled A/B can measure it
        // and promote it. Production (trial=false) never auto-applies an unvalidated fix.
        boolean autoEligible = haveCard && (cardValidated || trial);
        Rung earned = !haveCard ? Rung.LOCALIZE : (autoEligible ? Rung.UNATTENDED : Rung.PROPOSE);
        Rung r = min(ceiling, earned);
        if (!confident && r.ordinal() > Rung.PROPOSE.ordinal()) r = Rung.PROPOSE;   // uncertain ⇒ don't auto-act
        return r;
    }

    /** True when the trial (measurement) lane is enabled — a candidate card may auto-apply to be A/B'd. */
    public boolean trial() { return trial; }

    public static Rung min(Rung a, Rung b) { return a.ordinal() <= b.ordinal() ? a : b; }

    /** Does this rung auto-apply a fix? (GUARDED and UNATTENDED do; OBSERVE/LOCALIZE/PROPOSE do not.) */
    public static boolean autoRemediates(Rung r) { return r.ordinal() >= Rung.GUARDED.ordinal(); }

    /** Append a structured audit record (JSON line). No-op if no audit path configured. Never throws. */
    public void audit(String event, String detail) {
        // The audit trail is the one artifact guaranteed to outlive the run, and `detail` carries
        // command lines and service output — the places a password shows up. Mask before it is logged
        // AND before it is written: an audit file is exactly what gets attached to a ticket. The event too.
        event = Redactor.scrub(event);
        detail = Redactor.scrub(detail);
        log.info("AUDIT {} — {}", event, detail);
        if (auditPath == null) return;
        try {
            String ts = safeNow();
            String line = "{\"ts\":\"" + ts + "\",\"event\":\"" + esc(event) + "\",\"detail\":\"" + esc(detail) + "\"}\n";
            Files.writeString(auditPath, line, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.warn("audit write failed: {}", e.getMessage());
        }
    }

    /** Fire a HIGH-priority ALERT (also audited): POST it to the alert webhook if configured. Fire-and-forget,
     *  never blocks the loop. Use for events an operator must SEE — a broken bystander (harm) or a rollback. What leaves the machine is
     *  masked first, the event and the detail, as the audit line is (round 13: the audit masked its own copy and the webhook got the
     *  detail as it came). */
    public void alert(String event, String detail) {
        event = Redactor.scrub(event);
        detail = Redactor.scrub(detail);
        audit("ALERT:" + event, detail);
        if (alertUrl == null) return;
        try {
            String body = "{\"ts\":\"" + safeNow() + "\",\"severity\":\"alert\",\"event\":\"" + esc(event)
                    + "\",\"detail\":\"" + esc(detail) + "\"}";
            var client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(4)).build();
            var req = HttpRequest.newBuilder(URI.create(alertUrl))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            client.sendAsync(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.warn("alert POST failed: {}", e.getMessage());
        }
    }

    private static String safeNow() {
        try { return Instant.now().toString(); } catch (Exception e) { return "unknown"; }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
