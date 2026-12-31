package org.codezaiku.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadImageTool;
import org.codezaiku.tools.VisionAttachments;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hermetic Tier-1 tests for {@link UiAuditRules}, {@link BrowserAudit#validateTargetUrl},
 * wireframe rendering, and {@link ReadImageTool}. Zero sockets, zero browser processes.
 */
class UiAuditRulesTest {

    private static final ObjectMapper J = new ObjectMapper();

    @AfterEach
    void cleanup() {
        VisionAttachments.clear();
    }

    @Test
    void paintAnalysisDistinguishesBlankLightAndDarkRenders() throws Exception {
        byte[] blank = makeSolidPng(200, 120, Color.WHITE);
        UiAuditRules.PaintMetrics blankMetrics = UiAuditRules.analyzePngPaint(blank);
        assertEquals(200, blankMetrics.width());
        assertEquals(120, blankMetrics.height());
        assertFalse(blankMetrics.paintedContent(), "solid white image must be flagged as blank");

        byte[] lightUi = makeUiPng(Color.WHITE, new Color(240, 244, 248), new Color(15, 118, 110));
        UiAuditRules.PaintMetrics lightMetrics = UiAuditRules.analyzePngPaint(lightUi);
        assertTrue(lightMetrics.paintedContent());
        assertTrue(lightMetrics.avgLuminance() > 0.70);

        byte[] darkUi = makeUiPng(new Color(15, 23, 42), new Color(30, 41, 59), new Color(45, 212, 191));
        UiAuditRules.PaintMetrics darkMetrics = UiAuditRules.analyzePngPaint(darkUi);
        assertTrue(darkMetrics.paintedContent());
        assertTrue(darkMetrics.avgLuminance() < 0.15);
    }

    @Test
    void evaluatesLayoutContrastDarkModeAndAntiSlopRules() throws Exception {
        ObjectNode snap = J.createObjectNode();
        snap.put("innerWidth", 1280).put("scrollWidth", 1360).put("horizontalOverflow", 80);
        snap.put("textLength", 420).put("visibleElements", 64);
        snap.put("themeToggleFound", false);
        snap.put("aiPurpleHalo", true).put("aiPurpleEvidence", ".login-shell uses purple radial-gradient");
        snap.put("interDefaultOnly", true).put("bodyFontFamily", "Inter, sans-serif");
        snap.putArray("clippedNavItems").add("Tags").add("Templates");
        snap.putArray("centeredSidebarNavItems").add("Overview").add("Campaigns").add("Journeys");
        snap.putArray("orphanGridCells").add("dl.overview-grid (5 items in 2 cols)");
        snap.putArray("lowContrastElements").add("span.muted (2.8:1 < 4.5:1)");
        snap.putArray("kickerAboveHeading").add("\"PROJECT OVERVIEW\" above h1");
        snap.putArray("sideBorderAccents").add("button.nav-item");
        snap.putArray("nestedCards").add("div.card inside section.panel");
        snap.putArray("gradientTextElements").add("h1.hero");
        snap.putArray("darkModeLightLeaks").add("input.search (lum=0.98)");

        UiAuditRules.PaintMetrics darkPaint = new UiAuditRules.PaintMetrics(1280, 800, 0.12, 0.02, 0.90, 24, true);
        List<UiAuditRules.Finding> findings = UiAuditRules.evaluateSnapshot(
                snap, darkPaint, "desktop", "dark",
                List.of("Failed to fetch /api/x"), List.of(), List.of("ERR_CONNECTION_REFUSED"));

        List<String> ids = findings.stream().map(UiAuditRules.Finding::ruleId).toList();
        assertTrue(ids.contains("console-error"));
        assertTrue(ids.contains("failed-network-request"));
        assertTrue(ids.contains("horizontal-overflow"));
        assertTrue(ids.contains("clipped-navigation"));
        assertTrue(ids.contains("centered-sidebar-nav"));
        assertTrue(ids.contains("orphan-grid-cell"));
        assertTrue(ids.contains("low-contrast"));
        assertTrue(ids.contains("kicker-above-heading"));
        assertTrue(ids.contains("ai-purple-palette"));
        assertTrue(ids.contains("side-border-accent"));
        assertTrue(ids.contains("nested-cards"));
        assertTrue(ids.contains("gradient-text"));
        assertTrue(ids.contains("overused-font-only"));
        assertTrue(ids.contains("dark-mode-light-leak"));

        UiAuditRules.Scorecard sc = UiAuditRules.scorecard(findings);
        assertTrue(sc.p0Count() >= 1);
        assertTrue(sc.p1Count() >= 4);
        assertFalse(sc.band().equals("Excellent") || sc.band().equals("Good"),
                "P0/P1 issues must cap qualitative rating");
    }

    @Test
    void themePairFlagsMissingToggleAndNoopDarkMode() {
        UiAuditRules.PaintMetrics bright = new UiAuditRules.PaintMetrics(1280, 800, 0.88, 0.05, 1.0, 20, true);
        UiAuditRules.PaintMetrics stillBright = new UiAuditRules.PaintMetrics(1280, 800, 0.85, 0.05, 1.0, 20, true);
        UiAuditRules.PaintMetrics trueDark = new UiAuditRules.PaintMetrics(1280, 800, 0.09, 0.01, 0.85, 22, true);

        UiAuditRules.ViewportReport lightNoToggle = new UiAuditRules.ViewportReport(
                "desktop", "light", 1280, 800, 1280, 800, 0, bright, false, "", List.of(), List.of(), List.of(), List.of(), "a.png");
        UiAuditRules.ViewportReport darkNoop = new UiAuditRules.ViewportReport(
                "desktop", "dark", 1280, 800, 1280, 800, 0, stillBright, false, "", List.of(), List.of(), List.of(), List.of(), "b.png");

        List<String> bad = UiAuditRules.evaluateThemePair(lightNoToggle, darkNoop).stream()
                .map(UiAuditRules.Finding::ruleId).toList();
        assertTrue(bad.contains("missing-theme-toggle"));
        assertTrue(bad.contains("dark-mode-noop"));

        UiAuditRules.ViewportReport lightWithToggle = new UiAuditRules.ViewportReport(
                "desktop", "light", 1280, 800, 1280, 800, 0, bright, true, "[data-theme-toggle]", List.of(), List.of(), List.of(), List.of(), "a.png");
        UiAuditRules.ViewportReport darkOk = new UiAuditRules.ViewportReport(
                "desktop", "dark", 1280, 800, 1280, 800, 0, trueDark, true, "[data-theme-toggle]", List.of(), List.of(), List.of(), List.of(), "b.png");
        assertTrue(UiAuditRules.evaluateThemePair(lightWithToggle, darkOk).isEmpty());
    }

    @Test
    void wireframeOverlayProducesValidPng() {
        ObjectNode snap = J.createObjectNode();
        var boxes = snap.putArray("boxes");
        boxes.addObject().put("x", 0).put("y", 0).put("w", 1280).put("h", 64).put("kind", "nav").put("label", "header");
        boxes.addObject().put("x", 24).put("y", 96).put("w", 300).put("h", 40).put("kind", "clipped").put("label", "Tags");
        byte[] png = UiAuditRules.renderWireframeOverlay(snap, 640, 400);
        UiAuditRules.PaintMetrics pm = UiAuditRules.analyzePngPaint(png);
        assertEquals(640, pm.width());
        assertEquals(400, pm.height());
        assertTrue(pm.paintedContent());
    }

    @Test
    void validateTargetUrlEnforcesLoopbackConfinementForAgentCalls(@TempDir Path root) throws Exception {
        Path html = root.resolve("index.html");
        Files.writeString(html, "<!doctype html><html><body>Hi</body></html>");

        assertTrue(BrowserAudit.validateTargetUrl("http://127.0.0.1:3000/app", root, false).startsWith("http://127.0.0.1:3000"));
        assertTrue(BrowserAudit.validateTargetUrl("http://localhost:5173/", root, false).startsWith("http://localhost:5173"));
        assertTrue(BrowserAudit.validateTargetUrl("index.html", root, false).startsWith("file:"));

        assertThrows(IllegalArgumentException.class,
                () -> BrowserAudit.validateTargetUrl("http://169.254.169.254/latest/meta-data", root, false));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserAudit.validateTargetUrl("https://example.com/", root, false));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserAudit.validateTargetUrl("../outside.html", root, false));

        // Explicit CLI allows LAN / external URLs
        assertTrue(BrowserAudit.validateTargetUrl("http://192.168.1.20:3000/", root, true).startsWith("http://192.168.1.20:3000"));
    }

    @Test
    void readImageToolAttachesWorkspacePngAndRejectsEscape(@TempDir Path root) throws Exception {
        Path shot = root.resolve(".codezaiku/ui-audit/desktop-dark.png");
        Files.createDirectories(shot.getParent());
        Files.write(shot, makeUiPng(new Color(15, 23, 42), new Color(30, 41, 59), new Color(56, 189, 248)));

        ReadImageTool tool = new ReadImageTool(new PathScope(root));
        ObjectNode args = J.createObjectNode().put("path", ".codezaiku/ui-audit/desktop-dark.png").put("label", "desktop-dark");
        String res = tool.execute(args);
        assertTrue(res.contains("\"attached\" : true"));
        assertTrue(res.contains("\"paintedContent\" : true"));

        List<VisionAttachments.Attachment> queued = VisionAttachments.drain();
        assertEquals(1, queued.size());
        assertEquals("desktop-dark", queued.get(0).label());

        String badExt = tool.execute(J.createObjectNode().put("path", "README.md"));
        assertTrue(badExt.startsWith("ERROR:"));
        String escape = tool.execute(J.createObjectNode().put("path", "../../etc/passwd"));
        assertTrue(escape.startsWith("ERROR:"));
    }

    private static byte[] makeSolidPng(int w, int h, Color c) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] makeUiPng(Color canvas, Color card, Color accent) throws Exception {
        BufferedImage img = new BufferedImage(240, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(canvas);
        g.fillRect(0, 0, 240, 160);
        g.setColor(card);
        g.fillRect(20, 20, 200, 110);
        g.setColor(accent);
        g.fillRect(36, 92, 90, 24);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
