package com.stockflow.catalog.api;

/**
 * THE public API of the catalog module - the only package other modules may import.
 *
 * <p>The one price the catalogue keeps for the other modules is the standard price of a variant (kltn-docs 13 BR-04 as
 * changed on 2026-11-26), which the Sales Manager keeps for a usual print: a reference only, read by the assistant and
 * entering no check (P3). There is no price per customer or customer group (B2.4, owner decision 15/12/2026): a quote
 * is priced from the SKU's cost and the margin bands, in {@code order}. Nothing is priced here for a checkout: the
 * customer does not place orders (kltn-docs 14 BR-01, BR-02; team plan 5-2). Two rules from
 * {@code docs/adding-a-module.md} §1:</p>
 * <ul>
 *   <li>declare only what other modules actually call - the shortest surface that works;</li>
 *   <li>every parameter and return type is a record or enum declared in THIS package, never a
 *       domain object or JPA entity. {@code ArchitectureTest.theApiPackageLeaksNothingInternal}
 *       and {@code theApiPublishesNoEntities} enforce it.</li>
 * </ul>
 *
 */
public interface CatalogService {

    /**
     * The standard price of the variant {@code sku} of the catalogue, if it has one (13 BR-04, 2026-11-26), its breaks
     * counted in cartons: a reference for a customer's SKU drawn on that variant. Nothing is thrown when there is none.
     */
    java.util.Optional<PriceSchedule> standardPrice(String sku);
}
