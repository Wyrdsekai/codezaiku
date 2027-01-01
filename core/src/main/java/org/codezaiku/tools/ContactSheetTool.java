package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.ui.VisualTools;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java labeled contact-sheet composer ({@code contact_sheet}) that stitches 2–16 workspace
 * images (UI viewports, ML training frames, plots, or before/after captures) into a single PNG
 * saved inside the workspace and attached via {@link VisionAttachments} for single-turn visual QA.
 */
public final class ContactSheetTool implements Tool {

    public static final String NAME = "contact_sheet";
    private static final ObjectMapper J = new ObjectMapper();

    private final PathScope scope;

    public ContactSheetTool(PathScope scope) {
        this.scope = scope;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Stitch 2 to 16 workspace images (screenshots, ML detection frames, plots) into one labeled "
                + "contact-sheet PNG and attach it for single-turn multimodal visual inspection (pure Java, no Python needed).";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode().put("type", "object");
        ObjectNode props = root.putObject("properties");
        ObjectNode imgs = props.putObject("paths");
        imgs.put("type", "array").put("description", "2 to 16 workspace-relative image paths (.png, .jpg, .webp, .gif).");
        imgs.putObject("items").put("type", "string");
        props.putObject("out").put("type", "string")
                .put("description", "Optional workspace-relative output PNG path (default .codezaiku/ui-audit/contact-sheet.png).");
        props.putObject("cols").put("type", "integer")
                .put("description", "Grid columns (1-4; omit for auto).");
        props.putObject("attach").put("type", "boolean")
                .put("description", "Attach the composed contact sheet for vision inspection on the next turn (default true).");
        root.putArray("required").add("paths");
        return root;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        JsonNode pn = args.path("paths");
        if (!pn.isArray() || pn.isEmpty()) return "ERROR: paths array with 1-16 image paths is required.";
        List<VisualTools.LabeledImage> tiles = new ArrayList<>();
        for (JsonNode item : pn) {
            String rel = item.asText("").strip();
            if (rel.isEmpty()) continue;
            Path target;
            try {
                target = scope.resolve(rel);
            } catch (IllegalArgumentException e) {
                return "ERROR: invalid path '" + rel + "': " + e.getMessage();
            }
            Path matchRoot = scope.inProjectRoot(target) ? scope.root() : matchingDir(target);
            if (matchRoot == null || !Descent.isFileIn(matchRoot, target)) {
                return "ERROR: image not found: " + rel;
            }
            byte[] bytes = Descent.readIn(matchRoot, target, VisionAttachments.MAX_BYTES + 1L);
            if (bytes == null || bytes.length == 0 || bytes.length > VisionAttachments.MAX_BYTES) {
                return "ERROR: unreadable or oversized image: " + rel;
            }
            String label = target.getFileName().toString();
            tiles.add(new VisualTools.LabeledImage(label, bytes));
            if (tiles.size() >= 16) break;
        }
        if (tiles.isEmpty()) return "ERROR: no valid images found.";

        int cols = args.path("cols").asInt(0);
        byte[] sheetPng = VisualTools.composeContactSheet(tiles, cols, 360, 240);
        String outRel = args.path("out").asText(".codezaiku/ui-audit/contact-sheet.png").strip();
        if (outRel.isEmpty()) outRel = ".codezaiku/ui-audit/contact-sheet.png";
        Path outTarget = scope.resolve(outRel);
        if (!scope.inProjectRoot(outTarget)) {
            return "ERROR: output path must stay inside the project workspace: " + outRel;
        }
        boolean wrote = Descent.writeNoLinkIn(scope.root(), outTarget, sheetPng);
        if (!wrote) return "ERROR: could not write contact sheet to " + outRel;

        boolean attached = false;
        if (args.path("attach").asBoolean(true)) {
            attached = VisionAttachments.attach(outRel, "image/png", sheetPng);
        }
        ObjectNode out = J.createObjectNode();
        out.put("path", outRel);
        out.put("tiles", tiles.size());
        out.put("bytes", sheetPng.length);
        out.put("attached", attached);
        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }

    private Path matchingDir(Path target) {
        for (Path d : scope.allowedDirs()) if (target.startsWith(d)) return d;
        return null;
    }
}
