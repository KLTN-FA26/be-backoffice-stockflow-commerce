package com.stockflow.product.internal.domain;

/**
 * Why a catalogue variant is UNPUBLISHED (kltn-docs 01 §5.2, chốt lại 2026-12-04, vòng đời mới;
 * {@code product.variants.unpublished_cause}, set exactly while UNPUBLISHED).
 *
 * <p>The cause decides what publishing the product again does: a variant the product took off with it comes back on
 * its own (01 §4.9 step 2), one someone took off stays off until it is published by hand.</p>
 */
public enum VariantUnpublishedCause {
    /** The system unpublished it because its product was unpublished ("do sản phẩm"). */
    PRODUCT,
    /** A person unpublished it ("tự thân"). */
    OWN
}
