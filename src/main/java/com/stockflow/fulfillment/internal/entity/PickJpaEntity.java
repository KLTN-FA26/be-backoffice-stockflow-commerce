package com.stockflow.fulfillment.internal.entity;

import com.stockflow.fulfillment.api.PickDestination;
import com.stockflow.fulfillment.internal.domain.PickStatus;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.util.UUID;
import java.time.Instant;

/**
 * JPA mapping of a pick (table {@code fulfillment.pick}), and the task's own status moves (kltn-docs 07 §5.1). Not the
 * domain model of its lines, which is {@code PickList}.
 *
 * <p>Since team plan 4C-5 a task has a destination ({@link PickDestination}): DISPATCH deducts each carton as it is
 * scanned and completes PICKED; STAGING moves each carton to {@link #getStagingLocationCode the staging area} and
 * completes STAGED, and the warehouse manager later moves the whole task to dispatch ({@link #moveToDispatch}). The
 * assignee and the destination change only while PENDING (07 BR-08, {@code tg_pick_pending_edits}).</p>
 */
@Entity
@Table(name = "pick", schema = "fulfillment")
public class PickJpaEntity extends BaseEntity {

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "delivery_batch_id", updatable = false)
    private UUID deliveryBatchId;

    /**
     * WF-05 fix plan, section 2: the delivery failure case whose goods this task picks again - a second task of an
     * order and batch that were picked once already ({@code uk_fulfillment_pick_order_batch} counts it apart); null
     * for the first pick. {@code tg_pick_redelivery_case}: a case of this order and batch, released for redelivery.
     */
    @Column(name = "redelivery_case_id", updatable = false)
    private UUID redeliveryCaseId;

    /**
     * P7c (17 §4.16 step 74): the "Giao thiếu N thùng" card whose make-up delivery this task picks - a second task of
     * the card's batch; null otherwise. Never with {@link #redeliveryCaseId} ({@code ck_pick_one_redelivery});
     * {@code tg_pick_make_up_card}: a card of this order and batch, its make-up released.
     */
    @Column(name = "make_up_card_id", updatable = false)
    private UUID makeUpCardId;

    /**
     * The task's human number {@code PK-yyyyMMdd-nnnn}, given once when it is opened ({@code PickNumbers}); the back
     * office showed a slice of the UUID before. {@code uk_pick_task_number}, {@code tg_pick_task_number} (never changes).
     */
    @Column(name = "task_number", nullable = false, updatable = false, length = 32)
    private String taskNumber;

    /** The order's number when the task was opened, so a pick list needs no call to the orders module (SCRUM-466). */
    @Column(name = "order_number", nullable = false, length = 32)
    private String orderNumber;

    /** The warehouse the goods are picked from; the assignee must work there (BR-SEC-002, SCRUM-466). */
    @Column(name = "warehouse_id", nullable = false)
    private UUID warehouseId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private PickStatus status;
    @Column(name = "assigned_user_id") private UUID assignedUserId;
    @Column(name = "assigned_at") private Instant assignedAt;
    @Column(name = "started_at") private Instant startedAt;
    @Column(name = "picked_at") private Instant pickedAt;
    /** Goods already taken off their bins for a cancelled order: someone puts them back (17 BR-03). */
    @Column(name = "needs_put_back", nullable = false) private boolean needsPutBack;
    /** When the task was cancelled; null while it is not. The put-back queue goes by it (07 §4.5 step 13). */
    @Column(name = "cancelled_at") private Instant cancelledAt;
    /** 4C-5: where the cartons go; {@code ck_pick_destination}. */
    @Enumerated(EnumType.STRING)
    @Column(name = "destination", nullable = false, length = 16)
    private PickDestination destination = PickDestination.DISPATCH;
    /** 4C-5: the STAGING area of the task's warehouse a STAGING task moves its cartons to; null otherwise. */
    @Column(name = "staging_location_code", length = 64) private String stagingLocationCode;
    /** 4C-5: when the task last became STAGED - every line in the staging area. */
    @Column(name = "staged_at") private Instant stagedAt;
    /** 4C-5: when, and by whom, the staged task was moved to dispatch (07 §4.3 step 8). */
    @Column(name = "moved_to_dispatch_at") private Instant movedToDispatchAt;
    @Column(name = "moved_to_dispatch_by") private UUID movedToDispatchBy;
    /**
     * WF-05 redelivery (team decision 2026-12-02): the DISPATCH area this task's cartons were brought to when they left
     * stock - where a carrier's return of them for a reason Sales decide goes back to. Written once
     * ({@code tg_pick_dispatch_area}); null before the first carton left, or in a warehouse with no dispatch area.
     */
    @Column(name = "dispatch_location_code", length = 64) private String dispatchLocationCode;

    protected PickJpaEntity() {
    }

    public PickJpaEntity(UUID id, UUID orderId, String orderNumber, UUID warehouseId,
                         PickStatus status) {
        super(id);
        this.orderId = orderId;
        this.orderNumber = java.util.Objects.requireNonNull(orderNumber, "orderNumber");
        this.warehouseId = java.util.Objects.requireNonNull(warehouseId, "warehouseId");
        this.status = status;
    }

    /** A new task with its destination: {@code stagingLocationCode} for a STAGING task, null for a DISPATCH one. */
    public PickJpaEntity(UUID id, UUID orderId, String orderNumber, UUID warehouseId,
                         PickStatus status, PickDestination destination, String stagingLocationCode) {
        this(id, orderId, orderNumber, warehouseId, status);
        applyDestination(destination, stagingLocationCode);
    }

    /**
     * Who picks it: only while PENDING (kltn-docs 07 §4.1 step 3, BR-08). Once picking started, the lines are the
     * assignee's to scan - only they may (BR-08) - and handing a half-walked task to someone else is not the docs'
     * flow ({@code tg_pick_pending_edits} says the same).
     */
    public void assign(UUID userId, Instant now) {
        requirePending("assigned");
        assignedUserId = java.util.Objects.requireNonNull(userId);
        assignedAt = java.util.Objects.requireNonNull(now);
    }

    /**
     * Where the cartons go: only while PENDING (07 §4.1 step 3, BR-08). The caller checked that
     * {@code stagingLocationCode} is an active staging area of the task's warehouse ({@code tg_pick_pending_edits}
     * checks it is one); it is dropped for a DISPATCH task.
     */
    public void changeDestination(PickDestination destination, String stagingLocationCode) {
        requirePending("given another destination");
        applyDestination(destination, stagingLocationCode);
    }

    private void applyDestination(PickDestination destination, String stagingLocationCode) {
        this.destination = java.util.Objects.requireNonNull(destination, "destination");
        if (destination == PickDestination.STAGING) {
            this.stagingLocationCode = java.util.Objects.requireNonNull(stagingLocationCode, "stagingLocationCode");
        } else {
            this.stagingLocationCode = null;
        }
    }

    private void requirePending(String what) {
        if (status != PickStatus.PENDING) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "A pick is %s only while PENDING; it is %s".formatted(what, status));
        }
    }

    /**
     * Where a line confirmed now takes its carton: the staging area, for a STAGING task not moved to dispatch yet; null
     * when it is deducted on the spot - a DISPATCH task, or a STAGING task already moved to dispatch, whose top-up lines
     * go straight there (07 §4.3 step 7).
     */
    public String confirmsInto() {
        return destination == PickDestination.STAGING && movedToDispatchAt == null ? stagingLocationCode : null;
    }
    /**
     * The assignee starts walking. Starting a task that is already PICKING is answered, not refused: a
     * scanner retrying the call, or a task opened before pick lines existed whose lines are generated
     * now (SCRUM-267), both reach here.
     */
    public void start(UUID actor, Instant now) {
        requireAssigned(actor);
        begin(now);
    }

    /**
     * WF-05 redelivery: a task nobody walks - its cartons are taken where they wait in the dispatch area, at the
     * moment Sales' decision releases them - is started with no assignee. The check session that follows is the first
     * worker's to take: whoever starts it holds it (08 BR-06). Only for a task with no assignee, so it cannot be used
     * to work someone else's.
     */
    public void startUnassigned(Instant now) {
        requireNoAssignee();
        begin(now);
    }

    private void begin(Instant now) {
        if (status == PickStatus.PICKING) {
            return;
        }
        if (status != PickStatus.PENDING) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "Picking starts from PENDING; the task is " + status);
        }
        status = PickStatus.PICKING; startedAt = now;
    }

    private void requireNoAssignee() {
        if (assignedUserId != null) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "A task with an assignee is worked by that assignee");
        }
    }
    /**
     * Lines are checked by {@code PickList.requireAllPicked} before this; the entity checks the status. A task whose
     * lines were staged ({@link #confirmsInto} not null) is STAGED: its cartons wait in the staging area for the
     * warehouse manager (07 §4.2 step 6); any other is PICKED.
     */
    public void complete(UUID actor, Instant now) {
        requireAssigned(actor);
        finish(now);
    }

    /** The end of {@link #startUnassigned}: a task with no assignee completes, with no one's name on it. */
    public void completeUnassigned(Instant now) {
        requireNoAssignee();
        finish(now);
    }

    private void finish(Instant now) {
        if (status != PickStatus.PICKING) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "Picking completes from PICKING; the task is " + status);
        }
        if (confirmsInto() != null) {
            status = PickStatus.STAGED; stagedAt = now;
        } else {
            status = PickStatus.PICKED; pickedAt = now;
        }
    }

    /**
     * The warehouse manager moved the whole STAGED task to dispatch (07 §4.3 step 8): PICKED now, its lines deducted by
     * the caller in the same transaction; packing (checking and labelling) may start. Lines added later go straight to
     * dispatch ({@link #confirmsInto}).
     */
    public void moveToDispatch(UUID actor, Instant now) {
        if (status != PickStatus.STAGED) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "A task moves to dispatch from STAGED; it is " + status);
        }
        status = PickStatus.PICKED;
        pickedAt = java.util.Objects.requireNonNull(now, "now");
        movedToDispatchAt = now;
        movedToDispatchBy = java.util.Objects.requireNonNull(actor, "actor");
    }

    /**
     * Records the DISPATCH area the task's cartons are brought to, the first time one of them leaves stock; later
     * cartons go to the same area, so it is never changed. Null (a warehouse with no dispatch area) records nothing.
     */
    public void recordDispatchArea(String locationCode) {
        if (dispatchLocationCode == null && locationCode != null) {
            dispatchLocationCode = locationCode;
        }
    }

    /**
     * Marks the task as changed at {@code at} although none of its own columns did: a carton of it was scanned, put
     * back or reported short, or its check at the station moved on - news that lives in the lines and the check session
     * below it. The picking list, the check queue and the put-back queue read the task by when it last changed (owner
     * decision SORT-COL-0303), so each step brings the task it touched to the top (WF04 demo flow). The task is already
     * locked by every caller, so this adds no lock; it never moves the stamp back.
     */
    public void recordActivity(java.time.Instant at) {
        touch(at);
    }

    /**
     * Back to PICKING, for the same assignee, until the new lines are picked and the task completes again:
     * <ul>
     *   <li>from PICKED, the order's remaining cartons were allocated and added to the task (a top-up, 07 §4.3 step 7).
     *       Packing waits meanwhile - it works on a PICKED task only;</li>
     *   <li>from STAGED, a top-up: the new cartons join the others in the staging area.</li>
     * </ul>
     */
    public void reopen() {
        if (status != PickStatus.PICKED && status != PickStatus.STAGED) {
            throw new BusinessException(ErrorCode.PICK_TASK_STATE_CONFLICT,
                    "Only a picked or staged task goes back to picking; the task is " + status);
        }
        if (status == PickStatus.PICKED) {
            pickedAt = null;
        }
        status = PickStatus.PICKING;
    }
    /**
     * The rest of the order was closed while this task was back at PICKING for a top-up (07 §4.3 step 7; 17 §4.8 step
     * 33, WF4-CLOSE-REST 2026-11-13): its open lines were cancelled, and with every line now picked or cancelled it is
     * PICKED again, so the check station can finish its labelled cartons. Any other status is left as it is.
     *
     * @return whether this changed the task
     */
    public boolean pickedOnClosedRest(Instant now) {
        if (status != PickStatus.PICKING) {
            return false;
        }
        status = PickStatus.PICKED;
        pickedAt = java.util.Objects.requireNonNull(now, "now");
        return true;
    }

    /**
     * The order was cancelled (SCRUM-460). Once picking has started, goods may be off their bins, so
     * the pick is flagged for a put-back. Idempotent.
     *
     * @param now when the task is cancelled: where it stands in the put-back queue (07 §4.5 step 13)
     * @return false when it was already cancelled
     */
    public boolean cancel(Instant now) {
        if (status == PickStatus.CANCELLED) {
            return false;
        }
        needsPutBack = status != PickStatus.PENDING;
        status = PickStatus.CANCELLED;
        cancelledAt = java.util.Objects.requireNonNull(now, "now");
        return true;
    }
    public void requireAssigned(UUID actor) {
        if (actor == null || !actor.equals(assignedUserId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Fulfillment task is not assigned to this user");
        }
    }

    public UUID getOrderId() { return orderId; }

    /** 4B-8 (07 BR-07): the released delivery batch this task picks; null for an order without a schedule. */
    public UUID getDeliveryBatchId() { return deliveryBatchId; }

    public UUID getRedeliveryCaseId() { return redeliveryCaseId; }

    /** The task picks again the goods of this delivery failure case (set once, when the task is opened). */
    public PickJpaEntity forRedelivery(UUID caseId) {
        this.redeliveryCaseId = caseId;
        return this;
    }

    public UUID getMakeUpCardId() { return makeUpCardId; }

    /** P7c: the task picks the make-up delivery of this shortfall card (set once, when the task is opened). */
    public PickJpaEntity forMakeUp(UUID cardId) {
        this.makeUpCardId = cardId;
        return this;
    }

    /**
     * What the order knows this second pick by ({@code OrderService.redelivery}, {@code redeliveryToPick}, the
     * handover): the failure case it delivers again, or the shortfall card it makes up (P7c); null for a first pick.
     */
    public UUID getRedeliveryKey() {
        return redeliveryCaseId != null ? redeliveryCaseId : makeUpCardId;
    }

    /** Set once, when the task is opened, before it is first saved. */
    public PickJpaEntity numbered(String taskNumber) {
        this.taskNumber = java.util.Objects.requireNonNull(taskNumber, "taskNumber");
        return this;
    }

    /** Set once, when the task is opened. */
    public PickJpaEntity forDeliveryBatch(UUID batchId) {
        this.deliveryBatchId = batchId;
        return this;
    }
    public String getTaskNumber() { return taskNumber; }
    public String getOrderNumber() { return orderNumber; }
    public UUID getWarehouseId() { return warehouseId; }
    public PickStatus getStatus() { return status; }
    public UUID getAssignedUserId() { return assignedUserId; }
    public Instant getAssignedAt() { return assignedAt; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getPickedAt() { return pickedAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public boolean isNeedsPutBack() { return needsPutBack; }
    public PickDestination getDestination() { return destination; }
    public String getStagingLocationCode() { return stagingLocationCode; }
    public Instant getStagedAt() { return stagedAt; }
    public Instant getMovedToDispatchAt() { return movedToDispatchAt; }
    public UUID getMovedToDispatchBy() { return movedToDispatchBy; }
    public String getDispatchLocationCode() { return dispatchLocationCode; }
}
