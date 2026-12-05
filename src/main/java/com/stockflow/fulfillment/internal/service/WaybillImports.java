package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Vehicles booked in bulk from the system's file template (3-3; kltn-docs 09 §4.4 "Nhập hàng loạt từ file", BR-25;
 * E18; QD-17; owner decision 04/12/2026). A line is a booking: load code, plate, driver, phone and agreed price (whole
 * VND excluding VAT); there is no waybill column, the system makes the number when it books the vehicle. The dispatcher
 * previews a file - each line checked, nothing written - then imports it: the valid lines are applied as bookings, the
 * others kept with their reason, and the file is kept as a waybill file of every load a line changed.
 */
public interface WaybillImports {

    /**
     * One line and what it comes to.
     *
     * @param outcome     NEW (the vehicle is booked), OVERWRITE (a booked vehicle's details are replaced - "sẽ ghi
     *                    đè": confirm it to apply it), SAME or ERROR
     * @param problem     why it is not applied (see {@code WaybillImportCheck.Problem}); null unless ERROR
     * @param waybillNo   the number the load has (an import's answer: the one the system made); null on a preview
     *                    of a vehicle not booked yet
     * @param agreedPrice the line's price as written
     */
    record Line(int line, String loadCode, String waybillNo, String vehiclePlate, String driverName,
                String driverPhone, String agreedPrice, UUID loadId, String outcome, String problem) { }

    /** A file checked and not applied. */
    record Preview(int rowsTotal, int rowsApplicable, int rowsRejected, List<Line> lines) { }

    /**
     * A file imported, with its lines (only those the caller may see on another's import). {@code uploadedByName}: the
     * display name of {@code uploadedBy}; null if unknown.
     */
    record ImportView(UUID id, String fileName, UUID uploadedBy, Instant uploadedAt, int rowsTotal, int rowsApplied,
                      int rowsRejected, List<Line> lines, String uploadedByName) { }

    /** {@code uploadedByName}: the display name of {@code uploadedBy}; null if unknown. */
    record ImportRow(UUID id, String fileName, UUID uploadedBy, Instant uploadedAt, int rowsTotal, int rowsApplied,
                     int rowsRejected, String uploadedByName) { }

    /** A warehouse an import may be made for. */
    record WarehouseOption(UUID warehouseId, String code, String name) { }

    /**
     * The warehouses the caller may import bookings for (RTM-WBIMPORT-WH): every active warehouse, or only the
     * ones the caller is assigned to - the list the screen's picker offers, so no choice ends in a 403.
     */
    List<WarehouseOption> warehouses();

    /** The empty template, its headings in the request's language. */
    byte[] template();

    /**
     * Each line checked against the loads it names, as they are now; nothing written. Only loads of the chosen
     * warehouse {@code warehouseId} are accepted (RTM-WBIMPORT-WH): a line naming a load of another warehouse is a
     * refused line (LOAD_OUT_OF_SCOPE).
     *
     * @throws com.stockflow.common.error.BusinessException 404 {@code WAREHOUSE_NOT_FOUND}, 403 for a warehouse the
     *         caller is not assigned to; 400 {@code WAYBILL_IMPORT_INVALID_FILE} for a file that is
     *         not the template's table (not UTF-8, no data line, over 1,000 lines, a quote left open)
     */
    Preview preview(byte[] file, UUID warehouseId, CurrentUser actor);

    /**
     * Applies the file's valid lines, under the loads' locks and against the loads as they are then (a preview may be
     * stale), keeps the file and records the import.
     *
     * @param overwriteLines the lines whose overwrite the preview showed and the dispatcher confirmed (BR-25); a line
     *                       that would replace a booked vehicle's details and is not among them is refused
     *                       (OVERWRITE_NOT_CONFIRMED) - also one that became an overwrite after the preview
     * @throws com.stockflow.common.error.BusinessException 400 {@code WAYBILL_IMPORT_INVALID_FILE}; 503
     *         {@code STORAGE_ERROR} when the file cannot be kept
     */
    ImportView importFile(byte[] file, String fileName, UUID warehouseId, java.util.Set<Integer> overwriteLines,
                          CurrentUser actor);

    /** The imports the caller made, and those with a line on a load of their warehouses; newest first. */
    PageResponse<ImportRow> list(int page, int size, CurrentUser actor);

    /** @throws com.stockflow.common.error.BusinessException 404 {@code WAYBILL_IMPORT_NOT_FOUND} */
    ImportView get(UUID importId, CurrentUser actor);
}
