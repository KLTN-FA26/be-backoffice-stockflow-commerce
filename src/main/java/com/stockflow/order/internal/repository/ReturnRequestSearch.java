package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.ReturnReason;
import com.stockflow.order.internal.domain.ReturnResolution;
import com.stockflow.order.internal.domain.ReturnStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The paged lists of returns: the back-office queue and a customer's own. A projection of the header, never the
 * aggregate - a page of returns loads no lines, photos or history (list serves a row, detail the aggregate).
 */
public interface ReturnRequestSearch {

    /**
     * Every filter null (or empty) means "any".
     *
     * @param text            part of the RMA number or of the order number
     * @param vatAdjustment   true: resolved returns whose money needs an adjustment invoice (accounting's list)
     * @param customerIds     only the returns of these customers (role screens Q-8: the customers the caller answers
     *                        for, from {@code customer :: api}); null is any. Never empty: a caller who answers for no
     *                        customer is answered without a read, and an empty set here is refused loudly
     */
    record Criteria(List<ReturnStatus> statuses, UUID customerId, UUID orderId, String text, Boolean vatAdjustment,
                    java.util.Collection<UUID> customerIds) {

        public Criteria {
            if (customerIds != null && customerIds.isEmpty()) {
                throw new IllegalArgumentException(
                        "No customer to list: a caller who answers for none is answered without a read");
            }
            customerIds = customerIds == null ? null : List.copyOf(customerIds);
        }

        public Criteria(List<ReturnStatus> statuses, UUID customerId, UUID orderId, String text,
                        Boolean vatAdjustment) {
            this(statuses, customerId, orderId, text, vatAdjustment, null);
        }
    }

    /**
     * One return as a list shows it. {@code receiptDraftOpen} reads {@code open_draft_receipt_id} off the same header
     * row, so the flag costs no query per row (WF-05 BE-23).
     */
    record ReturnRequestRow(UUID id, String rmaNumber, UUID orderId, String orderNumber, UUID customerId,
                            ReturnStatus status, ReturnReason reason, ReturnResolution requestedResolution,
                            String channel, Instant requestedAt, Instant returnDeadline, BigDecimal settlementAmount,
                            BigDecimal refundedAmount, BigDecimal offsetAmount, String currency,
                            boolean vatAdjustmentRequired, Instant closedAt, long version, UUID shipmentId,
                            com.stockflow.order.internal.domain.ReturnRefusalReason refusalReason,
                            boolean receiptOpenable, boolean receiptDraftOpen, Instant decidedAt) {
    }

    Page<ReturnRequestRow> search(Criteria criteria, Pageable pageable);
}
