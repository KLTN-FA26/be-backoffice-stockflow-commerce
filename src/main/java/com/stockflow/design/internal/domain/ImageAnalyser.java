package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Measures a design image coarsely from its bytes (KE-HOACH §10.1 V5, task 2.5): the server's own reading of what the
 * studio declares, so a reviewer is pointed at the images where the two disagree. No state, deterministic.
 *
 * <p>The format is sniffed from the content - a PNG, JPEG or WebP signature, or markup whose root is {@code <svg>} - never
 * taken from a declared content type, which the client chose. PNG, JPEG and WebP go to {@link RasterAnalysis} (the
 * WebP decoder is TwelveMonkeys' ImageIO plugin), SVG to {@link SvgColours}; anything else is
 * {@link UnsureReason#UNSUPPORTED_FORMAT}. Input beyond {@value #MAX_BYTES} bytes (the design-image upload limit), or an
 * SVG beyond {@value #MAX_SVG_BYTES}, is not read at all.</p>
 */
public final class ImageAnalyser {

    /** As {@code FileCategory.DESIGN_ASSET}'s limit: no stored design image is larger. */
    public static final int MAX_BYTES = 50 * 1024 * 1024;
    /** An SVG is parsed into a DOM, so it gets a tighter bound than a raster decoded subsampled. */
    public static final int MAX_SVG_BYTES = 5 * 1024 * 1024;

    private static final int SNIFF_BYTES = 1024;

    private ImageAnalyser() {
    }

    /** Never throws on the bytes: an odd input is an {@link ImageAnalysis.Outcome#UNSURE} analysis saying why. */
    public static ImageAnalysis analyse(byte[] content) {
        if (content == null || content.length == 0) {
            return ImageAnalysis.unsure(Format.OTHER, UnsureReason.UNREADABLE);
        }
        Format format = sniff(content);
        if (content.length > MAX_BYTES || (format == Format.SVG && content.length > MAX_SVG_BYTES)) {
            return ImageAnalysis.unsure(format, UnsureReason.TOO_LARGE);
        }
        return switch (format) {
            case PNG, JPEG, WEBP -> RasterAnalysis.analyse(content, format);
            case SVG -> SvgColours.analyse(content);
            case OTHER -> ImageAnalysis.unsure(format, UnsureReason.UNSUPPORTED_FORMAT);
        };
    }

    static Format sniff(byte[] content) {
        if (content.length >= 8 && (content[0] & 0xFF) == 0x89 && content[1] == 'P' && content[2] == 'N'
                && content[3] == 'G' && content[4] == 0x0D && content[5] == 0x0A && content[6] == 0x1A
                && content[7] == 0x0A) {
            return Format.PNG;
        }
        if (content.length >= 3 && (content[0] & 0xFF) == 0xFF && (content[1] & 0xFF) == 0xD8
                && (content[2] & 0xFF) == 0xFF) {
            return Format.JPEG;
        }
        if (content.length >= 12 && content[0] == 'R' && content[1] == 'I' && content[2] == 'F' && content[3] == 'F'
                && content[8] == 'W' && content[9] == 'E' && content[10] == 'B' && content[11] == 'P') {
            return Format.WEBP;
        }
        String head = new String(content, 0, Math.min(content.length, SNIFF_BYTES), StandardCharsets.UTF_8)
                .replace("﻿", "").stripLeading().toLowerCase(Locale.ROOT);
        if (head.startsWith("<") && head.contains("<svg")) {
            return Format.SVG;
        }
        return Format.OTHER;
    }
}
