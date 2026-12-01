package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.FreightOverrunRule;
import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A trip's budget, the check of a booking's price against it, and the freight overrun reviews (VC-11, VC-12;
 * HOP-DONG-API §1.9, §1.10, §3.4 F1, F3, F5-F10). A booking whose price excluding VAT reaches the trip's budget plus the
 * threshold is refused ({@code FREIGHT_OVERRUN_APPROVAL_REQUIRED}) until the dispatcher asks and the Sales Manager
 * approves; the approval then covers a booking of the same load, carrier and budget up to the approved price.
 *
 * <p>Lock order. A booking checks under its own locks (plan vehicle → load row) and reads the reviews without a lock; a
 * request locks the load row only (the last lock a booking takes, so the two queue up on it and never cross); a
 * decision locks the review row only. An approval racing a booking is therefore seen whole or not at all: the booking
 * read the review either before (still REQUESTED: refused, book again) or after the decision committed.</p>
 */
public interface FreightOverrunReviews {

    /**
     * A booking's price.
     *
     * @param exclVat     excluding VAT; null when the carrier gave no price for the planned vehicle just now
     * @param vat         the carrier's VAT of it; null for a typed price
     * @param serviceCode the API carrier's service code of the planned vehicle; null for a typed price
     */
    record Price(BigDecimal exclVat, BigDecimal vat, FreightOverrunRule.PriceSource source, String serviceCode) {

        /** The price the dispatcher agreed with a carrier booked by hand, excluding VAT (O-8). */
        public static Price agreed(BigDecimal exclVat) {
            return new Price(exclVat, null, FreightOverrunRule.PriceSource.DISPATCHER, null);
        }

        public boolean available() {
            return exclVat != null;
        }
    }

    record OrderRef(UUID orderId, String orderNumber, String customerName) { }

    /**
     * A review as the screens show it (HOP-DONG-API F5 {@code FreightOverrunReviewResponse}).
     *
     * @param usable APPROVED and the load's trip budget still equals the one approved: it can cover a booking
     */
    record ReviewView(UUID id, String status, UUID loadId, String loadCode, String loadStatus, UUID warehouseId,
                      String warehouseName, UUID carrierId, String carrierName, String vehicleTypeCode,
                      String vehicleTypeName, BigDecimal priceExclVat, String priceSource, String serviceCode,
                      Instant pickupAt, BigDecimal freightBudget, String budgetStatus, BigDecimal thresholdPercent,
                      BigDecimal overrunPercent, BigDecimal approvalLimit, List<OrderRef> orders, String requestNote,
                      Instant requestedAt, UUID requestedBy, String requestedByName, Instant decidedAt,
                      UUID decidedBy, String decidedByName, String decisionNote, boolean usable, long version) { }

    record OrderBudget(UUID orderId, String orderNumber, String customerName, int cartons, BigDecimal budget) { }

    /**
     * The trip's budget as it stands (F3).
     *
     * @param approvalLimit   the price from which an approval is needed, whole VND, for display; null without budget
     * @param approvedReviews the approved reviews usable now (same budget)
     */
    record BudgetView(UUID loadId, String loadCode, BigDecimal freightBudget, String budgetStatus,
                      BigDecimal thresholdPercent, BigDecimal approvalLimit, int cartons, int cartonsWithoutBudget,
                      List<OrderBudget> orders, ReviewView pendingReview, List<ReviewView> approvedReviews,
                      ReviewView lastRejected) {

        /** The rule of §1.10 on these figures, for the price table (F2): whether booking at {@code price} needs one. */
        public boolean needsApproval(BigDecimal price) {
            return FreightOverrunRule.needsApproval(LoadFreightBudget.Status.valueOf(budgetStatus), freightBudget,
                    thresholdPercent, price);
        }
    }

    /**
     * F5.
     *
     * @param agreedPrice required for a carrier booked by hand, refused for an API carrier (whose estimate is taken)
     */
    record Request(UUID requestId, UUID carrierId, BigDecimal agreedPrice, Instant pickupAt, List<UUID> stopShipmentIds,
                   String note) { }

    /** @param created false: the same request id again, answered with the review it made */
    record Requested(ReviewView review, boolean created) { }

    /**
     * The check of §1.10, in the booking's transaction under its locks: the trip's budget now, the threshold now, and
     * the approved reviews of this load and carrier. Answers what the booking records.
     *
     * @return the price to record; null for a trip with no budget whose carrier gave no price (it books as before)
     * @throws com.stockflow.common.error.BusinessException 409 {@code FREIGHT_PRICE_UNAVAILABLE} (no price, the trip has
     *         a budget); 409 {@code FREIGHT_OVERRUN_APPROVAL_REQUIRED} (at or above the threshold and no approval
     *         covers it; field errors and details carry the price, the budget, the overrun and the threshold)
     */
    DispatchLoad.BookedPrice priceForBooking(UUID loadId, String loadCode, UUID carrierId, Price price, Instant at);

    /**
     * An API carrier's price of the load's planned vehicle now, from {@link CarrierEstimatePreview} with exactly the
     * arguments of the booking dialog, so that its three-minute cache answers the figure the dispatcher just saw. No
     * transaction may be open. Never throws for the carrier: no price is {@link Price#available()} false.
     */
    Price carrierPrice(UUID loadId, UUID carrierId, Instant pickupAt, List<UUID> stopShipmentIds);

    /** F3. @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE} */
    BudgetView budget(UUID loadId);

    /**
     * F5: asks to book at a price that needs approval.
     *
     * @throws com.stockflow.common.error.BusinessException 404 {@code LOAD_NOT_FOUND}, {@code CARRIER_NOT_FOUND}; 409
     *         {@code INVALID_LOAD_TRANSITION}, {@code FREIGHT_OVERRUN_NOT_NEEDED}, {@code FREIGHT_OVERRUN_REVIEW_PENDING},
     *         {@code FREIGHT_PRICE_UNAVAILABLE}; 400 {@code VALIDATION_FAILED}
     */
    Requested request(UUID loadId, Request request, CurrentUser actor);

    /** F6. @throws com.stockflow.common.error.BusinessException 404, 409 {@code OPTIMISTIC_LOCK}, {@code ..._NOT_PENDING}; 403 {@code ..._SELF} */
    ReviewView approve(UUID reviewId, long version, String note, CurrentUser actor);

    /** F7. As {@link #approve}, the reason required. */
    ReviewView reject(UUID reviewId, long version, String reason, CurrentUser actor);

    /** F8: the dispatcher of the load's warehouse withdraws a request still waiting. */
    ReviewView withdraw(UUID reviewId, long version, CurrentUser actor);

    /**
     * F9: REQUESTED oldest first, the others newest first; limited to the caller's warehouses.
     *
     * @param status one of REQUESTED, APPROVED, REJECTED, WITHDRAWN, or null for all
     */
    PageResponse<ReviewView> list(String status, UUID warehouseId, int page, int size);

    /** F10. */
    ReviewView get(UUID reviewId);
}
