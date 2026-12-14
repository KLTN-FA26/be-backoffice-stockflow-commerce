package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A customer credit ("khoản trừ", kltn-docs 15 §4.5 step 16a, §5.6, BR-36; TT-1, TT-12, TT-15): a sum payable to the
 * customer that they chose to keep. Used by offset receipts paying installments of their other orders
 * ({@link #use}), given back when such a receipt is voided ({@link #restore}), turned back into a refund of its source
 * order when the customer changes their mind ({@link #turnIntoRefund}). It never expires and does not lower the
 * customer's debt or credit limit by itself.
 *
 * <p>Its status is what its figures say ({@code ck_customer_credit_status}): OPEN while something is left; with
 * nothing left, USED - or REFUNDED once part of it was turned back into a refund.</p>
 */
public final class CustomerCredit {

    public enum Status { OPEN, USED, REFUNDED }

    public static final int REASON_MAX = 500;

    private final UUID id;
    private final String code;
    private final UUID customerId;
    private final UUID sourceOrderId;
    private final String sourceOrderNumber;
    private final UUID payableId;
    private final String currency;
    private final BigDecimal amount;
    private BigDecimal usedAmount;
    private BigDecimal refundedAmount;
    private Status status;
    private final UUID createdBy;
    private Instant refundedAt;
    private UUID refundedBy;
    private String refundReason;
    private final Instant createdAt;
    private final long version;

    public CustomerCredit(UUID id, String code, UUID customerId, UUID sourceOrderId, String sourceOrderNumber,
                          UUID payableId, String currency, BigDecimal amount, BigDecimal usedAmount,
                          BigDecimal refundedAmount, Status status, UUID createdBy, Instant refundedAt,
                          UUID refundedBy, String refundReason, Instant createdAt, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = Objects.requireNonNull(code, "code");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.sourceOrderId = Objects.requireNonNull(sourceOrderId, "sourceOrderId");
        this.sourceOrderNumber = Objects.requireNonNull(sourceOrderNumber, "sourceOrderNumber");
        this.payableId = Objects.requireNonNull(payableId, "payableId");
        this.currency = Objects.requireNonNull(currency, "currency");
        this.amount = Objects.requireNonNull(amount, "amount");
        this.usedAmount = usedAmount == null ? BigDecimal.ZERO : usedAmount;
        this.refundedAmount = refundedAmount == null ? BigDecimal.ZERO : refundedAmount;
        this.status = Objects.requireNonNull(status, "status");
        this.createdBy = createdBy;
        this.refundedAt = refundedAt;
        this.refundedBy = refundedBy;
        this.refundReason = refundReason;
        this.createdAt = createdAt;
        this.version = version;
        if (amount.signum() <= 0 || this.usedAmount.add(this.refundedAmount).compareTo(amount) > 0) {
            throw new IllegalArgumentException("A credit of %s cannot have used %s and refunded %s".formatted(amount,
                    this.usedAmount, this.refundedAmount));
        }
    }

    /** The credit {@code payable} is kept as: {@code amount} of it (what of the order was still to refund, TT-19). */
    public static CustomerCredit keep(CustomerPayable payable, String code, BigDecimal amount, UUID by, Instant at) {
        Objects.requireNonNull(amount, "amount");
        if (amount.signum() <= 0 || amount.compareTo(payable.amount()) > 0) {
            throw new IllegalArgumentException("A credit is kept of up to its payable, not " + amount);
        }
        return new CustomerCredit(Identifiers.newId(), code, payable.customerId(), payable.orderId(),
                payable.orderNumber(), payable.id(), payable.currency(), amount, BigDecimal.ZERO, BigDecimal.ZERO,
                Status.OPEN, by, null, null, null, at, 0L);
    }

    /** What is left of it: its amount less what offset receipts used and what was turned back into a refund. */
    public BigDecimal remaining() {
        return amount.subtract(usedAmount).subtract(refundedAmount);
    }

    /** What it still keeps out of its source order's refund: its amount less what was turned back (15 §5.2). */
    public BigDecimal credited() {
        return amount.subtract(refundedAmount);
    }

    /**
     * An offset receipt pays {@code money} out of it (15 §4.2 step 6c): never more than is left, only while OPEN.
     *
     * @throws BusinessException {@code CUSTOMER_CREDIT_NOT_OPEN}; {@code OFFSET_RECEIPT_EXCEEDS_CREDIT}
     */
    public void use(BigDecimal money) {
        Objects.requireNonNull(money, "money");
        if (status != Status.OPEN) {
            throw notOpen();
        }
        if (money.signum() <= 0 || money.compareTo(remaining()) > 0) {
            throw new BusinessException(ErrorCode.OFFSET_RECEIPT_EXCEEDS_CREDIT,
                    "Credit %s has %s left, not %s".formatted(code, remaining().toPlainString(), money.toPlainString()),
                    java.util.List.of(), java.util.Map.of("remaining", remaining(), "creditId", id),
                    "refusal.credit.exceeds", code, remaining(), money);
        }
        this.usedAmount = usedAmount.add(money);
        follow();
    }

    /**
     * An offset receipt that paid {@code money} out of it was voided (15 §4.4 step 13a): what it used comes back, and the
     * credit is OPEN again with it - also after the rest was turned into a refund.
     */
    public void restore(BigDecimal money) {
        Objects.requireNonNull(money, "money");
        if (money.signum() <= 0 || money.compareTo(usedAmount) > 0) {
            throw new IllegalStateException("Credit %s used %s, not %s".formatted(code, usedAmount, money));
        }
        this.usedAmount = usedAmount.subtract(money);
        follow();
    }

    /**
     * The customer changed their mind (15 §4.5 step 16b): all that is left becomes refundable again on the source order;
     * what was used stays used.
     *
     * @throws BusinessException {@code CUSTOMER_CREDIT_NOT_OPEN}; {@code VALIDATION_FAILED} without a reason
     */
    public BigDecimal turnIntoRefund(UUID by, String reason, Instant at) {
        if (status != Status.OPEN) {
            throw notOpen();
        }
        String why = reason == null ? "" : reason.strip();
        if (why.isEmpty() || why.length() > REASON_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Turning a credit back into a refund says why, in at most %d characters".formatted(REASON_MAX))
                    .localized("refusal.credit.reason", REASON_MAX);
        }
        BigDecimal left = remaining();
        this.refundedAmount = refundedAmount.add(left);
        this.refundedAt = Objects.requireNonNull(at, "at");
        this.refundedBy = by;
        this.refundReason = why;
        follow();
        return left;
    }

    private void follow() {
        this.status = remaining().signum() > 0 ? Status.OPEN
                : refundedAmount.signum() > 0 ? Status.REFUNDED : Status.USED;
    }

    private BusinessException notOpen() {
        return new BusinessException(ErrorCode.CUSTOMER_CREDIT_NOT_OPEN, "Credit %s is %s".formatted(code, status))
                .localized("refusal.credit.notOpen", code, status);
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public UUID customerId() { return customerId; }
    public UUID sourceOrderId() { return sourceOrderId; }
    public String sourceOrderNumber() { return sourceOrderNumber; }
    public UUID payableId() { return payableId; }
    public String currency() { return currency; }
    public BigDecimal amount() { return amount; }
    public BigDecimal usedAmount() { return usedAmount; }
    public BigDecimal refundedAmount() { return refundedAmount; }
    public Status status() { return status; }
    public UUID createdBy() { return createdBy; }
    public Instant refundedAt() { return refundedAt; }
    public UUID refundedBy() { return refundedBy; }
    public String refundReason() { return refundReason; }
    public Instant createdAt() { return createdAt; }
    public long version() { return version; }
}
