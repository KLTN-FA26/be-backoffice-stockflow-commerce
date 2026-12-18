package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.Specs;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import com.stockflow.order.internal.entity.SkuMarginOverrideJpaEntity;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDate;
import java.util.UUID;

/**
 * The filters of the cost sheet list ("Giá vốn & khung giá", THIET-KE k.1) the database answers; the print product type
 * and the layer are another module's facts and narrow the candidates in the service.
 */
public final class CostSheetSpecs {

    private CostSheetSpecs() {
    }

    /**
     * The sheets in force: the list's rows. Since the quote rework (D4) every sheet in force costs a line of a pricing
     * request - one per SKU and request - and the SKU-level sheets of before are CLOSED, read on a SKU's own history.
     */
    public static Specification<SkuCostSheetJpaEntity> active() {
        return Specs.eq("status", "ACTIVE");
    }

    /** The sheets of pricing request {@code requestId}; null: every request. */
    public static Specification<SkuCostSheetJpaEntity> pricingRequest(UUID requestId) {
        return Specs.eq("pricingRequestId", requestId);
    }

    public static Specification<SkuCostSheetJpaEntity> customer(UUID customerId) {
        return Specs.eq("customerId", customerId);
    }

    public static Specification<SkuCostSheetJpaEntity> skuContains(String term) {
        return Specs.contains("sku", term);
    }

    /** Not past its last day on {@code today} ({@code valid}) or past it; null: either. */
    public static Specification<SkuCostSheetJpaEntity> validOn(LocalDate today, Boolean valid) {
        if (valid == null) {
            return Specs.all();
        }
        return (root, query, cb) -> valid
                ? cb.greaterThanOrEqualTo(root.get("validUntil"), today)
                : cb.lessThan(root.get("validUntil"), today);
    }

    /** Still valid on {@code today} and ending within {@code days} days of it; null: no filter. */
    public static Specification<SkuCostSheetJpaEntity> endingWithin(LocalDate today, Integer days) {
        if (days == null) {
            return Specs.all();
        }
        return (root, query, cb) -> cb.between(root.get("validUntil"), today, today.plusDays(days));
    }

    /** With a SKU band of its own ({@code true}) or without; null: either. */
    public static Specification<SkuCostSheetJpaEntity> hasOwnBand(Boolean own) {
        if (own == null) {
            return Specs.all();
        }
        return (root, query, cb) -> {
            Subquery<UUID> band = query.subquery(UUID.class);
            Root<SkuMarginOverrideJpaEntity> override = band.from(SkuMarginOverrideJpaEntity.class);
            band.select(override.get("id")).where(cb.equal(override.get("costSheetId"), root.get("id")));
            return own ? cb.exists(band) : cb.not(cb.exists(band));
        };
    }
}
