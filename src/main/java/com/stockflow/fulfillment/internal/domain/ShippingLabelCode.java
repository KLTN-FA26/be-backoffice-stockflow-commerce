package com.stockflow.fulfillment.internal.domain;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The code a carton's shipping label carries as its barcode and QR: {@code <label_code>-V<label_version>}, for example
 * {@code SO-20261126-000001-C3-V2} (owner decisions LC-MA, LC-REPRINT, 2026-12-02; kltn-docs 08 §4.3). One place splits it
 * and builds it, for the check station and for loading.
 *
 * <p>A code without the {@code -V<n>} part is read as the latest version of that label (owner decision LC-Q5): the
 * parts the loader may type by hand are forgiving, and a label that was printed again has voided the old one by its
 * version, which the barcode always carries.</p>
 */
public final class ShippingLabelCode {

    private static final Pattern VERSIONED = Pattern.compile("^(.+-C\\d+)-V(\\d+)$", Pattern.CASE_INSENSITIVE);

    /** @param version null when the scanned text carried none: the latest version is meant */
    public record Parsed(String labelCode, Integer version) { }

    private ShippingLabelCode() {
    }

    /** {@code labelCode-V<version>}. */
    public static String format(String labelCode, int version) {
        return labelCode + "-V" + version;
    }

    /** The scanned text split into label code (upper case) and version; a text of another shape is kept whole, no version. */
    public static Parsed parse(String scanned) {
        String text = scanned == null ? "" : scanned.trim();
        Matcher matcher = VERSIONED.matcher(text);
        if (matcher.matches()) {
            try {
                return new Parsed(matcher.group(1).toUpperCase(Locale.ROOT), Integer.parseInt(matcher.group(2)));
            } catch (NumberFormatException tooBig) {
                return new Parsed(text.toUpperCase(Locale.ROOT), null);
            }
        }
        return new Parsed(text.toUpperCase(Locale.ROOT), null);
    }

    /** The barcode of a label that was issued, or empty for version 0 (no label yet). */
    public static Optional<String> barcode(String labelCode, int version) {
        return version > 0 ? Optional.of(format(labelCode, version)) : Optional.empty();
    }
}
