package com.stockflow.fulfillment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * "Thử quét" at a vehicle (kltn-docs 09 §4.2 step 5, decision 04/12/2026): what a code is, said without writing anything.
 * The same JSON as the carton check station's test scan, {@code kind} first; every field but {@code kind}, {@code code}
 * and {@code inThisContext} is absent when it does not apply (an unknown code names nothing).
 *
 * @param kind           {@code LPN} (a carton's LPN), {@code LABEL} (a code its shipping label carries), {@code UNKNOWN}
 *                       (no such carton, a label version never printed, or a carton of a warehouse the caller is not assigned to)
 * @param code           the code as typed
 * @param lpn            the carton's LPN
 * @param labelCode      the carton's label code, without a version
 * @param scannedVersion the version the label carries ({@code -V<n>}); absent for a code without one and for an LPN
 * @param currentVersion the carton's newest label version; absent while it has no label
 * @param current        a label: it is the newest ({@code scannedVersion} is absent or equals {@code currentVersion})
 * @param orderNumber    the order the carton is for
 * @param packageNo      the carton's number in its order's check session (the "C3" of its label code)
 * @param sku            what it holds
 * @param quantity       the pieces in it
 * @param cartonStatus   {@code TO_CHECK}, {@code CHECKED}, {@code LABELED}, {@code REMOVED}, ...
 * @param shipmentCode   the shipment it is in, once it is in one
 * @param loadCode       the live load whose plan places the carton on its vehicle, when one does
 * @param inThisContext  the carton is placed on THIS load's vehicle
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LoadScanPreviewResponse(String kind, String code, String lpn, String labelCode, Integer scannedVersion,
                                      Integer currentVersion, Boolean current, String orderNumber, Integer packageNo,
                                      String sku, Integer quantity, String cartonStatus, String shipmentCode,
                                      String loadCode, boolean inThisContext) {
}
