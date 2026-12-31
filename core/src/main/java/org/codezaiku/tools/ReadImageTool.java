package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.ui.UiAuditRules;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Safe read-only image attachment tool ({@code read_image}) confined to {@link PathScope}.
 *
 * <p>Reads a PNG, JPEG, WebP, or GIF image inside the project workspace via {@link Descent#readIn}
 * (no symlinks followed, capped at {@link VisionAttachments#MAX_BYTES}), queues it via
 * {@link VisionAttachments} so a multimodal model receives it as a real vision block on the next
 * turn, and returns a compact JSON acknowledgment with pixel dimensions and average luminance.
 */
public final class ReadImageTool implements Tool {

    public static final String NAME = "read_image";
    private static final ObjectMapper J = new ObjectMapper();

    private final PathScope scope;

    public ReadImageTool(PathScope scope) {
        this.scope = scope;
    }

    @Override
    public String name() { return NAME; }

    @Override
    public String description() {
        return "Read an image file (PNG, JPEG, WebP, GIF) inside the workspace (such as a captured UI "
                + "screenshot in .codezaiku/ui-audit/) and attach it for visual inspection on the next turn.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Path to the image file relative to the project root (e.g. .codezaiku/ui-audit/desktop-dark.png).");
        props.putObject("label")
                .put("type", "string")
                .put("description", "Optional short label for the attached image (e.g. desktop-dark).");
        ArrayNode req = root.putArray("required");
        req.add("path");
        return root;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String rawPath = args.path("path").asText("").strip();
        if (rawPath.isEmpty()) return "ERROR: path is required.";
        Path target;
        try {
            target = scope.resolve(rawPath);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        String mime = mimeFromPath(target.getFileName().toString());
        if (mime == null) {
            return "ERROR: unsupported image extension (expected .png, .jpg, .jpeg, .webp, or .gif): " + rawPath;
        }
        Path root = matchingRoot(target);
        if (root == null) return "ERROR: path is outside the allowed workspace: " + rawPath;
        if (!Descent.isFileIn(root, target)) {
            return "ERROR: image file not found: " + rawPath;
        }
        byte[] bytes = Descent.readIn(root, target, VisionAttachments.MAX_BYTES + 1L);
        if (bytes == null || bytes.length == 0) {
            return "ERROR: image file is empty or unreadable: " + rawPath;
        }
        if (bytes.length > VisionAttachments.MAX_BYTES) {
            return "ERROR: image exceeds " + (VisionAttachments.MAX_BYTES / (1024 * 1024)) + " MiB limit: " + rawPath;
        }
        String label = args.path("label").asText("").strip();
        if (label.isEmpty()) label = rawPath;
        boolean attached = VisionAttachments.attach(label, mime, bytes);

        ObjectNode out = J.createObjectNode();
        out.put("path", rawPath);
        out.put("label", label);
        out.put("mediaType", mime);
        out.put("bytes", bytes.length);
        out.put("attached", attached);
        if ("image/png".equals(mime)) {
            UiAuditRules.PaintMetrics pm = UiAuditRules.analyzePngPaint(bytes);
            out.put("width", pm.width());
            out.put("height", pm.height());
            out.put("avgLuminance", pm.avgLuminance());
            out.put("paintedContent", pm.paintedContent());
        }
        if (!attached) {
            out.put("note", "Per-turn image attachment limit (" + VisionAttachments.MAX_PER_TURN + ") reached; inspect already-attached images first and re-read on the next turn.");
        }
        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }

    private Path matchingRoot(Path target) {
        if (scope.inProjectRoot(target)) return scope.root();
        for (Path dir : scope.allowedDirs()) {
            if (target.startsWith(dir)) return dir;
        }
        return null;
    }

    static String mimeFromPath(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return null;
    }
}
