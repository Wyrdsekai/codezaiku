package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.codezaiku.exec.Descent;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;

/**
 * Multimodal PDF reader ({@code read_document}) confined to {@link PathScope}.
 *
 * <p>Uses Apache PDFBox (already bundled in CodeZaiku) to extract text AND optionally render
 * 1–4 pages into PNG images attached via {@link VisionAttachments}, enabling vision models to
 * inspect figures, architecture diagrams, charts, and patent drawings directly.
 */
public final class ReadDocumentTool implements Tool {

    public static final String NAME = "read_document";
    private static final long MAX_PDF_BYTES = 25 * 1024 * 1024L;
    private static final int MAX_RENDER_PAGES = 4;
    private static final ObjectMapper J = new ObjectMapper();

    private final PathScope scope;

    public ReadDocumentTool(PathScope scope) {
        this.scope = scope;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Read a PDF document inside the workspace: extracts page text and optionally renders "
                + "1 to 4 pages into PNGs attached for multimodal visual inspection of figures, charts, "
                + "architecture diagrams, or patent drawings.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode().put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("path").put("type", "string")
                .put("description", "Workspace-relative path to the PDF file.");
        props.putObject("start_page").put("type", "integer")
                .put("description", "1-indexed first page to read/render (default 1).");
        props.putObject("end_page").put("type", "integer")
                .put("description", "1-indexed inclusive last page to read/render (default start_page; max 4 pages rendered per call).");
        props.putObject("render_images").put("type", "boolean")
                .put("description", "Render page images for visual inspection (default true).");
        props.putObject("dpi").put("type", "integer")
                .put("description", "Render DPI (72-180, default 120).");
        root.putArray("required").add("path");
        return root;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String rel = args.path("path").asText("").strip();
        if (rel.isEmpty()) return "ERROR: path is required.";
        Path target;
        try {
            target = scope.resolve(rel);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        Path matchRoot = scope.inProjectRoot(target) ? scope.root() : matchingDir(target);
        if (matchRoot == null || !Descent.isFileIn(matchRoot, target)) {
            return "ERROR: document not found: " + rel;
        }
        byte[] bytes = Descent.readIn(matchRoot, target, MAX_PDF_BYTES + 1L);
        if (bytes == null || bytes.length == 0) return "ERROR: document is empty or unreadable: " + rel;
        if (bytes.length > MAX_PDF_BYTES) return "ERROR: PDF exceeds 25 MiB limit: " + rel;
        if (!DocText.isPdf(bytes)) return "ERROR: file is not a valid PDF: " + rel;

        int startPage = Math.max(1, args.path("start_page").asInt(1));
        int requestedEnd = args.path("end_page").asInt(startPage);
        boolean render = args.path("render_images").asBoolean(true);
        int dpi = Math.max(72, Math.min(180, args.path("dpi").asInt(120)));

        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int total = doc.getNumberOfPages();
            if (total == 0) return "ERROR: PDF has 0 pages.";
            int from = Math.min(startPage, total);
            int to = Math.min(total, Math.max(from, requestedEnd));
            if (render && to - from + 1 > MAX_RENDER_PAGES) {
                to = from + MAX_RENDER_PAGES - 1;
            }

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            PDFRenderer renderer = render ? new PDFRenderer(doc) : null;

            ObjectNode out = J.createObjectNode();
            out.put("path", rel);
            out.put("totalPages", total);
            out.put("startPage", from);
            out.put("endPage", to);
            ArrayNode pagesArr = out.putArray("pages");
            int attached = 0;

            for (int p = from; p <= to; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(doc);
                if (text != null && text.length() > 6000) text = text.substring(0, 6000) + "\n...(truncated)";
                ObjectNode pn = pagesArr.addObject();
                pn.put("page", p);
                pn.put("text", text == null ? "" : text.strip());
                if (renderer != null) {
                    BufferedImage bim = renderer.renderImageWithDPI(p - 1, dpi, ImageType.RGB);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    ImageIO.write(bim, "png", baos);
                    byte[] png = baos.toByteArray();
                    boolean ok = VisionAttachments.attach(rel + "#p" + p, "image/png", png);
                    pn.put("renderedWidth", bim.getWidth());
                    pn.put("renderedHeight", bim.getHeight());
                    pn.put("imageAttached", ok);
                    if (ok) attached++;
                }
            }
            out.put("imagesAttached", attached);
            return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
        }
    }

    private Path matchingDir(Path target) {
        for (Path d : scope.allowedDirs()) if (target.startsWith(d)) return d;
        return null;
    }
}
