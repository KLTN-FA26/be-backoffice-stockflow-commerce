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
    static final String VEHICLE_TYPES = FulfillmentPermissions.VEHICLE_TYPES;
    static final String VEHICLES = FulfillmentPermissions.VEHICLES;
    static final String DRIVERS = FulfillmentPermissions.DRIVERS;
    /** SCRUM-287 PR D (V20261022001300): READ plans and candidates; CREATE a plan; UPDATE everything else. */
    static final String LOAD_PLANS = "fulfillment-load-plans";
    static final String LOAD_ESTIMATES = FulfillmentPermissions.LOAD_ESTIMATES;
    static final String DISPATCH = FulfillmentPermissions.DISPATCH;
    static final String CONTROLLED_CANCELLATIONS = FulfillmentPermissions.CONTROLLED_CANCELLATIONS;
    static final String TRACKING_MILESTONES = FulfillmentPermissions.TRACKING_MILESTONES;
    /** Delivery round P4 (V20270330000300): the driver's own trips on the app - the role DRIVER only. */
    static final String DRIVER_TRIPS = "driver-trips";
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

    private FulfillmentResources() { }
}
