package com.stockflow.payment.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** {@code payment.installment} (4B-6): what it is is written once; the money, the milestone and the status move. */
@Entity
@Table(name = "installment", schema = "payment")
public class InstallmentJpaEntity extends BaseEntity {

    @Column(name = "contract_id", nullable = false, updatable = false)
    private UUID contractId;

    /** The signed plan row it was made from; null for a cancellation fee item (4B-9), which has none. */
    @Column(name = "contract_installment_id", updatable = false)
    private UUID contractInstallmentId;

    @Column(name = "order_id", nullable = false, updatable = false)
    private UUID orderId;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Column(name = "contract_number", nullable = false, updatable = false, length = 40)
    private String contractNumber;

    @Column(name = "order_number", nullable = false, updatable = false, length = 32)
    private String orderNumber;

    @Column(name = "seq", nullable = false, updatable = false)
    private short seq;

    @Column(name = "name", nullable = false, updatable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "milestone", nullable = false, updatable = false, length = 32)
    private InstallmentMilestone milestone;

    @Column(name = "delivery_batch_id", updatable = false)
    private UUID deliveryBatchId;

    @Column(name = "delivery_batch_seq", updatable = false)
    private Short deliveryBatchSeq;

    /** The plan row's amount; lowered on an original by its split, and moved within the pair (P8, 15 BR-38). */
    @Column(name = "amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(name = "paid_amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal paidAmount;

    /** 4B-9: what closures of the rest took off it (payment.installment_reduction). */
    @Column(name = "reduced_amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal reducedAmount;

    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "due_days", updatable = false)
    private Integer dueDays;

    @Column(name = "reached_at")
    private Instant reachedAt;

    @Column(name = "due_date")
    private LocalDate dueDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private InstallmentStatus status;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    /**
     * WF-05 BE-49: the due date Sales were last told it was overdue for. Read here for the overdue scan's filter only;
     * written by the scan's own statement ({@code InstallmentBook.markOverdueAnnounced}), never by a save - a receipt
     * saved from a copy read before the scan must not put an older value back.
     */
    @Column(name = "overdue_announced_for", insertable = false, updatable = false)
    private LocalDate overdueAnnouncedFor;

    /** P8 (15 BR-38): ORIGINAL once split, REMAINDER for the "phần còn lại" row; null otherwise. */
    @Enumerated(EnumType.STRING)
    @Column(name = "split_role", length = 16)
    private Installment.SplitRole splitRole;

    /** P8: the original a remainder was split from. */
    @Column(name = "parent_installment_id", updatable = false)
    private UUID parentInstallmentId;

    /** P8 (BR-34, TT-6): due from Sales' decision to keep the goods for the customer. */
    @Enumerated(EnumType.STRING)
    @Column(name = "due_basis", length = 24)
    private Installment.DueBasis dueBasis;

    protected InstallmentJpaEntity() {
    }

    public InstallmentJpaEntity(UUID id, UUID contractId, UUID contractInstallmentId, UUID orderId, UUID customerId,
                                String contractNumber, String orderNumber, int seq, String name,
                                InstallmentMilestone milestone, UUID deliveryBatchId, Integer deliveryBatchSeq,
                                BigDecimal amount, String currency, Integer dueDays) {
        super(id);
        this.contractId = contractId;
        this.contractInstallmentId = contractInstallmentId;
        this.orderId = orderId;
        this.customerId = customerId;
        this.contractNumber = contractNumber;
        this.orderNumber = orderNumber;
        this.seq = (short) seq;
        this.name = name;
        this.milestone = milestone;
        this.deliveryBatchId = deliveryBatchId;
        this.deliveryBatchSeq = deliveryBatchSeq == null ? null : deliveryBatchSeq.shortValue();
        this.amount = amount;
        this.paidAmount = BigDecimal.ZERO;
        this.reducedAmount = BigDecimal.ZERO;
        this.currency = currency;
        this.dueDays = dueDays;
        this.status = InstallmentStatus.NOT_DUE;
    }

    /** P8: the split and the reason it fell due early, as the domain has them; the parent is written once, at insert. */
    public void applySplit(BigDecimal amount, Installment.SplitRole splitRole, UUID parentInstallmentId,
                           Installment.DueBasis dueBasis) {
        this.amount = amount;
        this.splitRole = splitRole;
        if (this.parentInstallmentId == null) {
            this.parentInstallmentId = parentInstallmentId;
        }
        this.dueBasis = dueBasis;
    }

    /** What moves: the money, the milestone and the status (the rest is {@code updatable = false}). */
    public void apply(BigDecimal paidAmount, BigDecimal reducedAmount, Instant reachedAt, LocalDate dueDate,
                      InstallmentStatus status, Instant paidAt, Instant cancelledAt) {
        this.paidAmount = paidAmount;
        this.reducedAmount = reducedAmount;
        this.reachedAt = reachedAt;
        this.dueDate = dueDate;
        this.status = status;
        this.paidAt = paidAt;
        this.cancelledAt = cancelledAt;
    }

    public UUID getContractId() { return contractId; }
    public UUID getContractInstallmentId() { return contractInstallmentId; }
    public UUID getOrderId() { return orderId; }
    public UUID getCustomerId() { return customerId; }
    public String getContractNumber() { return contractNumber; }
    public String getOrderNumber() { return orderNumber; }
    public int getSeq() { return seq; }
    public String getName() { return name; }
    public InstallmentMilestone getMilestone() { return milestone; }
    public UUID getDeliveryBatchId() { return deliveryBatchId; }
    public Integer getDeliveryBatchSeq() { return deliveryBatchSeq == null ? null : deliveryBatchSeq.intValue(); }
    public BigDecimal getAmount() { return amount; }
    public BigDecimal getPaidAmount() { return paidAmount; }
    public BigDecimal getReducedAmount() { return reducedAmount; }
    public String getCurrency() { return currency; }
    public Integer getDueDays() { return dueDays; }
    public Instant getReachedAt() { return reachedAt; }
    public LocalDate getDueDate() { return dueDate; }
    public InstallmentStatus getStatus() { return status; }
    public Instant getPaidAt() { return paidAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public LocalDate getOverdueAnnouncedFor() { return overdueAnnouncedFor; }
    public Installment.SplitRole getSplitRole() { return splitRole; }
    public UUID getParentInstallmentId() { return parentInstallmentId; }
    public Installment.DueBasis getDueBasis() { return dueBasis; }
}
