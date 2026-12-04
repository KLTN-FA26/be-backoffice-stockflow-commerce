package com.stockflow.fulfillment.internal.service;

/**
 * Where a load's waybill number came from, as its history records it ({@code ck_waybill_change_source}): SYSTEM is the
 * number the system makes when a vehicle is booked (decisions NC-2, NC-2b, 04/12/2026), the only one made now; MANUAL
 * also marks the number leaving with a cancelled booking. FILE, WEBHOOK and API are history only: the waybill import
 * and the carrier integration that wrote them are gone, and nothing writes them any more.
 */
public enum WaybillSource { MANUAL, FILE, WEBHOOK, API, SYSTEM }
