package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.service.FulfillmentPermissions;

/** Permission resource codes of the fulfillment module (the service-checked ones live in FulfillmentPermissions). */
final class FulfillmentResources {
    static final String PICK_LISTS = FulfillmentPermissions.PICK_LISTS;
    static final String PACKAGES = "fulfillment-packages";
    static final String SHIPMENTS = "fulfillment-shipments";

    static final String TASK_ASSIGNMENT = FulfillmentPermissions.TASK_ASSIGNMENT;
    static final String TASK_OVERSIGHT = FulfillmentPermissions.TASK_OVERSIGHT;
    static final String PICKING = FulfillmentPermissions.PICKING;
    static final String PACKING = FulfillmentPermissions.PACKING;
    static final String PACKING_ASSIGNMENT = FulfillmentPermissions.PACKING_ASSIGNMENT;
    static final String CARRIERS = FulfillmentPermissions.CARRIERS;
    static final String VEHICLE_TYPES = FulfillmentPermissions.VEHICLE_TYPES;
    /** SCRUM-287 PR D (V20261022001300): READ plans and candidates; CREATE a plan; UPDATE everything else. */
    static final String LOAD_PLANS = "fulfillment-load-plans";
    static final String LOAD_ESTIMATES = FulfillmentPermissions.LOAD_ESTIMATES;
    static final String DISPATCH = FulfillmentPermissions.DISPATCH;
    static final String CONTROLLED_CANCELLATIONS = FulfillmentPermissions.CONTROLLED_CANCELLATIONS;
    static final String WAYBILL_CORRECTIONS = FulfillmentPermissions.WAYBILL_CORRECTIONS;
    static final String WAYBILL_IMPORTS = FulfillmentPermissions.WAYBILL_IMPORTS;
    static final String CARRIER_EVENTS = FulfillmentPermissions.CARRIER_EVENTS;
    static final String DELIVERY_OUTCOME_IMPORTS = FulfillmentPermissions.DELIVERY_OUTCOME_IMPORTS;
    static final String DELIVERY_CORRECTIONS = FulfillmentPermissions.DELIVERY_CORRECTIONS;
    /**
     * The order module's resource, declared there ({@code OrderResources.ORDERS}): a customer reads their own order's
     * vehicles with what reads the order (3-6).
     */
    static final String ORDERS = "sales-orders";
    static final String DELIVERY_OUTCOMES = FulfillmentPermissions.DELIVERY_OUTCOMES;
    static final String DELIVERY_DOCUMENTS = FulfillmentPermissions.DELIVERY_DOCUMENTS;
    static final String SHIPMENT_CANCELLATIONS = FulfillmentPermissions.SHIPMENT_CANCELLATIONS;

    /** VC-13: the consolidation switch (V20270204000130). */
    static final String CONSOLIDATION_SETTINGS = FulfillmentPermissions.CONSOLIDATION_SETTINGS;
    /** VC-12: requests to book over the trip's budget, and their approval (V20270204000130). */
    static final String FREIGHT_OVERRUNS = FulfillmentPermissions.FREIGHT_OVERRUNS;

    private FulfillmentResources() { }
}
