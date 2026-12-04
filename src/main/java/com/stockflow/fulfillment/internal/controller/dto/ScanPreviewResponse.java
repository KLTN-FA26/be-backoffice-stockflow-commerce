package com.stockflow.fulfillment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * "Thử quét" (XUAT3-KT): what a code scanned or typed at the carton check station - or on a load - is. Writes nothing,
 * so asking twice answers the same, and nothing is recorded of the question.
 *
 * <p>{@code kind} {@code UNKNOWN} says only that: the other fields are then absent ({@code inThisContext} is false). It
 * is also the answer for a carton of a warehouse the caller is not assigned to, and for a label code of a version
 * never issued. Fields that do not apply are left out of the JSON.</p>
 *
 * @param kind           {@code LPN} (a carton's LPN), {@code LABEL} (the code of a shipping label, with or without its
 *                       {@code -V<n>}) or {@code UNKNOWN}
 * @param code           what was asked, trimmed
 * @param lpn            the carton's LPN
 * @param labelCode      the carton's label code without its version, {@code <order>-C<n>}
 * @param scannedVersion the {@code n} of a label code {@code ...-V<n>}; absent when the code carried none (and for an LPN)
 * @param currentVersion the latest version of the carton's label; absent when it has none yet
 * @param current        {@code LABEL} only: the code is the carton's latest label (a code without a version means the
 *                       latest); false for an older version, which the client says as "Nhãn cũ v{scannedVersion}, mới
 *                       nhất v{currentVersion}"
 * @param orderNumber    the carton's order
 * @param packageNo      the carton's number in its order ({@code C<n>})
 * @param sku            what the carton holds
 * @param quantity       the units it holds
 * @param cartonStatus   {@code TO_CHECK}, {@code CHECKED}, {@code LABELED} or {@code REMOVED} ("Thùng đã loại")
 * @param shipmentCode   the shipment the carton is in; absent while it is in none
 * @param loadCode       the live load (vehicle) whose plan places the carton; absent when none does
 * @param inThisContext  the carton belongs to the task the scan was made in (at the station), or to the load
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScanPreviewResponse(String kind, String code, String lpn, String labelCode, Integer scannedVersion,
                                  Integer currentVersion, Boolean current, String orderNumber, Integer packageNo,
                                  String sku, Integer quantity, String cartonStatus, String shipmentCode,
                                  String loadCode, boolean inThisContext) { }
