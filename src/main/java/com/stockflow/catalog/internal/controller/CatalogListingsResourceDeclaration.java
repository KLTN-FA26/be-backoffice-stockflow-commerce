package com.stockflow.catalog.internal.controller;

import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code catalog-listings} (V20270130000100): editing a product's storefront slug and SEO,
 * {@code PUT /api/v1/products/{id}/ecommerce}. The Sales Manager's and the administrator's. Its own resource because
 * {@code product-products:UPDATE}, which guarded it, is also held by Sales for their customers' own products, and the
 * storefront's addresses and search text are not theirs to change (role screens, KE-HOACH §6.2). Publishing and
 * unpublishing stay {@code product-products:APPROVE}. Declared apart because CatalogManagementController guards with
 * the product module's resource and declares none of its own.
 */
@PermissionResource(code = CatalogListingsResourceDeclaration.CODE, group = "Product",
        label = "Storefront listing (slug and SEO)", route = "/products",
        apiPath = "/api/v1/products/{id}/ecommerce", actions = {Action.UPDATE})
final class CatalogListingsResourceDeclaration {

    static final String CODE = "catalog-listings";

    private CatalogListingsResourceDeclaration() { }
}
