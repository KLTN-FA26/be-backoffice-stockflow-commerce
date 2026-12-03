package com.stockflow.catalog.internal.service;

import com.stockflow.catalog.internal.domain.SearchQuery;
import com.stockflow.catalog.internal.domain.SearchQueryNormalizer;
import com.stockflow.catalog.internal.repository.CatalogVariantSearchRepository;
import com.stockflow.catalog.internal.repository.CatalogVariantSearchRepository.Row;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.persistence.Pages;
import com.stockflow.product.api.CategoryNavigation;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductPublication;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.PublishedProductImage;
import com.stockflow.product.api.StorefrontProduct;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The storefront by variant (kltn-docs 13 chốt lại 2026-12-02, BR-19; owner decisions Q1-Q3, Q8): every card and
 * every page is one variant marked for the storefront, its product only grouping it. A variant off the storefront -
 * unmarked, blocked, obsolete, or its product hidden - is {@code NOT_FOUND}, whatever entry the projection still
 * holds. No price and no stock (13 BR-04, BR-11).
 */
@Service
@Transactional(readOnly = true)
public class CatalogVariantService {

    /** One card: a variant page, its lead image (none without one). */
    public record Card(UUID variantId, UUID productId, String sku, String slug, String title, String seoTitle,
                       String primaryImageUrl) {}

    /** A variant's storefront entry: its page's slug, title and SEO. */
    public record Entry(UUID variantId, UUID productId, String sku, String slug, String title, String seoTitle,
                        String seoDescription) {
        static Entry of(CatalogVariantSearchRepository.Row r) {
            return new Entry(r.variantId(), r.productId(), r.sku(), r.slug(), r.title(), r.seoTitle(),
                    r.seoDescription());
        }
    }

    /** A variant's page: its entry, the product's facts it is shown with, its own options, and its siblings. */
    public record VariantView(Entry entry, String productName, ProductKind kind, StorefrontProduct page,
                              StorefrontProduct.Variant variant, List<Sibling> siblings) {}

    /** Another variant of the same product on the storefront, to switch to. */
    public record Sibling(Entry entry, StorefrontProduct.Variant variant) {}

    /** No {@code price}: the storefront shows no price, so nothing sorts by one (kltn-docs 13 §1, BR-04). */
    public enum Sort {
        RELEVANCE, NEWEST, TITLE;

        static Sort parse(String value) {
            if (value == null || value.isBlank()) return null;
            try {
                return valueOf(value.strip().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER,
                        "Sort must be one of relevance, newest, title",
                        List.of(new FieldError("sort", "must be one of relevance, newest, title", null)));
            }
        }
    }

    private final CatalogVariantSearchRepository entries;
    private final ProductPublication products;
    private final CategoryNavigation categories;
    private final CatalogCustomizationService customizations;
    private final com.stockflow.product.api.PrintConfigs printConfigs;
    private final SearchProperties properties;

    public CatalogVariantService(CatalogVariantSearchRepository entries, ProductPublication products,
                                 CategoryNavigation categories, CatalogCustomizationService customizations,
                                 com.stockflow.product.api.PrintConfigs printConfigs, SearchProperties properties) {
        this.entries = entries;
        this.products = products;
        this.categories = categories;
        this.customizations = customizations;
        this.printConfigs = printConfigs;
        this.properties = properties;
    }

    /**
     * A page of variant cards, searched when {@code q} is given. {@code sort} as the product search reads it:
     * {@code relevance} (default with a text), {@code newest} (default without) or {@code title}. {@code category} (a
     * slug) narrows to that category and those under it.
     */
    public PageResponse<Card> search(String q, String sort, String category, int page, int size) {
        var paging = Pages.of(page, size);
        Set<UUID> only = null;
        if (category != null && !category.isBlank()) {
            Set<UUID> subtree = categories.visibleSubtree(category).orElseThrow(() ->
                    new BusinessException(ErrorCode.CATEGORY_NOT_FOUND, "No category " + category.strip()));
            only = categories.productsIn(subtree);
            if (only.isEmpty()) return PageResponse.empty(page, size);
        }
        Sort requested = Sort.parse(sort);
        SearchQuery query = SearchQueryNormalizer.normalize(q);
        boolean hasText = q != null && !q.isBlank();
        if (hasText && query.isEmpty()) return PageResponse.empty(page, size);
        var order = switch (requested != null ? requested
                : hasText ? Sort.RELEVANCE : Sort.NEWEST) {
            case RELEVANCE -> hasText ? CatalogVariantSearchRepository.Order.RELEVANCE
                    : CatalogVariantSearchRepository.Order.NEWEST;
            case NEWEST -> CatalogVariantSearchRepository.Order.NEWEST;
            case TITLE -> CatalogVariantSearchRepository.Order.TITLE;
        };
        // The best rankingWindow matches are read and the ones whose product left publication dropped before paging:
        // the projection may lag a hidden product by an event, and a page must stay full and the total true, as the
        // product search did (SearchProperties.rankingWindow).
        var found = entries.search(query, order, only, 0, properties.rankingWindow());
        Set<UUID> live = products.published(found.rows().stream().map(CatalogVariantSearchRepository.Row::productId)
                .collect(Collectors.toSet()));
        List<CatalogVariantSearchRepository.Row> visible = found.rows().stream()
                .filter(r -> live.contains(r.productId())).toList();
        int from = (int) Math.min(paging.getOffset(), visible.size());
        List<CatalogVariantSearchRepository.Row> pageRows =
                visible.subList(from, Math.min(from + paging.getPageSize(), visible.size()));
        Set<UUID> onPage = pageRows.stream().map(CatalogVariantSearchRepository.Row::productId)
                .collect(Collectors.toSet());
        Map<UUID, String> images = onPage.isEmpty() ? Map.of() : products.variantImageUrls(onPage);
        List<Card> cards = pageRows.stream()
                .map(r -> new Card(r.variantId(), r.productId(), r.sku(), r.slug(), r.title(), r.seoTitle(),
                        images.get(r.variantId())))
                .toList();
        return PageResponse.of(cards, page, size, visible.size());
    }

    public VariantView detail(String slug) {
        Entry entry = visible(slug);
        var product = products.read(entry.productId());
        StorefrontProduct page = products.storefront(entry.productId());
        Map<String, StorefrontProduct.Variant> marked = page.variants().stream()
                .collect(Collectors.toMap(StorefrontProduct.Variant::sku, v -> v, (a, b) -> a));
        StorefrontProduct.Variant variant = marked.get(entry.sku());
        if (variant == null) throw new BusinessException(ErrorCode.NOT_FOUND);
        List<Sibling> siblings = entries.ofProduct(entry.productId()).stream()
                .filter(r -> marked.containsKey(r.sku()))
                .map(r -> new Sibling(Entry.of(r), marked.get(r.sku())))
                .toList();
        return new VariantView(entry, product.name(), product.kind(), page, variant, siblings);
    }

    /**
     * What to offer on the "no longer available" page of a slug (kltn-docs 13 Q8): the other variants of its product on
     * the storefront now. None for a slug no variant has, or a product that is not published; never an error, so the
     * page shows without suggestions.
     */
    public List<Card> alternatives(String slug) {
        String key = slug == null ? "" : slug.strip();
        UUID productId = products.productOfVariantSlug(key).orElse(null);
        if (productId == null || products.published(Set.of(productId)).isEmpty()) return List.of();
        Map<UUID, String> images = products.variantImageUrls(Set.of(productId));
        return entries.ofProduct(productId).stream()
                .filter(r -> !r.slug().equals(key))
                .map(r -> new Card(r.variantId(), r.productId(), r.sku(), r.slug(), r.title(), r.seoTitle(),
                        images.get(r.variantId())))
                .toList();
    }

    /** The variant's own published images; with none, its product's lead images stand in. */
    public List<PublishedProductImage> gallery(String slug) {
        Entry entry = visible(slug);
        List<PublishedProductImage> all = products.publishedImages(entry.productId());
        List<PublishedProductImage> own = all.stream().filter(i -> entry.variantId().equals(i.variantId())).toList();
        return own.isEmpty() ? all : own;
    }

    public CatalogCustomizationService.Customization customization(String slug) {
        Entry entry = visible(slug);
        return customizations.variantCustomization(entry.productId(), entry.sku(), entry.title());
    }

    /** A group of the "new design" chooser: a product and its variants a design may start on. */
    public record DesignableProduct(UUID productId, String productName, String imageUrl,
                                    List<DesignableVariant> variants) {}

    /** A variant on the storefront with an active template: its page and the template a design starts on. */
    public record DesignableVariant(UUID variantId, String sku, String slug, String name, String imageUrl,
                                    String templateCode) {}

    /** Products per page at most: each product of the page is read on its own. */
    static final int MAX_DESIGNABLE_PAGE = 50;

    /**
     * The "new design" chooser and the clone dialog (kltn-docs 13 §4.5, 12 §4.7; owner decision Q11): products grouped
     * with their variants a design may start on - CUSTOMIZABLE, published, the variant marked for the storefront with
     * an active template (12 BR-02). Paged by product; {@code q} matches a variant's title or SKU prefix;
     * {@code productId} gives one product's group (the clone dialog's).
     */
    public PageResponse<DesignableProduct> designable(String q, UUID productId, int page, int size) {
        int bounded = Math.min(Math.max(size, 1), MAX_DESIGNABLE_PAGE);
        var found = entries.designableProducts(q, productId, Math.max(page, 0), bounded);
        Set<UUID> ids = Set.copyOf(found.productIds());
        Map<UUID, String> images = ids.isEmpty() ? Map.of() : products.variantImageUrls(ids);
        Map<UUID, com.stockflow.product.api.PublishedProductCard> cards = ids.isEmpty() ? Map.of()
                : products.cards(ids);
        // shortcut: two reads per product of the page (at most MAX_DESIGNABLE_PAGE), batch them if pages grow.
        List<DesignableProduct> groups = found.productIds().stream()
                .filter(id -> cards.containsKey(id) && cards.get(id).kind() == ProductKind.CUSTOMIZABLE)
                .map(id -> {
                    var product = products.read(id);
                    Map<String, String> templates = printConfigs.activeOfProduct(id).stream()
                            .collect(Collectors.toMap(c -> c.sku(), c -> c.code(), (a, b) -> a));
                    Map<String, Row> pages = entries.ofProduct(id).stream()
                            .collect(Collectors.toMap(Row::sku, r -> r, (a, b) -> a));
                    List<DesignableVariant> variants = product.skus().stream()
                            .filter(sku -> templates.containsKey(sku.sku()) && pages.containsKey(sku.sku()))
                            .map(sku -> new DesignableVariant(sku.skuId(), sku.sku(), pages.get(sku.sku()).slug(),
                                    sku.name(), images.get(sku.skuId()), templates.get(sku.sku())))
                            .toList();
                    return new DesignableProduct(id, product.name(), cards.get(id).primaryImageUrl(), variants);
                })
                .filter(group -> !group.variants().isEmpty())
                .toList();
        long totalPages = (found.total() + bounded - 1) / bounded;
        return new PageResponse<>(groups, Math.max(page, 0), bounded, found.total(), (int) totalPages,
                Math.max(page, 0) + 1 < totalPages, page > 0);
    }

    /** The entry of a variant on the storefront now; anything else is {@code NOT_FOUND} (13 Q8). */
    private Entry visible(String slug) {
        Entry entry = entries.bySlug(slug == null ? "" : slug.strip()).map(Entry::of)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (products.read(entry.productId()).status() != ProductStatus.PUBLISHED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return entry;
    }
}
