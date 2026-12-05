package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.OrderRefund;
import com.stockflow.payment.internal.domain.RefundRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.UUID;

/** Paged lists of refunds for the accountant (4B-9, kltn-docs 15 §4.5). */
public interface RefundSearch {

    /** Refund records, newest first; every filter null means "any". */
    Page<RefundRecord> records(UUID customerId, UUID orderId, RefundRecord.Status status, Pageable pageable);

    /**
     * Orders with something refundable, the one whose refund (settlement, record, fee item) changed last first; {@code outstanding} true keeps the ones not yet
     * refunded in full, false those refunded in full, null all of them.
     */
    default Page<OrderRefund> orderRefunds(UUID customerId, Boolean outstanding, Pageable pageable) {
        return orderRefunds(customerId, null, outstanding, pageable);
    }

    /**
     * The same, of the orders of one of {@code customerIds} when it is not null (role screens Q-10: the customers the
     * caller answers for, ids from {@code customer :: api} matched in this schema). Never empty: a caller who answers
     * for no customer is answered without a read.
     */
    Page<OrderRefund> orderRefunds(UUID customerId, java.util.Collection<UUID> customerIds, Boolean outstanding,
                                   Pageable pageable);
}
