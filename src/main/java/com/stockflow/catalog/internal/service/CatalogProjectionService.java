package com.stockflow.catalog.internal.service;

import com.stockflow.catalog.internal.domain.Listing;
import com.stockflow.catalog.internal.repository.ListingRepository;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.ProductPublication;
import com.stockflow.product.api.ProductStatus;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class CatalogProjectionService {
    private final ListingRepository listings;
    private final ProductPublication products;
    private final Clock clock;

    public CatalogProjectionService(
            ListingRepository listings, ProductPublication products, Clock clock) {
        this.listings = listings;
        this.products = products;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void attempt(UUID id) {
        listings.attempted(id, clock.instant());
    }

    /** Healthy snapshots need no writer lock; a repair rechecks current source under the lock. */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public boolean needsRepair(UUID id) {
        var listing = listings.find(id).orElse(null);
        if (listing == null) return true;
        var product = products.read(id);
        long revision = products.revision(id);
        return product.status() != ProductStatus.PUBLISHED
                || !listing.enabled()
                || listing.publishedTitle() == null
                || listing.revision() != revision
                || listing.projectedRevision() != revision
                || !listings.projectedEntries(id, revision).equals(signatures(shown(product)));
    }

    /**
     * The entries a published product shows: one per marked variant, or none while a card cannot be whole. Publishing
     * and marking come in either order (kltn-docs 13 chốt lại 2026-12-04, Q13), so a product with nothing marked, or
     * whose category or every variant image went away after publishing, is hidden and settled, not refused: a refusal
     * would roll the hiding back and leave the last card listed.
     */
    private java.util.List<Entry> shown(com.stockflow.product.api.PublicationProduct product) {
        if (product.skus().isEmpty() || product.categoryId() == null
                || products.publishedImages(product.productId()).isEmpty())
            return java.util.List.of();
        return entries(product);
    }

    /**
     * What one marked variant's entry holds (kltn-docs 13 BR-19): its own page, the product's description standing in
     * for a variant with none. SEO is the variant's alone: a product has none (13 chốt lại 2026-12-02, Q2).
     */
    record Entry(java.util.UUID variantId, String sku, String slug, String title, String description, String seoTitle,
                 String seoDescription) {
        String signature() {
            return String.join(String.valueOf((char) 31), sku, slug, title, description == null ? "" : description,
                    seoTitle == null ? "" : seoTitle, seoDescription == null ? "" : seoDescription);
        }
    }

    private static java.util.List<Entry> entries(com.stockflow.product.api.PublicationProduct product) {
        return product.skus().stream().map(sku -> new Entry(sku.skuId(), sku.sku(), sku.slug(),
                variantTitle(product.name(), sku.name()),
                sku.description() != null && !sku.description().isBlank() ? sku.description() : product.description(),
                sku.seoTitle(), sku.seoDescription())).toList();
    }

    private static java.util.Set<String> signatures(java.util.List<Entry> entries) {
        return entries.stream().map(Entry::signature).collect(Collectors.toSet());
    }

    /** Current-source rebuild is idempotent and cannot resurrect a stale publish event. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void project(UUID id) {
        var product = products.lock(id);
        var listing = listings.find(id).orElse(null);
        if (listing == null && product.status() != ProductStatus.PUBLISHED) return;
        long revision = products.revision(id);
        if (listing == null) {
            // Backfill the snapshot, never the source publication.
            listings.save(Listing.fresh(id, revision));
            listing = listings.find(id).orElseThrow();
        }
        if (listing.revision() > revision)
            throw new BusinessException(ErrorCode.CONFLICT);
        if (listing.revision() != revision) {
            listings.save(new Listing(id, revision, listing.projectedRevision(), listing.enabled(),
                    listing.everPublished(), listing.publishedTitle(), listing.publishedDescription()));
            listing = listings.find(id).orElseThrow();
        }
        if (product.status() == ProductStatus.PUBLISHED) {
            if (!listing.enabled()) {
                listings.enable(id, true);
                listing = listings.find(id).orElseThrow();
            }
            var shown = shown(product);
            // Nothing to do when the product and every marked variant's page are as projected (a variant's slug, SEO
            // or description is edited apart from its product, kltn-docs 13 BR-18, so the entries are compared).
            if (listing.publishedTitle() != null && listing.revision() == listing.projectedRevision()
                    && listings.projectedEntries(id, revision).equals(signatures(shown)))
                return;
            listings.hideEntries(id);
            // No price is copied: the storefront shows none (kltn-docs 13 BR-04), so a SKU is listed without one.
            for (var entry : shown) {
                listings.projectSku(id, entry.variantId(), entry.sku(), entry.slug(), entry.title(),
                        entry.description(), entry.seoTitle(), entry.seoDescription(), listing.revision(),
                        clock.instant());
            }
            listings.projected(id, product.name(), product.description());
        } else {
            listings.hideEntries(id);
            if (listing.enabled()) listings.enable(id, false);
            listings.acknowledgeHidden(id);
        }
    }

    /**
     * A variant's page title: the product's name and the variant's ("Ly giấy 1 lớp · 12oz Trắng"), the variant's alone
     * when it already starts with the product's (a default variant is often named like its product).
     */
    static String variantTitle(String product, String variant) {
        if (variant == null || variant.isBlank()) return product;
        String folded = variant.strip().toLowerCase(java.util.Locale.ROOT);
        return folded.startsWith(product.strip().toLowerCase(java.util.Locale.ROOT)) ? variant.strip()
                : product.strip() + " · " + variant.strip();
    }
}
