package com.stockflow.product.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.storage.StorageKeys;
import com.stockflow.product.api.ProductPublication;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.PublicationProduct;
import com.stockflow.product.api.PublishedProductCard;
import com.stockflow.product.api.PublishedProductImage;
import com.stockflow.product.api.StorefrontProduct;
import com.stockflow.product.internal.repository.ProductCommerceRepository;
import com.stockflow.product.internal.repository.ProductImageRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
class ProductPublicationAdapter implements ProductPublication {
    private final ProductCommerceRepository products;
    private final CurrentUserProvider users;
    private final ProductMediaProperties media;
    private final ProductImageRepository productImages;
    private final ProductImageService productImageFiles;
    private final ProductAttributeService attributes;
    private final ProductVariantService variants;

    ProductPublicationAdapter(
            ProductCommerceRepository products,
            CurrentUserProvider users,
            ProductMediaProperties media,
            ProductImageRepository productImages,
            ProductImageService productImageFiles,
            ProductAttributeService attributes,
            ProductVariantService variants) {
        this.attributes = attributes;
        this.variants = variants;
        this.products = products;
        this.users = users;
        this.media = media;
        this.productImages = productImages;
        this.productImageFiles = productImageFiles;
    }

    public PublicationProduct lock(UUID id) {
        return products.read(id, true);
    }

    @Transactional(readOnly = true)
    public PublicationProduct read(UUID id) {
        return products.read(id, false);
    }

    @Transactional(readOnly = true)
    public Set<UUID> published(Set<UUID> ids) {
        return products.published(ids);
    }

    @Transactional(readOnly = true)
    public List<UUID> publishedPage(UUID after, int size) {
        return products.publishedPage(after, size);
    }

    @Transactional(readOnly = true)
    public long revision(UUID id) {
        return products.revision(id);
    }

    @Transactional(readOnly = true)
    public List<PublishedProductImage> publishedImages(UUID id) {
        if (read(id).status() != ProductStatus.PUBLISHED)
            throw new BusinessException(ErrorCode.NOT_FOUND);
        return approvedMedia(List.of(id)).stream().map(this::image).toList();
    }

    /**
     * One query for the published products among {@code ids}, one for their own images, one for their ACTIVE
     * variants and one for their approved variant images, whatever {@code ids.size()} is: a list page costs the same
     * as a single card. The card shows the product's own image (ADR-0012: the product's face in a grouping), by its
     * largest rendition. A product without one shows its variants' lead image, chosen as the product page leads its
     * gallery: across the whole product (the primary flag is unique per variant, so a product can have several
     * primaries), primary first, then {@code sort_order}, then id; it is given the very URL the gallery returns.
     */
    @Transactional(readOnly = true)
    public Map<UUID, PublishedProductCard> cards(Set<UUID> ids) {
        Map<UUID, com.stockflow.product.api.ProductKind> kinds = products.publishedKinds(ids);
        Set<UUID> published = kinds.keySet();
        if (published.isEmpty()) return Map.of();
        Map<UUID, List<PublishedProductCard.Sku>> skus = new HashMap<>();
        products.activeVariants(published).forEach(v ->
                skus.computeIfAbsent(v.productId(), k -> new java.util.ArrayList<>())
                        .add(new PublishedProductCard.Sku(v.sku(), v.name())));
        Map<UUID, String> own = productImages.leadRenditionKeys(published);
        Map<UUID, ProductCommerceRepository.PublishedMedia> lead = new HashMap<>();
        for (var m : approvedMedia(published)) lead.merge(m.productId(), m, (a, b) -> LEAD_FIRST.compare(a, b) <= 0 ? a : b);
        Map<UUID, PublishedProductCard> cards = new LinkedHashMap<>();
        for (UUID id : published) {
            var first = lead.get(id);
            String ownKey = own.get(id);
            String url = ownKey != null ? media.publicUrl(StorageKeys.publishedKeyOf(ownKey))
                    : first == null ? null : image(first).url();
            cards.put(id, new PublishedProductCard(url,
                    List.copyOf(skus.getOrDefault(id, List.of())), kinds.get(id)));
        }
        return cards;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> variantImageUrls(Set<UUID> ids) {
        Set<UUID> published = products.published(ids);
        if (published.isEmpty()) return Map.of();
        Map<UUID, ProductCommerceRepository.PublishedMedia> lead = new HashMap<>();
        for (var m : approvedMedia(published)) lead.merge(m.variantId(), m, (a, b) -> LEAD_FIRST.compare(a, b) <= 0 ? a : b);
        Map<UUID, String> urls = new HashMap<>();
        lead.forEach((variantId, m) -> urls.put(variantId, image(m).url()));
        return urls;
    }

    /** The product page's gallery order: the primary image leads, then {@code sort_order}, then id. */
    private static final java.util.Comparator<ProductCommerceRepository.PublishedMedia> LEAD_FIRST =
            java.util.Comparator
                    .comparing((ProductCommerceRepository.PublishedMedia m) -> !m.primary())
                    .thenComparingInt(ProductCommerceRepository.PublishedMedia::sortOrder)
                    .thenComparing(ProductCommerceRepository.PublishedMedia::id);

    private PublishedProductImage image(ProductCommerceRepository.PublishedMedia m) {
        return new PublishedProductImage(
                m.id(),
                m.variantId(),
                m.sku(),
                m.renditionKey() == null
                        ? m.url()
                        : media.publicUrl(StorageKeys.publishedKeyOf(m.renditionKey())),
                m.altText(),
                m.sortOrder(),
                m.primary());
    }

    /**
     * The product page's facts (ADR-0013). The description is read live: a published product's description cannot
     * change (it is edited only while DRAFT), so the live HTML is the published one. A variant's own description can
     * change at any time and shows as soon as it is saved, like its images once published.
     */
    @Transactional(readOnly = true)
    public StorefrontProduct storefront(UUID id) {
        if (read(id).status() != ProductStatus.PUBLISHED)
            throw new BusinessException(ErrorCode.NOT_FOUND);
        var facts = products.storefrontFacts(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        var described = attributes.get(id);
        Map<UUID, String> axisNames = new HashMap<>();
        described.axes().forEach(a -> axisNames.put(a.attributeId(), a.name()));
        var active = variants.active(id);
        // Each variant's own values, two statements for every variant (kltn-docs 13 chốt lại 2026-12-04).
        var values = attributes.variantValues(id, ProductStatus.PUBLISHED,
                active.stream().map(v -> v.id()).toList());
        var sold = active.stream()
                .map(v -> new StorefrontProduct.Variant(v.id(), v.sku(), v.name(),
                        v.description() != null ? v.description() : facts.descriptionHtml(), v.description() != null,
                        v.options().stream().map(o -> new StorefrontProduct.Option(o.attributeCode(),
                                axisNames.getOrDefault(o.attributeId(), o.attributeCode()), o.valueCode(), o.label()))
                                .toList(),
                        values.getOrDefault(v.id(), List.of()).stream().filter(ProductPublicationAdapter::held)
                                .map(d -> new StorefrontProduct.Attribute(d.code(), d.name(), d.dataType().name(),
                                        d.unit(), d.values().stream().map(ProductAttributeService.ValueRef::label)
                                        .toList(), d.text(), d.number(), d.bool()))
                                .toList()))
                .toList();
        return new StorefrontProduct(id, facts.descriptionHtml(), facts.brand(), facts.category(), sold);
    }

    /** A declared attribute the variant has no value for is not shown. */
    private static boolean held(ProductAttributeService.DescriptiveView d) {
        return !d.values().isEmpty() || d.text() != null || d.number() != null || d.bool() != null;
    }

    public void publish(UUID id) {
        var p = lock(id);
        if (p.status() != ProductStatus.APPROVED && p.status() != ProductStatus.PUBLISHED)
            throw new BusinessException(ErrorCode.PRODUCT_NOT_APPROVED);
        if (p.categoryId() == null)
            throw new BusinessException(ErrorCode.PRODUCT_CATEGORY_REQUIRED);
        // 13 Q13 (chốt lại 2026-12-04): a product may go up before any variant is marked. The gallery is the marked
        // variants' images, each marked one has its own (publishVariant), so it is asked only once one is marked.
        if (!p.skus().isEmpty() && approvedMedia(List.of(id)).isEmpty())
            throw new BusinessException(ErrorCode.PRODUCT_GALLERY_REQUIRED);
        // The product's own image has no approval of its own: it goes public with the product (ADR-0012).
        productImageFiles.publishFor(id);
        if (p.status() != ProductStatus.PUBLISHED) products.publication(id, true, actor());
    }

    public void unpublish(UUID id) {
        var p = lock(id);
        if (p.status() == ProductStatus.APPROVED) return;
        if (p.status() != ProductStatus.PUBLISHED) throw new BusinessException(ErrorCode.CONFLICT);
        products.publication(id, false, actor());
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<com.stockflow.product.api.VariantCommerce> variantCommerceOf(UUID variantId) {
        return variants.findVariant(variantId).map(v -> commerce(read(v.getProductId()).status(), v));
    }

    @Override
    public java.util.Optional<UUID> productOfVariantSlug(String slug) {
        return variants.productOfSlug(slug);
    }

    @Override
    public com.stockflow.product.api.VariantCommerce variantCommerce(UUID productId, UUID variantId) {
        return commerce(read(productId).status(), variants.commerceOf(productId, variantId));
    }

    @Override
    public com.stockflow.product.api.VariantCommerce editVariantCommerce(UUID productId, UUID variantId,
                                                                         long version, String slug, String seoTitle,
                                                                         String seoDescription) {
        var product = lock(productId);
        return commerce(product.status(),
                variants.editCommerce(productId, variantId, version, slug, seoTitle, seoDescription));
    }

    /** Checklist of kltn-docs 13 BR-19: the product locked first, then a published image of the variant's own. */
    @Override
    public com.stockflow.product.api.VariantCommerce publishVariant(UUID productId, UUID variantId) {
        var product = lock(productId);
        // 13 BR-19 (chốt lại 2026-12-04): the product goes up first - said before what the variant itself lacks.
        if (product.status() != ProductStatus.PUBLISHED)
            throw new BusinessException(ErrorCode.PRODUCT_NOT_PUBLISHED);
        boolean ownImage = products.hasPublishedImage(variantId);
        if (!ownImage && variants.commerceOf(productId, variantId).getStatus()
                == com.stockflow.product.internal.domain.VariantStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.PRODUCT_GALLERY_REQUIRED,
                    "The variant needs a published image of its own to go on the storefront");
        }
        return commerce(product.status(), variants.publishVariant(productId, variantId, actor()));
    }

    @Override
    public com.stockflow.product.api.VariantCommerce unpublishVariant(UUID productId, UUID variantId) {
        var product = lock(productId);
        return commerce(product.status(), variants.unpublishVariant(productId, variantId));
    }

    private static com.stockflow.product.api.VariantCommerce commerce(
            ProductStatus productStatus, com.stockflow.product.internal.entity.VariantJpaEntity v) {
        return new com.stockflow.product.api.VariantCommerce(v.getProductId(), v.getId(), v.getSku(), v.getName(),
                v.getStatus().name(), productStatus, v.getSlug(), v.getSeoTitle(), v.getSeoDescription(),
                v.getPublishedAt(), v.getPublishedBy(),
                // The trigger stamps first_published_at in the database; a variant just marked has not been re-read.
                v.getFirstPublishedAt() != null ? v.getFirstPublishedAt() : v.getPublishedAt(), v.getVersion());
    }

    /** The published images: whoever published one, its uploader included (ADR-0012 dropped four-eyes). */
    private List<ProductCommerceRepository.PublishedMedia> approvedMedia(Collection<UUID> ids) {
        return products.publishedMedia(ids);
    }

    private String actor() {
        return users.current().map(u -> u.userId().toString()).orElse("system");
    }
}
