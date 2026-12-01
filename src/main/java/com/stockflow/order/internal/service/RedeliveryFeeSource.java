package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.spi.QuoteShippingEstimator;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Where a redelivery fee suggestion comes from (WF-05 redelivery spec §3.9.4; D58 (4), point C): an ordered chain the
 * suggestion service asks in turn, keeping the first answer that prices the trip. Round one ships one source,
 * {@link VehicleRentalFeeSource} - vehicles x the reference rental price of the vehicle type. A live carrier quote
 * (Ahamove, D58 point C, not decided) is one more source ahead of it, backed by an {@code order :: spi} interface that
 * fulfillment - which owns the carrier connections - implements; the endpoint, the table (its {@code source} CHECK
 * widened) and the API's parse-tolerant {@code source} do not change.
 */
interface RedeliveryFeeSource {

    /**
     * What a source is asked.
     *
     * @param warehouseId the warehouse the goods came back to, and leave from again
     * @param returned    the returned cartons, measured: every carton of the case's units, opened ones included - the
     *                    redelivery carries the units, whatever stock covers them
     * @param nextBatch   the next batch's cartons, measured, for {@link RedeliveryMode#WITH_NEXT_BATCH}; null for a
     *                    trip of its own
     */
    record FeeQuestion(UUID orderId, UUID caseId, RedeliveryMode mode, UUID warehouseId,
                       List<QuoteShippingEstimator.Carton> returned, List<QuoteShippingEstimator.Carton> nextBatch) {
    }

    /**
     * A source's answer.
     *
     * @param amount           whole VND before VAT, or null when the source could not price the trip
     * @param notPricedBecause why not, when {@code amount} is null ({@code NO_PRICED_VEHICLE}, {@code TIMED_OUT})
     * @param source           the source's code, stored and shown ({@code VEHICLE_RENTAL_ESTIMATE})
     * @param withReturnedGoods the vehicle options the trip with the returned goods was priced from (with the next
     *                         batch's cartons too, for {@link RedeliveryMode#WITH_NEXT_BATCH}); empty for a source that
     *                         plans no vehicles
     * @param nextBatchAlone   the next batch's own options, for {@link RedeliveryMode#WITH_NEXT_BATCH}; else empty
     */
    record SourcedFee(BigDecimal amount, String currency, String source, String notPricedBecause,
                      List<QuoteShippingEstimator.VehicleOption> withReturnedGoods,
                      List<QuoteShippingEstimator.VehicleOption> nextBatchAlone) {

        public SourcedFee {
            withReturnedGoods = withReturnedGoods == null ? List.of() : List.copyOf(withReturnedGoods);
            nextBatchAlone = nextBatchAlone == null ? List.of() : List.copyOf(nextBatchAlone);
        }

        boolean priced() {
            return amount != null;
        }
    }

    /** The source's answer, or empty when it has none to give (not configured, not reachable). */
    Optional<SourcedFee> price(FeeQuestion question);
}
