package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.ui.BrowserAudit;
import org.codezaiku.ui.VisualTools;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Headless Chromium UI audit and screenshot capture tool ({@code ui_inspect}).
 *
 * <p>Restricted strictly to loopback URLs ({@code http://127.0.0.1:*}, {@code http://localhost:*},
 * {@code http://[::1]:*}) or HTML files inside the project workspace. Captures desktop-light,
 * desktop-dark, and mobile screenshots under {@code .codezaiku/ui-audit/}, evaluates deterministic
 * layout/contrast/dark-mode/anti-slop rules, and optionally queues the screenshots via
 * {@link VisionAttachments} so multimodal models see the real rendered page on the next turn.
 */
public final class UiInspectTool implements Tool {

    public static final String NAME = "ui_inspect";
    private static final ObjectMapper J = new ObjectMapper();

    private final Path projectRoot;
    private final boolean allowLan;

    public UiInspectTool(Path projectRoot) {
        this(projectRoot, false);
    }

    public UiInspectTool(Path projectRoot, boolean allowLan) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.allowLan = allowLan;
    }

    @Override
    public String name() { return NAME; }

    @Override
    public String description() {
        return "Render a local web UI (localhost/127.0.0.1 URL or workspace HTML file) in headless Chromium, "
                + "capture desktop-light, desktop-dark, and mobile screenshots under .codezaiku/ui-audit/, "
                + "run deterministic layout, WCAG contrast, dark-mode, overflow, and anti-slop checks, "
                + "and attach the captured screenshots to the next turn for visual inspection.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("url")
                .put("type", "string")
                .put("description", "Localhost URL (e.g. http://127.0.0.1:3000) or relative HTML path inside the project.");
        props.putObject("check_dark_mode")
                .put("type", "boolean")
                .put("description", "Verify light/dark mode toggle and dark-theme contrast/light-leaks (default true).");
        props.putObject("include_mobile")
                .put("type", "boolean")
                .put("description", "Also capture and audit mobile 390x844 viewport (default true).");
        props.putObject("wireframe_overlay")
                .put("type", "boolean")
                .put("description", "Also generate an annotated layout wireframe PNG showing boxes and clipped elements (default false).");
        props.putObject("attach_screenshots")
                .put("type", "boolean")
                .put("description", "Attach captured PNGs as vision blocks on the next turn (default true).");
        props.putObject("settle_ms")
                .put("type", "integer")
                .put("description", "Milliseconds to wait after initial navigation before capturing (default 900).");
        ObjectNode routes = props.putObject("routes");
        routes.put("type", "array")
                .put("description", "Optional list of additional relative routes to audit against the base URL (e.g. ['/settings', '/campaigns'], max 4).");
        routes.putObject("items").put("type", "string");
        props.putObject("compare_with")
                .put("type", "string")
                .put("description", "Optional workspace-relative path to a previous PNG screenshot to compute a pixel-diff overlay.");
        ObjectNode steps = props.putObject("steps");
        steps.put("type", "array")
                .put("description", "Optional setup actions before capture (e.g., sign in): [{action: 'fill'|'click'|'navigate', selector, value, wait_ms}].");
        ObjectNode stepItem = steps.putObject("items");
        stepItem.put("type", "object");
        ObjectNode stepProps = stepItem.putObject("properties");
        stepProps.putObject("action").put("type", "string");
        stepProps.putObject("selector").put("type", "string");
        stepProps.putObject("value").put("type", "string");
        stepProps.putObject("wait_ms").put("type", "integer");

        ArrayNode req = root.putArray("required");
        req.add("url");
        return root;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String url = args.path("url").asText("").strip();
        boolean checkDark = args.path("check_dark_mode").asBoolean(true);
        boolean includeMobile = args.path("include_mobile").asBoolean(true);
        boolean wireframe = args.path("wireframe_overlay").asBoolean(false);
        boolean attach = args.path("attach_screenshots").asBoolean(true);
        int settleMs = args.path("settle_ms").asInt(900);

        List<BrowserAudit.Step> steps = new ArrayList<>();
        JsonNode stepsNode = args.path("steps");
        if (stepsNode.isArray()) {
            for (JsonNode s : stepsNode) {
                steps.add(new BrowserAudit.Step(
                        s.path("action").asText(""),
                        s.path("selector").asText(""),
                        s.path("value").asText(""),
                        s.path("wait_ms").asInt(250)));
            }
        }

        Path outDir = projectRoot.resolve(".codezaiku").resolve("ui-audit");
        BrowserAudit.Options opts = new BrowserAudit.Options(
                url, projectRoot, outDir, allowLan, checkDark, includeMobile, wireframe, settleMs, steps);
        BrowserAudit.Report report;
        try {
            report = BrowserAudit.audit(opts);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        } catch (Exception e) {
            return "ERROR: ui_inspect failed: " + e.getMessage();
        }

        int attached = 0;
        if (attach) {
            for (BrowserAudit.CapturedImage img : report.images()) {
                if (VisionAttachments.attach(img.label(), "image/png", img.pngBytes())) {
                    attached++;
                }
            }
        }

        ObjectNode out = report.toJson();
        out.put("screenshotsAttached", attached);

        // Optional before/after pixel diff comparison against a prior screenshot
        String compareRel = args.path("compare_with").asText("").strip();
        if (!compareRel.isEmpty() && !report.images().isEmpty()) {
            PathScope ps = new PathScope(projectRoot);
            try {
                Path beforePath = ps.resolve(compareRel);
                if (ps.inProjectRoot(beforePath) && Descent.isFileIn(projectRoot, beforePath)) {
                    byte[] beforeBytes = Descent.readIn(projectRoot, beforePath, VisionAttachments.MAX_BYTES);
                    if (beforeBytes != null && beforeBytes.length > 0) {
                        VisualTools.DiffResult diff = VisualTools.diffPng(beforeBytes, report.images().get(0).pngBytes());
                        String diffRel = ".codezaiku/ui-audit/diff-desktop-light.png";
                        Descent.writeNoLinkIn(projectRoot, projectRoot.resolve(diffRel), diff.diffPng());
                        if (attach && VisionAttachments.attach("diff:" + compareRel, "image/png", diff.diffPng())) {
                            attached++;
                            out.put("screenshotsAttached", attached);
                        }
                        ObjectNode dn = out.putObject("visualDiff");
                        dn.put("comparedWith", compareRel);
                        dn.put("diffPath", diffRel);
                        dn.put("changedPixels", diff.changedPixels());
                        dn.put("changedPercent", Math.round(diff.changedPercent() * 100.0) / 100.0);
                    }
                }
            } catch (Exception e) {
                out.put("visualDiffError", e.getMessage());
            }
        }

        // Optional multi-route capture (up to 4 additional routes on the same base origin)
        JsonNode routesNode = args.path("routes");
        if (routesNode.isArray() && !routesNode.isEmpty()) {
            ArrayNode extraRoutes = out.putArray("extraRoutes");
            int rCount = 0;
            for (JsonNode rn : routesNode) {
                if (rCount >= 4) break;
                String relRoute = rn.asText("").strip();
                if (relRoute.isEmpty()) continue;
                String routeUrl = resolveRouteUrl(url, relRoute);
                if (routeUrl == null) continue;
                String slug = relRoute.replaceAll("[^a-zA-Z0-9._-]+", "_").replaceAll("^_+|_+$", "");
                if (slug.isEmpty()) slug = "route-" + (rCount + 1);
                Path subDir = outDir.resolve(slug);
                try {
                    BrowserAudit.Report rr = BrowserAudit.audit(new BrowserAudit.Options(
                            routeUrl, projectRoot, subDir, allowLan, checkDark, includeMobile, false, settleMs, steps));
                    extraRoutes.add(rr.toJson());
                    if (attach && !rr.images().isEmpty()) {
                        if (VisionAttachments.attach(slug + ":" + rr.images().get(0).label(), "image/png", rr.images().get(0).pngBytes())) {
                            attached++;
                            out.put("screenshotsAttached", attached);
                        }
                    }
                    rCount++;
                } catch (Exception e) {
                    extraRoutes.addObject().put("route", relRoute).put("error", e.getMessage());
                }
            }
        }

        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }

    private static String resolveRouteUrl(String baseUrl, String route) {
        try {
            URI base = URI.create(baseUrl);
            if (!"http".equalsIgnoreCase(base.getScheme()) && !"https".equalsIgnoreCase(base.getScheme())) return null;
            String cleanRoute = route.startsWith("/") ? route : "/" + route;
            URI resolved = base.resolve(cleanRoute);
            // Confine multi-route navigation strictly to the exact same origin as the validated base URL.
            if (!base.getHost().equalsIgnoreCase(resolved.getHost()) || base.getPort() != resolved.getPort()) return null;
            return resolved.toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
