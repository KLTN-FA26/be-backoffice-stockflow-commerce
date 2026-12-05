package com.stockflow.product.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.internal.domain.Product;
import com.stockflow.product.internal.domain.ProductChangeType;
import com.stockflow.product.internal.domain.ProductId;
import com.stockflow.product.internal.domain.ProductRepository;
import com.stockflow.product.internal.repository.ProductChangeLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/**
 * The product's publication moves (kltn-docs 01 §4.5 step 1, §4.9, chốt lại 2026-12-04, vòng đời mới), called only
 * by the catalog's publication ({@code ProductPublicationAdapter}).
 *
 * <p>A bean of its own rather than methods of {@link ProductServiceImpl}: the adapter would otherwise depend on the
 * concrete class of the {@code ProductService} bean, and every module test that mocks {@code ProductService} replaces
 * that bean with a mock of the interface, so the context would not start.</p>
 */
@Service
@Transactional
class ProductPublishing {

    private final ProductRepository products;
    private final ProductVariantService variants;
    private final ProductEventPublisher events;
    private final ProductChangeLogRepository history;
    private final Clock clock;

    ProductPublishing(ProductRepository products, ProductVariantService variants, ProductEventPublisher events,
                      ProductChangeLogRepository history, Clock clock) {
        this.products = products;
        this.variants = variants;
        this.events = events;
        this.history = history;
        this.clock = clock;
    }

    /**
     * DRAFT or UNPUBLISHED to PUBLISHED, and the variants the product took off with it back on (kltn-docs 01 §4.5
     * step 1, §4.9 step 2). The catalog's publication has locked the product row already; it is locked again here
     * through the aggregate's repository, a no-op in the same transaction. The product moves first, so a variant is
     * published only on a published product ({@code tg_variants_published_product}). Publishing a published product
     * writes nothing.
     *
     * @return the variants that stayed UNPUBLISHED because they may no longer be published on their own (G19)
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "product", resourceId = "#productId")
    public List<UUID> publish(UUID productId, String by) {
        Product product = requireProductForUpdate(productId);
        ProductStatus from = product.status();
        if (!product.publish(clock.instant())) {
            return List.of();
        }
        save(product);
        history.record(productId, ProductChangeType.PUBLISHED, null, from.name(), ProductStatus.PUBLISHED.name(), null,
                List.of());
        return variants.republishWithProduct(productId, by);
    }

    /**
     * PUBLISHED to UNPUBLISHED with a reason, and every PUBLISHED variant with it, cause PRODUCT (kltn-docs 01 §4.9
     * step 1). The aggregate refuses a blank reason or a product that is not published before anything changes;
     * orders already running are not touched (BR-04).
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "product", resourceId = "#productId")
    public void unpublish(UUID productId, String reason) {
        Product product = requireProductForUpdate(productId);
        ProductStatus from = product.status();
        product.unpublish(reason, clock.instant());
        variants.unpublishWithProduct(productId, product.unpublishReason());
        save(product);
        history.record(productId, ProductChangeType.UNPUBLISHED, null, from.name(),
                ProductStatus.UNPUBLISHED.name(), product.unpublishReason(), List.of());
    }

    /** Events are drained from the instance that recorded them: {@code save} returns a fresh one. */
    private void save(Product product) {
        products.save(product);
        events.publishEventsOf(product);
    }

    private Product requireProductForUpdate(UUID productId) {
        return products.findForUpdate(new ProductId(productId))
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "No product with id " + productId));
    }
}
