package com.stockflow.payment.internal.controller;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.api.BatchDeliveries;
import com.stockflow.payment.api.FeeBearer;
import com.stockflow.payment.api.VietQr;
import com.stockflow.payment.internal.controller.dto.InstallmentResponse;
import com.stockflow.payment.internal.controller.dto.InstallmentTransferResponse;
import com.stockflow.payment.internal.controller.dto.OrderInstallmentsResponse;
import com.stockflow.payment.internal.controller.dto.OrderRefundResponse;
import com.stockflow.payment.internal.controller.dto.PaymentReceiptResponse;
import com.stockflow.payment.internal.controller.dto.RefundRecordResponse;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.OrderRefund;
import com.stockflow.payment.internal.domain.OrderSettlement;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.domain.RefundRecord;
import com.stockflow.payment.internal.domain.RefundStanding;
import com.stockflow.payment.internal.service.InstallmentService;
import com.stockflow.payment.internal.service.RefundService;

import java.util.List;

/**
 * The payment module's wire shapes, built from its domain types. Hand-written: the records are flat and some fields
 * are derived ({@code outstanding}, a refund's standing).
 */
final class PaymentWebMapper {

    private PaymentWebMapper() {
    }

    // ---- 4B-6: installments and receipts ----------------------------------------------------------------------------

    static InstallmentResponse toResponse(
            Installment i,
            List<InstallmentBook.ReceiptOfInstallment> receipts,
            java.time.LocalDate today, java.util.Map<java.util.UUID, CustomerLabel> labels) {
        return toResponse(i, receipts, today, labels, java.util.Map.of());
    }

    /**
     * @param batches when the batches of the answer were delivered in full and whether they were closed, by batch id
     *                (HOP-DONG-API-2 §C6 BS3), read once for the answer ({@code BatchDeliveries}); a batch not a key is
     *                neither delivered nor closed yet
     */
    static InstallmentResponse toResponse(
            Installment i,
            List<InstallmentBook.ReceiptOfInstallment> receipts,
            java.time.LocalDate today, java.util.Map<java.util.UUID, CustomerLabel> labels,
            java.util.Map<java.util.UUID, BatchDeliveries.BatchDelivery> batches) {
        var batch = i.deliveryBatchId() == null ? null : batches.get(i.deliveryBatchId());
        var label = labelOf(labels, i.customerId());
        return new InstallmentResponse(i.id(), i.contractId(),
                i.contractNumber(), i.orderId(), i.orderNumber(), i.customerId(),
                label == null ? null : label.name(), label == null ? null : label.code(), i.seq(), i.name(),
                i.milestone().name(), i.deliveryBatchSeq(), i.amount(), i.paidAmount(), i.reducedAmount(),
                i.outstanding(), i.currency(),
                i.dueDays(), i.reachedAt(), i.dueDate(), i.status().name(), i.overdue(today), i.paidAt(),
                i.cancelledAt(),
                i.transferReference(), receipts == null ? null : receipts.stream()
                        .map(r -> new InstallmentResponse.Receipt(
                                r.receiptId(), r.reference(), r.receivedOn(), r.amount(), r.status().name(),
                                r.recordedAt())).toList(), i.daysOverdue(today), i.deliveryBatchId(),
                batch == null ? null : batch.deliveredAt(),
                i.deliveryBatchId() == null ? null : batch != null && batch.closed(), null, null,
                i.splitRole() == null ? null : i.splitRole().name(), i.parentInstallmentId(),
                i.isRemainder() ? i.seq() - Installment.REMAINDER_SEQ_OFFSET : null,
                i.dueBasis() == null ? null : i.dueBasis().name());
    }

    static OrderInstallmentsResponse toResponse(
            InstallmentService.OrderInstallments o,
            java.time.LocalDate today, java.util.Map<java.util.UUID, CustomerLabel> labels) {
        return toResponse(o, today, labels, java.util.Map.of(), null);
    }

    /**
     * As above, with when each tied batch was delivered in full and whether it was closed, by batch id.
     *
     * @param feeBorneByCompany what the company bears of the order's fees (D50): staff only, null for the customer
     */
    static OrderInstallmentsResponse toResponse(
            InstallmentService.OrderInstallments o,
            java.time.LocalDate today, java.util.Map<java.util.UUID, CustomerLabel> labels,
            java.util.Map<java.util.UUID, BatchDeliveries.BatchDelivery> deliveredAt,
            java.math.BigDecimal feeBorneByCompany) {
        var standing = o.standing();
        var first = o.installments().getFirst();
        return new OrderInstallmentsResponse(standing.orderId(),
                first.orderNumber(), first.contractNumber(),
                standing.paymentStatus() == null ? null : standing.paymentStatus().name(), standing.total(),
                standing.paid(), standing.outstanding(), standing.onSigningPaid(),
                standing.beforeDeliveryUnpaid(), standing.dueBeforeHandover(), first.currency(),
                o.installments().stream().map(i -> toResponse(i, null, today, labels, deliveredAt)).toList(),
                feeBorneByCompany);
    }

    static InstallmentTransferResponse toResponse(
            InstallmentService.TransferInstructions t) {
        var i = t.installment();
        return new InstallmentTransferResponse(i.id(),
                i.contractNumber(), i.orderNumber(), i.seq(), i.name(), t.account().bankName(),
                t.account().accountNumber(), t.account().accountName(), t.amountDue(), i.currency(), t.reference(),
                i.dueDate(), VietQr.forInstallment(t.account(), t.amountDue(), i.currency(),
                        i.status().name(), t.reference()));
    }

    /**
     * @param names         R5-8: display names of the staff who recorded and voided receipts, by user id
     * @param voidable      whether the receipt may be voided now; null where it was not worked out (the list)
     * @param voidBlockedBy why not; null when voidable or not worked out
     */
    static PaymentReceiptResponse toResponse(
            PaymentReceipt r,
            java.util.Map<java.util.UUID, Installment> installments,
            java.util.Map<java.util.UUID, CustomerLabel> labels,
            java.util.Map<java.util.UUID, String> names, Boolean voidable,
            ErrorCode voidBlockedBy) {
        var label = labelOf(labels, r.customerId());
        return new PaymentReceiptResponse(r.id(), r.customerId(),
                label == null ? null : label.name(), label == null ? null : label.code(),
                r.reference(), r.receivedOn(), r.amount(), r.currency(), r.note(), r.status().name(), r.recordedBy(),
                r.recordedAt(), r.voidedBy(), r.voidedAt(), r.voidReason(), r.lines().stream().map(line -> {
                    var i = installments == null ? null : installments.get(line.installmentId());
                    return new PaymentReceiptResponse.Line(
                            line.installmentId(), line.amount(), i == null ? null : i.contractNumber(),
                            i == null ? null : i.orderId(), i == null ? null : i.orderNumber(),
                            i == null ? null : i.seq(), i == null ? null : i.name(),
                            i == null ? null : i.milestone().name());
                }).toList(), r.recordedBy() == null ? null : names.get(r.recordedBy()),
                r.voidedBy() == null ? null : names.get(r.voidedBy()), voidable,
                voidBlockedBy == null ? null : voidBlockedBy.name())
                .withKind(r.kind().name(), r.customerCreditId());
    }

    /** The label of a customer from a batch read; null when there is no batch (a customer's own view) or no such customer. */
    private static CustomerLabel labelOf(
            java.util.Map<java.util.UUID, CustomerLabel> labels, java.util.UUID customerId) {
        return labels == null || customerId == null ? null : labels.get(customerId);
    }

    // ---- 4B-9: refunds ------------------------------------------------------------------------------------------------

    /**
     * @param forCustomer the customer's own view: live records only (a voided one is the accountant's correction), and
     *                    no fee reason or detail - the agreement behind them is Sales'
     */
    static OrderRefundResponse toResponse(
            RefundService.OrderRefundDetail d, boolean forCustomer) {
        return toResponse(d, forCustomer, java.util.Map.of(), null);
    }

    /**
     * @param names  who recorded and voided the records, by user id (staff view only)
     * @param labels the customer's label, by customer id (staff view only)
     */
    static OrderRefundResponse toResponse(
            RefundService.OrderRefundDetail d, boolean forCustomer,
            java.util.Map<java.util.UUID, String> names,
            java.util.Map<java.util.UUID, CustomerLabel> labels) {
        var standing = d.standing();
        return new OrderRefundResponse(standing.orderId(),
                d.orderNumber(), d.currency(), standing.status().name(), standing.refundable(), standing.refunded(),
                standing.remaining(), d.settlements().stream().map(s -> {
                    var terms = s.feeTerms();
                    return new OrderRefundResponse.Settlement(s.id(),
                            s.kind().name(), s.collected(), s.closed(), s.reduced(), s.surplus(), s.fee(),
                            // The customer never sees a fee the company bears: it charged them nothing (D50).
                            forCustomer && s.feeBearer() == FeeBearer.COMPANY ? null
                                    : terms.percent(),
                            forCustomer ? null : terms.reason(), forCustomer ? null : terms.detail(),
                            s.feeCovered(), s.refundable(), s.feeOwed(), s.feeItemId(), s.settledAt(), s.shipmentId(),
                            s.shippingFeeWaived(), s.carriedToFee(),
                            forCustomer || s.feeBearer() == null ? null : s.feeBearer().name(),
                            forCustomer ? null : s.companyFee());
                }).toList(), d.records().stream()
                .filter(r -> !forCustomer
                        || r.status() == RefundRecord.Status.RECORDED)
                .map(r -> forCustomer ? forCustomer(r) : toResponse(r, names, labels)).toList(), d.feeOwed(),
                forCustomer ? null : d.settlements().stream().map(OrderSettlement::companyFee)
                        .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add),
                standing.credited(),
                d.payables() == null ? null : d.payables().payables().stream()
                        .map(p -> CustomerPayableController.payable(d.payables(), p,
                                forCustomer ? java.util.Map.of() : names)).toList(),
                d.payables() == null ? null : d.payables().credits().stream()
                        .map(CustomerPayableController::summaryOf).toList());
    }

    /** What the customer sees of a refund made: the money and the statement line, not the accountant's note or name. */
    private static RefundRecordResponse forCustomer(
            RefundRecord r) {
        return new RefundRecordResponse(r.id(), r.orderId(),
                r.orderNumber(), r.customerId(), r.amount(), r.currency(), r.refundedOn(), r.reference(), null,
                r.status().name(), null, r.recordedAt(), null, null, null, null, null, null, null);
    }

    /** A row of the accountant's work list: amounts only, {@code remaining} what is still owed (TT-4). */
    static OrderRefundResponse toResponse(
            OrderRefund o) {
        var standing = RefundStanding.of(o.orderId(), o.refundable(), o.refunded(), o.credited());
        return new OrderRefundResponse(o.orderId(), o.orderNumber(),
                o.currency(), standing.status().name(), o.refundable(), o.refunded(), o.remaining(), null, null,
                o.feeOwed(), null, o.credited(), null, null);
    }

    /**
     * A refund record as the accountant reads it.
     *
     * @param names  who recorded and voided it, by user id, read once for the page
     * @param labels its customer's name and code, by customer id, read once for the page; null for none
     */
    static RefundRecordResponse toResponse(
            RefundRecord r, java.util.Map<java.util.UUID, String> names,
            java.util.Map<java.util.UUID, CustomerLabel> labels) {
        var label = labelOf(labels, r.customerId());
        return new RefundRecordResponse(r.id(), r.orderId(),
                r.orderNumber(), r.customerId(), r.amount(), r.currency(), r.refundedOn(), r.reference(), r.note(),
                r.status().name(), r.recordedBy(), r.recordedAt(), r.voidedBy(), r.voidedAt(), r.voidReason(),
                r.recordedBy() == null ? null : names.get(r.recordedBy()),
                r.voidedBy() == null ? null : names.get(r.voidedBy()), label == null ? null : label.name(),
                label == null ? null : label.code());
    }

    /** Who recorded and voided {@code records}, by user id, in one read. */
    static java.util.Map<java.util.UUID, String> namesOf(IdentityService identities,
            java.util.Collection<RefundRecord> records) {
        var ids = records.stream().flatMap(r -> java.util.stream.Stream.of(r.recordedBy(), r.voidedBy()))
                .filter(java.util.Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? java.util.Map.of() : identities.displayNames(ids);
    }

    /** The staff named on an order's refund - its records' and who recorded each payable's choice - in one read. */
    static java.util.Map<java.util.UUID, String> namesOf(IdentityService identities,
            RefundService.OrderRefundDetail detail) {
        var ids = java.util.stream.Stream.concat(
                        detail.records().stream().flatMap(r -> java.util.stream.Stream.of(r.recordedBy(), r.voidedBy())),
                        detail.payables() == null ? java.util.stream.Stream.<java.util.UUID>empty()
                                : detail.payables().payables().stream().map(
                                        com.stockflow.payment.internal.domain.CustomerPayable::chosenBy))
                .filter(java.util.Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? java.util.Map.of() : identities.displayNames(ids);
    }

    /** The customers of {@code records}, by id, in one read. */
    static java.util.Map<java.util.UUID, CustomerLabel> labelsOf(
            CustomerService customers,
            java.util.Collection<RefundRecord> records) {
        var ids = records.stream().map(RefundRecord::customerId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? java.util.Map.of() : customers.labels(ids);
    }
}
