package com.stockflow.fulfillment.internal.service;

/**
 * Where a load's waybill number came from (kltn-docs 09 §4.4: imported from a file or typed), as its history records
 * it ({@code ck_waybill_change_source}). WEBHOOK and API are history only: the carrier integration that wrote them was
 * removed on 2026-12-02, and nothing writes them any more.
 */
public enum WaybillSource { MANUAL, FILE, WEBHOOK, API }
