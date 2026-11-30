package com.stockflow.product.internal.controller;

import com.stockflow.product.internal.service.ProductPermissions;

/**
 * Permission resource codes owned by the product module. See {@code InventoryResources} for why
 * these are constants rather than string literals.
 */
public final class ProductResources {

    public static final String PRODUCTS = "product-products";
    public static final String ATTRIBUTES = "product-attributes";
    public static final String VARIANTS = "product-variants";
    /** Customization templates (kltn-docs 01 §4.10): the Sales Manager's, declared on CustomizationTemplateController. */
    public static final String CUSTOMIZATION_TEMPLATES = "product-customization-templates";
    /**
     * Suspend, resume, discontinue: the System Admin's (kltn-docs 01 §5.1), apart from approving and publishing; also
     * what lets an approver approve their own submission (BR-PRD-003, checked in the service).
     */
    public static final String LIFECYCLE = ProductPermissions.LIFECYCLE;
    /**
     * WF-05 D-8: a product's VAT group, set or changed in any status - the accountant's and the Sales Manager's
     * (V20261224000350), apart from editing a draft ({@link #PRODUCTS}).
     */
    public static final String TAX_CLASS = "product-tax-class";
    /**
     * Brands and categories, declared on ProductTaxonomyController (V20270130000100): CREATE and UPDATE for the Sales
     * Manager and the administrator. Reading them stays {@link #PRODUCTS} READ, since every product form shows them;
     * writing them does not follow {@link #PRODUCTS}, because Sales keep CREATE/UPDATE on their customers' own products
     * while the reference data every product is filed under is the manager's (role screens, KE-HOACH §2.5).
     */
    public static final String TAXONOMY = "product-taxonomy";

    private ProductResources() {
    }
}
