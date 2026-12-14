package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One sum the system owes the customer on an order ("số tiền phải trả khách", kltn-docs 15 §4.5 step 15, BR-36;
 * TT-1): what a settlement made refundable - a cancellation, a closure of the rest (a termination of a failed delivery
 * among them, re-labelled {@link SourceKind#FAILURE_TERMINATION}), a return, a shipment back - or what a reduction
 * lowered beyond what was still unpaid (BR-37), or - GT-44 - what was paid on a redelivery fee item cancelled when Sales
 * withdrew the decision that charged it ({@link SourceKind#FEE_CANCELLED}). The customer chooses to have it refunded or
 * kept as a credit (15a);
 * Sales record the choice, none is a refund (TT-11). Its sum is the order's "phải hoàn" (§5.2).
 *
 * <p>Choices go one way: none → REFUND or CREDIT, REFUND → CREDIT. CREDIT is final here - a change of mind is the
 * credit's ({@link CustomerCredit#turnIntoRefund}). {@code cancelledAt} is read only for a reduction's payable cancelled
 * with a reversal before 14/12/2026 (TT-9 as it was): a reduction is final since GT-43, nothing cancels a payable now.</p>
 */
public final class CustomerPayable {

    public enum SourceKind { SETTLEMENT, REDUCTION, FAILURE_TERMINATION, FEE_CANCELLED }

    public enum Choice { REFUND, CREDIT }

    public enum ChoiceSource { SALES, CUSTOMER }

    /** Why a choice is refused (CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED {@code details.reason}). */
    public enum Refusal { ALREADY_CREDIT, CANCELLED, NOTHING_TO_REFUND }

    public static final int NOTE_MAX = 500;

    private final UUID id;
    private final UUID orderId;
    private final UUID customerId;
    private final String orderNumber;
    private final String currency;
    private SourceKind sourceKind;
    private final UUID settlementId;
    private final UUID reductionId;
    private UUID failureCaseId;
    /** GT-44: the FAILED_TRIP_FEE item cancelled ({@link SourceKind#FEE_CANCELLED}); null for every other kind. */
    private final UUID feeInstallmentId;
    private final BigDecimal amount;
    private Choice choice;
    private ChoiceSource choiceSource;
    private UUID chosenBy;
    private Instant chosenAt;
    private String choiceNote;
    private UUID creditId;
    private Instant cancelledAt;
    private final Instant createdAt;
    private final long version;

    /** A payable of any kind but {@link SourceKind#FEE_CANCELLED}. */
    public CustomerPayable(UUID id, UUID orderId, UUID customerId, String orderNumber, String currency,
                           SourceKind sourceKind, UUID settlementId, UUID reductionId, UUID failureCaseId,
                           BigDecimal amount, Choice choice, ChoiceSource choiceSource, UUID chosenBy,
                           Instant chosenAt, String choiceNote, UUID creditId, Instant cancelledAt, Instant createdAt,
                           long version) {
        this(id, orderId, customerId, orderNumber, currency, sourceKind, settlementId, reductionId, failureCaseId, null,
                amount, choice, choiceSource, chosenBy, chosenAt, choiceNote, creditId, cancelledAt, createdAt, version);
    }

    public CustomerPayable(UUID id, UUID orderId, UUID customerId, String orderNumber, String currency,
                           SourceKind sourceKind, UUID settlementId, UUID reductionId, UUID failureCaseId,
                           UUID feeInstallmentId, BigDecimal amount, Choice choice, ChoiceSource choiceSource,
                           UUID chosenBy, Instant chosenAt, String choiceNote, UUID creditId, Instant cancelledAt,
                           Instant createdAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.orderId = Objects.requireNonNull(orderId, "orderId");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.orderNumber = Objects.requireNonNull(orderNumber, "orderNumber");
        this.currency = Objects.requireNonNull(currency, "currency");
        this.sourceKind = Objects.requireNonNull(sourceKind, "sourceKind");
        this.settlementId = settlementId;
        this.reductionId = reductionId;
        this.failureCaseId = failureCaseId;
        this.feeInstallmentId = feeInstallmentId;
        this.amount = Objects.requireNonNull(amount, "amount");
        if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("A payable is a positive whole amount, not " + amount);
        }
        boolean settles = sourceKind == SourceKind.SETTLEMENT || sourceKind == SourceKind.FAILURE_TERMINATION;
        if ((sourceKind == SourceKind.REDUCTION) != (reductionId != null) || settles != (settlementId != null)
                || (sourceKind == SourceKind.FEE_CANCELLED) != (feeInstallmentId != null)
                || (sourceKind == SourceKind.FAILURE_TERMINATION || sourceKind == SourceKind.FEE_CANCELLED)
                != (failureCaseId != null)) {
            throw new IllegalArgumentException("A payable names its one source (ck_customer_payable_source)");
        }
        this.choice = choice;
        this.choiceSource = choiceSource;
        this.chosenBy = chosenBy;
        this.chosenAt = chosenAt;
        this.choiceNote = choiceNote;
        this.creditId = creditId;
        this.cancelledAt = cancelledAt;
        this.createdAt = createdAt;
        this.version = version;
    }

    /** What a settlement made refundable, payable to its customer. */
    public static CustomerPayable ofSettlement(OrderSettlement settlement, Instant at) {
        return new CustomerPayable(Identifiers.newId(), settlement.orderId(), settlement.customerId(),
                settlement.orderNumber(), settlement.currency(), SourceKind.SETTLEMENT, settlement.id(), null, null,
                settlement.refundable(), null, null, null, null, null, null, null, at, 0L);
    }

    /** What a reduction lowered beyond what was unpaid (15 BR-37), payable to the customer. */
    public static CustomerPayable ofReduction(Installment ofOrder, UUID reductionId, BigDecimal excess, Instant at) {
        return new CustomerPayable(Identifiers.newId(), ofOrder.orderId(), ofOrder.customerId(), ofOrder.orderNumber(),
                ofOrder.currency(), SourceKind.REDUCTION, null, Objects.requireNonNull(reductionId), null, excess,
                null, null, null, null, null, null, null, at, 0L);
    }

    /**
     * GT-44: what was paid on redelivery fee item {@code fee} - cancelled because Sales withdrew the decision of failure
     * case {@code caseId} that charged it - payable to the customer.
     */
    public static CustomerPayable ofCancelledFee(Installment fee, UUID caseId, Instant at) {
        return new CustomerPayable(Identifiers.newId(), fee.orderId(), fee.customerId(), fee.orderNumber(),
                fee.currency(), SourceKind.FEE_CANCELLED, null, null, Objects.requireNonNull(caseId, "caseId"),
                fee.id(), fee.paidAmount(), null, null, null, null, null, null, null, at, 0L);
    }

    /**
     * The customer wants it refunded (15 §4.5 step 15a): nothing else changes - the accountant refunds it.
     *
     * @throws BusinessException {@code CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED} once kept as a credit, or cancelled
     * @return whether anything changed (REFUND again changes nothing)
     */
    public boolean chooseRefund(UUID by, ChoiceSource source, String note, Instant at) {
        requireOpen();
        if (choice == Choice.REFUND) {
            return false;
        }
        record(Choice.REFUND, by, source, note, at);
        return true;
    }

    /**
     * The customer keeps it as a credit (15 §4.5 step 16a): {@code creditId} is the credit just made of it.
     *
     * @throws BusinessException {@code CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED} once kept as a credit, or cancelled
     */
    public void chooseCredit(UUID creditId, UUID by, ChoiceSource source, String note, Instant at) {
        requireOpen();
        record(Choice.CREDIT, by, source, note, at);
        this.creditId = Objects.requireNonNull(creditId, "creditId");
    }

    /** The checks {@link #chooseCredit} makes before a credit is drawn up. */
    public void requireOpen() {
        if (cancelledAt != null) {
            throw refused(Refusal.CANCELLED);
        }
        if (choice == Choice.CREDIT) {
            throw refused(Refusal.ALREADY_CREDIT);
        }
    }

    private void record(Choice chosen, UUID by, ChoiceSource source, String note, Instant at) {
        String text = note == null || note.isBlank() ? null : note.strip();
        if (text != null && text.length() > NOTE_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A note is at most %d characters"
                    .formatted(NOTE_MAX));
        }
        this.choice = chosen;
        this.choiceSource = Objects.requireNonNull(source, "source");
        this.chosenBy = by;
        this.chosenAt = Objects.requireNonNull(at, "at");
        this.choiceNote = text;
    }

    /** The closure it came from was the termination of failed delivery case {@code caseId} (17 §4.15, 15 §4.6 19a). */
    public boolean markTermination(UUID caseId) {
        if (sourceKind != SourceKind.SETTLEMENT) {
            return false;
        }
        this.sourceKind = SourceKind.FAILURE_TERMINATION;
        this.failureCaseId = Objects.requireNonNull(caseId, "caseId");
        return true;
    }

    public static BusinessException refused(Refusal reason) {
        return new BusinessException(ErrorCode.CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED, switch (reason) {
            case ALREADY_CREDIT -> "This sum was kept as a credit already; a change of mind is recorded on the credit";
            case CANCELLED -> "This sum is no longer owed: its reduction was reversed";
            case NOTHING_TO_REFUND -> "Nothing of the order is left to refund: it was refunded or kept as a credit";
        }, java.util.List.of(), Map.of("reason", reason.name()), "refusal.payable." + reason.name(), new Object[0]);
    }

    public boolean inForce() { return cancelledAt == null; }
    public UUID id() { return id; }
    public UUID orderId() { return orderId; }
    public UUID customerId() { return customerId; }
    public String orderNumber() { return orderNumber; }
    public String currency() { return currency; }
    public SourceKind sourceKind() { return sourceKind; }
    public UUID settlementId() { return settlementId; }
    public UUID reductionId() { return reductionId; }
    public UUID failureCaseId() { return failureCaseId; }
    public UUID feeInstallmentId() { return feeInstallmentId; }
    /**
     * The source it is owed for: the settlement, the reduction, the failure case terminated, or the fee item cancelled.
     */
    public UUID sourceId() {
        return switch (sourceKind) {
            case SETTLEMENT -> settlementId;
            case REDUCTION -> reductionId;
            case FAILURE_TERMINATION -> failureCaseId;
            case FEE_CANCELLED -> feeInstallmentId;
        };
    }
    public BigDecimal amount() { return amount; }
    public Choice choice() { return choice; }
    public ChoiceSource choiceSource() { return choiceSource; }
    public UUID chosenBy() { return chosenBy; }
    public Instant chosenAt() { return chosenAt; }
    public String choiceNote() { return choiceNote; }
    public UUID creditId() { return creditId; }
    public Instant cancelledAt() { return cancelledAt; }
    public Instant createdAt() { return createdAt; }
    public long version() { return version; }
}
