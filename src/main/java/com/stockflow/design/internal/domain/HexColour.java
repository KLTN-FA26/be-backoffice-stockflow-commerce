package com.stockflow.design.internal.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * An opaque sRGB colour as the image analysis and the ink comparison handle it. Distances are plain Euclidean in RGB:
 * coarse next to the studio's CIEDE2000, which is why every tolerance built on it is generous.
 */
record HexColour(int r, int g, int b) {

    HexColour {
        if ((r | g | b) < 0 || r > 255 || g > 255 || b > 255) {
            throw new IllegalArgumentException("A channel is 0..255");
        }
    }

    static HexColour ofRgb(int rgb) {
        return new HexColour((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
    }

    /** {@code #RGB} or {@code #RRGGBB}, any case, with or without the {@code #}; anything else is empty. */
    static Optional<HexColour> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String hex = value.trim();
        if (hex.startsWith("#")) {
            hex = hex.substring(1);
        }
        if (hex.length() == 3) {
            hex = "" + hex.charAt(0) + hex.charAt(0) + hex.charAt(1) + hex.charAt(1) + hex.charAt(2) + hex.charAt(2);
        }
        if (hex.length() != 6) {
            return Optional.empty();
        }
        for (int i = 0; i < 6; i++) {
            if (Character.digit(hex.charAt(i), 16) < 0) {
                return Optional.empty();
            }
        }
        return Optional.of(ofRgb(Integer.parseInt(hex, 16)));
    }

    double distance(HexColour other) {
        return distance(r, g, b, other.r, other.g, other.b);
    }

    static double distance(double r1, double g1, double b1, double r2, double g2, double b2) {
        double dr = r1 - r2;
        double dg = g1 - g2;
        double db = b1 - b2;
        return Math.sqrt(dr * dr + dg * dg + db * db);
    }

    /** Light and nearly grey: what reads as white on paper, and is a white ink on a clear or brown material. */
    boolean nearWhite() {
        return nearWhite(r, g, b);
    }

    static boolean nearWhite(int r, int g, int b) {
        int min = Math.min(r, Math.min(g, b));
        int max = Math.max(r, Math.max(g, b));
        return min >= 235 && max - min <= 20;
    }

    /**
     * Dark and nearly grey: what the eye calls black. Design programs write the black ink many ways (#000000, #231F20,
     * #1D1D1B), further apart than two shades of one ink are, and the press prints them all with its one black.
     */
    boolean nearBlack() {
        int min = Math.min(r, Math.min(g, b));
        int max = Math.max(r, Math.max(g, b));
        return max <= 48 && max - min <= 16;
    }

    String hex() {
        return String.format(Locale.ROOT, "#%02X%02X%02X", r, g, b);
    }
}
