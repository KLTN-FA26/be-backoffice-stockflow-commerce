package com.stockflow.product.internal.controller;

/**
 * Permission resource codes owned by the product module. See {@code InventoryResources} for why
 * these are constants rather than string literals.
 */
public final class ProductResources {

    /**
     * Products: CREATE/UPDATE edit them, APPROVE publishes, unpublishes and discontinues them (kltn-docs 01 §5, chốt
     * lại 2026-12-04, vòng đời mới). Only the Sales Manager and the administrator write products; Sales Staff read them
     * (V20270316000100, which also retired {@code product-lifecycle}).
     */
    public static final String PRODUCTS = "product-products";
    public static final String ATTRIBUTES = "product-attributes";
    public static final String VARIANTS = "product-variants";
    /** Customization templates (kltn-docs 01 §4.10): the Sales Manager's, declared on CustomizationTemplateController. */
    public static final String CUSTOMIZATION_TEMPLATES = "product-customization-templates";
    /**
     * WF-05 D-8: a product's VAT group, set or changed in any status - the accountant's and the Sales Manager's
     * (V20261224000350), apart from editing a draft ({@link #PRODUCTS}).
     */
    public static final String TAX_CLASS = "product-tax-class";
    /**
     * Brands, declared on ProductTaxonomyController (V20270130000100): CREATE and UPDATE for the Sales Manager and the
     * administrator. Reading them stays {@link #PRODUCTS} READ, since every product form shows them; writing them is
     * its own resource, the shared reference data (role screens, KE-HOACH §2.5). Categories are gone (kltn-docs
     * open-questions A12, 2026-12-10).
     */
    public static final String TAXONOMY = "product-taxonomy";

    private ProductResources() {
    }
}
