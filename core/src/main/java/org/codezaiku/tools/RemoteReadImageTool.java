package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.ui.UiAuditRules;
import org.codezaiku.ui.VisualTools;

import java.nio.file.Path;

/**
 * {@code remote_read_image}: fetches a bounded image (PNG, JPEG, WebP, GIF, &lt;= 4 MiB) from an
 * attached remote host (e.g. a training contact sheet or evaluation plot on a GPU server) and
 * attaches it directly via {@link VisionAttachments} for multimodal inspection on the next turn.
 */
public final class RemoteReadImageTool implements Tool {

    public static final String NAME = "remote_read_image";
    private static final ObjectMapper J = new ObjectMapper();

    private final Path root;

    public RemoteReadImageTool(Path root) {
        this.root = root;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Read a bounded image (PNG, JPEG, WebP, GIF, <= 4 MiB) from an attached remote host "
                + "(such as a training contact sheet or plot on a GPU box) and attach it for visual "
                + "inspection on the next turn.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Attached remote host spec; omit to use the active remote host.");
        p.putObject("path").put("type", "string")
                .put("description", "Remote path to the image file.");
        p.putObject("label").put("type", "string")
                .put("description", "Optional short label for the attached image.");
        s.putArray("required").add("path");
        return s;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String host = args.path("host").asText("");
        String remotePath = args.path("path").asText("").strip();
        if (remotePath.isEmpty()) return "ERROR: path is required.";
        RemoteOutside.BinaryRead res = RemoteOutside.readImageBytes(root, host, remotePath, VisionAttachments.MAX_BYTES);
        if (res.error() != null) return res.error();
        String mime = VisualTools.sniffImageMime(res.bytes());
        if (mime == null) {
            return "ERROR: remote file is not a valid PNG, JPEG, WebP, or GIF image: " + remotePath;
        }
        String label = args.path("label").asText("").strip();
        if (label.isEmpty()) label = (res.host() + ":" + remotePath);
        boolean attached = VisionAttachments.attach(label, mime, res.bytes());

        ObjectNode out = J.createObjectNode();
        out.put("host", res.host());
        out.put("path", remotePath);
        out.put("label", label);
        out.put("mediaType", mime);
        out.put("bytes", res.bytes().length);
        out.put("attached", attached);
        if ("image/png".equals(mime)) {
            UiAuditRules.PaintMetrics pm = UiAuditRules.analyzePngPaint(res.bytes());
            out.put("width", pm.width());
            out.put("height", pm.height());
            out.put("avgLuminance", pm.avgLuminance());
            out.put("paintedContent", pm.paintedContent());
        }
        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }
}
