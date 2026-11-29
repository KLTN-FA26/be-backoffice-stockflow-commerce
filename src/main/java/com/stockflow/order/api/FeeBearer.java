package com.stockflow.order.api;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Who bears a cancellation or closure fee (kltn-docs 15 §4.6 steps 18-19, 17 §4.8 steps 30, 33; open questions D46,
 * D50): the customer - paid from what was collected, a shortfall owed on a fee item - or the company, whose cost it then
 * is: the customer pays nothing and is refunded as if no fee was kept. Sales choose it with every fee, with no default
 * (D46); a percentage of what was collected is always the customer's.
 */
public enum FeeBearer {
    CUSTOMER,
    COMPANY;

    /**
     * What one order's fees say of who bore them, for the back office (HOP-DONG-API-2 §C7): the cancellation's bearer,
     * and what the company bore - its cancellation fee and its closures' fees.
     *
     * @param cancellationFeeBearer who bears the cancellation's fee; null for none, and for an order cancelled before
     *                              the bearer was recorded
     * @param companyBorneFee       the agreed amounts the company bore on the order, whole; zero for none
     */
    public record OfOrder(FeeBearer cancellationFeeBearer, BigDecimal companyBorneFee) {

        public static final OfOrder NONE = new OfOrder(null, BigDecimal.ZERO);

        public OfOrder {
            Objects.requireNonNull(companyBorneFee, "companyBorneFee");
        }
    }
}
