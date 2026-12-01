package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A freight overrun review (VC-12; HOP-DONG-API F5): a request to book a trip at a price at or above its budget plus the
 * threshold, and the Sales Manager's decision. Amounts are VND excluding VAT.
 *
 * @param status         REQUESTED, APPROVED, REJECTED or WITHDRAWN
 * @param priceSource    CARRIER_ESTIMATE (an API carrier's estimate, with {@code serviceCode}) or DISPATCHER (typed)
 * @param freightBudget  the trip's budget when it was asked
 * @param budgetStatus   FULL or PARTIAL (some cartons had no budget and counted 0)
 * @param overrunPercent how far over the budget, 2 decimals; null for a budget of 0
 * @param approvalLimit  the price from which an approval was needed, whole VND, for display
 * @param usable         APPROVED and the load's trip budget still equals {@code freightBudget}: it covers a booking of
 *                       the same carrier up to {@code priceExclVat}
 * @param version        send it back with a decision
 */
public record FreightOverrunReviewResponse(UUID id, String status, UUID loadId, String loadCode, String loadStatus,
                                           UUID warehouseId, String warehouseName, UUID carrierId, String carrierName,
                                           String vehicleTypeCode, String vehicleTypeName, BigDecimal priceExclVat,
                                           String priceSource, String serviceCode, Instant pickupAt,
                                           BigDecimal freightBudget, String budgetStatus, BigDecimal thresholdPercent,
                                           BigDecimal overrunPercent, BigDecimal approvalLimit, List<Order> orders,
                                           String requestNote, Instant requestedAt, UUID requestedBy,
                                           String requestedByName, Instant decidedAt, UUID decidedBy,
                                           String decidedByName, String decisionNote, boolean usable, long version) {

    /** An order on the load's manifest. */
    public record Order(UUID orderId, String orderNumber, String customerName) { }
}
