package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.cost_request} (V20270420000300; ADR-0021): a customer SKU waiting for a cost sheet - a row of the
 * Accountant's queue. What it is about never changes ({@code tg_cost_request_immutable}); its moments - reminded, told
 * overdue, fulfilled, cancelled - are written once each, and its status leaves OPEN once ({@code tg_cost_request_check}).
 * Its sources are rows of their own ({@link CostRequestSourceJpaEntity}).
 */
@Entity
@Table(name = "cost_request", schema = "ordering")
public class CostRequestJpaEntity extends BaseEntity {

    @Column(name = "customer_sku_id", nullable = false, updatable = false) private UUID customerSkuId;
    @Column(name = "sku", nullable = false, updatable = false, length = 64) private String sku;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "status", nullable = false, length = 16) private String status;
    @Column(name = "opened_at", nullable = false, updatable = false) private Instant openedAt;
    @Column(name = "due_at", nullable = false) private Instant dueAt;
    @Column(name = "reminded_at") private Instant remindedAt;
    @Column(name = "overdue_notified_at") private Instant overdueNotifiedAt;
    @Column(name = "fulfilled_by_sheet_id") private UUID fulfilledBySheetId;
    @Column(name = "fulfilled_at") private Instant fulfilledAt;
    @Column(name = "cancelled_at") private Instant cancelledAt;
    @Column(name = "cancel_kind", length = 24) private String cancelKind;
    @Column(name = "cancel_reason", length = 500) private String cancelReason;
    @Column(name = "revision_of_customer_sku_id", updatable = false) private UUID revisionOfCustomerSkuId;
    @Column(name = "revision_of_sku", updatable = false, length = 64) private String revisionOfSku;

    protected CostRequestJpaEntity() {
    }

    public CostRequestJpaEntity(UUID id, UUID customerSkuId, String sku, UUID customerId, String status,
                                Instant openedAt, Instant dueAt, UUID revisionOfCustomerSkuId, String revisionOfSku) {
        super(id);
        this.customerSkuId = customerSkuId;
        this.sku = sku;
        this.customerId = customerId;
        this.status = status;
        this.openedAt = openedAt;
        this.dueAt = dueAt;
        this.revisionOfCustomerSkuId = revisionOfCustomerSkuId;
        this.revisionOfSku = revisionOfSku;
    }

    /** What a request may change after it opened: its status and its moments, each written once. */
    public void apply(String status, Instant remindedAt, Instant overdueNotifiedAt, UUID fulfilledBySheetId,
                      Instant fulfilledAt, Instant cancelledAt, String cancelKind, String cancelReason) {
        this.status = status;
        this.remindedAt = remindedAt;
        this.overdueNotifiedAt = overdueNotifiedAt;
        this.fulfilledBySheetId = fulfilledBySheetId;
        this.fulfilledAt = fulfilledAt;
        this.cancelledAt = cancelledAt;
        this.cancelKind = cancelKind;
        this.cancelReason = cancelReason;
    }

    public UUID getCustomerSkuId() { return customerSkuId; }
    public String getSku() { return sku; }
    public UUID getCustomerId() { return customerId; }
    public String getStatus() { return status; }
    public Instant getOpenedAt() { return openedAt; }
    public Instant getDueAt() { return dueAt; }
    public Instant getRemindedAt() { return remindedAt; }
    public Instant getOverdueNotifiedAt() { return overdueNotifiedAt; }
    public UUID getFulfilledBySheetId() { return fulfilledBySheetId; }
    public Instant getFulfilledAt() { return fulfilledAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public String getCancelKind() { return cancelKind; }
    public String getCancelReason() { return cancelReason; }
    public UUID getRevisionOfCustomerSkuId() { return revisionOfCustomerSkuId; }
    public String getRevisionOfSku() { return revisionOfSku; }
}
