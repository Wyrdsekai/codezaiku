package org.codezaiku.ui;

import com.fasterxml.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic UI layout, accessibility, light/dark theme, and anti-slop evaluator.
 *
 * <p>Runs purely in memory over DOM/computed-style JSON snapshots and PNG image bytes with zero
 * LLM tokens, zero network calls, and zero filesystem I/O. Feeds hard evidence into both the
 * {@code ui_inspect} tool and the {@code ui-critic} multimodal subagent so subjective critique is
 * always anchored in measured browser facts.
 */
public final class UiAuditRules {

    private UiAuditRules() { }

    /** One prioritized deterministic UI finding (P0 blocking through P3 polish). */
    public record Finding(
            String severity,
            String ruleId,
            String category,
            String viewport,
            String theme,
            String message,
            String evidence
    ) { }

    /** Deterministic pixel-level paint analysis of a rendered PNG screenshot. */
    public record PaintMetrics(
            int width,
            int height,
            double avgLuminance,
            double minLuminance,
            double maxLuminance,
            int distinctBuckets,
            boolean paintedContent
    ) { }

    /** Deterministic summary for one rendered viewport/theme pass. */
    public record ViewportReport(
            String label,
            String theme,
            int width,
            int height,
            int scrollWidth,
            int scrollHeight,
            int horizontalOverflowPx,
            PaintMetrics paint,
            boolean themeToggleFound,
            String themeToggleSelector,
            List<String> consoleErrors,
            List<String> pageErrors,
            List<String> failedRequests,
            List<Finding> findings,
            String screenshotPath
    ) { }

    /** Five-dimension 0-4 technical scorecard (total out of 20), matching industry audit rubrics. */
    public record Scorecard(
            int layout,
            int theme,
            int contrast,
            int responsive,
            int craft,
            int total,
            String band,
            int p0Count,
            int p1Count,
            int p2Count,
            int p3Count
    ) { }

    /**
     * Computes deterministic pixel paint statistics (dimensions, luminance spread, color buckets,
     * and whether the frame actually painted content rather than a blank white/black screen).
     */
    public static PaintMetrics analyzePngPaint(byte[] pngBytes) {
        if (pngBytes == null || pngBytes.length == 0) {
            return new PaintMetrics(0, 0, 0.0, 0.0, 0.0, 0, false);
        }
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
            if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
                return new PaintMetrics(0, 0, 0.0, 0.0, 0.0, 0, false);
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int stepX = Math.max(1, w / 96);
            int stepY = Math.max(1, h / 96);
            double sumLum = 0.0;
            double minLum = 1.0;
            double maxLum = 0.0;
            int samples = 0;
            boolean[] buckets = new boolean[4096];
            int distinct = 0;
            for (int y = 0; y < h; y += stepY) {
                for (int x = 0; x < w; x += stepX) {
                    int rgb = img.getRGB(x, y);
                    int r = (rgb >> 16) & 0xFF;
                    int g = (rgb >> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    double lum = relativeLuminance(r, g, b);
                    sumLum += lum;
                    if (lum < minLum) minLum = lum;
                    if (lum > maxLum) maxLum = lum;
                    int key = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4);
                    if (!buckets[key]) {
                        buckets[key] = true;
                        distinct++;
                    }
                    samples++;
                }
            }
            double avg = samples == 0 ? 0.0 : sumLum / samples;
            boolean painted = samples > 0 && distinct >= 2 && (maxLum - minLum) >= 0.05;
            return new PaintMetrics(w, h, round3(avg), round3(minLum), round3(maxLum), distinct, painted);
        } catch (IOException e) {
            return new PaintMetrics(0, 0, 0.0, 0.0, 0.0, 0, false);
        }
    }

    /** Evaluates one viewport's DOM snapshot, runtime errors, and paint metrics into deterministic findings. */
    public static List<Finding> evaluateSnapshot(
            JsonNode snap,
            PaintMetrics paint,
            String viewport,
            String theme,
            List<String> consoleErrors,
            List<String> pageErrors,
            List<String> failedRequests
    ) {
        List<Finding> out = new ArrayList<>();
        String vp = viewport == null ? "desktop" : viewport;
        String th = theme == null ? "light" : theme;

        int textLen = snap == null ? 0 : snap.path("textLength").asInt(0);
        int visibleEls = snap == null ? 0 : snap.path("visibleElements").asInt(0);
        if ((paint != null && !paint.paintedContent()) || (textLen == 0 && visibleEls < 3)) {
            out.add(new Finding("P0", "blank-render", "layout", vp, th,
                    "Rendered viewport appears blank or unpainted.",
                    "textLength=" + textLen + ", visibleElements=" + visibleEls
                            + (paint != null ? ", distinctColorBuckets=" + paint.distinctBuckets() : "")));
        }

        if (pageErrors != null && !pageErrors.isEmpty()) {
            out.add(new Finding("P0", "page-error", "layout", vp, th,
                    "Uncaught JavaScript runtime exception(s) occurred during render.",
                    String.join(" | ", pageErrors.subList(0, Math.min(3, pageErrors.size())))));
        }
        if (consoleErrors != null && !consoleErrors.isEmpty()) {
            out.add(new Finding("P0", "console-error", "layout", vp, th,
                    "Browser console emitted error message(s).",
                    String.join(" | ", consoleErrors.subList(0, Math.min(3, consoleErrors.size())))));
        }
        if (failedRequests != null && !failedRequests.isEmpty()) {
            out.add(new Finding("P1", "failed-network-request", "layout", vp, th,
                    "One or more local asset or API requests failed to load.",
                    String.join(" | ", failedRequests.subList(0, Math.min(4, failedRequests.size())))));
        }
        if (snap == null || snap.isMissingNode() || !snap.isObject()) {
            return List.copyOf(out);
        }

        int overflowX = snap.path("horizontalOverflow").asInt(0);
        if (overflowX > 2) {
            out.add(new Finding("P1", "horizontal-overflow", "responsive", vp, th,
                    "Document overflows viewport horizontally by " + overflowX + "px.",
                    "scrollWidth=" + snap.path("scrollWidth").asInt() + ", innerWidth=" + snap.path("innerWidth").asInt()));
        }

        JsonNode clippedNav = snap.path("clippedNavItems");
        if (clippedNav.isArray() && !clippedNav.isEmpty()) {
            out.add(new Finding("P1", "clipped-navigation", "responsive", vp, th,
                    clippedNav.size() + " navigation item(s) are clipped or occluded by the viewport or another panel.",
                    summarizeArray(clippedNav, 4)));
        }

        JsonNode centeredNav = snap.path("centeredSidebarNavItems");
        if (centeredNav.isArray() && centeredNav.size() >= 2) {
            out.add(new Finding("P2", "centered-sidebar-nav", "layout", vp, th,
                    "Sidebar navigation items (" + centeredNav.size() + ") are center-aligned instead of left/start-aligned.",
                    summarizeArray(centeredNav, 4)));
        }

        JsonNode orphanGrids = snap.path("orphanGridCells");
        if (orphanGrids.isArray() && !orphanGrids.isEmpty()) {
            out.add(new Finding("P2", "orphan-grid-cell", "layout", vp, th,
                    "Bordered multi-column grid leaves awkward trailing empty cell(s).",
                    summarizeArray(orphanGrids, 3)));
        }

        JsonNode lowContrast = snap.path("lowContrastElements");
        if (lowContrast.isArray() && !lowContrast.isEmpty()) {
            out.add(new Finding("P1", "low-contrast", "contrast", vp, th,
                    lowContrast.size() + " visible text/control element(s) fall below WCAG AA contrast.",
                    summarizeArray(lowContrast, 4)));
        }

        if ("mobile".equalsIgnoreCase(vp)) {
            JsonNode smallTargets = snap.path("smallTouchTargets");
            if (smallTargets.isArray() && !smallTargets.isEmpty()) {
                out.add(new Finding("P2", "small-touch-target", "responsive", vp, th,
                        smallTargets.size() + " interactive mobile control(s) are smaller than WCAG 24x24px minimum.",
                        summarizeArray(smallTargets, 4)));
            }
        }

        JsonNode kickers = snap.path("kickerAboveHeading");
        if (kickers.isArray() && !kickers.isEmpty()) {
            out.add(new Finding("P2", "kicker-above-heading", "craft", vp, th,
                    "Uppercase eyebrow/kicker label placed directly above a heading (" + kickers.size() + " instance(s)).",
                    summarizeArray(kickers, 3)));
        }

        if (snap.path("aiPurpleHalo").asBoolean(false)) {
            out.add(new Finding("P2", "ai-purple-palette", "craft", vp, th,
                    "Default AI indigo/purple accent paired with radial halo or graph-grid background detected.",
                    snap.path("aiPurpleEvidence").asText("indigo/purple radial-gradient motif")));
        }

        JsonNode sideTabs = snap.path("sideBorderAccents");
        if (sideTabs.isArray() && !sideTabs.isEmpty()) {
            out.add(new Finding("P2", "side-border-accent", "craft", vp, th,
                    "Thin side-bar accent attached to rounded control/card (" + sideTabs.size() + " instance(s)).",
                    summarizeArray(sideTabs, 3)));
        }

        JsonNode nestedCards = snap.path("nestedCards");
        if (nestedCards.isArray() && !nestedCards.isEmpty()) {
            out.add(new Finding("P2", "nested-cards", "craft", vp, th,
                    "Bordered/shadowed card nested directly inside another card (" + nestedCards.size() + " instance(s)).",
                    summarizeArray(nestedCards, 3)));
        }

        JsonNode gradientText = snap.path("gradientTextElements");
        if (gradientText.isArray() && !gradientText.isEmpty()) {
            out.add(new Finding("P2", "gradient-text", "craft", vp, th,
                    "Decorative background-clip:text gradient heading detected.",
                    summarizeArray(gradientText, 3)));
        }

        if (snap.path("interDefaultOnly").asBoolean(false)) {
            out.add(new Finding("P3", "overused-font-only", "craft", vp, th,
                    "Body typography relies solely on generic Inter/system fallback with flat scale.",
                    snap.path("bodyFontFamily").asText("Inter")));
        }

        if ("dark".equalsIgnoreCase(th)) {
            JsonNode lightLeaks = snap.path("darkModeLightLeaks");
            if (lightLeaks.isArray() && !lightLeaks.isEmpty()) {
                out.add(new Finding("P1", "dark-mode-light-leak", "theme", vp, th,
                        lightLeaks.size() + " major surface/input/card element(s) remain bright white inside dark mode.",
                        summarizeArray(lightLeaks, 4)));
            }
        }

        return List.copyOf(out);
    }

    /**
     * Evaluates the paired light and dark desktop renders to verify a working, accessible
     * light/dark mode mechanism.
     */
    public static List<Finding> evaluateThemePair(ViewportReport light, ViewportReport dark) {
        List<Finding> out = new ArrayList<>();
        if (light == null) return out;
        if (!light.themeToggleFound()) {
            out.add(new Finding("P1", "missing-theme-toggle", "theme", "desktop", "both",
                    "No accessible light/dark theme toggle control was found in the interface.",
                    "Expected a button/switch with theme/dark/light label or aria-label."));
        }
        if (dark == null || dark.paint() == null || light.paint() == null) {
            return List.copyOf(out);
        }
        double lightLum = light.paint().avgLuminance();
        double darkLum = dark.paint().avgLuminance();
        double drop = lightLum - darkLum;
        if (drop < 0.20 || darkLum > 0.45) {
            out.add(new Finding("P0", "dark-mode-noop", "theme", "desktop", "dark",
                    "Activating dark mode did not visibly darken the rendered page.",
                    String.format(Locale.ROOT, "lightAvgLuminance=%.3f, darkAvgLuminance=%.3f, delta=%.3f",
                            lightLum, darkLum, drop)));
        }
        return List.copyOf(out);
    }

    /** Computes a 5-dimension 0-4 technical health score (/20) with P0/P1 rating-band capping. */
    public static Scorecard scorecard(List<Finding> allFindings) {
        Map<String, Integer> scores = new LinkedHashMap<>();
        for (String cat : List.of("layout", "theme", "contrast", "responsive", "craft")) {
            scores.put(cat, 4);
        }
        int p0 = 0, p1 = 0, p2 = 0, p3 = 0;
        // Deduplicate score penalties by (category, ruleId) taking worst severity so the same
        // global CSS issue across desktop-light, desktop-dark, and mobile does not triple-penalize.
        Map<String, Integer> worstPenaltyByRule = new LinkedHashMap<>();
        Map<String, String> catByRule = new LinkedHashMap<>();
        if (allFindings != null) {
            for (Finding f : allFindings) {
                int penalty = switch (f.severity()) {
                    case "P0" -> { p0++; yield 3; }
                    case "P1" -> { p1++; yield 2; }
                    case "P2" -> { p2++; yield 1; }
                    default -> { p3++; yield 0; }
                };
                String cat = scores.containsKey(f.category()) ? f.category() : "layout";
                String key = cat + ":" + f.ruleId();
                worstPenaltyByRule.merge(key, penalty, Math::max);
                catByRule.put(key, cat);
            }
        }
        for (Map.Entry<String, Integer> entry : worstPenaltyByRule.entrySet()) {
            String cat = catByRule.get(entry.getKey());
            scores.put(cat, Math.max(0, scores.get(cat) - entry.getValue()));
        }
        int total = scores.values().stream().mapToInt(Integer::intValue).sum();
        String band;
        if (total >= 18) band = "Excellent";
        else if (total >= 14) band = "Good";
        else if (total >= 10) band = "Acceptable";
        else if (total >= 6) band = "Poor";
        else band = "Critical";
        // Any blocking/high finding caps the qualitative rating at Acceptable (honest scoring).
        if ((p0 > 0 || p1 > 0) && (band.equals("Excellent") || band.equals("Good"))) {
            band = "Acceptable";
        }
        return new Scorecard(
                scores.get("layout"),
                scores.get("theme"),
                scores.get("contrast"),
                scores.get("responsive"),
                scores.get("craft"),
                total, band, p0, p1, p2, p3);
    }

    /**
     * Renders an annotated wireframe + alignment guide PNG from captured DOM bounding rectangles
     * (inspired by layout-box diagnostic overlays so a vision critic immediately sees misalignment
     * and clipping without guessing pixel positions).
     */
    public static byte[] renderWireframeOverlay(JsonNode snap, int width, int height) {
        int w = Math.max(320, Math.min(2000, width));
        int h = Math.max(240, Math.min(2400, height));
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);

        // Soft 8px rhythm reference grid
        g.setColor(new Color(238, 240, 245));
        for (int x = 0; x < w; x += 64) g.drawLine(x, 0, x, h);
        for (int y = 0; y < h; y += 64) g.drawLine(0, y, w, y);

        if (snap != null && snap.path("boxes").isArray()) {
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
            for (JsonNode b : snap.path("boxes")) {
                int x = b.path("x").asInt(0);
                int y = b.path("y").asInt(0);
                int bw = b.path("w").asInt(0);
                int bh = b.path("h").asInt(0);
                if (bw <= 0 || bh <= 0 || y > h || x > w) continue;
                String kind = b.path("kind").asText("box");
                Color fill;
                Color stroke;
                switch (kind) {
                    case "clipped" -> { fill = new Color(220, 38, 38, 40); stroke = new Color(220, 38, 38); }
                    case "control" -> { fill = new Color(37, 99, 235, 32); stroke = new Color(37, 99, 235); }
                    case "nav" -> { fill = new Color(15, 118, 110, 28); stroke = new Color(15, 118, 110); }
                    case "heading" -> { fill = new Color(180, 83, 9, 28); stroke = new Color(180, 83, 9); }
                    default -> { fill = new Color(100, 116, 139, 18); stroke = new Color(148, 163, 184); }
                }
                g.setColor(fill);
                g.fillRect(x, y, bw, bh);
                g.setStroke(new BasicStroke("clipped".equals(kind) ? 2.0f : 1.0f));
                g.setColor(stroke);
                g.drawRect(x, y, bw, bh);
                String tag = b.path("label").asText("");
                if (!tag.isBlank() && bh >= 16 && bw >= 40) {
                    g.drawString(tag.length() > 24 ? tag.substring(0, 24) : tag, x + 3, Math.min(h - 2, y + 12));
                }
            }
        }
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException("could not encode wireframe overlay PNG", e);
        }
        return out.toByteArray();
    }

    /** Computes WCAG 2.x relative luminance in [0.0, 1.0] for 8-bit sRGB channels. */
    public static double relativeLuminance(int r, int g, int b) {
        return 0.2126 * srgbChannel(r) + 0.7152 * srgbChannel(g) + 0.0722 * srgbChannel(b);
    }

    /** Computes WCAG 2.x contrast ratio in [1.0, 21.0]. */
    public static double contrastRatio(double lumA, double lumB) {
        double hi = Math.max(lumA, lumB);
        double lo = Math.min(lumA, lumB);
        return (hi + 0.05) / (lo + 0.05);
    }

    private static double srgbChannel(int c) {
        double v = Math.max(0, Math.min(255, c)) / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static String summarizeArray(JsonNode arr, int max) {
        List<String> parts = new ArrayList<>();
        int limit = Math.min(max, arr.size());
        for (int i = 0; i < limit; i++) {
            JsonNode item = arr.get(i);
            parts.add(item.isTextual() ? item.asText() : item.toString());
        }
        if (arr.size() > max) parts.add("+" + (arr.size() - max) + " more");
        return String.join("; ", parts);
    }
}
