package dev.localagent.core;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import java.awt.image.BufferedImage;
import java.io.IOException;

/** PDF attachments: the text layer, or page images when the PDF is a scan with (almost) no text. */
final class PdfReader {
    static final int MAX_PAGES_RENDERED = 4;
    static final float RENDER_DPI = 110f;

    private PdfReader() {}

    static void read(String name, byte[] bytes, Attachments.Parsed out) throws IOException {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int pages = doc.getNumberOfPages();
            String text = new PDFTextStripper().getText(doc).trim();
            PDFRenderer renderer = new PDFRenderer(doc);
            BufferedImage first = pages > 0 ? renderer.renderImageWithDPI(0, 40f, ImageType.RGB) : null;
            if (first != null) out.thumb = Attachments.thumbnail(first);

            boolean scanned = text.length() < 40L * Math.max(1, pages);
            if (!scanned) {
                out.parts.add(Attachment.text(name, Attachments.cap(text)));
                out.summary = pages + (pages == 1 ? " page" : " pages");
                return;
            }
            // little or no text layer: let the vision model read the pages
            int n = Math.min(pages, MAX_PAGES_RENDERED);
            for (int i = 0; i < n; i++) {
                BufferedImage img = renderer.renderImageWithDPI(i, RENDER_DPI, ImageType.RGB);
                out.parts.add(Attachment.image(name + " - page " + (i + 1), Attachments.encodeForModel(img)));
            }
            if (!text.isEmpty()) out.parts.add(0, Attachment.text(name, Attachments.cap(text)));
            out.summary = "scanned PDF, " + n + (n == 1 ? " page" : " pages") + " as images"
                    + (pages > n ? " (of " + pages + ")" : "");
        } catch (IOException e) {
            throw new IOException("Could not read " + name + " as a PDF: " + e.getMessage(), e);
        }
    }
}
