package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What a warehouse prints (owner decision 2026-12-22, ADR-0023): the customers' goods are printed at the warehouse their
 * order ships from, so there is no producer to choose any more - the Production Coordinator chooses the warehouse, and
 * this says which print methods it can print and how long it takes from sending a production order to the goods in stock
 * (default 14 days, open question B44), which the late warnings measure against (17 §4.12).
 *
 * <p>A warehouse prints <b>only</b> the methods it declares: one that declares none prints nothing, and no order can be
 * given to it that has a line to print by a method. For each method it may state its own minimum order quantity and lead
 * time ({@link WarehousePrintTerms}); what it leaves unstated is the method's default. Which methods may be declared
 * (only ACTIVE ones) is the service's to check: the methods belong to {@code product}.</p>
 *
 * <p>The warehouse itself - its code, name, address, whether it is active - is {@code warehouse}'s and is not repeated
 * here. A warehouse nobody declared anything for has no row: {@link #none}.</p>
 */
public final class WarehousePrintProfile {

    /** The default standard lead time (open question B44). */
    public static final int DEFAULT_LEAD_DAYS = 14;

    private final UUID warehouseId;
    private int standardLeadDays;
    /** The methods it prints, each with what it states for it; insertion order kept for a stable answer. */
    private Map<UUID, WarehousePrintTerms> printMethods;
    /** Null while nothing was ever declared for the warehouse. */
    private final Long version;

    /** Restores one as stored. */
    public WarehousePrintProfile(UUID warehouseId, int standardLeadDays, Map<UUID, WarehousePrintTerms> printMethods,
                                 Long version) {
        this.warehouseId = Objects.requireNonNull(warehouseId, "warehouseId");
        this.standardLeadDays = standardLeadDays;
        this.printMethods = copy(printMethods);
        this.version = version;
    }

    /** The profile of a warehouse nothing was declared for: the default lead time, no method printed. */
    public static WarehousePrintProfile none(UUID warehouseId) {
        return new WarehousePrintProfile(warehouseId, DEFAULT_LEAD_DAYS, Map.of(), null);
    }

    /**
     * What it prints from now on, replacing methods and figures whole (null terms: nothing stated); an empty map: it
     * prints nothing. A null lead time is the default (B44).
     *
     * @throws BusinessException {@code VALIDATION_FAILED} for a lead time out of 1-365 days or a null method id
     */
    public void declare(Integer leadDays, Map<UUID, WarehousePrintTerms> methods) {
        int lead = leadDays == null ? DEFAULT_LEAD_DAYS : leadDays;
        if (lead < 1 || lead > WarehousePrintTerms.MAX_LEAD_TIME_DAYS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The standard lead time is 1 to 365 days");
        }
        this.printMethods = copy(methods);
        this.standardLeadDays = lead;
    }

    private static Map<UUID, WarehousePrintTerms> copy(Map<UUID, WarehousePrintTerms> methods) {
        Map<UUID, WarehousePrintTerms> copied = new LinkedHashMap<>();
        Objects.requireNonNull(methods, "printMethods").forEach((methodId, terms) -> {
            if (methodId == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A print method is named by its id");
            }
            copied.put(methodId, terms == null ? WarehousePrintTerms.NONE : terms);
        });
        return Collections.unmodifiableMap(copied);
    }

    /** Whether it prints by the method of id {@code methodId}: only when it declares it. */
    public boolean prints(UUID methodId) {
        return printMethods.containsKey(methodId);
    }

    public UUID warehouseId() { return warehouseId; }
    public int standardLeadDays() { return standardLeadDays; }
    /** The print methods it prints with what it states for each; empty when it prints nothing. */
    public Map<UUID, WarehousePrintTerms> printMethods() { return printMethods; }
    /** Null while nothing was ever declared for the warehouse. */
    public Long version() { return version; }
}
