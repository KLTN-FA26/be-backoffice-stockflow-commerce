package com.stockflow.product.api;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One way a customer may print on one customization template: a print method in a layout, with the rule in force for
 * it once the three tiers are merged (design-3d-print plan §3.2; data design d). The one answer every reader takes -
 * the studio, the server-side check, the review screen, the production order - so nobody merges the tiers again.
 * Enumerations are their names, as {@link PrintConfig#printColor} is.
 *
 * <p>Every millimetre or point value has scale 2, as {@code numeric(n,2)} stores it. The fields in
 * {@code fingerprint} are the ones that decide whether a design prints; the names, the note, the product type and the
 * sources are not in it (data design d).</p>
 *
 * @param templateId         the template the option is for (not the variant: a variant has several templates)
 * @param printMethodId      the print method
 * @param methodCode         the method's code, which a layout document and a frozen snapshot name
 * @param methodName         what the customer is shown
 * @param customerNote       the method's short note for the customer, or null
 * @param printLayout        {@code ONE_SIDE}, {@code TWO_SIDES} or {@code FULL_WRAP}
 * @param inkMode            {@code SPOT}, {@code PROCESS} or {@code PROCESS_SPOT}
 * @param maxColours         the colours one design may use: exception, else matrix cell, else method; 1 on a
 *                           {@code BLACK_ONLY} template
 * @param whiteInk           whether white ink may be used; false on a {@code BLACK_ONLY} template
 * @param toneMode           {@code SOLID}, {@code TINT} or {@code PHOTO}
 * @param overLimitPolicy    {@code BLOCK} or {@code REVIEW}
 * @param taperedCupArtwork  {@code FLAT_DEVELOPED} or {@code RECT_MEDIAN}
 * @param frameWidthMm       a cup on one or two sides: the width of each frame; else null
 * @param frameHeightMm      a cup: the frame height as declared (null = the printable band's height); else null
 * @param seamMode           a cup all round: {@code GAP}, {@code OVERLAP} or {@code GLUE}; else null
 * @param seamGapMm          with the seam: its width
 * @param safeTopMm          the safe margins and the bleed; 0 = none
 * @param printProductTypeId the print product type the template belongs to, or null when only a variant exception
 *                           switched the option on
 * @param productTypeCode    that type's code, or null
 * @param productTypeName    that type's name, or null
 * @param sources            where each value came from, by field name: {@code METHOD}, {@code MATRIX},
 *                           {@code EXCEPTION} or {@code TEMPLATE}; {@code allowed} says which tier switched the option
 *                           on. A cell value no tier states is absent (a margin is then 0, a frame none)
 * @param fingerprint        the rule's SHA-256 (64 lower-case hex digits) over the canonical string of
 *                           {@code print-rule/1}: equal exactly when every field that decides printability is equal
 * @param minOrderQuantity   the method's minimum order quantity in pieces, or null when it declares none. Shown, never
 *                           priced or enforced, and not in {@code fingerprint}: changing it outdates no design
 * @param leadTimeDays       the method's lead time in working days, or null; shown only, not in {@code fingerprint}
 */
public record PrintOption(UUID templateId, UUID printMethodId, String methodCode, String methodName,
                          String customerNote, String printLayout, String inkMode, int maxColours, boolean whiteInk,
                          boolean whiteCounts, boolean whiteUnderbase, String toneMode, BigDecimal minLineMm,
                          BigDecimal minTextPt, BigDecimal minReverseLineMm, BigDecimal minReverseTextPt,
                          boolean specialInks, String overLimitPolicy, String taperedCupArtwork,
                          BigDecimal frameWidthMm, BigDecimal frameHeightMm, String seamMode, BigDecimal seamGapMm,
                          BigDecimal safeTopMm, BigDecimal safeBottomMm, BigDecimal safeSideMm, BigDecimal bleedMm,
                          UUID printProductTypeId, String productTypeCode, String productTypeName,
                          Map<String, String> sources, String fingerprint, Integer minOrderQuantity,
                          Integer leadTimeDays) {

    public PrintOption {
        sources = sources == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sources));
    }

    /** An option of a method that declares neither a minimum order quantity nor a lead time. */
    @SuppressWarnings("java:S107") // one argument per field of the rule
    public PrintOption(UUID templateId, UUID printMethodId, String methodCode, String methodName,
                       String customerNote, String printLayout, String inkMode, int maxColours, boolean whiteInk,
                       boolean whiteCounts, boolean whiteUnderbase, String toneMode, BigDecimal minLineMm,
                       BigDecimal minTextPt, BigDecimal minReverseLineMm, BigDecimal minReverseTextPt,
                       boolean specialInks, String overLimitPolicy, String taperedCupArtwork,
                       BigDecimal frameWidthMm, BigDecimal frameHeightMm, String seamMode, BigDecimal seamGapMm,
                       BigDecimal safeTopMm, BigDecimal safeBottomMm, BigDecimal safeSideMm, BigDecimal bleedMm,
                       UUID printProductTypeId, String productTypeCode, String productTypeName,
                       Map<String, String> sources, String fingerprint) {
        this(templateId, printMethodId, methodCode, methodName, customerNote, printLayout, inkMode, maxColours,
                whiteInk, whiteCounts, whiteUnderbase, toneMode, minLineMm, minTextPt, minReverseLineMm,
                minReverseTextPt, specialInks, overLimitPolicy, taperedCupArtwork, frameWidthMm, frameHeightMm,
                seamMode, seamGapMm, safeTopMm, safeBottomMm, safeSideMm, bleedMm, printProductTypeId,
                productTypeCode, productTypeName, sources, fingerprint, null, null);
    }

    /** Whether this is the option of {@code methodCode} in {@code printLayout}. */
    public boolean isOf(String methodCode, String printLayout) {
        return this.methodCode.equals(methodCode) && this.printLayout.equals(printLayout);
    }
}
