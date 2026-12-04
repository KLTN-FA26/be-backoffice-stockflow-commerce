package com.stockflow.product.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Customization templates as other modules read them: the storefront's design studio (catalog), and a customer's
 * design, which is drawn on one template and checked against it (design). Read-only; templates are written through the
 * product module's own back-office API.
 */
public interface PrintConfigs {

    /**
     * The active template of every PUBLISHED variant of a product, by variant position - what a customer may start a
     * design on (kltn-docs 13 BR-14; 12 BR-02 and 01 §5, chốt lại 2026-12-04: only a
     * PUBLISHED variant of a PUBLISHED product starts a design). Empty for a product that is not CUSTOMIZABLE.
     */
    List<PrintConfig> activeOfProduct(UUID productId);

    /** The template {@code code} of the variant {@code sku}, active or not (a draft keeps its template - B39). */
    Optional<PrintConfig> ofVariant(String sku, String code);

    /** A template by id, active or not. */
    Optional<PrintConfig> byId(UUID templateId);

    /**
     * Whether a design drawn on this template can still be submitted (kltn-docs 12 BR-02, BR-05): its variant is
     * PUBLISHED and an ordinary one, not a customer's own, of a PUBLISHED CUSTOMIZABLE product. Whether the template
     * itself is still active does not matter: a draft keeps its template (B39).
     */
    boolean designable(UUID templateId);

    /**
     * The template a revision of an approved design is drawn on, when it may still be revised (kltn-docs 12 BR-02 as
     * the owner read it on 2026-12-04): the template active, its variant PUBLISHED or UNPUBLISHED, of a PUBLISHED or
     * UNPUBLISHED CUSTOMIZABLE product. Unpublishing stops new designs, submissions, approvals and customer SKUs, not a
     * customer's own work on what was approved: a revision is a draft, and submitting it asks {@link #designable}.
     * Empty for a DRAFT or OBSOLETE variant, a DRAFT or DISCONTINUED product, or an inactive template.
     */
    Optional<PrintConfig> revisable(UUID templateId);

    /** The fonts the design studio offers, in its order; a template's {@code allowedFontCodes} name only these. */
    default List<PrintFont> fonts() {
        return List.of(PrintFont.values());
    }
}
