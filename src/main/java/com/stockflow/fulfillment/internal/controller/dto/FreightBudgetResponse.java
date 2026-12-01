package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * A trip's budget as it stands (VC-11; HOP-DONG-API F3): the per-carton budgets of the cartons on the vehicle, fixed
 * on the order lines when their quotes were sent, summed and rounded once. Staff only: never shown to a customer.
 *
 * @param freightBudget        null when no carton has a budget ({@code budgetStatus} NONE: the price is not checked)
 * @param budgetStatus         FULL, PARTIAL (cartons without a budget count 0) or NONE
 * @param thresholdPercent     the overrun threshold in force (VC-12, VC-14)
 * @param approvalLimit        the price from which the Sales Manager must approve, whole VND; null unless FULL
 * @param cartonsWithoutBudget of {@code cartons}, those whose order line has no budget
 * @param approvedReviews      the approved reviews usable now (same budget): a booking of their carrier up to their
 *                             price goes through
 * @param lastRejected         the latest rejection, with its reason
 * @param freightCheck         CHECKED (FULL), SKIPPED_NO_BUDGET (NONE) or SKIPPED_INCOMPLETE_BUDGET (PARTIAL): only a
 *                             trip whose every carton has a budget is checked (review fix 2026-12-01)
 */
public record FreightBudgetResponse(UUID loadId, String loadCode, BigDecimal freightBudget, String budgetStatus,
                                    BigDecimal thresholdPercent, BigDecimal approvalLimit, int cartons,
                                    int cartonsWithoutBudget, List<Order> orders,
                                    FreightOverrunReviewResponse pendingReview,
                                    List<FreightOverrunReviewResponse> approvedReviews,
                                    FreightOverrunReviewResponse lastRejected, String freightCheck) {

    /** @param budget the order's cartons' budgets on this vehicle, whole VND; null when none has one */
    public record Order(UUID orderId, String orderNumber, String customerName, int cartons, BigDecimal budget) { }
}
