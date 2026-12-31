package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.ui.BrowserAudit;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }
}
