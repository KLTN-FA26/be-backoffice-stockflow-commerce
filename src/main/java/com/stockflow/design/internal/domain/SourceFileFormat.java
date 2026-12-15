package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * What a design's source file is (design and print plan 2026-12-12, task 4.3; KE-HOACH §10 V22): the vector original of
 * the customer's artwork, which the producer separates colours from. Recognised by its extension <b>and</b> its first
 * bytes together, and stored under the type this format assigns - never the browser's guess, which for these files is
 * unreliable: a CorelDRAW file arrives as {@code application/octet-stream} or with no type on most machines, an
 * Illustrator file as {@code application/postscript}, {@code application/pdf} or {@code application/illustrator}.
 * Stated again by {@code ck_design_source_file_type}.
 *
 * <p>The extension says what the customer means the file to be; the bytes say it can be that. A file whose bytes are of
 * another kind is refused rather than re-labelled: a PDF renamed {@code .cdr} would be saved by the producer as a
 * CorelDRAW file that does not open. The check is a signature, not a parse - the file is stored as it is, never
 * rendered, and only downloaded as an attachment.</p>
 */
public enum SourceFileFormat {

    /**
     * Adobe Illustrator: a PDF inside since CS (when saved PDF-compatible, and with a PDF header even when not),
     * PostScript before. One that is a PDF is inspected as a PDF when stored ({@code PdfContentPolicy}), under this type.
     */
    AI("ai", "application/illustrator"),
    PDF("pdf", "application/pdf"),
    /** Encapsulated PostScript: "%!PS-Adobe-n.n EPSF-n.n" on its first line, or the DOS EPS binary header. */
    EPS("eps", "application/postscript"),
    /** XML whose root element is {@code svg}, read here only far enough to find that element. */
    SVG("svg", "image/svg+xml"),
    /**
     * CorelDRAW: a RIFF container whose form type starts "CDR" up to X3, a ZIP container since X4. The ZIP signature
     * says only "some archive"; the stored upload is read further ({@code CorelDrawContainerPolicy}, common storage),
     * which refuses an archive without the drawing's own stream in it.
     */
    CDR("cdr", "application/vnd.corel-draw");

    /** How many first bytes {@link #of} reads: an SVG's root element may follow an XML declaration and comments. */
    public static final int HEAD_BYTES = 4096;

    private final String extension;
    private final String contentType;

    SourceFileFormat(String extension, String contentType) {
        this.extension = extension;
        this.contentType = contentType;
    }

    /** The type a file of this format is stored and served under. */
    public String contentType() {
        return contentType;
    }

    /**
     * The format of a file named {@code originalName} whose first bytes are {@code head} (up to {@link #HEAD_BYTES}).
     *
     * @throws BusinessException {@code UNSUPPORTED_MEDIA_TYPE} for an extension that is not a source file's, or bytes
     *                           that are not of the kind the extension names
     */
    public static SourceFileFormat of(String originalName, byte[] head) {
        SourceFileFormat format = byExtension(originalName);
        if (!format.matches(head == null ? new byte[0] : head)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                    "The file is named ." + format.extension + " but its contents are not a " + format + " file")
                    .localized("refusal.upload.contentMismatch");
        }
        return format;
    }

    private static SourceFileFormat byExtension(String originalName) {
        String name = originalName == null ? "" : originalName.strip();
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (SourceFileFormat format : values()) {
            if (format.extension.equals(extension)) {
                return format;
            }
        }
        throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "A source file is an .ai, .pdf, .eps, .svg or .cdr file")
                .localized("refusal.upload.type", "AI, PDF, EPS, SVG, CDR");
    }

    boolean matches(byte[] head) {
        return switch (this) {
            case PDF -> startsWith(head, "%PDF-");
            case AI -> startsWith(head, "%PDF-") || startsWith(head, "%!PS-Adobe");
            case EPS -> (startsWith(head, "%!PS-Adobe") && firstLine(head).contains("EPSF"))
                    || startsWith(head, 0xC5, 0xD0, 0xD3, 0xC6);
            case SVG -> isSvg(head);
            case CDR -> (startsWith(head, "RIFF") && head.length >= 11
                    && new String(head, 8, 3, StandardCharsets.US_ASCII).equalsIgnoreCase("CDR"))
                    || startsWith(head, 0x50, 0x4B, 0x03, 0x04);
        };
    }

    /**
     * Markup first (after an optional UTF-8 byte order mark and white space), and an {@code <svg} element within the
     * bytes read - after any XML declaration, comment or doctype. A file whose root is something else, or that is not
     * markup at all, is not an SVG.
     */
    private static boolean isSvg(byte[] head) {
        int start = startsWith(head, 0xEF, 0xBB, 0xBF) ? 3 : 0;
        String text = new String(head, start, head.length - start, StandardCharsets.UTF_8).stripLeading();
        if (!text.startsWith("<")) {
            return false;
        }
        int root = text.indexOf("<svg");
        return root >= 0 && root + 4 < text.length()
                && (Character.isWhitespace(text.charAt(root + 4)) || text.charAt(root + 4) == '>');
    }

    private static String firstLine(byte[] head) {
        int end = 0;
        while (end < head.length && head[end] != '\n' && head[end] != '\r') {
            end++;
        }
        return new String(head, 0, end, StandardCharsets.US_ASCII);
    }

    private static boolean startsWith(byte[] head, String ascii) {
        byte[] signature = ascii.getBytes(StandardCharsets.US_ASCII);
        return head.length >= signature.length && Arrays.equals(head, 0, signature.length, signature, 0,
                signature.length);
    }

    private static boolean startsWith(byte[] head, int... signature) {
        if (head.length < signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((head[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }
}
