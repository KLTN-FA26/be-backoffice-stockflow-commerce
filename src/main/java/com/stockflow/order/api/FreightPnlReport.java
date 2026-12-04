package com.stockflow.order.api;

import com.stockflow.common.api.PageResponse;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

/**
 * The profit and loss of carriage over a period (owner decision 2026-12-04; pricing plan 2026-12-03 section 5): per
 * order, the shipping fee charged against the vehicle budget its quote was sent with - the figures of the order's own
 * freight margin - for the orders whose contract was signed in the months asked. Staff figures; read only.
 */
public interface FreightPnlReport {

    /** The widest period one report covers, in months. */
    int MAX_MONTHS = 12;

    /**
     * @param from       the first month, inclusive
     * @param to         the last month, inclusive; at most {@link #MAX_MONTHS} months counting {@code from}
     * @param customerId one customer; null for all
     * @param sort       margin, marginPercent, shippingFeeCharged, vehicleBudget, contractSignedOn or orderNumber, with
     *                   {@code ,asc} / {@code ,desc}; default margin ascending (the worst first)
     * @throws com.stockflow.common.error.BusinessException 400 {@code VALIDATION_FAILED} for a period ending before it
     *         starts or longer than {@link #MAX_MONTHS} months, or a sort outside the list
     */
    Report report(YearMonth from, YearMonth to, UUID customerId, int page, int size, String sort);

    /**
     * @param totals over every order of the filter, not only the page
     * @param rows   the page asked
     */
    record Report(YearMonth from, YearMonth to, Totals totals, PageResponse<Row> rows) {
    }

    /**
     * @param shippingFeeCharged the SHIPPING_FEE of every order of the filter, excl. VAT
     * @param vehicleCost        the vehicles as priced at the send, over every order that has them
     * @param vehicleBudget      cost plus contingency, over the priced orders only; null when none is priced
     * @param margin             charged - budget over the priced orders only; null when none is priced
     * @param marginPercent      margin x 100 / vehicleBudget, two decimals; null when none is priced
     * @param orders             the orders of the filter, priced or not
     */
    record Totals(BigDecimal shippingFeeCharged, BigDecimal vehicleCost, BigDecimal vehicleBudget, BigDecimal margin,
                  BigDecimal marginPercent, long orders) {
    }

    /**
     * One order: the fields of its freight margin, with its customer and the day its contract was signed.
     *
     * @param contractSignedOn the day the order's first contract was signed: what the period is read against
     */
    record Row(UUID orderId, String orderNumber, UUID customerId, LocalDate contractSignedOn, UUID quoteId,
               Integer quoteRevision, String budgetStatus, String notPricedReason, BigDecimal contingencyPercent,
               BigDecimal shippingFeeCharged, BigDecimal vehicleCost, BigDecimal vehicleBudget, BigDecimal distanceFee,
               BigDecimal margin, BigDecimal marginPercent, List<Batch> batches) {

        public Row {
            batches = batches == null ? List.of() : List.copyOf(batches);
        }
    }

    /** One delivery batch, as the order's freight margin gives it. */
    record Batch(int batchNo, BigDecimal charged, BigDecimal vehicleCost, BigDecimal vehicleBudget,
                 BigDecimal distanceFee, BigDecimal margin) {
    }
}
