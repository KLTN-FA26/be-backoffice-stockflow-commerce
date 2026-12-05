package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.CompanyBankAccount;
import com.stockflow.payment.api.ContractInstallments;
import com.stockflow.payment.api.CreditPosition;
import com.stockflow.payment.api.InstallmentProgress;
import com.stockflow.payment.api.InstallmentStanding;
import com.stockflow.payment.api.OrderPaymentAmounts;
import com.stockflow.payment.api.OrderSettlementResult;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.payment.api.RefundProgress;
import com.stockflow.payment.api.SettleCancellationCommand;
import com.stockflow.payment.api.SettleRemainderClosureCommand;
import com.stockflow.payment.api.SettleReturnCommand;
import com.stockflow.payment.api.SettleShipmentReturnCommand;
import com.stockflow.payment.internal.domain.InstallmentBook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The only implementation of {@link PaymentService}, and the module's transaction boundary.
 * Package-private class, public interface: Spring injects it by the interface.
 */
@Service
@Transactional
class PaymentServiceImpl implements PaymentService {

    private final CompanyBankProperties bank;
    private final InstallmentBook installmentBook;
    private final InstallmentService installments;
    private final OrderSettlementService settlements;

    PaymentServiceImpl(CompanyBankProperties bank,
                       InstallmentBook installmentBook,
                       InstallmentService installments, OrderSettlementService settlements) {
        this.bank = bank;
        this.installmentBook = installmentBook;
        this.installments = installments;
        this.settlements = settlements;
    }

    /**
     * The installments of the customer's signed contracts (15 BR-10): what those paid after delivery still owe, not yet
     * due included, with the cancellation fee items; and whatever installment is overdue (§4.3 step 9: an overdue
     * installment on signing counts as much as one after delivery). Since 4B-10 nothing else: the money ledger's
     * receivables went with it.
     */
    @Override
    @Transactional(readOnly = true)
    public CreditPosition creditPosition(UUID customerId) {
        var overdue = installmentBook.overdue(customerId, installments.today());
        return new CreditPosition(installmentBook.afterDeliveryUnpaid(customerId), overdue.amount().signum() > 0,
                overdue.amount(), overdue.oldestDueDate());
    }

    /** {@link #creditPosition} of many customers: one statement, and a zero position for whoever owes nothing. */
    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, CreditPosition> creditPositions(java.util.Collection<UUID> customerIds) {
        if (customerIds == null || customerIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.List<UUID> ids = customerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        var owing = installmentBook.owing(ids, installments.today());
        java.util.Map<UUID, CreditPosition> positions = new java.util.HashMap<>();
        for (UUID id : ids) {
            var owed = owing.getOrDefault(id, InstallmentBook.Owing.NOTHING);
            var overdue = owed.overdue();
            positions.put(id, new CreditPosition(owed.afterDeliveryUnpaid(), overdue.amount().signum() > 0,
                    overdue.amount(), overdue.oldestDueDate()));
        }
        return positions;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, InstallmentProgress> installmentProgress(
            java.util.Collection<UUID> orderIds) {
        return installments.progress(orderIds);
    }

    @Override
    public void announceDueAfterCreditApproval(UUID orderId) {
        installments.announceDueAfterCreditApproval(orderId);
    }

    @Override
    public void openInstallments(ContractInstallments contract) {
        installments.open(contract);
    }

    @Override
    @Transactional(readOnly = true)
    public InstallmentStanding installmentStanding(UUID orderId) {
        return installments.standing(orderId);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, InstallmentStanding> installmentStandings(
            java.util.Collection<UUID> orderIds) {
        return installments.standings(orderIds);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, OrderPaymentAmounts> paymentAmounts(
            java.util.Collection<UUID> orderIds) {
        return installments.amounts(orderIds);
    }

    @Override
    @Transactional(readOnly = true)
    public java.math.BigDecimal dueBeforeHandover(UUID orderId, UUID deliveryBatchId) {
        return installments.dueBeforeHandover(orderId, deliveryBatchId);
    }

    @Override
    public java.util.Optional<OrderSettlementResult> settleCancellation(
            SettleCancellationCommand command) {
        return settlements.settleCancellation(command);
    }

    @Override
    public java.util.Optional<OrderSettlementResult> settleRemainderClosure(
            SettleRemainderClosureCommand command) {
        return settlements.settleRemainderClosure(command);
    }

    @Override
    public java.util.Optional<OrderSettlementResult> settleReturn(
            SettleReturnCommand command) {
        return settlements.settleReturn(command);
    }

    /**
     * MANDATORY here as well as on {@link OrderSettlementService}: this class's REQUIRED would otherwise open a
     * transaction of its own for a caller that has none, and the settlement would commit apart from the closure of the
     * shipment's units it settles - the one thing the synchronous call is for.
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public java.util.Optional<OrderSettlementResult> settleShipmentReturn(
            SettleShipmentReturnCommand command) {
        return settlements.settleShipmentReturn(command);
    }

    @Override
    @Transactional(readOnly = true)
    public RefundProgress refundProgress(UUID orderId) {
        return settlements.refundProgress(orderId);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<String> refundVoidReason(UUID refundRecordId) {
        return settlements.refundVoidReason(refundRecordId);
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<CompanyBankAccount> companyBankAccount() {
        return bank.configured()
                ? java.util.Optional.of(new CompanyBankAccount(bank.bankName().strip(),
                        bank.accountNumber().strip(), bank.accountName().strip(), bank.bin()))
                : java.util.Optional.empty();
    }
}
