package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.api.RedeliveryFees;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * {@link RedeliveryFees}: the redelivery fee of a delivery failure case is owed on a fee item of its own (WF-05
 * redelivery spec PR 2; kltn-docs 15 §4.10 step 30, BR-25) - milestone {@code FAILED_TRIP_FEE}, no plan row, due with three days to pay
 * from the outcome of the trip delivering again, numbered after the contract's other fee items. It is paid and
 * counted as every fee item is (receivables, credit exposure, the customer's ledger) and never blocks a handover
 * ({@code dueBeforeHandover} reads only the plan's rows).
 *
 * <p>Why FAILED_TRIP_FEE and not a new milestone: the database already has exactly the rules wanted for it - a fee item,
 * never lowered by a closure, never cancelled, its money its own and never counted as collected for goods - and every
 * CHECK, settlement function and IN list already names it. Q-19 stopped making it only because no contract clause
 * allowed the charge; the failed-delivery clause (R4) now does.</p>
 *
 * <p>The item holds the fee with its VAT, as a plan installment holds its share with VAT (15 BR-18); the net amount and
 * the rate stay on the case, from which invoicing draws the e-invoice line. <b>In the caller's transaction</b>
 * ({@code MANDATORY}), after the caller locked the order's row: the order, then the installments
 * ({@link com.stockflow.payment.api.InstallmentOrders}).</p>
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class RedeliveryFeeService implements RedeliveryFees {

    private static final Logger log = LoggerFactory.getLogger(RedeliveryFeeService.class);

    /** The name the installment lists print, in the business's language, read from the Vietnamese bundle. */
    static final String NAME = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"))
            .getString("payment.fee-item-name.FAILED_TRIP_FEE");

    private InstallmentOrders dueOrders;
    private org.springframework.context.ApplicationEventPublisher dueEvents = event -> { };

    @org.springframework.beans.factory.annotation.Autowired
    public void dueEvents(org.springframework.context.ApplicationEventPublisher events,
                          InstallmentOrders orders) {
        this.dueOrders = orders;
        this.dueEvents = events;
    }

    private final InstallmentBook installments;

    RedeliveryFeeService(InstallmentBook installments) {
        this.installments = installments;
    }

    /** GT-44: where what was paid on a fee cancelled with its decision becomes payable to the customer. */
    private com.stockflow.payment.internal.domain.CustomerMoneyBook money;

    @org.springframework.beans.factory.annotation.Autowired
    void money(com.stockflow.payment.internal.domain.CustomerMoneyBook money) {
        this.money = money;
    }

    /**
     * @throws IllegalArgumentException a fee not above zero, or a fee or VAT not a whole, non-negative amount: the
     *                                  caller fixed them at the decision, a wrong one is a defect, not a refusal
     * @throws IllegalStateException    an order without a signed contract's installments
     * @throws com.stockflow.common.error.BusinessException {@code CONTRACT_FEE_ITEMS_EXHAUSTED}: a contract with no room
     *                                  for another fee item
     */
    @Override
    public UUID charge(ChargeRedelivery command) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(command.orderId(), "orderId");
        Objects.requireNonNull(command.caseId(), "caseId");
        Objects.requireNonNull(command.chargedAt(), "chargedAt");
        BigDecimal net = command.net();
        BigDecimal tax = command.taxAmount();
        if (net == null || net.signum() <= 0 || !whole(net)) {
            throw new IllegalArgumentException("A redelivery fee item is for a positive whole fee, not " + net);
        }
        if (tax == null || tax.signum() < 0 || !whole(tax)) {
            throw new IllegalArgumentException("The redelivery fee's VAT is a whole amount, zero or more, not " + tax);
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        Installment first = ofOrder.stream().filter(i -> !i.isFeeItem()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Order %s has no signed contract's installments: a "
                        + "redelivery fee is owed under a signed contract".formatted(command.orderId())));
        BigDecimal amount = net.add(tax);
        LocalDate day = LocalDate.ofInstant(command.chargedAt(), InstallmentService.BUSINESS_ZONE);
        Installment fee = Installment.openFailedTripFee(first, Installment.nextFeeSeq(ofOrder), NAME, amount,
                command.chargedAt(), day);
        installments.save(fee);
        InstallmentDuePublisher.publish(dueEvents, dueOrders, fee);
        log.info("Order {}: delivery failure case {} charged {} {} (fee {} + VAT {}) on fee item {} of contract {}",
                first.orderNumber(), command.caseId(), amount, first.currency(), net, tax, fee.seq(),
                first.contractNumber());
        return fee.id();
    }

    /** Under the order's installments' lock, as {@link #charge}. */
    @Override
    public BigDecimal cancel(UUID orderId, UUID feeInstallmentId, java.time.Instant at) {
        Installment fee = installments.lockOfOrder(Objects.requireNonNull(orderId, "orderId")).stream()
                .filter(i -> i.id().equals(feeInstallmentId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Order %s has no fee item %s".formatted(orderId,
                        feeInstallmentId)));
        if (!fee.cancelFailedTripFee(at)) {
            return BigDecimal.ZERO;
        }
        installments.save(fee);
        log.info("Order {}: redelivery fee item {} cancelled, {} paid on it owed back", fee.orderNumber(), fee.seq(),
                fee.paidAmount().toPlainString());
        return fee.paidAmount();
    }

    /**
     * GT-44: under the order's installments' lock, as {@link #charge}. The item is cancelled as {@link #cancel} does;
     * what was paid on it is a {@code FEE_CANCELLED} payable of the order - the customer's to have refunded or keep as a
     * credit - instead of the D58 case's owed-back figure.
     */
    @Override
    public BigDecimal cancelWithdrawn(UUID orderId, UUID caseId, UUID feeInstallmentId, java.time.Instant at) {
        Objects.requireNonNull(caseId, "caseId");
        Installment fee = installments.lockOfOrder(Objects.requireNonNull(orderId, "orderId")).stream()
                .filter(i -> i.id().equals(feeInstallmentId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Order %s has no fee item %s".formatted(orderId,
                        feeInstallmentId)));
        if (!fee.cancelFailedTripFee(at)) {
            return BigDecimal.ZERO;
        }
        Installment saved = installments.save(fee);
        BigDecimal paid = saved.paidAmount();
        if (paid.signum() > 0) {
            money.insert(com.stockflow.payment.internal.domain.CustomerPayable.ofCancelledFee(saved, caseId, at));
        }
        log.info("Order {}: redelivery fee item {} cancelled with its decision's withdrawal (case {}), {} paid on it "
                + "payable to the customer", fee.orderNumber(), fee.seq(), caseId, paid.toPlainString());
        return paid;
    }

    private static boolean whole(BigDecimal amount) {
        return amount.stripTrailingZeros().scale() <= 0;
    }
}
