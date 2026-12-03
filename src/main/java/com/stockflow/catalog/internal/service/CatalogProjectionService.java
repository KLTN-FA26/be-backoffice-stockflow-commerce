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
import java.util.Objects;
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
        var source = products.ecommerce(id);
        return product.status() != ProductStatus.PUBLISHED
                || !listing.enabled()
                || listing.publishedTitle() == null
                || listing.revision() != source.version()
                || listing.projectedRevision() != source.version()
                || !Objects.equals(listing.slug(), source.slug())
                || !Objects.equals(listing.seoTitle(), source.seoTitle())
                || !Objects.equals(listing.seoDescription(), source.seoDescription())
                || !listings.projectedEntries(id, source.version()).equals(signatures(entries(product, listing)));
    }

    /** What one marked variant's entry holds (kltn-docs 13 BR-19): its own page, the product's text standing in. */
    record Entry(java.util.UUID variantId, String sku, String slug, String title, String description, String seoTitle,
                 String seoDescription) {
        String signature() {
            return String.join(String.valueOf((char) 31), sku, slug, title, description == null ? "" : description,
                    seoTitle == null ? "" : seoTitle, seoDescription == null ? "" : seoDescription);
        }
    }

    private static java.util.List<Entry> entries(com.stockflow.product.api.PublicationProduct product,
                                                 com.stockflow.catalog.internal.domain.Listing listing) {
        return product.skus().stream().map(sku -> new Entry(sku.skuId(), sku.sku(), sku.slug(),
                variantTitle(product.name(), sku.name()),
                sku.description() != null && !sku.description().isBlank() ? sku.description() : product.description(),
                sku.seoTitle() != null ? sku.seoTitle() : listing.seoTitle(),
                sku.seoDescription() != null ? sku.seoDescription() : listing.seoDescription())).toList();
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
        var source = products.ecommerce(id);
        if (listing == null) {
            // Backfill the snapshot, never the source publication.
            if (!Listing.normalizeSlug(source.slug()).equals(source.slug()))
                throw new BusinessException(ErrorCode.VALIDATION_FAILED);
            listings.save(new Listing(id, source.slug(), source.seoTitle(), source.seoDescription(),
                    source.version(), -1, false, source.everPublished(), null, null, null, null));
            listing = listings.find(id).orElseThrow();
        }
        if (listing.revision() > source.version())
            throw new BusinessException(ErrorCode.CONFLICT);
        if (listing.revision() != source.version()
                || !Objects.equals(listing.slug(), source.slug())
                || !Objects.equals(listing.seoTitle(), source.seoTitle())
                || !Objects.equals(listing.seoDescription(), source.seoDescription())) {
            listings.save(
                    new Listing(
                            id,
                            source.slug(),
                            source.seoTitle(),
                            source.seoDescription(),
                            source.version(),
                            listing.projectedRevision(),
                            listing.enabled(),
                            source.everPublished(),
                            listing.publishedTitle(),
                            listing.publishedDescription(),
                            listing.publishedSeoTitle(),
                            listing.publishedSeoDescription()));
            listing = listings.find(id).orElseThrow();
        }
        if (product.status() == ProductStatus.PUBLISHED) {
            if (!listing.enabled()) {
                listings.enable(id, true);
                listing = listings.find(id).orElseThrow();
            }
            // Nothing to do when the product and every marked variant's page are as projected (a variant's slug, SEO
            // or description is edited apart from its product, kltn-docs 13 BR-18, so the entries are compared).
            if (listing.publishedTitle() != null && listing.revision() == listing.projectedRevision()
                    && listings.projectedEntries(id, source.version()).equals(signatures(entries(product, listing))))
                return;
            if (product.categoryId() == null)
                throw new BusinessException(ErrorCode.PRODUCT_CATEGORY_REQUIRED);
            if (products.publishedImages(id).isEmpty())
                throw new BusinessException(ErrorCode.PRODUCT_GALLERY_REQUIRED);
        }
        listings.hideEntries(id);
        if (listing.enabled() && product.status() == ProductStatus.PUBLISHED) {
            if (product.skus().isEmpty())
                throw new BusinessException(ErrorCode.PRODUCT_SKU_REQUIRED);
            // No price is copied: the storefront shows none (kltn-docs 13 BR-04), so a SKU is listed without one.
            for (var entry : entries(product, listing)) {
                listings.projectSku(id, entry.variantId(), entry.sku(), entry.slug(), entry.title(),
                        entry.description(), entry.seoTitle(), entry.seoDescription(), listing.revision(),
                        clock.instant());
            }
            listings.projected(id, product.name(), product.description());
        } else {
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
