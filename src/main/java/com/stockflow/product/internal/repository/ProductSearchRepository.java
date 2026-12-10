package com.stockflow.product.internal.repository;

import com.stockflow.product.api.ProductSummary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The read side of the product master — deliberately <b>not</b> part of {@code ProductRepository},
 * the aggregate's domain port.
 *
 * <p>{@code AggregateRepository}'s own javadoc, and {@code ArchitectureTest.
 * domainDoesNotDependOnFrameworks}, ban {@code Page}/{@code Pageable}/{@code Specification} from
 * anything in {@code internal.domain}. A list screen genuinely needs all three, so this interface
 * lives here instead, next to the port rather than on it — implemented by the same adapter class,
 * reachable only by this module's own service.</p>
 *
 * <p>The summary carries the brand name, which is not the aggregate's; it comes from a scalar subquery on the
 * entity, so a page of products is one query.</p>
 */
public interface ProductSearchRepository {

    Page<ProductSummary> search(ProductSearchCriteria criteria, Pageable pageable);

    /** As stored now: called after a write, it reads what the write left, flushed and refreshed. */
    Optional<ProductSummary> summary(UUID productId);

    /**
     * Every product of this brand, except the discontinued: the candidates a possible duplicate is looked for among
     * (SCRUM-88; kltn-docs 01 §4.3, chốt lại 2026-12-10: no category any more). The id is required.
     */
    List<ProductSummary> sameBrand(UUID brandId);

    /** The products named, in one query; an unknown id is left out. For a list of variants across products. */
    List<ProductSummary> summaries(Collection<UUID> productIds);
}
