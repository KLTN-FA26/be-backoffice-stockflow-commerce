package com.stockflow.chat.internal.domain;

/**
 * What a conversation can be about (kltn-docs 16 §1 "chat gắn ngữ cảnh", §3 Input). Each kind is a foreign key of
 * {@code chat.conversation_context}. Mapped {@code EnumType.STRING}.
 */
public enum ContextKind {
    /** A product of the catalogue - anyone's to ask about. */
    PRODUCT,
    /** The customer's own SKU, made to their approved design ({@code product.customer_skus}). */
    CUSTOMER_SKU,
    /** A design of the customer. */
    DESIGN,
    /** A design project of the customer. */
    DESIGN_PROJECT,
    QUOTE,
    ORDER,
    /** A sales contract. */
    CONTRACT,
    PRODUCTION_ORDER,
    /** An issued e-invoice. */
    EINVOICE,
    /**
     * A catalogue variant (quy cách) - anyone's to ask about, like a product: the storefront shows one page per variant
     * (kltn-docs 13 chốt lại 2026-12-02, 16 §3; owner decision Q12).
     */
    VARIANT;

    /** Whether the document belongs to one customer, who alone may talk about it (16 BR-02). */
    public boolean belongsToACustomer() {
        return this != PRODUCT && this != VARIANT;
    }
}
