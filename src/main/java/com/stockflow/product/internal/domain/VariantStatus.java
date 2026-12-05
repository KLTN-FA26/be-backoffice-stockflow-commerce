package com.stockflow.product.internal.domain;

/**
 * Lifecycle of a catalogue variant (kltn-docs 01 §5.2, chốt lại 2026-12-04, vòng đời mới; {@code ck_variants_status}).
 *
 * <pre>
 *   DRAFT ──publish──▶ PUBLISHED ◀──publish── UNPUBLISHED
 *     │                   │  └───unpublish──▶   │
 *     └──────────────obsolete──────────────────┴──▶ OBSOLETE
 * </pre>
 *
 * <p>{@code PUBLISHED} replaces both {@code ACTIVE} and the storefront "mark" of 2026-12-02 (13 BR-19): only a
 * published variant of a published product is on the storefront, may start a design, have a design on it submitted
 * or approved, and have a customer's SKU drawn on it. {@code UNPUBLISHED} replaces {@code BLOCKED} and "taken off the
 * storefront", and carries why ({@link VariantUnpublishedCause}). A variant never goes back to {@code DRAFT}: its SKU
 * and axis values are frozen from its first publication. {@code OBSOLETE} is terminal — the SKU stays for the
 * cartons, prices and designs that name it.</p>
 */
public enum VariantStatus {
    DRAFT,
    PUBLISHED,
    UNPUBLISHED,
    OBSOLETE;

    public boolean canTransitionTo(VariantStatus target) {
        return switch (this) {
            case DRAFT -> target == PUBLISHED || target == OBSOLETE;
            case PUBLISHED -> target == UNPUBLISHED || target == OBSOLETE;
            case UNPUBLISHED -> target == PUBLISHED || target == OBSOLETE;
            case OBSOLETE -> false;
        };
    }
}
