package com.stockflow.catalog.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.text.Normalizer;
import java.util.Locale;
import java.util.UUID;

/**
 * A product's projection progress on the storefront. The product has no slug or SEO of its own: the storefront shows
 * its marked variants, each with its own (kltn-docs 13 chốt lại 2026-12-02, Q2).
 */
public record Listing(
        UUID productId,
        long revision,
        long projectedRevision,
        boolean enabled,
        boolean everPublished,
        String publishedTitle,
        String publishedDescription) {

    /** A storefront slug as typed, folded to {@code a-z0-9} words joined by "-"; {@code VALIDATION_FAILED} if empty. */
    public static String normalizeSlug(String input) {
        if (input == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        String value =
                Normalizer.normalize(
                                input.trim().toLowerCase(Locale.ROOT).replace('đ', 'd'),
                                Normalizer.Form.NFD)
                        .replaceAll("\\p{M}+", "")
                        .replaceAll("[^a-z0-9]+", "-")
                        .replaceAll("^-|-$", "");
        if (value.isBlank() || value.length() > 255)
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        return value;
    }

    /** A product never projected yet, read at {@code revision}. */
    public static Listing fresh(UUID productId, long revision) {
        return new Listing(productId, revision, -1, false, false, null, null);
    }
}
