package com.stockflow.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The shipping surcharge agreed with the customer when the delivery address of a signed contract's order changes
 * (HOP-DONG-API-2 AC, QUYET-DINH C3): charged as an installment of its own, so the money is owed and collected like
 * every other part of the contract, and kept apart from the fixed shipping fee the contract priced.
 *
 * <p>Called by the order module, in the transaction that records the address change, and implemented here: the
 * installments are payment's, and {@code order} already depends on {@code payment :: api}.</p>
 */
public interface AddressChangeFees {

    /**
     * Opens the ADDRESS_CHANGE_FEE item of the order's contract, due with three days to pay; in the caller's transaction, after the
     * caller locked the order row (the {@link InstallmentOrders} lock order: the order before payment's rows). Returns
     * the new installment id. The item's amount is {@code surcharge + taxAmount}: the surcharge before VAT (&gt; 0) and
     * its VAT as the order taxes its shipping fee line (&gt;= 0, computed by the caller, §C3), both whole VND. Payment
     * keeps no rate: the invoice is invoicing's (§C3.2).
     */
    UUID charge(ChargeAddressChange command);

    /**
     * @param orderId         the order whose delivery address changed; its contract is signed
     * @param addressChangeId the address change the surcharge was agreed for
     * @param surcharge       before VAT, whole VND, &gt; 0
     * @param taxAmount       its VAT, whole VND, &gt;= 0
     * @param chargedBy       who recorded the change
     * @param chargedAt       when
     */
    record ChargeAddressChange(UUID orderId, UUID addressChangeId, BigDecimal surcharge, BigDecimal taxAmount,
                               UUID chargedBy, Instant chargedAt) {
    }
}
