package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.order.internal.domain.ProductionOrderKind;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * {@code ordering.production_order} (4A-2). Its lines ({@code production_order_line}) and its history
 * ({@code production_order_status_history}) are written by the adapter beside it: plain rows with no life of their own.
 */
@Entity
@Table(name = "production_order", schema = "ordering")
public class ProductionOrderJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, updatable = false, length = 32)
    private String code;

    @Column(name = "sales_order_id", nullable = false, updatable = false)
    private UUID salesOrderId;

    @Column(name = "delivery_batch_id", nullable = false, updatable = false)
    private UUID deliveryBatchId;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Column(name = "receiving_warehouse_id", nullable = false)
    private UUID receivingWarehouseId;

    /** The workshop of the receiving warehouse that prints it (fk_production_order_workshop); fixed once sent. */
    @Column(name = "workshop_id", nullable = false)
    private UUID workshopId;

    /** Its workshop's name as sent; null exactly until then (ck_production_order_workshop_name). */
    @Column(name = "workshop_name", length = 200)
    private String workshopName;

    @Column(name = "need_by_date", nullable = false)
    private LocalDate needByDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private ProductionOrderStatus status;

    @Column(name = "sample_approval_required", nullable = false)
    private boolean sampleApprovalRequired;

    @Column(name = "sample_required_by_default", nullable = false, updatable = false)
    private boolean sampleRequiredByDefault;

    @Column(name = "sample_waiver_reason", length = 500)
    private String sampleWaiverReason;

    @Column(name = "note", length = 500)
    private String note;

    @Column(name = "drawn_up_by", nullable = false, updatable = false)
    private UUID drawnUpBy;

    @Column(name = "submitted_at")
    private Instant submittedAt;

    @Column(name = "approved_by")
    private UUID approvedBy;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "returned_reason", length = 500)
    private String returnedReason;

    @Column(name = "sent_at")
    private Instant sentAt;

    /** Who sent it (17 §4.3 step 7): the coordinator; before 2026-11-20, the approver. */
    @Column(name = "sent_by")
    private UUID sentBy;

    /** 17 §4.3 step 8: what the coordinator kept with the acceptance; written once, with it. */
    @Column(name = "acceptance_note", length = 500)
    private String acceptanceNote;

    @Column(name = "production_started_at")
    private Instant productionStartedAt;

    /** 4A-4 (17 §4.3 step 8): the expected completion day, from ACCEPTED on. */
    @Column(name = "expected_completion_date")
    private LocalDate expectedCompletionDate;

    @Column(name = "cancelled_by")
    private UUID cancelledBy;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "cancellation_reason", length = 500)
    private String cancellationReason;

    @Column(name = "closed_by")
    private UUID closedBy;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "closing_reason", length = 500)
    private String closingReason;

    /** SCRUM-839 (17 §4.13): STANDARD, or a REPLACEMENT of damaged cartons; written once. */
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, updatable = false, length = 16)
    private ProductionOrderKind kind = ProductionOrderKind.STANDARD;

    /** The production order a REPLACEMENT makes up the damaged cartons of (17 BR-31); written once. */
    @Column(name = "replaces_production_order_id", updatable = false)
    private UUID replacesProductionOrderId;

    /** P7c: the shortfall card a MAKE_UP makes the missing cartons of; written once. */
    @Column(name = "shortfall_card_id", updatable = false)
    private UUID shortfallCardId;

    /** Why the coordinator is sure the lost cartons a MAKE_UP makes again will not be found; written once. */
    @Column(name = "lost_cartons_note", updatable = false, length = 500)
    private String lostCartonsNote;

    @Column(name = "lost_cartons_confirmed_at", updatable = false)
    private Instant lostCartonsConfirmedAt;

    protected ProductionOrderJpaEntity() {
    }

    public ProductionOrderJpaEntity(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                                    boolean sampleRequiredByDefault, UUID drawnUpBy) {
        super(id);
        this.code = code;
        this.salesOrderId = salesOrderId;
        this.deliveryBatchId = deliveryBatchId;
        this.customerId = customerId;
        this.sampleRequiredByDefault = sampleRequiredByDefault;
        this.drawnUpBy = drawnUpBy;
    }

    /** A new REPLACEMENT of the damaged cartons of production order {@code replacesProductionOrderId} (17 BR-31). */
    public void replacing(UUID replacesProductionOrderId) {
        this.kind = ProductionOrderKind.REPLACEMENT;
        this.replacesProductionOrderId = replacesProductionOrderId;
    }

    /** Everything that moves after it was drawn up. */
    public void apply(UUID receivingWarehouseId, UUID workshopId, String workshopName, LocalDate needByDate,
                      ProductionOrderStatus status,
                      boolean sampleApprovalRequired, String sampleWaiverReason, String note,
                      Instant submittedAt, UUID approvedBy, Instant approvedAt, String returnedReason, Instant sentAt,
                      UUID sentBy, Instant productionStartedAt, UUID cancelledBy, Instant cancelledAt,
                      String cancellationReason, UUID closedBy, Instant closedAt, String closingReason) {
        this.receivingWarehouseId = receivingWarehouseId;
        this.workshopId = workshopId;
        this.workshopName = workshopName;
        this.needByDate = needByDate;
        this.status = status;
        this.sampleApprovalRequired = sampleApprovalRequired;
        this.sampleWaiverReason = sampleWaiverReason;
        this.note = note;
        this.submittedAt = submittedAt;
        this.approvedBy = approvedBy;
        this.approvedAt = approvedAt;
        this.returnedReason = returnedReason;
        this.sentAt = sentAt;
        this.sentBy = sentBy;
        this.productionStartedAt = productionStartedAt;
        this.cancelledBy = cancelledBy;
        this.cancelledAt = cancelledAt;
        this.cancellationReason = cancellationReason;
        this.closedBy = closedBy;
        this.closedAt = closedAt;
        this.closingReason = closingReason;
    }

    /** Set beside {@link #apply}: the expected day moves on its own, after the rest is settled. */
    public void expectCompletion(LocalDate expectedCompletionDate, String acceptanceNote) {
        this.expectedCompletionDate = expectedCompletionDate;
        this.acceptanceNote = acceptanceNote;
    }

    public String getCode() { return code; }
    public UUID getSalesOrderId() { return salesOrderId; }
    public UUID getDeliveryBatchId() { return deliveryBatchId; }
    public UUID getCustomerId() { return customerId; }
    public UUID getReceivingWarehouseId() { return receivingWarehouseId; }
    public UUID getWorkshopId() { return workshopId; }
    public String getWorkshopName() { return workshopName; }
    public LocalDate getNeedByDate() { return needByDate; }
    public ProductionOrderStatus getStatus() { return status; }
    public boolean isSampleApprovalRequired() { return sampleApprovalRequired; }
    public boolean isSampleRequiredByDefault() { return sampleRequiredByDefault; }
    public String getSampleWaiverReason() { return sampleWaiverReason; }
    public String getNote() { return note; }
    public UUID getDrawnUpBy() { return drawnUpBy; }
    public Instant getSubmittedAt() { return submittedAt; }
    public UUID getApprovedBy() { return approvedBy; }
    public Instant getApprovedAt() { return approvedAt; }
    public String getReturnedReason() { return returnedReason; }
    public Instant getSentAt() { return sentAt; }
    public UUID getSentBy() { return sentBy; }
    public Instant getProductionStartedAt() { return productionStartedAt; }
    public LocalDate getExpectedCompletionDate() { return expectedCompletionDate; }

    public String getAcceptanceNote() { return acceptanceNote; }
    public UUID getCancelledBy() { return cancelledBy; }
    public Instant getCancelledAt() { return cancelledAt; }
    public String getCancellationReason() { return cancellationReason; }
    public UUID getClosedBy() { return closedBy; }
    public Instant getClosedAt() { return closedAt; }
    public String getClosingReason() { return closingReason; }
    public ProductionOrderKind getKind() { return kind; }

    /** P7c: a new MAKE_UP of the missing cartons of shortfall card {@code cardId}. */
    public void makingUp(UUID cardId) {
        this.kind = ProductionOrderKind.MAKE_UP;
        this.shortfallCardId = cardId;
    }

    /** The lost cartons a new MAKE_UP makes again were confirmed gone. */
    public void lostCartons(String note, Instant confirmedAt) {
        this.lostCartonsNote = note;
        this.lostCartonsConfirmedAt = confirmedAt;
    }

    public UUID getShortfallCardId() { return shortfallCardId; }
    public String getLostCartonsNote() { return lostCartonsNote; }
    public Instant getLostCartonsConfirmedAt() { return lostCartonsConfirmedAt; }
    public UUID getReplacesProductionOrderId() { return replacesProductionOrderId; }
}
