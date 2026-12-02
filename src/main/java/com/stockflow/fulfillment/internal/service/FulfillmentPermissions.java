package com.stockflow.fulfillment.internal.service;

/**
 * Permission resources of the fulfillment module that a service checks as well as a controller (seeded by
 * V20261022000200). The controller layer reads them through {@code FulfillmentResources}; they live here because a
 * service may not depend on the controller package.
 *
 * <p>Every check is a permission, never a role name: an administrator who ticks one of these for another role in the
 * matrix screen (ADR-0008) widens the rule without a code change.</p>
 */
public final class FulfillmentPermissions {

    /** READ: the task list (data-scoped further by the codes below), a task and its pick lines. */
    public static final String PICK_LISTS = "fulfillment-pick-lists";

    /** CREATE opens a task for a released order; UPDATE (re)assigns it and lists who it can go to. */
    public static final String TASK_ASSIGNMENT = "fulfillment-task-assignment";

    /**
     * The consolidation switch (VC-13; V20270204000130): READ for whoever plans loads, the Sales Manager and the
     * administrator; UPDATE, logged, for the administrator alone. Declared by {@code ConsolidationSettingController}.
     */
    public static final String CONSOLIDATION_SETTINGS = "fulfillment-consolidation-settings";

    /**
     * Requests to book a vehicle over its trip's budget (VC-12; V20270204000130): READ for whoever books vehicles, the
     * Sales Manager and the administrator; APPROVE (approve or reject, never one's own request) for the Sales Manager
     * and the administrator. A service checks it too: the approvers are the ones told of a new request. Declared by
     * {@code FreightOverrunsResourceDeclaration}.
     */
    public static final String FREIGHT_OVERRUNS = "fulfillment-freight-overruns";

    /** READ: every task of the caller's warehouses, not only the ones assigned to them. */
    public static final String TASK_OVERSIGHT = "fulfillment-task-oversight";

    /** READ: the put-back queue; UPDATE: start, scan-confirm, complete picking and put goods back. */
    public static final String PICKING = "fulfillment-picking";

    /**
     * READ: a package label; UPDATE: work the packing station (start, packages, scans, seal, reopen, complete) - and,
     * once picking is done, see the task at the packing table; APPROVE: work or take over another packer's session.
     */
    public static final String PACKING = "fulfillment-packing";

    /**
     * UPDATE: hand a carton-check session that is in progress to another warehouse staff member (08 BR-12;
     * V20270206000600) - the warehouse manager's.
     */
    public static final String PACKING_ASSIGNMENT = "fulfillment-packing-assignment";

    /** UPDATE: add and edit carriers in the carrier catalogue. */
    public static final String CARRIERS = "fulfillment-carriers";

    /** READ: the vehicle-type catalogue of load planning; UPDATE: declare and edit vehicle types (V20261022000700). */
    public static final String VEHICLE_TYPES = "fulfillment-vehicle-types";

    /**
     * CREATE: estimate how an order loads before packing (advisory, LP2-1); READ: an estimate, the current estimate
     * of an order and its estimate state at its shipping warehouse (V20261022001200; role screens W-5). The warehouse
     * manager's: Sales lost both with V20270130000100 (the estimate is warehouse work, role screens §5).
     */
    public static final String LOAD_ESTIMATES = "fulfillment-load-estimates";

    /**
     * UPDATE: book a load plan's vehicle (and cancel the booking), start loading, scan and unscan parcels, scan off a
     * parcel to unload, and sign the manifest (handover). Loads are born from confirmed plans: nothing opens one.
     */
    public static final String DISPATCH = "fulfillment-dispatch";

    /**
     * UPDATE: call a load plan, or one of its vehicles, off AFTER loading started - the controlled cancel, with a reason
     * code and a note - and confirm a parcel off the vehicle without a scan when its label is damaged (SCRUM-474
     * UNLOAD-DESIGN points 5-6; V20261102020100). Warehouse manager and system admin only.
     */
    public static final String CONTROLLED_CANCELLATIONS = "fulfillment-controlled-cancellations";

    /**
     * UPDATE: correct a load's waybill number after the vehicle left the warehouse, with a reason (3-2; kltn-docs 09
     * BR-24 "sau khi rời kho chỉ Quản lý kho"; V20261108001400). Before that, recording it is
     * {@link #DISPATCH}'s. Warehouse manager and system admin only.
     */
    public static final String WAYBILL_CORRECTIONS = "fulfillment-waybill-corrections";

    /**
     * READ: the import template and past imports; CREATE: preview and import a file of waybill numbers (3-3; kltn-docs
     * 09 §4.4 "Nhập hàng loạt từ file"; V20261108001500). Dispatchers, warehouse managers and the system admin.
     */
    public static final String WAYBILL_IMPORTS = "fulfillment-waybill-imports";

    /**
     * READ: the template and past imports; CREATE: preview and apply a file of delivery outcomes (WF-05 fix plan item
     * 5; V20261122000100). Warehouse managers and the system admin.
     */
    public static final String DELIVERY_OUTCOME_IMPORTS = "fulfillment-delivery-outcome-imports";

    /**
     * READ: what carriers reported through their webhooks, and the error list; UPDATE: mark an error-list event dealt
     * with, with a note (3-5; kltn-docs 09 §4.5 step 8; V20261108001700). Warehouse manager and system admin.
     */
    public static final String CARRIER_EVENTS = "fulfillment-carrier-events";

    /**
     * UPDATE: correct a shipment's outcome the carrier reported wrongly, DELIVERED ↔ DELIVERY_FAILED with a reason
     * (3-6; kltn-docs 09 §4.3 step 5, E17; V20261108001800). Warehouse manager and system admin.
     */
    public static final String DELIVERY_CORRECTIONS = "fulfillment-delivery-corrections";

    /**
     * UPDATE: record a delivery outcome - on its own, RETURNED only; APPROVE: also DELIVERED and DELIVERY_FAILED, which
     * move the order and bill it (kltn-docs 09 BR-02).
     */
    public static final String DELIVERY_OUTCOMES = "fulfillment-delivery-outcomes";

    /**
     * READ: an order's proofs of delivery and the waybill files of the vehicles that carried it, which Sales sends a
     * customer who asks in the chat (kltn-docs 09 §2, §7 row 16; V20261207010100). Sales staff, Sales Manager and the
     * system admin; never the customer (BR-05).
     */
    public static final String DELIVERY_DOCUMENTS = "fulfillment-delivery-documents";

    /**
     * UPDATE: cancel a shipment waiting for dispatch, with a reason and the cartons that are damaged - the order is
     * held for stock, the cartons go to quarantine or back onto a bin, and replacements are reallocated, picked and
     * checked into a new shipment (kltn-docs 09 §5.1 "Cancelled", 08 §5.1; RTM-RTDCANCEL; V20261207010600). Warehouse
     * manager and system admin.
     */
    public static final String SHIPMENT_CANCELLATIONS = "fulfillment-shipment-cancellations";

    private FulfillmentPermissions() {
    }
}
