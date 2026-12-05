package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.AddressChangeFees;
import com.stockflow.payment.api.InstallmentOrders;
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
 * {@link AddressChangeFees}: the shipping surcharge agreed when the delivery address of a signed contract's order
 * changed is owed on a fee item of its own (HOP-DONG-API-2 §C3.1, QUYET-DINH C3) - milestone {@code ADDRESS_CHANGE_FEE},
 * no plan row, due with three days to pay, numbered after the contract's other fee items. It is paid and counted as every fee item is
 * (receivables, credit exposure, the customer's ledger) and never blocks a handover ({@code dueBeforeHandover} reads
 * only the plan's rows).
 *
 * <p>The item holds the surcharge with its VAT, as a plan installment holds its share of the contract's total with VAT
 * (15 BR-18): the order works the VAT out as it taxes its shipping fee line, and the net amount and the rate stay on the
 * order's address change, from which invoicing draws the e-invoice line. Payment keeps no rate.</p>
 *
 * <p><b>In the caller's transaction</b> ({@code MANDATORY}), after the caller locked the order's row: the order, then
 * the installments - the lock order every money movement keeps ({@link com.stockflow.payment.api.InstallmentOrders}).
 * The installments are locked here so that the next free number is not taken by a settlement meanwhile.</p>
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class AddressChangeFeeService implements AddressChangeFees {

    private static final Logger log = LoggerFactory.getLogger(AddressChangeFeeService.class);

    /**
     * What the installment lists show beside its milestone, as a settlement names the fee item it opens - stored in the
     * business's language, as Sales name the plan's rows: every reader (the order's payment card, the customer's
     * schedule, the receipts, the chat's transfer card) prints the name as it is, and an English one showed through on
     * the back office (run-through of wave 2, O2). Read from the Vietnamese bundle, so no Vietnamese is written in code.
     */
    static final String NAME = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"))
            .getString("payment.fee-item-name.ADDRESS_CHANGE_FEE");

    private InstallmentOrders dueOrders;
    private org.springframework.context.ApplicationEventPublisher dueEvents = event -> { };

    @org.springframework.beans.factory.annotation.Autowired
    public void dueEvents(org.springframework.context.ApplicationEventPublisher events,
                          InstallmentOrders orders) {
        this.dueOrders = orders;
        this.dueEvents = events;
    }

    private final InstallmentBook installments;

    AddressChangeFeeService(InstallmentBook installments) {
        this.installments = installments;
    }

    /**
     * @throws IllegalArgumentException a surcharge not above zero, or a surcharge or VAT not a whole, non-negative
     *                                  amount: the caller worked them out, a wrong one is a defect, not a refusal
     * @throws IllegalStateException    an order without a signed contract's installments, or a contract with no room
     *                                  for another fee item
     */
    @Override
    public UUID charge(ChargeAddressChange command) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(command.orderId(), "orderId");
        Objects.requireNonNull(command.addressChangeId(), "addressChangeId");
        Objects.requireNonNull(command.chargedAt(), "chargedAt");
        BigDecimal surcharge = command.surcharge();
        BigDecimal tax = command.taxAmount();
        if (surcharge == null || surcharge.signum() <= 0 || !whole(surcharge)) {
            throw new IllegalArgumentException("A surcharge is a positive whole amount, not " + surcharge);
        }
        if (tax == null || tax.signum() < 0 || !whole(tax)) {
            throw new IllegalArgumentException("The surcharge's VAT is a whole amount, zero or more, not " + tax);
        }
        List<Installment> ofOrder = installments.lockOfOrder(command.orderId());
        Installment first = ofOrder.stream().filter(i -> !i.isFeeItem()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Order %s has no signed contract's installments: an "
                        + "address change surcharge is owed under a signed contract".formatted(command.orderId())));
        BigDecimal amount = surcharge.add(tax);
        LocalDate day = LocalDate.ofInstant(command.chargedAt(), InstallmentService.BUSINESS_ZONE);
        Installment fee = Installment.openAddressChangeFee(first, Installment.nextFeeSeq(ofOrder), NAME,
                amount, command.chargedAt(), day);
        installments.save(fee);
        InstallmentDuePublisher.publish(dueEvents, dueOrders, fee);
        log.info("Order {}: address change {} charged {} {} (surcharge {} + VAT {}) on fee item {} of contract {}",
                first.orderNumber(), command.addressChangeId(), amount, first.currency(), surcharge, tax, fee.seq(),
                first.contractNumber());
        return fee.id();
    }

    private static boolean whole(BigDecimal amount) {
        return amount.stripTrailingZeros().scale() <= 0;
    }
}
