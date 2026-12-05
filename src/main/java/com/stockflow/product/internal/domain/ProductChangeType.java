package com.stockflow.product.internal.domain;

/**
 * What an entry of the product's history says happened (SCRUM-461, {@code ck_product_change_log_type}).
 * Each type belongs to one kind of subject, which the table also checks.
 */
public enum ProductChangeType {

    CREATED(Subject.PRODUCT),
    UPDATED(Subject.PRODUCT),
    /** Only read: the submission, approval, suspension and resumption went with the lifecycle of 2026-12-04
     *  (kltn-docs 01 §5.1, vòng đời mới); nothing writes these five and old rows remain. */
    SUBMITTED(Subject.PRODUCT),
    APPROVED(Subject.PRODUCT),
    REJECTED(Subject.PRODUCT),
    SUSPENDED(Subject.PRODUCT),
    RESUMED(Subject.PRODUCT),
    /** DRAFT or UNPUBLISHED to PUBLISHED (01 §4.5, §4.9 step 2). */
    PUBLISHED(Subject.PRODUCT),
    /** PUBLISHED to UNPUBLISHED, with its reason (01 §4.9 step 1). */
    UNPUBLISHED(Subject.PRODUCT),
    DISCONTINUED(Subject.PRODUCT),
    VARIANT_ADDED(Subject.VARIANT),
    VARIANT_UPDATED(Subject.VARIANT),
    VARIANT_STATUS(Subject.VARIANT),
    MEDIA(Subject.MEDIA),
    /** Only read: logistics are edited on the inventory item now and nothing writes this; old rows remain. */
    LOGISTICS(Subject.LOGISTICS),
    /** Only read: the stock policy is edited on the inventory item now and nothing writes this; old rows remain. */
    INVENTORY_CONTROL(Subject.INVENTORY_CONTROL),
    PURCHASING(Subject.PURCHASING),
    UOM_CONVERSION(Subject.UOM_CONVERSION),
    SALES_UNIT(Subject.SALES_UNIT);

    /**
     * What changed: the product itself, a variant, an image, or the logistics / stock policy / purchasing
     * information / units of measure / sales units of a SKU (V20261019000400).
     */
    public enum Subject {
        PRODUCT, VARIANT, MEDIA, LOGISTICS, INVENTORY_CONTROL, PURCHASING, UOM_CONVERSION, SALES_UNIT
    }

    private final Subject subject;

    ProductChangeType(Subject subject) {
        this.subject = subject;
    }

    public Subject subject() {
        return subject;
    }
}
