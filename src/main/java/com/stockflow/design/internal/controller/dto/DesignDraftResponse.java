package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A design. {@code version} is the optimistic-lock token every write must echo back (kltn-docs 12 BR-11).
 * {@code sku} and {@code templateCode} say what the design is drawn on - both are absent for
 * a design staff started before customers designed; {@code previewArtifactId} is the current customer preview, the same
 * as {@code currentArtifactId}; {@code reviewedBy} and {@code reviewedAt} the Production Coordinator's last decision,
 * {@code reviewNotes} their reason when they returned it; {@code updatedAt} is when the design or its layout last changed;
 * {@code projectId} the design project it is in, if any (kltn-docs 12 §4.9). {@code previewUrl} shows the current customer
 * preview inline (a short-lived signed link, absent while there is none), so a list or a project draws its thumbnails
 * without a download link - an existence check and an export audit row - per design; {@code variantName} is the
 * variant's name, or its SKU when it has none to show; {@code productName} names the product even once it is no
 * longer published. {@code customerSku} is the customer's own SKU, issued when the design is approved and absent
 * before; {@code customerName} names the customer. A list of approved designs, the review queue and the answer to an
 * approval show them without a snapshot read per design, which only the owner may make. {@code unitsPerCarton} (R5-13)
 * is how many pieces one carton of it holds - the carton of the variant it is drawn on, which the customer's SKU an
 * approval issues is packed in too (owner decision Q1) - so a quote request can say "1 carton = N pieces"; null while
 * the variant has no single carton unit, or the design is on no variant. {@code projectName} and {@code projectStatus}
 * ({@code ACTIVE}, {@code ARCHIVED}) name the design project it is in, read for the whole page, so the studio does not
 * read every project to label its designs; null when it is in none. {@code reviewedByName} is who {@code reviewedBy} is
 * (full name, else username), so a returned or approved design says who decided it; null before a decision, or when
 * the account is gone. {@code variantSlug} is the storefront page of the variant it is drawn on (kltn-docs 13 chốt lại
 * 2026-12-02); the product has no page of its own. {@code print} is how it prints - the method and layout chosen, what
 * the machine counted at submission, the method's limit and policy - null before a method is chosen (design-3d-print
 * plan §4.3); {@code lastReturn} is what the latest return said, by Sales or the coordinator, with the issues and a
 * suggested print method, only while it is a draft returned for changes (plan §11.3).
 */
public record DesignDraftResponse(UUID id, UUID customerId, UUID productId, UUID ownerUserId, String name,
                                  String spec, String status, UUID currentArtifactId, UUID reviewedBy,
                                  String reviewNotes, long version, UUID parentSnapshotId,
                                  String sku, String templateCode, Instant reviewRequestedAt, Instant reviewedAt,
                                  Instant updatedAt, UUID previewArtifactId, UUID projectId, String previewUrl,
                                  String variantName, String productName, String customerSku,
                                  String customerName, Integer unitsPerCarton, String projectName,
                                  String projectStatus, String reviewedByName,
                                  String variantSlug, Print print, LastReturn lastReturn) {

    /**
     * How the design prints: {@code countedColours} and {@code reviewFlags} ({@code [{rule, surfaceCode, elementId,
     * estimated, limit}]}) as counted at submission, absent before; {@code maxColours} and {@code overLimitPolicy}
     * ({@code REVIEW}, {@code BLOCK}) of the method as it is now, absent when it is no longer offered.
     * {@code confirmed}: once APPROVED, what the snapshot froze (owner item 8); absent before. {@code artworkForm}: how a
     * tapered cup's wall is laid out in the print file under the method ({@code RECT_MEDIAN}, {@code FLAT_DEVELOPED},
     * owner decision N1); absent for a bag, a box, a straight cup or a method no longer offered. {@code modelKind}: the
     * kind of product the design is on ({@code parametric-box}), which decides the faces a layout prints.
     */
    public record Print(String methodCode, String methodName, String layout, Integer countedColours,
                        List<Map<String, Object>> reviewFlags, Integer maxColours, String overLimitPolicy,
                        ConfirmedPrint confirmed, String artworkForm, String modelKind) {
    }

    /**
     * What an approved design is printed with, as its snapshot froze it: the method and its name at approval, the
     * layout, the colours and plates the coordinator confirmed, why it was approved over the limit (absent within it)
     * and the fingerprint of the rule its print file was drawn under (absent when the file recorded none).
     */
    public record ConfirmedPrint(String methodCode, String methodName, String layout, int colourCount,
                                 int plateCount, String overLimitReason, String ruleFingerprint) {
    }

    /**
     * The latest return: {@code decision} {@code SALES_RETURNED} or {@code RETURNED}, the note, who and when, the
     * issues in order, and the suggested print method and layout, both or neither.
     */
    public record LastReturn(String decision, String notes, UUID returnedBy, Instant returnedAt, List<Issue> issues,
                             String suggestedPrintMethodCode, String suggestedPrintLayout) {
    }

    /** One thing to fix: the rule, the print area and element (absent for the whole design), a note. */
    public record Issue(String rule, String surfaceCode, String elementId, String note) {
    }
}
