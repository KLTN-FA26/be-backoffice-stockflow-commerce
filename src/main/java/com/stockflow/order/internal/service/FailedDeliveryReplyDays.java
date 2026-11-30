package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.ReturnPolicy;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * How long a customer has to answer after goods they made fail came back (WF-05 redelivery spec R3, R4): the days
 * printed on the order's contract, or - for a contract sent before the clause existed (A6) - the configured default.
 * The one place both are read, so the case's due day, the work queue's {@code overdue} and the reminder count the same
 * days ({@code DeliveryFailureCasesAdapter} and {@code SalesFollowUpsAdapter} say the same in SQL with
 * {@link #defaultDays()}).
 *
 * <p>Counted from the case's opening - the receipt confirmed (A5) - in whole calendar days of Asia/Ho_Chi_Minh, as a
 * return window is ({@link ReturnPolicy#endOfDays}): Sales' phone call to the customer is not recorded, so the day the
 * goods were seen back is the one fact both sides can point to.</p>
 */
@Component
class FailedDeliveryReplyDays {

    /**
     * The answer period of one order.
     *
     * @param days    the days the customer has
     * @param printed whether its contract prints them (R4's clause); false: the configured default reminds Sales, and
     *                no redelivery fee may be charged (A6, PR 2)
     */
    record ReplyDays(int days, boolean printed) {

        /**
         * When the period ends for goods received back at {@code goodsBackAt} (17 §4.15 step 66): the start of the day
         * after its last day.
         */
        Instant dueAt(Instant goodsBackAt) {
            return ReturnPolicy.endOfDays(Objects.requireNonNull(goodsBackAt, "goodsBackAt"), Duration.ofDays(days));
        }
    }

    private final SalesContractRepository contracts;
    private final int defaultDays;

    FailedDeliveryReplyDays(SalesContractRepository contracts, ContractProperties terms) {
        this.contracts = contracts;
        this.defaultDays = terms.failedDeliveryReplyDays();
    }

    /** The configured default, for a contract without the clause. */
    int defaultDays() {
        return defaultDays;
    }

    /** The period of {@code orderId}'s live contract, or the default when it has none or its contract has no clause. */
    ReplyDays of(UUID orderId) {
        Integer printed = contracts.findLiveByOrderId(orderId).map(SalesContract::failedDeliveryReplyDays)
                .orElse(null);
        return printed == null ? new ReplyDays(defaultDays, false) : new ReplyDays(printed, true);
    }
}
