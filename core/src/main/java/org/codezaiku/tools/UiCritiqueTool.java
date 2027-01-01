package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.exec.Descent;
import org.codezaiku.ui.BrowserAudit;
import org.codezaiku.ui.UiAuditRules;
import org.codezaiku.ui.VisualTools;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Direct multimodal fresh-eyes visual critique tool ({@code ui_critique}).
 *
 * <p>Solves two gaps in {@code 0.5.0}: (1) when {@code ui-designer} runs inside a subagent,
 * {@code MAX_DEPTH = 1} previously blocked it from spawning {@code ui-critic}; and (2) when the
 * active coding model is text-only, it could not inspect rendered screenshots. Calling
 * {@code ui_critique} sends the real captured PNGs directly to the configured {@code vision} role
 * model using the anti-anchoring {@code ui-critic} rubric and returns a structured {@code /24}
 * scorecard and prioritized {@code P0-P3} fixes.
 */
public final class UiCritiqueTool implements Tool {

    public static final String NAME = "ui_critique";
    private static final ObjectMapper J = new ObjectMapper();

    /** Seam for hermetic Tier-1 testing without hitting a live model endpoint. */
    @FunctionalInterface
    public interface VisionCaller {
        String critique(SavedModels.Entry visionEntry, String systemPrompt, ArrayNode userContent);
    }

    private final Path projectRoot;
    private final PathScope scope;
    private final VisionCaller caller;

    public UiCritiqueTool(Path projectRoot, PathScope scope) {
        this(projectRoot, scope, UiCritiqueTool::defaultCall);
    }

    public UiCritiqueTool(Path projectRoot, PathScope scope, VisionCaller caller) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.scope = scope != null ? scope : new PathScope(this.projectRoot);
        this.caller = caller == null ? UiCritiqueTool::defaultCall : caller;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Run an independent multimodal visual critique of captured UI screenshots using the "
                + "configured vision model (works inside subagents and from text-only coding models). "
                + "Checks desktop-light, desktop-dark, and mobile PNGs (or captures from 'url' first), "
                + "optionally compares against a 'reference_image', and returns disposition (pass|revise|recapture), "
                + "a /24 rubric scorecard, and prioritized P0-P3 CSS/component fixes.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode().put("type", "object");
        ObjectNode props = root.putObject("properties");
        ObjectNode paths = props.putObject("paths");
        paths.put("type", "array")
                .put("description", "Optional workspace-relative screenshot paths (defaults to .codezaiku/ui-audit/desktop-light.png, desktop-dark.png, mobile-light.png).");
        paths.putObject("items").put("type", "string");
        props.putObject("url").put("type", "string")
                .put("description", "Optional localhost URL to capture via headless Chromium first if screenshots do not exist yet.");
        props.putObject("reference_image").put("type", "string")
                .put("description", "Optional workspace-relative mockup, sketch, or before screenshot to compare against.");
        props.putObject("focus").put("type", "string")
                .put("description", "Optional specific focus areas (e.g. 'dark mode contrast and mobile nav').");
        return root;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        List<String> requestedPaths = new ArrayList<>();
        JsonNode pn = args.path("paths");
        if (pn.isArray()) {
            for (JsonNode item : pn) {
                String s = item.asText("").strip();
                if (!s.isEmpty()) requestedPaths.add(s);
            }
        }
        String url = args.path("url").asText("").strip();
        String auditSummary = "";
        if (requestedPaths.isEmpty() && !url.isEmpty()) {
            Path outDir = projectRoot.resolve(".codezaiku").resolve("ui-audit");
            BrowserAudit.Options opts = new BrowserAudit.Options(
                    url, projectRoot, outDir, false, true, true, false, 900, List.of());
            BrowserAudit.Report report = BrowserAudit.audit(opts);
            auditSummary = report.toJson().toString();
            for (BrowserAudit.CapturedImage ci : report.images()) {
                requestedPaths.add(ci.path());
            }
        }
        if (requestedPaths.isEmpty()) {
            for (String def : List.of(
                    ".codezaiku/ui-audit/desktop-light.png",
                    ".codezaiku/ui-audit/desktop-dark.png",
                    ".codezaiku/ui-audit/mobile-light.png")) {
                if (Descent.isFileIn(projectRoot, projectRoot.resolve(def))) {
                    requestedPaths.add(def);
                }
            }
        }
        if (requestedPaths.isEmpty()) {
            return "disposition: recapture\nNo UI screenshots found under .codezaiku/ui-audit/. Run `ui_inspect` or pass `url` first.";
        }

        // Check-0 evidence gate: verify non-blank painted content before invoking vision model
        List<LoadedShot> shots = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (String rel : requestedPaths) {
            Path target;
            try {
                target = scope.resolve(rel);
            } catch (IllegalArgumentException e) {
                problems.add(rel + " (" + e.getMessage() + ")");
                continue;
            }
            Path matchRoot = scope.inProjectRoot(target) ? scope.root() : matchingAllowedDir(target);
            if (matchRoot == null || !Descent.isFileIn(matchRoot, target)) {
                problems.add(rel + " (missing)");
                continue;
            }
            byte[] bytes = Descent.readIn(matchRoot, target, VisionAttachments.MAX_BYTES + 1L);
            if (bytes == null || bytes.length == 0 || bytes.length > VisionAttachments.MAX_BYTES) {
                problems.add(rel + " (empty or >4MiB)");
                continue;
            }
            String mime = VisualTools.sniffImageMime(bytes);
            if (mime == null) {
                problems.add(rel + " (unsupported image format)");
                continue;
            }
            String paintNote = "";
            if ("image/png".equals(mime)) {
                UiAuditRules.PaintMetrics pm = UiAuditRules.analyzePngPaint(bytes);
                if (!pm.paintedContent()) {
                    problems.add(rel + " (blank/unpainted capture)");
                    continue;
                }
                paintNote = pm.width() + "x" + pm.height() + " avgLum=" + String.format(Locale.ROOT, "%.3f", pm.avgLuminance());
            }
            VisualTools.PreparedImage prepped = VisualTools.prepareForVision(bytes, mime, 1280, 1800, 350_000);
            if (prepped.cropped()) {
                paintNote = (paintNote.isEmpty() ? "" : paintNote + " -> ") + "sent top viewport " + prepped.width() + "x" + prepped.height();
            }
            shots.add(new LoadedShot(rel, prepped.mime(), prepped.bytes(), paintNote));
            if (shots.size() >= VisionAttachments.MAX_PER_TURN) break;
        }
        if (shots.isEmpty()) {
            return "disposition: recapture\nEvery capture failed the Check-0 evidence gate: " + String.join("; ", problems);
        }

        String refRel = args.path("reference_image").asText("").strip();
        LoadedShot refShot = null;
        if (!refRel.isEmpty()) {
            try {
                Path rt = scope.resolve(refRel);
                Path mr = scope.inProjectRoot(rt) ? scope.root() : matchingAllowedDir(rt);
                if (mr != null && Descent.isFileIn(mr, rt)) {
                    byte[] rb = Descent.readIn(mr, rt, VisionAttachments.MAX_BYTES);
                    String rm = VisualTools.sniffImageMime(rb);
                    if (rb != null && rm != null) {
                        VisualTools.PreparedImage rp = VisualTools.prepareForVision(rb, rm, 1280, 1800, 350_000);
                        refShot = new LoadedShot("reference:" + refRel, rp.mime(), rp.bytes(), "");
                    }
                }
            } catch (IllegalArgumentException ignored) { }
        }

        SavedModels.Entry vision = ModelRoles.resolve("vision", projectRoot);
        if (vision == null) {
            return "disposition: revise\n[vision unavailable] " + SavedModels.noEyesGuidance()
                    + "\nVerified " + shots.size() + " non-blank capture(s): "
                    + String.join(", ", shots.stream().map(s -> s.label + " (" + s.paintNote + ")").toList());
        }

        ArrayNode content = J.createArrayNode();
        StringBuilder prompt = new StringBuilder();
        prompt.append("Inspect the attached rendered UI screenshot(s) independently BEFORE making judgments.\n");
        if (!problems.isEmpty()) {
            prompt.append("Missing/invalid captures noted by Check-0: ").append(String.join("; ", problems)).append('\n');
        }
        if (!auditSummary.isBlank()) {
            prompt.append("Deterministic DOM/contrast audit JSON:\n").append(auditSummary).append('\n');
        }
        String focus = args.path("focus").asText("").strip();
        if (!focus.isEmpty()) {
            prompt.append("Focus specifically on: ").append(focus).append('\n');
        }
        if (refShot != null) {
            prompt.append("Also compare against the final attached reference mockup/image (").append(refShot.label).append(").\n");
        }
        prompt.append("\nShots attached:\n");
        for (LoadedShot s : shots) {
            prompt.append("  - ").append(s.label).append(s.paintNote.isEmpty() ? "" : " (" + s.paintNote + ")").append('\n');
        }
        content.addObject().put("type", "text").put("text", prompt.toString());
        for (LoadedShot s : shots) {
            content.add(DriveClient.imageUrlPart(J, s.mime, s.bytes));
        }
        if (refShot != null) {
            content.add(DriveClient.imageUrlPart(J, refShot.mime, refShot.bytes));
        }

        String systemPrompt = """
                You are an independent, read-only multimodal UI visual critic.
                Inspect the real rendered screenshots first and inventory what you visually see before scoring.
                Score 6 dimensions (0-4 each, /24 total):
                1. Visual Craft & Anti-Slop (intentional palette/typography; no purple-halo AI cliché, no eyebrow kickers, no emoji icons)
                2. Layout Alignment, Grid Balance & Spacing (left-aligned nav, balanced grids, no awkward holes)
                3. Light & Dark Mode Fidelity (working toggle, stepped dark surfaces, zero white input/card light leaks)
                4. Responsive & Mobile Ergonomics (no horizontal overflow, unclipped nav, usable touch targets)
                5. Accessibility & WCAG Contrast (body >= 4.5:1, controls >= 3:1 in both themes)
                6. Functional Integrity (zero dead buttons, clean empty/loading/error states)
                Format strictly:
                Line 1: disposition: pass | revise | recapture (pass ONLY if zero P0/P1 and score >= 18/24)
                Then: Visual Inventory (3-5 bullets), Scorecard Table (/24), and Prioritized Fixes (P0/P1/P2/P3 naming exact viewport, theme, defect, and CSS/component fix).
                """;

        String reply = caller.critique(vision, systemPrompt, content);
        return (reply == null || reply.isBlank())
                ? "disposition: revise\nVision model returned an empty critique."
                : reply.strip();
    }

    private Path matchingAllowedDir(Path target) {
        for (Path dir : scope.allowedDirs()) {
            if (target.startsWith(dir)) return dir;
        }
        return null;
    }

    private record LoadedShot(String label, String mime, byte[] bytes, String paintNote) { }

    private static String defaultCall(SavedModels.Entry vision, String systemPrompt, ArrayNode userContent) {
        DriveClient drive = new DriveClient(vision.drive(), vision.model());
        ArrayNode msgs = J.createArrayNode();
        msgs.addObject().put("role", "system").put("content", systemPrompt);
        ObjectNode user = msgs.addObject().put("role", "user");
        user.set("content", userContent);
        return drive.chat(msgs, J.createArrayNode(), 4096, "none").path("content").asText("").strip();
    }
}
