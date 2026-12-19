package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.domain.PricingPolicy;
import com.stockflow.order.internal.domain.SkuMarginBand;
import com.stockflow.order.internal.entity.PricingPolicyJpaEntity;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import com.stockflow.order.internal.entity.SkuMarginOverrideJpaEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The cost sheet tables to the pure cost and margin model and back (ADR-0021). */
public final class CostSheetPersistenceMapper {

    private CostSheetPersistenceMapper() {
    }

    public static CostSheet toDomain(SkuCostSheetJpaEntity row) {
        List<CostBreak> breaks = row.getBreaks().stream()
                .map(b -> new CostBreak(b.getMinCartons(), b.getUnitCost())).toList();
        return new CostSheet(row.getId(), row.getCustomerSkuId(), row.getSku(), row.getCustomerId(),
                CostSheet.Status.valueOf(row.getStatus()), row.getValidFrom(), row.getValidUntil(),
                CostSheet.Origin.valueOf(row.getOrigin()), row.getSourceSheetId(), row.getCopiedForPlateSetId(),
                row.getEnteredBy(),
                row.getEnteredAt(), row.getSupersededAt(), row.getSupersededById(), row.getNote(), breaks,
                row.getPricingRequestId(), row.getPricingRequestRouteId(), row.getClosedAt(), row.getVersion());
    }

    /** A new sheet's row with its breaks. */
    public static SkuCostSheetJpaEntity toNewRow(CostSheet sheet) {
        List<SkuCostSheetJpaEntity.Break> breaks = sheet.breaks().stream()
                .map(b -> new SkuCostSheetJpaEntity.Break(b.minCartons(), b.unitCost())).toList();
        return new SkuCostSheetJpaEntity(sheet.id(), sheet.customerSkuId(), sheet.sku(), sheet.customerId(),
                sheet.status().name(), sheet.validFrom(), sheet.validUntil(), sheet.origin().name(),
                sheet.sourceSheetId(), sheet.copiedForPlateSetId(), sheet.enteredBy(), sheet.enteredAt(), sheet.note(),
                breaks, sheet.pricingRequestId(), sheet.pricingRouteId());
    }

    public static SkuMarginBand toDomain(SkuMarginOverrideJpaEntity row) {
        Map<Integer, MarginPair> breaks = new LinkedHashMap<>();
        for (SkuMarginOverrideJpaEntity.BreakPair pair : row.getBreaks()) {
            breaks.put(pair.getMinCartons(), new MarginPair(pair.getMinMarkupPercent(),
                    pair.getTargetMarkupPercent()));
        }
        return new SkuMarginBand(row.getId(), row.getCostSheetId(),
                new MarginPair(row.getMinMarkupPercent(), row.getTargetMarkupPercent()), breaks, row.getReason(),
                row.getSetBy(), row.getSetAt(), row.getKeptFromOverrideId(), row.getVersion());
    }

    /** The band's values onto its row (new or loaded). */
    public static void apply(SkuMarginBand band, SkuMarginOverrideJpaEntity row) {
        List<SkuMarginOverrideJpaEntity.BreakPair> breaks = band.breakPairs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> new SkuMarginOverrideJpaEntity.BreakPair(band.costSheetId(), e.getKey(),
                        e.getValue().minPercent(), e.getValue().targetPercent()))
                .toList();
        row.apply(band.pair().minPercent(), band.pair().targetPercent(), breaks, band.reason(), band.setBy(),
                band.setAt(), band.keptFromBandId());
    }

    public static PricingPolicy toDomain(PricingPolicyJpaEntity row) {
        return new PricingPolicy(new MarginPair(row.getMinMarkupPercent(), row.getTargetMarkupPercent()),
                row.getSuggestedPriceStep(), row.getCostValidityDays(), row.getCostExpiryNoticeDays(),
                row.getCostDigestTime(), row.getCostRequestDueHours(), row.getPriceReviewDueHours(),
                row.getRouteDueHours());
    }
}
