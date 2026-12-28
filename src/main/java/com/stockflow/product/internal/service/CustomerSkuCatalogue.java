package com.stockflow.product.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.persistence.Specs;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.domain.CustomerSkuStatus;
import com.stockflow.product.internal.domain.VariantStatus;
import com.stockflow.product.internal.entity.CustomerSkuJpaEntity;
import com.stockflow.product.internal.entity.ProductJpaEntity;
import com.stockflow.product.internal.entity.VariantJpaEntity;
import com.stockflow.product.internal.repository.CustomerSkuJpaRepository;
import com.stockflow.product.internal.repository.ProductSearchRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Order;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Every customer's own SKUs across products, for the back-office list and detail pages of a customer SKU (kltn-docs 01
 * §4.8, chốt lại 2026-12-28): filtered, sorted and paged in one query, then the facts of the page as
 * {@link CustomerSkuListing} reads them, the products and the source variants - a fixed handful of statements whatever
 * the page holds.
 *
 * <p>Not narrowed to "the Sales owning the customer", as the other SKU listings are not (12 BR-03). The owner's name is
 * no filter or sort here: it is the customer module's, so the list filters by the customer's id.</p>
 */
@Service
@Transactional(readOnly = true)
public class CustomerSkuCatalogue {

    private static final String SOURCE_SKU = "sourceSku";
    private static final String PRODUCT_NAME = "productName";

    private static final SortWhitelist SORT = SortWhitelist
            .of("sku", "name", "status", "createdAt", SOURCE_SKU, PRODUCT_NAME)
            .withDefault("createdAt", Sort.Direction.DESC);

    private final CustomerSkuJpaRepository customerSkus;
    private final VariantJpaRepository variants;
    private final ProductSearchRepository products;
    private final CustomerSkuListing listing;

    CustomerSkuCatalogue(CustomerSkuJpaRepository customerSkus, VariantJpaRepository variants,
                         ProductSearchRepository products, CustomerSkuListing listing) {
        this.customerSkus = customerSkus;
        this.variants = variants;
        this.products = products;
        this.listing = listing;
    }

    /**
     * Every field optional.
     *
     * @param search      matches the SKU, its name, its source variant's SKU and its product's name or code
     * @param product     matches the product's name or code alone
     * @param createdFrom the first day issued, in the business's time zone
     * @param createdTo   the last day issued, that day included
     */
    public record Search(String search, String sku, String name, UUID customerId, UUID productId, String product,
                         String sourceSku, List<CustomerSkuStatus> statuses, LocalDate createdFrom,
                         LocalDate createdTo) {
    }

    /**
     * @param product      null only if the product row vanished between the reads
     * @param sourceStatus the status of the variant the SKU was drawn on: a SKU is ordered only while that is on sale
     */
    public record Row(CustomerSkuListing.Listed listed, Instant createdAt, Instant obsoletedAt, ProductSummary product,
                      VariantStatus sourceStatus) {
    }

    public PageResponse<Row> list(Search criteria, int page, int size, String sort) {
        var found = customerSkus.findAll(specOf(criteria).and(orderedBy(SORT.parse(sort))), Pages.of(page, size));
        return PageResponse.of(rows(found.getContent()), found.getNumber(), found.getSize(),
                found.getTotalElements());
    }

    /** One SKU as a row of the list; empty for an id that is no customer's SKU. */
    public Optional<Row> find(UUID id) {
        return customerSkus.findById(id).map(sku -> rows(List.of(sku)).getFirst());
    }

    private List<Row> rows(List<CustomerSkuJpaEntity> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, ProductSummary> owners = products.summaries(found.stream().map(CustomerSkuJpaEntity::getProductId)
                .collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(ProductSummary::productId, Function.identity()));
        Map<UUID, VariantStatus> sources = variants.findAllById(found.stream().map(CustomerSkuJpaEntity::getVariantId)
                .distinct().toList()).stream()
                .collect(Collectors.toMap(VariantJpaEntity::getId, VariantJpaEntity::getStatus));
        List<CustomerSkuListing.Listed> listed = listing.listed(CustomerSkuService.views(found, variants));
        List<Row> rows = new ArrayList<>(found.size());
        for (int i = 0; i < found.size(); i++) {
            CustomerSkuJpaEntity sku = found.get(i);
            rows.add(new Row(listed.get(i), sku.getCreatedAt(), sku.getObsoletedAt(), owners.get(sku.getProductId()),
                    sources.get(sku.getVariantId())));
        }
        return rows;
    }

    private static Specification<CustomerSkuJpaEntity> specOf(Search c) {
        Specification<CustomerSkuJpaEntity> text = c.search() == null || c.search().isBlank() ? Specs.all()
                : Specs.<CustomerSkuJpaEntity>contains("sku", c.search())
                        .or(Specs.contains("name", c.search()))
                        .or(drawnOn(c.search()))
                        .or(ofProduct(c.search()));
        return text
                .and(Specs.contains("sku", c.sku()))
                .and(Specs.contains("name", c.name()))
                .and(Specs.eq("customerId", c.customerId()))
                .and(Specs.eq("productId", c.productId()))
                .and(c.product() == null || c.product().isBlank() ? Specs.all() : ofProduct(c.product()))
                .and(c.sourceSku() == null || c.sourceSku().isBlank() ? Specs.all() : drawnOn(c.sourceSku()))
                .and(Specs.in("status", c.statuses()))
                .and(issued(c.createdFrom(), c.createdTo()));
    }

    /** {@code createdFrom <= created_at < the day after createdTo}, both days the business's. */
    private static Specification<CustomerSkuJpaEntity> issued(LocalDate from, LocalDate to) {
        Specification<CustomerSkuJpaEntity> spec = Specs.all();
        if (from != null) {
            Instant start = from.atStartOfDay(BusinessCalendar.ZONE).toInstant();
            spec = spec.and((root, query, cb) -> cb.greaterThanOrEqualTo(root.get("createdAt"), start));
        }
        if (to != null) {
            Instant end = to.plusDays(1).atStartOfDay(BusinessCalendar.ZONE).toInstant();
            spec = spec.and((root, query, cb) -> cb.lessThan(root.get("createdAt"), end));
        }
        return spec;
    }

    private static Specification<CustomerSkuJpaEntity> ofProduct(String term) {
        return among("productId", ProductJpaEntity.class, Specs.<ProductJpaEntity>contains("name", term)
                .or(Specs.contains("code", term)));
    }

    private static Specification<CustomerSkuJpaEntity> drawnOn(String term) {
        return among("variantId", VariantJpaEntity.class, Specs.contains("sku", term));
    }

    /** {@code attribute IN (select id from E where ...)}: there is no JPA association to join. */
    private static <E> Specification<CustomerSkuJpaEntity> among(String attribute, Class<E> entity,
                                                                 Specification<E> where) {
        return (root, query, cb) -> {
            Subquery<UUID> sub = query.subquery(UUID.class);
            Root<E> other = sub.from(entity);
            sub.select(other.get("id")).where(where.toPredicate(other, query, cb));
            return root.get(attribute).in(sub);
        };
    }

    /**
     * The order, set here rather than through the page request: the product's name and the source variant's SKU are
     * other tables', which a {@link Sort} cannot name. Ends with the id, so equal values never move between pages. The
     * count query takes none.
     */
    private static Specification<CustomerSkuJpaEntity> orderedBy(Sort sort) {
        return (root, query, cb) -> {
            if (query.getResultType() == CustomerSkuJpaEntity.class) {
                List<Order> orders = new ArrayList<>();
                sort.forEach(order -> {
                    Expression<?> by = switch (order.getProperty()) {
                        case SOURCE_SKU -> read(query.subquery(String.class), VariantJpaEntity.class, "sku",
                                root.get("variantId"), cb);
                        case PRODUCT_NAME -> read(query.subquery(String.class), ProductJpaEntity.class, "name",
                                root.get("productId"), cb);
                        default -> root.get(order.getProperty());
                    };
                    orders.add(order.isAscending() ? cb.asc(by) : cb.desc(by));
                });
                orders.add(cb.asc(root.get("id")));
                query.orderBy(orders);
            }
            return cb.conjunction();
        };
    }

    /** {@code (select attribute from E where id = :id)}. */
    private static <E> Expression<String> read(Subquery<String> sub, Class<E> entity, String attribute,
                                               Expression<UUID> id, CriteriaBuilder cb) {
        Root<E> other = sub.from(entity);
        return sub.select(other.get(attribute)).where(cb.equal(other.get("id"), id));
    }
}
