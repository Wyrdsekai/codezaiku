package org.codezaiku.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.codezaiku.Config;
import org.codezaiku.chat.SessionMedia;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.tools.ContactSheetTool;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.ReadDocumentTool;
import org.codezaiku.tools.RemoteReadImageTool;
import org.codezaiku.tools.UiCritiqueTool;
import org.codezaiku.tools.VisionAttachments;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tier-1 hermetic tests for VisualTools, UiCritiqueTool, ContactSheetTool, ReadDocumentTool, RemoteReadImageTool, and SessionMedia. */
class MultimodalUiAndVisionTest {

    private static final ObjectMapper J = new ObjectMapper();

    @AfterEach
    void cleanup() throws Exception {
        VisionAttachments.clear();
        VisionAttachments.listener(null);
        RemoteOutside.resetForTests();
        for (String r : ModelRoles.ROLES) Config.unset(ModelRoles.configKey(r));
        try { SavedModels.remove("vis-local"); } catch (Exception ignored) { }
        Config.invalidate();
    }

    private static byte[] makePng(int w, int h, Color bg, Color box) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(bg);
        g.fillRect(0, 0, w, h);
        g.setColor(box);
        g.fillRect(w / 4, h / 4, w / 2, h / 2);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void visualToolsPixelDiffAndContactSheetWorkInPureJava() throws Exception {
        byte[] a = makePng(120, 80, Color.WHITE, new Color(30, 64, 175));
        byte[] b = makePng(120, 80, Color.WHITE, new Color(220, 38, 38));

        assertEquals("image/png", VisualTools.sniffImageMime(a));
        assertNull(VisualTools.sniffImageMime("not an image".getBytes(StandardCharsets.UTF_8)));

        VisualTools.DiffResult same = VisualTools.diffPng(a, a);
        assertEquals(0, same.changedPixels());

        VisualTools.DiffResult diff = VisualTools.diffPng(a, b);
        assertTrue(diff.changedPixels() > 1000, "box color change should show changed pixels");
        assertTrue(diff.changedPercent() > 20.0 && diff.changedPercent() < 30.0, "pct=" + diff.changedPercent());
        assertEquals("image/png", VisualTools.sniffImageMime(diff.diffPng()));

        byte[] sheet = VisualTools.composeContactSheet(List.of(
                new VisualTools.LabeledImage("desktop-light", a),
                new VisualTools.LabeledImage("desktop-dark", b)), 2, 200, 140);
        assertEquals("image/png", VisualTools.sniffImageMime(sheet));
        assertTrue(sheet.length > 500);

        // Tall full-page captures (e.g. mobile 390x4000) crop to the top viewport and compress cleanly for vision APIs.
        byte[] tall = makePng(390, 4000, Color.WHITE, new Color(15, 118, 110));
        VisualTools.PreparedImage prepped = VisualTools.prepareForVision(tall, "image/png", 1280, 1800, 350_000);
        assertTrue(prepped.cropped(), "tall mobile capture should crop to top viewport");
        assertTrue(prepped.compressed(), "tall mobile capture should compress cleanly");
        assertEquals("image/jpeg", prepped.mime());
        assertTrue(prepped.height() <= 1800, "height=" + prepped.height());
        assertTrue(prepped.bytes().length <= 350_000, "bytes=" + prepped.bytes().length);

        byte[] tallSheet = VisualTools.composeContactSheet(List.of(
                new VisualTools.LabeledImage("mobile-tall", tall)), 1, 240, 180);
        assertEquals("image/png", VisualTools.sniffImageMime(tallSheet));
    }

    @Test
    void uiCritiqueEnforcesCheck0AndCallsVisionModelDirectly(@TempDir Path root) throws Exception {
        SavedModels.put("vis-local", "http://127.0.0.1:8212", "qwen3.8-27b", null, null, null, "local");
        SavedModels.putSees("vis-local", Boolean.TRUE);
        ModelRoles.set("vision", "vis-local");

        Path auditDir = root.resolve(".codezaiku/ui-audit");
        Files.createDirectories(auditDir);
        // Blank image should fail Check-0 evidence gate
        Files.write(auditDir.resolve("blank.png"), makePng(100, 100, Color.WHITE, Color.WHITE));

        AtomicInteger calls = new AtomicInteger();
        UiCritiqueTool tool = new UiCritiqueTool(root, new PathScope(root), (entry, sys, content) -> {
            calls.incrementAndGet();
            assertEquals("vis-local", entry.name());
            return "disposition: pass\nScore: 21/24\nNo P0 or P1 findings.";
        });

        String blankRes = tool.execute(J.createObjectNode().set("paths", J.createArrayNode().add(".codezaiku/ui-audit/blank.png")));
        assertTrue(blankRes.startsWith("disposition: recapture"), blankRes);
        assertEquals(0, calls.get(), "blank capture must fail Check-0 without calling vision model");

        // Real painted screenshots + reference mockup pass Check-0 and invoke vision model
        Files.write(auditDir.resolve("desktop-light.png"), makePng(200, 120, Color.WHITE, new Color(15, 23, 42)));
        Files.write(auditDir.resolve("desktop-dark.png"), makePng(200, 120, new Color(15, 23, 42), new Color(248, 250, 252)));
        Files.write(auditDir.resolve("mobile-light.png"), makePng(120, 200, Color.WHITE, new Color(30, 64, 175)));
        Files.write(root.resolve("mockup.png"), makePng(200, 120, Color.WHITE, new Color(15, 118, 110)));

        String okRes = tool.execute(J.createObjectNode()
                .put("reference_image", "mockup.png")
                .put("focus", "dark mode contrast"));
        assertTrue(okRes.startsWith("disposition: pass"), okRes);
        assertEquals(1, calls.get());
    }

    @Test
    void contactSheetAndReadDocumentAttachVisionImages(@TempDir Path root) throws Exception {
        Files.write(root.resolve("a.png"), makePng(160, 100, Color.WHITE, Color.BLUE));
        Files.write(root.resolve("b.png"), makePng(160, 100, Color.BLACK, Color.ORANGE));

        ContactSheetTool cs = new ContactSheetTool(new PathScope(root));
        ObjectNode csArgs = J.createObjectNode();
        ArrayNode paths = csArgs.putArray("paths");
        paths.add("a.png").add("b.png");
        String csOut = cs.execute(csArgs);
        assertTrue(csOut.contains("\"attached\" : true"), csOut);
        assertEquals(1, VisionAttachments.drain().size());

        // Create a real 1-page PDF in workspace and inspect via ReadDocumentTool
        Path pdf = root.resolve("figure.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 16);
                stream.newLineAtOffset(72, 700);
                stream.showText("Architecture Diagram Page 1");
                stream.endText();
            }
            doc.save(pdf.toFile());
        }

        ReadDocumentTool rd = new ReadDocumentTool(new PathScope(root));
        String rdOut = rd.execute(J.createObjectNode().put("path", "figure.pdf").put("start_page", 1).put("end_page", 1));
        assertTrue(rdOut.contains("Architecture Diagram Page 1"), rdOut);
        assertTrue(rdOut.contains("\"imagesAttached\" : 1"), rdOut);
        List<VisionAttachments.Attachment> pdfImgs = VisionAttachments.drain();
        assertEquals(1, pdfImgs.size());
        assertEquals("image/png", pdfImgs.get(0).mediaType());
    }

    @Test
    void remoteReadImagePullsAndAttachesRemoteContactSheet(@TempDir Path root) throws Exception {
        byte[] sample = makePng(100, 80, Color.DARK_GRAY, Color.CYAN);
        String b64 = Base64.getEncoder().encodeToString(sample);

        RemoteOutside.attach(root, "gpu-box");
        RemoteOutside.asker(root, new RemoteOutside.Asker() {
            @Override public String ask(String h, String k, String w, List<String> p, boolean m) { return null; }
            @Override public void liveOut(String h, String c) { }
        });
        RemoteOutside.runnerForTests((argv, stdin, timeout, live) -> {
            String script = stdin == null ? "" : new String(stdin, StandardCharsets.UTF_8);
            if (script.contains("uname -s")) return new RemoteOutside.RunResult(0, "Linux\n1\n", "", false);
            int idx = script.indexOf("__CZ_EXIT_");
            String nonce = "";
            if (idx >= 0) {
                int e = idx;
                while (e < script.length() && (Character.isLetterOrDigit(script.charAt(e)) || script.charAt(e) == '_')) e++;
                nonce = script.substring(idx, e);
            }
            return new RemoteOutside.RunResult(0, "CZ_IMG_B64_START\n" + b64 + "\nCZ_IMG_B64_END\n" + nonce + ":0\n", "", false);
        });

        RemoteReadImageTool tool = new RemoteReadImageTool(root);
        String res = tool.execute(J.createObjectNode().put("host", "gpu-box").put("path", "/tmp/qa_sheet.png"));
        assertTrue(res.contains("\"attached\" : true"), res);
        assertEquals(1, VisionAttachments.drain().size());

        // Also test SessionMedia loadUserFile
        Path localShot = root.resolve("shot.png");
        Files.write(localShot, sample);
        SessionMedia media = new SessionMedia();
        SessionMedia.Item item = media.loadUserFile(localShot, "shot.png");
        assertNotNull(item);
        assertEquals(item, media.get(item.token()));
    }
}
