package com.stockflow.order.internal.service;

import com.stockflow.order.api.PlateCostsBorne;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * "Tiền khuôn công ty chịu" for the margin report (SOAT-CODE-8 BLOCKER, coordinator choice C1; LUONG-NGHIEP-VU 4.3):
 * the plate sets made in a period whose making no order pays for in full. One SQL statement for the facts
 * ({@link PlateUsageQuery#borne}), one for the SKUs; a backfilled set, one with no cost entered and a set made for every
 * run are not in it (a backfill is history; every run's plates are on the quote that prints them).
 */
@Service
class PlateCostsBorneService implements PlateCostsBorne {

    private final PlateUsageQuery usage;

    PlateCostsBorneService(PlateUsageQuery usage) {
        this.usage = usage;
    }

    @Override
    @Transactional(readOnly = true)
    public List<PlateCostBorne> madeBetween(LocalDate from, LocalDate to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (to.isBefore(from)) {
            return List.of();
        }
        List<PlateUsageQuery.BorneRow> rows = usage.borne(from, to);
        Map<UUID, List<PlateUsageQuery.SkuRef>> skus = usage.skusOf(rows.stream()
                .map(PlateUsageQuery.BorneRow::plateSetId).distinct().toList());
        return rows.stream().map(row -> new PlateCostBorne(row.plateSetId(),
                skus.getOrDefault(row.plateSetId(), List.of()).stream().map(PlateUsageQuery.SkuRef::sku).sorted()
                        .toList(), row.datedOn(), Kind.valueOf(row.kind()), row.amount(), row.orderId())).toList();
    }
}
