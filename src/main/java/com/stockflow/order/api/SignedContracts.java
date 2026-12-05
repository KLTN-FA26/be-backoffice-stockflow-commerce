package com.stockflow.order.api;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The contracts signed in a period and who their orders are of, for the accountant's "Thanh toán theo hợp đồng"
 * (owner decision 2026-12-05): which contracts, not what was paid on them - the money is the payment module's. Read
 * only; also names the orders other reports list (the vehicle costs' manifests).
 */
public interface SignedContracts {

    /**
     * @param status DRAFT, SENT, CUSTOMER_SIGNED, SIGNED, COMPLETED, CANCELLED or LIQUIDATED, the order module's names
     */
    record SignedContract(UUID contractId, String contractNumber, UUID orderId, String orderNumber, UUID customerId,
                          LocalDate signedOn, String status) {
    }

    /** An order's number and customer. */
    record OrderRef(UUID orderId, String orderNumber, UUID customerId) {
    }

    /**
     * Every contract whose signing day is from {@code from} to {@code to}, both inclusive, whatever happened to it
     * since, the last signed first.
     *
     * @param customerIdOrNull one customer, or null for all
     */
    List<SignedContract> signedBetween(LocalDate from, LocalDate to, UUID customerIdOrNull);

    /** The orders asked for that exist, by id. */
    Map<UUID, OrderRef> orders(Collection<UUID> orderIds);
}
