package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.CancellationRequest;
import com.stockflow.order.internal.domain.CancellationRequestStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.UUID;

/** The back-office queue of cancellation requests. */
public interface CancellationRequestSearch {

    /** {@code status} and {@code orderId} null mean "any". */
    default Page<CancellationRequest> search(CancellationRequestStatus status, UUID orderId, Pageable pageable) {
        return search(status, orderId, null, null, pageable);
    }

    /**
     * The same, also kept to the requests on orders of {@code customerId} (null: any) and of one of {@code customerIds}
     * (role screens Q-5, the customers the caller answers for; null: any). The order's customer is read in this
     * schema; the ids come from {@code customer :: api}, whose schema is not joined.
     *
     * @throws IllegalArgumentException for an empty {@code customerIds}: a caller who answers for no customer is
     *         answered without a read, never with every request
     */
    Page<CancellationRequest> search(CancellationRequestStatus status, UUID orderId, UUID customerId,
                                     java.util.Collection<UUID> customerIds, Pageable pageable);

    /**
     * What Sales weigh a request against (R5-6), of the orders a page of requests names.
     *
     * @param total             the order's total with VAT
     * @param printingStartedAt when its printing was recorded started (17 §4.7: from then on a cancellation costs a fee);
     *                          null before
     */
    record OrderFacts(UUID orderId, String orderNumber, UUID customerId, String status, java.math.BigDecimal total,
                      String currency, java.time.Instant printingStartedAt) {
    }

    /** {@link OrderFacts} of each of {@code orderIds} in one statement, by order id; an unknown id is absent. */
    java.util.Map<UUID, OrderFacts> orderFacts(java.util.Collection<UUID> orderIds);
}
