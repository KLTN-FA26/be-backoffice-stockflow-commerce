package com.stockflow.payment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.payment.api.InstallmentOrder;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.CustomerCredit;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import com.stockflow.payment.internal.domain.OrderSettlement;
import com.stockflow.payment.internal.domain.SettlementBook;
import com.stockflow.payment.internal.repository.CustomerCreditSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What the system owes customers and what they kept (P8; kltn-docs 15 §4.5 steps 15-16b, §5.2, §5.6, BR-14, BR-36,
 * BR-39; TT-1, TT-11, TT-15, TT-19).
 *
 * <ul>
 *   <li>Every settlement that makes money refundable makes one payable of it ({@link #openForSettlement}, in the
 *       settlement's transaction); a termination of a failed delivery re-labels its closure's
 *       ({@link #markTermination}); a reduction's excess is {@link ReductionMoneyService}'s; what was paid on a
 *       redelivery fee cancelled with its decision's withdrawal is {@link RedeliveryFeeService}'s (GT-44).</li>
 *   <li>The customer's choice, recorded by Sales or made by the customer on the portal ({@link #choose}): REFUND, or
 *       CREDIT - a credit of what of the order is still to refund, at most the payable (TT-19).</li>
 *   <li>A credit turned back into a refund when the customer changes their mind ({@link #turnIntoRefund}).</li>
 * </ul>
 *
 * <p>Lock order: the order ({@link InstallmentOrders#lockForPayment}), then the payable or the credit.</p>
 */
@Service
@Transactional
public class CustomerPayableService {

    private static final Logger log = LoggerFactory.getLogger(CustomerPayableService.class);

    /** An order's money owed to its customer, as its payment section shows it (15 §5.2). */
    public record OrderPayables(UUID orderId, String orderNumber, UUID customerId, String currency,
                                CustomerMoneyBook.RefundFigures figures, List<CustomerPayable> payables,
                                List<CustomerCredit> credits, Map<UUID, OrderSettlement.Kind> settlementKinds) {

        /** Whether a CREDIT may be chosen for {@code payable} now: open, and something of the order left to refund. */
        public boolean canChooseCredit(CustomerPayable payable) {
            return payable.inForce() && payable.choice() != CustomerPayable.Choice.CREDIT
                    && figures.remaining().signum() > 0;
        }

        /**
         * What the payable is owed for, as people read it: the settlement's kind, REDUCTION, FAILURE_TERMINATION or
         * FEE_CANCELLED (GT-44).
         */
        public String sourceLabel(CustomerPayable payable) {
            return switch (payable.sourceKind()) {
                case SETTLEMENT -> {
                    OrderSettlement.Kind kind = settlementKinds.get(payable.settlementId());
                    yield kind == null ? "SETTLEMENT" : kind.name();
                }
                case REDUCTION, FAILURE_TERMINATION, FEE_CANCELLED -> payable.sourceKind().name();
            };
        }

        /** The credit kept of {@code payable}; null when none. */
        public CustomerCredit creditOf(CustomerPayable payable) {
            return payable.creditId() == null ? null : credits.stream()
                    .filter(c -> c.id().equals(payable.creditId())).findFirst().orElse(null);
        }
    }

    /** A credit and the offset receipts that used it. */
    public record CreditDetail(CustomerCredit credit, CustomerPayable payable, String sourceLabel,
                               List<CustomerMoneyBook.CreditUse> uses) {
    }

    private final CustomerMoneyBook book;
    private final CustomerCreditSearch search;
    private final SettlementBook settlements;
    private final InstallmentOrders orders;
    private final Clock clock;

    CustomerPayableService(CustomerMoneyBook book, CustomerCreditSearch search, SettlementBook settlements,
                           InstallmentOrders orders, Clock clock) {
        this.book = book;
        this.search = search;
        this.settlements = settlements;
        this.orders = orders;
        this.clock = clock;
    }

    // ---- made by the money ------------------------------------------------------------------------------------------

    /**
     * The settlement made money refundable (15 §4.5 step 15): one payable of it, no choice yet - a refund unless the
     * customer keeps it (TT-11). In the settlement's transaction; once per settlement.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void openForSettlement(OrderSettlement settlement) {
        if (settlement.refundable().signum() <= 0 || book.payableOfSettlement(settlement.id()).isPresent()) {
            return;
        }
        book.insert(CustomerPayable.ofSettlement(settlement, settlement.settledAt()));
    }

    /**
     * A termination of failed delivery case {@code caseId} (17 §4.15, 15 §4.6 step 19a) closed the rest of the order in
     * its decision's transaction: the payable of that closure - the first closure of the rest settled at or after the
     * decision - reads FAILURE_TERMINATION. Heard after the termination's commit; nothing payable, nothing to do.
     */
    public void markTermination(UUID orderId, Instant decidedAt, UUID caseId) {
        if (caseId == null || decidedAt == null) {
            return;
        }
        orders.lockForPayment(orderId);
        settlements.ofOrder(orderId).stream()
                .filter(s -> s.kind() == OrderSettlement.Kind.REMAINDER_CLOSED && !s.settledAt().isBefore(decidedAt))
                .min(java.util.Comparator.comparing(OrderSettlement::settledAt))
                .flatMap(settlement -> book.payableOfSettlement(settlement.id()))
                .flatMap(payable -> book.lockPayable(payable.id()))
                .filter(payable -> payable.markTermination(caseId))
                .ifPresent(payable -> {
                    book.update(payable);
                    log.info("Order {}: payable {} is the termination of failed delivery case {}",
                            payable.orderNumber(), payable.id(), caseId);
                });
    }

    // ---- the customer's choice --------------------------------------------------------------------------------------

    /**
     * Records the customer's choice for one payable of the order (15 §4.5 step 15a; TT-11: Sales record it, or the
     * customer chooses on the portal). CREDIT keeps what of the order is still to refund, at most the payable (TT-19).
     *
     * @param ownCustomerId not null: the customer choosing on the portal - only their own order
     * @throws BusinessException {@code NOT_FOUND} (no such order, or another customer's); {@code
     *         CUSTOMER_PAYABLE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED};
     *         {@code VALIDATION_FAILED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "customer-payable", resourceId = "#payableId",
            details = "{choice: #choice}")
    public OrderPayables choose(UUID orderId, UUID payableId, CustomerPayable.Choice choice, long version, String note,
                                UUID by, UUID ownCustomerId) {
        if (choice == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say whether the customer wants a refund or a "
                    + "credit", List.of(new com.stockflow.common.api.FieldError("choice", "choice is required", "NotNull")));
        }
        InstallmentOrder order = orders.lockForPayment(orderId)
                .filter(o -> ownCustomerId == null || ownCustomerId.equals(o.customerId()))
                .orElseThrow(() -> orderNotFound(orderId));
        CustomerPayable payable = book.lockPayable(payableId).filter(p -> p.orderId().equals(orderId))
                .orElseThrow(() -> payableNotFound(payableId));
        if (payable.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Payable %s changed since it was read (version %d, "
                    .formatted(payableId, version) + "now %d)".formatted(payable.version()));
        }
        Instant now = clock.instant();
        CustomerPayable.ChoiceSource source = ownCustomerId == null ? CustomerPayable.ChoiceSource.SALES
                : CustomerPayable.ChoiceSource.CUSTOMER;
        if (choice == CustomerPayable.Choice.REFUND) {
            if (payable.chooseRefund(by, source, note, now)) {
                book.update(payable);
                log.info("Order {}: payable {} to be refunded ({})", order.orderNumber(), payableId, source);
            }
            return payables(orderId, ownCustomerId);
        }
        payable.requireOpen();
        BigDecimal remaining = book.figuresOf(orderId).remaining();
        if (remaining.signum() <= 0) {
            throw CustomerPayable.refused(CustomerPayable.Refusal.NOTHING_TO_REFUND);
        }
        CustomerCredit credit = CustomerCredit.keep(payable, book.nextCreditCode(), payable.amount().min(remaining), by,
                now);
        book.insert(credit);
        payable.chooseCredit(credit.id(), by, source, note, now);
        book.update(payable);
        log.info("Order {}: payable {} kept as credit {} of {} ({})", order.orderNumber(), payableId, credit.code(),
                credit.amount(), source);
        return payables(orderId, ownCustomerId);
    }

    /**
     * The customer changed their mind (15 §4.5 step 16b): what is left of the credit becomes refundable again on its
     * source order. Recorded by Sales (TT-11).
     *
     * @throws BusinessException {@code CUSTOMER_CREDIT_NOT_FOUND}; {@code OPTIMISTIC_LOCK};
     *         {@code CUSTOMER_CREDIT_NOT_OPEN}; {@code VALIDATION_FAILED} without a reason
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "customer-credit", resourceId = "#creditId",
            details = "{to: 'REFUNDED'}")
    public CreditDetail turnIntoRefund(UUID creditId, String reason, long version, UUID by) {
        CustomerCredit unlocked = book.findCredit(creditId).orElseThrow(() -> creditNotFound(creditId));
        orders.lockForPayment(unlocked.sourceOrderId());
        CustomerCredit credit = book.lockCredit(creditId).orElseThrow(() -> creditNotFound(creditId));
        if (credit.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Credit %s changed since it was read"
                    .formatted(credit.code()));
        }
        BigDecimal back = credit.turnIntoRefund(by, reason, clock.instant());
        book.update(credit);
        log.info("Credit {}: {} turned back into a refund of order {}", credit.code(), back,
                credit.sourceOrderNumber());
        return credit(creditId, null);
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    /**
     * The order's payables, its credits and its figures; {@code ownCustomerId} not null: only that customer's order.
     *
     * @throws BusinessException {@code NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public OrderPayables payables(UUID orderId, UUID ownCustomerId) {
        InstallmentOrder order = orders.find(orderId)
                .filter(o -> ownCustomerId == null || ownCustomerId.equals(o.customerId()))
                .orElseThrow(() -> orderNotFound(orderId));
        Map<UUID, OrderSettlement.Kind> kinds = settlements.ofOrder(orderId).stream()
                .collect(Collectors.toMap(OrderSettlement::id, OrderSettlement::kind, (a, b) -> a));
        return new OrderPayables(orderId, order.orderNumber(), order.customerId(), order.currency(),
                book.figuresOf(orderId), book.payablesOf(orderId), book.creditsOfOrder(orderId), kinds);
    }

    /** The order's figures alone (15 §5.2): payable, refunded, credited. */
    @Transactional(readOnly = true)
    public CustomerMoneyBook.RefundFigures figures(UUID orderId) {
        return book.figuresOf(orderId);
    }

    /**
     * The credits, changed last first; {@code ownCustomerId} not null: only that customer's (the filter's
     * {@code customerId} is then theirs whatever was asked).
     */
    @Transactional(readOnly = true)
    public PageResponse<CustomerCredit> credits(UUID customerId, CustomerCredit.Status status, UUID sourceOrderId,
                                                UUID ownCustomerId, int page, int size) {
        UUID customer = ownCustomerId != null ? ownCustomerId : customerId;
        return Pages.toResponse(search.credits(customer, status, sourceOrderId,
                Pages.of(page, size)));
    }

    /**
     * One credit with its uses; {@code ownCustomerId} not null: only that customer's.
     *
     * @throws BusinessException {@code CUSTOMER_CREDIT_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public CreditDetail credit(UUID creditId, UUID ownCustomerId) {
        CustomerCredit credit = book.findCredit(creditId)
                .filter(c -> ownCustomerId == null || ownCustomerId.equals(c.customerId()))
                .orElseThrow(() -> creditNotFound(creditId));
        CustomerPayable payable = book.findPayable(credit.payableId()).orElseThrow();
        String label = payable.sourceKind() == CustomerPayable.SourceKind.SETTLEMENT
                ? settlements.ofOrder(payable.orderId()).stream().filter(s -> s.id().equals(payable.settlementId()))
                .map(s -> s.kind().name()).findFirst().orElse("SETTLEMENT")
                : payable.sourceKind().name();
        return new CreditDetail(credit, payable, label, book.usesOf(creditId));
    }

    /** What is left of the customer's credits (15 §4.5 step 16a: on the customer's profile). */
    @Transactional(readOnly = true)
    public CustomerMoneyBook.CreditSummary summary(UUID customerId) {
        return book.summaryOf(customerId);
    }

    /** The payables of {@code ids}, by id, for a list that names them. */
    @Transactional(readOnly = true)
    public Map<UUID, CustomerPayable> payablesById(java.util.Collection<UUID> ids) {
        return book.payables(ids.stream().distinct().toList()).stream()
                .collect(Collectors.toMap(CustomerPayable::id, Function.identity()));
    }

    static BusinessException creditNotFound(UUID creditId) {
        return new BusinessException(ErrorCode.CUSTOMER_CREDIT_NOT_FOUND, "No customer credit " + creditId);
    }

    private static BusinessException payableNotFound(UUID payableId) {
        return new BusinessException(ErrorCode.CUSTOMER_PAYABLE_NOT_FOUND, "No payable " + payableId + " on the order");
    }

    private static BusinessException orderNotFound(UUID orderId) {
        return new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId)
                .localized("refusal.payment.orderNotFound");
    }
}
