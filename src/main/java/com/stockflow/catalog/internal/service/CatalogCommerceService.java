package com.stockflow.catalog.internal.service;

import com.stockflow.catalog.internal.domain.Listing;
import com.stockflow.catalog.internal.repository.ListingRepository;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.contracts.CatalogListingChanged;
import com.stockflow.product.api.ProductPublication;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * A product's storefront listing: its SEO content, publication and the pages a signed-in customer reads.
 *
 * <p>Nothing here carries a price or a stock figure (kltn-docs 13 BR-04, BR-11): a variant (quy cách) is only looked at
 * and designed on, and the internal price of a customer's own SKU is staff-only ({@link CustomerPriceService}). A
 * customer's stock indicator is {@link StorefrontAvailabilityService}'s, for its own SKUs alone.</p>
 */
@Service
@Transactional
public class CatalogCommerceService {
    private final ProductPublication products;
    private final ListingRepository listings;
    private final ApplicationEventPublisher events;

    public CatalogCommerceService(
            ProductPublication products,
            ListingRepository listings,
            ApplicationEventPublisher events) {
        this.products = products;
        this.listings = listings;
        this.events = events;
    }

    /**
     * Publishes a DRAFT or UNPUBLISHED product (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới): the product
     * module checks category, brand and tax class, and on republishing brings back the variants its unpublication took
     * down. Answers the ids of those that stay UNPUBLISHED because they no longer have a published image of their own
     * (open question G19), for the back office to list.
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "catalog-listing", resourceId = "#id")
    public List<UUID> publish(UUID id) {
        products.lock(id);
        // The product has no storefront content of its own any more (kltn-docs 13 chốt lại 2026-12-02, Q2): nobody has to
        // save one before publishing, so the listing's bookkeeping row is made here when it is missing, as the
        // projection's backfill makes it.
        var listing = listings.find(id).orElseGet(() -> {
            listings.save(Listing.fresh(id, products.revision(id)));
            return listings.find(id).orElseThrow();
        });
        // No published variant is asked for: the product and its variants are published in either order, and the
        // storefront shows nothing until a variant is PUBLISHED (kltn-docs 01 §5, 13 BR-19, chốt lại 2026-12-04).
        // No price is asked for: a variant has none, so publishing has no price condition (kltn-docs 13 §4.1 step 2).
        List<UUID> leftUnpublished = products.publish(id); // Same transaction; the product module checks its details.
        if (!listing.enabled()) listings.enable(id, true);
        listings.sourceRevision(id, products.revision(id));
        events.publishEvent(new CatalogListingChanged(id));
        return leftUnpublished;
    }

    /** PUBLISHED to UNPUBLISHED with a reason; every PUBLISHED variant goes down with it (kltn-docs 01 §5). */
    @Auditable(action = AuditAction.UPDATE, resourceType = "catalog-listing", resourceId = "#id")
    public void unpublish(UUID id, String reason) {
        products.lock(id);
        products.unpublish(id, reason);
        if (listings.find(id).map(Listing::enabled).orElse(false)) listings.enable(id, false);
        listings.sourceRevision(id, products.revision(id));
        events.publishEvent(new CatalogListingChanged(id));
    }

    /* ── A variant's storefront content and publication (kltn-docs 13 BR-18, BR-19, Q13-Q17) ─────────────── */

    @Transactional(readOnly = true)
    public com.stockflow.product.api.VariantCommerce variant(UUID productId, UUID variantId) {
        return products.variantCommerce(productId, variantId);
    }

    /** The slug is normalised ({@link Listing#normalizeSlug}); the product module checks the rest. */
    public com.stockflow.product.api.VariantCommerce editVariant(UUID productId, UUID variantId, long version,
                                                                 String slug, String seoTitle, String seoDescription) {
        var edited = products.editVariantCommerce(productId, variantId, version, Listing.normalizeSlug(slug),
                seoTitle, seoDescription);
        events.publishEvent(new CatalogListingChanged(productId));
        return edited;
    }

    public com.stockflow.product.api.VariantCommerce publishVariant(UUID productId, UUID variantId) {
        var marked = products.publishVariant(productId, variantId);
        events.publishEvent(new CatalogListingChanged(productId));
        return marked;
    }

    public com.stockflow.product.api.VariantCommerce unpublishVariant(UUID productId, UUID variantId) {
        var unmarked = products.unpublishVariant(productId, variantId);
        events.publishEvent(new CatalogListingChanged(productId));
        return unmarked;
    }
}
