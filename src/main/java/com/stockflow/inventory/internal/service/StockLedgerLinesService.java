package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.StockLedgerLines;
import com.stockflow.inventory.internal.repository.StockLedgerLineSearch;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * {@link StockLedgerLines}: the warehouse checked against the caller's own first (BR-SEC-002), as the totals limit
 * theirs, then named by its prefix - the ledger knows a warehouse only by the prefix of its location codes (06 BR-13).
 * The days are the totals' business days, so a line is listed in exactly the period whose totals count it.
 */
@Service
@Transactional(readOnly = true)
class StockLedgerLinesService implements StockLedgerLines {

    private final StockLedgerLineSearch search;
    private final WarehouseService warehouses;

    StockLedgerLinesService(StockLedgerLineSearch search, WarehouseService warehouses) {
        this.search = search;
        this.warehouses = warehouses;
    }

    @Override
    public PageResponse<Line> lines(UUID warehouseId, String sku, LocalDate from, LocalDate to, int page, int size) {
        if (warehouseId == null || sku == null || sku.isBlank() || from == null || to == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A warehouse, a SKU and both days are required",
                    List.of(new FieldError(warehouseId == null ? "warehouseId" : sku == null || sku.isBlank() ? "sku"
                            : from == null ? "from" : "to", "is required", "NotNull")));
        }
        if (from.isAfter(to)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The period starts after it ends",
                    List.of(new FieldError("from", "must not be after 'to'", "RangeInverted")));
        }
        Pageable pageable = Pages.of(page, size);
        WarehouseScope.requireWarehouse(warehouseId);
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId).orElseThrow(() -> new BusinessException(
                ErrorCode.WAREHOUSE_NOT_FOUND, "No warehouse " + warehouseId));
        String code;
        try {
            code = new Sku(sku).code();
        } catch (IllegalArgumentException malformed) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Not a SKU: " + sku,
                    List.of(new FieldError("sku", "is not a SKU", "Pattern")));
        }
        Instant since = from.atStartOfDay(BusinessCalendar.ZONE).toInstant();
        Instant until = to.plusDays(1).atStartOfDay(BusinessCalendar.ZONE).toInstant();
        long total = search.count(warehouse.prefix(), code, since, until);
        List<Line> items = total == 0 ? List.of()
                : search.page(warehouse.prefix(), code, since, until, pageable.getOffset(), pageable.getPageSize());
        return PageResponse.of(items, pageable.getPageNumber(), pageable.getPageSize(), total);
    }
}
