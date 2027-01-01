package org.codezaiku.ui;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;

/**
 * Pure-Java visual utilities: pixel-level before/after UI diffing and labeled contact-sheet
 * composition for multimodal visual QA (UI screenshots, ML training frames, plots, and diagrams)
 * with zero external Python or Node dependencies.
 */
public final class VisualTools {

    private VisualTools() { }

    /** One labeled image tile for {@link #composeContactSheet}. */
    public record LabeledImage(String label, byte[] bytes) { }

    /** Vision-ready image payload returned by {@link #prepareForVision}. */
    public record PreparedImage(String mime, byte[] bytes, int width, int height, boolean cropped, boolean compressed) { }

    /** Result of comparing two UI screenshots pixel-by-pixel. */
    public record DiffResult(
            int width,
            int height,
            int changedPixels,
            int totalPixels,
            double changedPercent,
            int[] changedBbox,
            byte[] diffPng
    ) { }

    /** Sniffs PNG, JPEG, WebP, or GIF from magic bytes (never trusts extensions alone). */
    public static String sniffImageMime(byte[] bytes) {
        if (bytes == null || bytes.length < 12) return null;
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "image/png";
        }
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "image/gif";
        }
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    /**
     * Compares two images pixel-by-pixel and produces a highlighted diff PNG where unchanged areas
     * are dimmed grayscale and changed pixels are highlighted in coral red, with a bounding box
     * around the changed region.
     */
    public static DiffResult diffPng(byte[] beforeBytes, byte[] afterBytes) throws IOException {
        BufferedImage before = ImageIO.read(new ByteArrayInputStream(beforeBytes));
        BufferedImage after = ImageIO.read(new ByteArrayInputStream(afterBytes));
        if (before == null || after == null) {
            throw new IOException("Could not decode before/after PNG images.");
        }
        int w = Math.max(before.getWidth(), after.getWidth());
        int h = Math.max(before.getHeight(), after.getHeight());
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);

        int changed = 0;
        int minX = w, minY = h, maxX = -1, maxY = -1;
        int threshold = 14; // per-channel delta threshold suppressing sub-pixel antialiasing noise

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean inBefore = x < before.getWidth() && y < before.getHeight();
                boolean inAfter = x < after.getWidth() && y < after.getHeight();
                if (!inBefore || !inAfter) {
                    changed++;
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                    out.setRGB(x, y, 0xE05A47);
                    continue;
                }
                int rgb1 = before.getRGB(x, y);
                int rgb2 = after.getRGB(x, y);
                int dr = Math.abs(((rgb1 >> 16) & 0xFF) - ((rgb2 >> 16) & 0xFF));
                int dg = Math.abs(((rgb1 >> 8) & 0xFF) - ((rgb2 >> 8) & 0xFF));
                int db = Math.abs((rgb1 & 0xFF) - (rgb2 & 0xFF));
                if (dr > threshold || dg > threshold || db > threshold) {
                    changed++;
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                    out.setRGB(x, y, 0xE05A47);
                } else {
                    int r = (rgb2 >> 16) & 0xFF;
                    int g = (rgb2 >> 8) & 0xFF;
                    int b = rgb2 & 0xFF;
                    int gray = ((r * 30 + g * 59 + b * 11) / 100) / 2 + 24;
                    out.setRGB(x, y, (gray << 16) | (gray << 8) | gray);
                }
            }
        }

        int[] bbox = changed > 0 ? new int[] {minX, minY, maxX - minX + 1, maxY - minY + 1} : new int[] {0, 0, 0, 0};
        if (changed > 0) {
            Graphics2D g2 = out.createGraphics();
            g2.setColor(new Color(255, 200, 60));
            g2.drawRect(minX, minY, Math.max(1, maxX - minX), Math.max(1, maxY - minY));
            g2.dispose();
        }
        int total = Math.max(1, w * h);
        double pct = (changed * 100.0) / total;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(out, "png", baos);
        return new DiffResult(w, h, changed, total, pct, bbox, baos.toByteArray());
    }

    /**
     * Composes 1–16 labeled images into a single crisp dark-framed contact sheet PNG so a
     * multimodal vision model can inspect many screenshots, training frames, or plots in one turn.
     */
    public static byte[] composeContactSheet(List<LabeledImage> items, int cols, int tileWidth, int tileHeight) throws IOException {
        if (items == null || items.isEmpty()) throw new IllegalArgumentException("At least one image is required.");
        int n = Math.min(16, items.size());
        int c = Math.max(1, Math.min(4, cols <= 0 ? (n <= 2 ? n : (n <= 4 ? 2 : (n <= 9 ? 3 : 4))) : cols));
        int rows = (n + c - 1) / c;
        int tw = Math.max(160, Math.min(640, tileWidth <= 0 ? 360 : tileWidth));
        int th = Math.max(120, Math.min(480, tileHeight <= 0 ? 240 : tileHeight));
        int pad = 10;
        int headerH = 26;
        int cellW = tw + pad * 2;
        int cellH = th + headerH + pad * 2;

        BufferedImage sheet = new BufferedImage(c * cellW + pad, rows * cellH + pad, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(18, 22, 29));
        g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        FontMetrics fm = g.getFontMetrics();

        for (int i = 0; i < n; i++) {
            int col = i % c;
            int row = i / c;
            int x0 = pad + col * cellW;
            int y0 = pad + row * cellH;
            g.setColor(new Color(30, 36, 48));
            g.fillRect(x0, y0, tw + pad, th + headerH + pad);
            g.setColor(new Color(55, 65, 81));
            g.drawRect(x0, y0, tw + pad - 1, th + headerH + pad - 1);

            LabeledImage item = items.get(i);
            String label = item.label() == null || item.label().isBlank() ? "#" + (i + 1) : item.label();
            while (label.length() > 6 && fm.stringWidth(label) > tw) {
                label = label.substring(0, label.length() - 2) + "…";
            }
            g.setColor(new Color(241, 245, 249));
            g.drawString(label, x0 + 6, y0 + 18);

            BufferedImage img = ImageIO.read(new ByteArrayInputStream(item.bytes()));
            int boxX = x0 + pad / 2;
            int boxY = y0 + headerH;
            if (img != null) {
                // Full-page captures of tall dashboards (e.g. 390x16000 mobile) shrink into illegible
                // vertical hairlines if scaled whole; crop to the top viewport region before scaling.
                BufferedImage tileSrc = img;
                boolean tallCropped = false;
                if (img.getHeight() > Math.round(img.getWidth() * 2.2)) {
                    int cropH = Math.min(img.getHeight(), Math.max(img.getWidth(), (int) Math.round(img.getWidth() * 1.5)));
                    tileSrc = img.getSubimage(0, 0, img.getWidth(), cropH);
                    tallCropped = true;
                }
                double sx = (double) tw / tileSrc.getWidth();
                double sy = (double) th / tileSrc.getHeight();
                double scale = Math.min(sx, sy);
                int dw = Math.max(1, (int) Math.round(tileSrc.getWidth() * scale));
                int dh = Math.max(1, (int) Math.round(tileSrc.getHeight() * scale));
                int dx = boxX + (tw - dw) / 2;
                int dy = boxY + (th - dh) / 2;
                g.setColor(new Color(12, 15, 20));
                g.fillRect(boxX, boxY, tw, th);
                g.drawImage(tileSrc, dx, dy, dw, dh, null);
                if (tallCropped) {
                    g.setColor(new Color(15, 23, 42, 210));
                    g.fillRect(boxX + 4, boxY + th - 18, 92, 15);
                    g.setColor(new Color(226, 232, 240));
                    g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
                    g.drawString("top viewport", boxX + 9, boxY + th - 7);
                    g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
                }
            } else {
                g.setColor(new Color(224, 101, 79));
                g.drawString("(unreadable image)", boxX + 8, boxY + th / 2);
            }
        }
        g.dispose();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(sheet, "png", baos);
        return baos.toByteArray();
    }

    /**
     * Bounds oversized or ultra-tall screenshots (such as 390x16000 full-page mobile PNGs that trigger
     * upstream provider {@code 413 body_too_large} errors) before sending them to a vision model.
     * Crops ultra-tall aspect ratios to the top primary viewport, downscales to {@code maxWidth x maxHeight},
     * and JPEG-compresses when raw bytes exceed {@code targetMaxBytes}.
     */
    public static PreparedImage prepareForVision(byte[] rawBytes, String origMime,
                                                 int maxWidth, int maxHeight, int targetMaxBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return new PreparedImage(origMime, rawBytes, 0, 0, false, false);
        }
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(rawBytes));
        } catch (IOException e) {
            return new PreparedImage(origMime, rawBytes, 0, 0, false, false);
        }
        if (img == null) {
            return new PreparedImage(origMime, rawBytes, 0, 0, false, false);
        }
        int w = img.getWidth();
        int h = img.getHeight();
        boolean cropped = false;
        BufferedImage work = img;
        if (h > Math.round(w * 2.5)) {
            int cropH = Math.min(h, Math.max(maxHeight, (int) Math.round(w * 2.2)));
            work = img.getSubimage(0, 0, w, cropH);
            h = cropH;
            cropped = true;
        }
        boolean needsResize = w > maxWidth || h > maxHeight;
        if (!cropped && !needsResize && rawBytes.length <= targetMaxBytes) {
            return new PreparedImage(origMime, rawBytes, w, h, false, false);
        }
        double scale = Math.min(1.0, Math.min((double) maxWidth / w, (double) maxHeight / h));
        int outW = Math.max(1, (int) Math.round(w * scale));
        int outH = Math.max(1, (int) Math.round(h * scale));
        BufferedImage rgb = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, outW, outH);
        g.drawImage(work, 0, 0, outW, outH, null);
        g.dispose();

        try {
            byte[] jpeg = encodeJpeg(rgb, 0.84f);
            if (jpeg.length > targetMaxBytes) {
                jpeg = encodeJpeg(rgb, 0.70f);
            }
            if (jpeg.length > 0 && (cropped || needsResize || jpeg.length < rawBytes.length)) {
                return new PreparedImage("image/jpeg", jpeg, outW, outH, cropped, true);
            }
        } catch (IOException ignored) { }
        return new PreparedImage(origMime, rawBytes, w, h, false, false);
    }

    private static byte[] encodeJpeg(BufferedImage rgb, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(rgb, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }
}
