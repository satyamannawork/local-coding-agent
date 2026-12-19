package dev.localagent.core;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Turns an attached or pasted file into {@link Attachment}s: images (screenshots) are scaled down for a
 * vision model, text and code files are kept as text, .docx gives its text plus its embedded images, and
 * .pdf gives its text (scanned PDFs are rendered to page images).
 */
public final class Attachments {
    public static final int MAX_FILE_BYTES = 25 * 1024 * 1024;
    /** Per attachment; the whole message is limited again in {@link Agent}. */
    static final int MAX_TEXT_CHARS = 40_000;
    static final int MAX_IMAGE_SIDE = 1568;
    static final int MAX_DOC_IMAGES = 8;
    static final int THUMB_HEIGHT = 72;

    private Attachments() {}

    /** Result of reading one file: what goes to the model, plus a short label and thumbnail for the chat. */
    public static final class Parsed {
        public final List<Attachment> parts = new ArrayList<>();
        public String summary = "";
        /** data: URL of a small preview image, or null. */
        public String thumb;
    }

    public static Parsed read(String name, byte[] bytes) throws IOException {
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException(name + " is larger than " + (MAX_FILE_BYTES / 1024 / 1024) + " MB.");
        }
        String lower = name.toLowerCase(Locale.ROOT);
        Parsed out = new Parsed();
        if (isImageName(lower) || looksLikeImage(bytes)) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null) {
                // a format ImageIO cannot decode (e.g. webp): pass it through unchanged
                out.parts.add(Attachment.image(name, Base64.getEncoder().encodeToString(bytes)));
            } else {
                out.parts.add(Attachment.image(name, encodeForModel(img)));
                out.thumb = thumbnail(img);
            }
            out.summary = "image";
            return out;
        }
        if (lower.endsWith(".docx")) {
            readDocx(name, bytes, out);
            return out;
        }
        if (lower.endsWith(".pdf")) {
            PdfReader.read(name, bytes, out);
            return out;
        }
        if (lower.endsWith(".pptx")) {
            readPptx(name, bytes, out);
            return out;
        }
        String text = decodeText(bytes);
        if (text == null) {
            throw new IOException(name + " is not a text file, image, .docx, .pptx or .pdf, so it cannot be read.");
        }
        out.parts.add(Attachment.text(name, cap(text)));
        out.summary = lineCount(text) + " lines";
        return out;
    }

    // ------------------------------------------------------------------ images

    static boolean isImageName(String lower) {
        return lower.matches(".*\\.(png|jpe?g|gif|bmp|webp)$");
    }

    private static boolean looksLikeImage(byte[] b) {
        return b.length > 8 && ((b[0] == (byte) 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G')
                || (b[0] == (byte) 0xFF && b[1] == (byte) 0xD8));
    }

    /** Scales so the long side is at most {@link #MAX_IMAGE_SIDE}; PNG for screenshots, JPEG if that is much smaller. */
    public static String encodeForModel(BufferedImage src) throws IOException {
        BufferedImage img = scale(src, MAX_IMAGE_SIDE);
        byte[] png = write(img, "png");
        if (png.length > 1_500_000) {
            byte[] jpg = jpeg(img, 0.85f);
            if (jpg.length < png.length) return Base64.getEncoder().encodeToString(jpg);
        }
        return Base64.getEncoder().encodeToString(png);
    }

    public static String thumbnail(BufferedImage src) {
        try {
            double f = (double) THUMB_HEIGHT / src.getHeight();
            int w = Math.max(1, (int) Math.round(src.getWidth() * Math.min(1.0, f)));
            int h = Math.max(1, (int) Math.round(src.getHeight() * Math.min(1.0, f)));
            BufferedImage t = resize(src, w, h);
            return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg(t, 0.8f));
        } catch (IOException e) {
            return null;
        }
    }

    private static BufferedImage scale(BufferedImage src, int maxSide) {
        int w = src.getWidth();
        int h = src.getHeight();
        double f = Math.min(1.0, (double) maxSide / Math.max(w, h));
        if (f >= 1.0 && src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        return resize(src, Math.max(1, (int) Math.round(w * f)), Math.max(1, (int) Math.round(h * f)));
    }

    private static BufferedImage resize(BufferedImage src, int w, int h) {
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setColor(java.awt.Color.WHITE); // transparent screenshots get a white background, not black
        g.fillRect(0, 0, w, h);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return dst;
    }

    private static byte[] write(BufferedImage img, String format) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, format, bos);
        return bos.toByteArray();
    }

    private static byte[] jpeg(BufferedImage img, float quality) throws IOException {
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        if (!it.hasNext()) return write(img, "jpeg");
        ImageWriter w = it.next();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
            w.setOutput(ios);
            ImageWriteParam p = w.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(quality);
            w.write(null, new IIOImage(img, null, null), p);
        } finally {
            w.dispose();
        }
        return bos.toByteArray();
    }

    /** Adds an embedded image (from a document) as a model image; skips what cannot be decoded. */
    static boolean addImage(Parsed out, String name, byte[] bytes) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null || img.getWidth() < 16 || img.getHeight() < 16) return false; // icons, bullets, emf/wmf
            out.parts.add(Attachment.image(name, encodeForModel(img)));
            if (out.thumb == null) out.thumb = thumbnail(img);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ text

    /** UTF-8 (or Latin-1) text, or null when the bytes look binary. */
    static String decodeText(byte[] bytes) {
        int n = Math.min(bytes.length, 8192);
        for (int i = 0; i < n; i++) if (bytes[i] == 0) return null;
        int start = bytes.length >= 3 && bytes[0] == (byte) 0xEF && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, start, bytes.length - start)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    static String cap(String text) {
        return text.length() > MAX_TEXT_CHARS
                ? text.substring(0, MAX_TEXT_CHARS) + "\n...(truncated: the attachment is longer than " + MAX_TEXT_CHARS + " characters)"
                : text;
    }

    static int lineCount(String s) {
        if (s.isEmpty()) return 0;
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return s.endsWith("\n") ? n - 1 : n;
    }

    // ------------------------------------------------------------------ office files

    private static Map<String, byte[]> unzip(byte[] bytes) throws IOException {
        Map<String, byte[]> entries = new HashMap<>();
        long total = 0;
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                byte[] data = zin.readNBytes(MAX_FILE_BYTES);
                total += data.length;
                if (total > 4L * MAX_FILE_BYTES) throw new IOException("The document is too large once unpacked.");
                entries.put(e.getName(), data);
            }
        }
        return entries;
    }

    static String xmlText(String xml) {
        String s = xml
                .replaceAll("</w:p>|</a:p>", "\n")
                .replaceAll("<w:tab/>|<w:tab [^>]*/>", "\t")
                .replaceAll("<w:br/>|<w:br [^>]*/>|<a:br/>", "\n")
                .replaceAll("<[^>]+>", "");
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
        return s.replaceAll("\n{3,}", "\n\n").trim();
    }

    private static final Pattern REL = Pattern.compile("<Relationship [^>]*?Id=\"([^\"]+)\"[^>]*?Target=\"([^\"]+)\"");
    private static final Pattern REL_REVERSED = Pattern.compile("<Relationship [^>]*?Target=\"([^\"]+)\"[^>]*?Id=\"([^\"]+)\"");
    private static final Pattern DRAWING = Pattern.compile("(?s)<w:drawing>.*?</w:drawing>|<w:pict>.*?</w:pict>");
    private static final Pattern EMBED = Pattern.compile("r:(?:embed|id)=\"([^\"]+)\"");

    private static Map<String, String> rels(Map<String, byte[]> zip, String relsPath) {
        Map<String, String> m = new HashMap<>();
        byte[] r = zip.get(relsPath);
        if (r == null) return m;
        String x = new String(r, StandardCharsets.UTF_8);
        Matcher a = REL.matcher(x);
        while (a.find()) m.put(a.group(1), a.group(2));
        Matcher b = REL_REVERSED.matcher(x);
        while (b.find()) m.putIfAbsent(b.group(2), b.group(1));
        return m;
    }

    private static void readDocx(String name, byte[] bytes, Parsed out) throws IOException {
        Map<String, byte[]> zip = unzip(bytes);
        byte[] docXml = zip.get("word/document.xml");
        if (docXml == null) throw new IOException(name + " does not look like a Word document.");
        Map<String, String> rels = rels(zip, "word/_rels/document.xml.rels");

        // Replace each picture with a marker, in document order, so the model knows where it was.
        String xml = new String(docXml, StandardCharsets.UTF_8);
        List<String> imageOrder = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        Matcher d = DRAWING.matcher(xml);
        int last = 0;
        while (d.find()) {
            sb.append(xml, last, d.start());
            Matcher e = EMBED.matcher(d.group());
            String marker = "";
            if (e.find() && rels.containsKey(e.group(1)) && imageOrder.size() < MAX_DOC_IMAGES) {
                String target = rels.get(e.group(1));
                String path = target.startsWith("/") ? target.substring(1) : "word/" + target;
                if (zip.containsKey(path)) {
                    imageOrder.add(path);
                    marker = "<w:t>[Image " + imageOrder.size() + "]</w:t>";
                }
            }
            sb.append(marker);
            last = d.end();
        }
        sb.append(xml, last, xml.length());
        String text = xmlText(sb.toString());

        int images = 0;
        for (int i = 0; i < imageOrder.size(); i++) {
            if (addImage(out, name + " - Image " + (i + 1), zip.get(imageOrder.get(i)))) images++;
        }
        out.parts.add(0, Attachment.text(name, cap(text)));
        out.summary = "document" + (images > 0 ? " + " + images + (images == 1 ? " image" : " images") : "");
    }

    private static void readPptx(String name, byte[] bytes, Parsed out) throws IOException {
        Map<String, byte[]> zip = unzip(bytes);
        TreeMap<Integer, String> slides = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : zip.entrySet()) {
            Matcher m = Pattern.compile("ppt/slides/slide(\\d+)\\.xml").matcher(e.getKey());
            if (m.matches()) slides.put(Integer.parseInt(m.group(1)), xmlText(new String(e.getValue(), StandardCharsets.UTF_8)));
        }
        if (slides.isEmpty()) throw new IOException(name + " does not look like a PowerPoint file.");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, String> s : slides.entrySet()) {
            sb.append("--- Slide ").append(s.getKey()).append(" ---\n").append(s.getValue()).append("\n\n");
        }
        out.parts.add(Attachment.text(name, cap(sb.toString().trim())));
        out.summary = slides.size() + " slides";
    }
}
