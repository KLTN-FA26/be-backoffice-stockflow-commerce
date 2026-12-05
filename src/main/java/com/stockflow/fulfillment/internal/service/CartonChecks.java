package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.label.ShippingLabelSheet;
import com.stockflow.common.security.CurrentUser;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The carton check and labelling station (team plan 4C-6; kltn-docs 08): the queue of picked orders waiting at the
 * dispatch area, the check session of one task - its cartons get a label with their carton spec's size and weight, are
 * printed as one set, or removed when damaged - and the shipping labels themselves. Nobody scans a carton to check it
 * (XUAT3-KT, 04/12/2026): "Đã kiểm thùng", {@code FulfillmentService.completePacking}, needs the set printed and makes
 * the labelled cartons one shipment.
 *
 * <p>Inside {@code internal} on purpose, like {@link PickLists}: only this module's web layer calls it.</p>
 *
 * <p>Every write locks the task's pick first, so two workers on one order are serialised and the second sees what the
 * first did; only the worker who started the session, or a warehouse manager ({@code fulfillment-packing:APPROVE}),
 * works it ({@code PACKING_TAKEN}, 08 BR-06). Every call is limited to the caller's warehouses
 * ({@code OUT_OF_DATA_SCOPE}). Every carton is named by its LPN, in any case.</p>
 */
public interface CartonChecks {

    /**
     * Picked tasks waiting at the check station, oldest pick first (08 §4.1 step 1): their session PENDING or
     * IN_PROGRESS, or the one status asked for, and their order one the station may work on (not on hold). Limited to
     * the caller's warehouses and to {@code warehouseId}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OUT_OF_DATA_SCOPE}; {@code UNSUPPORTED_PARAMETER}
     */
    default PageResponse<QueueRow> queue(UUID warehouseId, String status, int page, int size, CurrentUser actor) {
        return queue(warehouseId, status, null, page, size, actor);
    }

    /**
     * The same, narrowed to the checks that match {@code search} - a part of the task number ({@code PK-...}), of the
     * order number, or of the LPN or label code of one of the check's cartons, in any case; blank or null for no
     * narrowing. The match is made in the database, before the working set is cut, so an old check is found too.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OUT_OF_DATA_SCOPE}; {@code UNSUPPORTED_PARAMETER}
     */
    PageResponse<QueueRow> queue(UUID warehouseId, String status, String search, int page, int size,
                                 CurrentUser actor);

    /**
     * A worker starts the order's check (08 §4.1 step 2, §5.1 Pending → In Progress): the cartons the task picked are
     * TO_CHECK. Again, answered as it is for that worker or a manager.
     *
     * <p>Starting also issues the version 1 shipping labels of every carton that has none, in the same transaction
     * (owner decisions LC-IN-0212, LC-MOBPHAT-0212: from the web station or the mobile app alike; the mobile app never
     * prints). It never fails for want of a label: an order on hold leaves the cartons
     * unlabelled - the session says so ({@code holdReason}, {@code labelsToPrint}) - and {@link #label} issues them
     * once the hold is resolved. A second start changes nothing more than that.</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code PACKING_NOT_READY} until picking is complete (a task
     *         still STAGED included, 08 BR-01); {@code PACKING_TAKEN}; {@code PACK_STATE_CONFLICT} on hold or cancelled
     */
    Session start(UUID taskId, CurrentUser actor);

    /**
     * A warehouse manager hands the session that is in progress to another warehouse staff member (08 BR-12): they
     * become who started it. Needs {@code fulfillment-packing-assignment:UPDATE}; limited to the caller's warehouses.
     *
     * @param assignedUserId an active warehouse staff member or manager assigned to the task's warehouse, other than
     *                       who holds the session
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} on {@code assignedUserId} when
     *         they cannot take it; {@code PACK_STATE_CONFLICT} unless the session is in progress or when they hold it
     *         already; {@code PACKING_NOT_READY}; {@code OUT_OF_DATA_SCOPE}
     */
    Session reassign(UUID taskId, UUID assignedUserId, CurrentUser actor);

    /** The session as it stands, with the cartons the task picked that it has not received yet as TO_CHECK. */
    Session session(UUID taskId, CurrentUser actor);

    /**
     * The LPN of a carton is scanned (08 §4.2 step 3): a carton picked for this task becomes CHECKED; scanned again,
     * nothing changes (BR-05). The scans are on their way out (XUAT3-KT: the check is the printed set and "Đã kiểm
     * thùng"; "Thử quét" is {@code ScanPreviews}); the endpoints stay until the mobile app no longer calls them.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CARTON_NOT_IN_TASK} for any other LPN (08 edge:
     *         refused, the warehouse manager checks); {@code PACK_STATE_CONFLICT} for a removed carton or a session not
     *         in progress; {@code PACKING_TAKEN}
     */
    Session check(UUID taskId, String lpn, CurrentUser actor);

    /**
     * Issues the shipping labels (08 §4.3; owner decisions LC-IN-0212, LC-MOBPHAT-0212): for the cartons named, or for
     * every carton that has none. {@link #start} already did it for every carton the session held then, so this is a
     * retry that changes nothing - except for a carton received since (a replacement) and after a hold that stopped the
     * labels at the start was resolved. Each takes its SKU's carton-spec size, full weight and
     * may-rotate flag, and the volumetric weight, at version 1; the carton's status does not change and nothing is
     * locked (owner decision LC-Q2). Print them with {@link #labels}. Asking again answers the session as it is.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CARTON_SPEC_UNMEASURED} naming each SKU whose carton
     *         spec has no size or weight (BR-07); {@code PACK_ORDER_ON_HOLD}; {@code CARTON_NOT_IN_TASK};
     *         {@code PACK_STATE_CONFLICT}; {@code PACKING_TAKEN}
     */
    Session label(UUID taskId, List<String> lpns, CurrentUser actor);

    /**
     * The second scan of the check (owner decisions LC-KHOP-0212, LC-Q1; on its way out, see {@link #check}): the code on
     * the label of the carton whose LPN is given, after {@link #check}. It must be the label of that exact carton, at its latest version
     * ({@link com.stockflow.fulfillment.internal.domain.CartonCheck#verifyLabel} lists what is refused and how); then
     * the carton is LABELED - checked. The first one of the order locks it against cancellation and a change of delivery
     * address (08 BR-04). The same label again answers the session as it is.
     */
    Session scanLabel(UUID taskId, String lpn, String labelCode, CurrentUser actor);

    /**
     * A label torn or lost is printed again (08 §4.3 step 7, BR-08), for any carton that has a label: its version goes up,
     * voiding the old one, and the carton needs the new label printed ({@link #labels}) before "Đã kiểm thùng" - nothing
     * is scanned again (XUAT3-KT); its measures follow the carton spec
     * unless a load plan or a vehicle holds it. Also once the session is completed, until the carton leaves; only by the
     * worker who started the session or a warehouse manager (BR-06).
     *
     * @param fromVersion the version on the label being replaced: a retry, the carton past it already, changes nothing;
     *                    null always reprints
     * @param reason      why, when the worker says; kept in the print history
     * @throws com.stockflow.common.error.BusinessException {@code LABEL_NOT_PRINTED} for a carton with no label;
     *         {@code CARTON_NOT_IN_TASK}; {@code PACK_STATE_CONFLICT} while PENDING or CANCELLED or for a removed carton;
     *         {@code PACKING_TAKEN}
     */
    Session reprint(UUID taskId, String lpn, Integer fromVersion,
                    com.stockflow.fulfillment.internal.domain.CartonCheck.ReprintReason reason, CurrentUser actor);

    /**
     * A carton damaged outside is removed from the order (08 §4.2 step 4): REMOVED, its label void if it had one. It
     * waits in the put-back queue ({@code GET /fulfillment/put-backs}, {@code quarantine = true}) to go whole into a
     * quarantine area. What it leaves missing is completed in part, if the order allows, or handled as a shortage.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CARTON_NOT_IN_TASK}; {@code PACKAGE_SHIPPED} for one
     *         in a shipment; {@code PACK_STATE_CONFLICT}; {@code PACKING_TAKEN}
     */
    Session remove(UUID taskId, String lpn, String note, CurrentUser actor);

    /**
     * What the shipping labels of the cartons named - or of every carton that has a label, is not removed and is in no
     * shipment yet when none is - print, at their current version, in carton order. Printing is recorded: each of those
     * cartons now has that version of its label printed, by {@code actor}, now (XUAT3-KT) - what "Đã kiểm thùng" asks of
     * a carton added after the set, or whose label was printed again. A reprint itself is {@link #reprint}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LABEL_NOT_PRINTED} for a carton with no label, or
     *         nothing to print; {@code CARTON_NOT_IN_TASK}
     */
    List<ShippingLabelSheet.ShippingLabel> labels(UUID taskId, List<String> lpns, CurrentUser actor);

    /**
     * Prints the session's set (XUAT3-KT): issues the labels of the cartons that have none, then draws ONE PDF - every
     * 100 x 150 mm label of the cartons not removed and not handed over (in no shipment, or in one waiting at dispatch),
     * at their current version, and the print-all sheet - and records the print: the set (who, when, how many) and, on
     * each of those cartons, the version printed. One transaction: if the drawing fails nothing is recorded. Anyone who
     * works at the station may print it, not only who started the session. Printed again - as often as wanted, after
     * "Đã kiểm thùng" too, until the cartons are handed over (owner decision 05/12/2026) - it is another print of the
     * set: no label version goes up, nothing is voided; the cartons received since are in it, those removed are not.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PACK_STATE_CONFLICT} while PENDING or once CANCELLED;
     *         {@code PACK_ORDER_ON_HOLD}; {@code CARTON_SPEC_UNMEASURED} naming the SKUs (BR-07);
     *         {@code LABEL_NOT_PRINTED} when no carton qualifies
     */
    PrintedSet printSet(UUID taskId, CurrentUser actor);

    /** The set as printed: the order it is for (the file's name) and the PDF. */
    record PrintedSet(String orderNumber, byte[] pdf) { }

    /**
     * The print-all sheet of the session (owner decisions LC-SHEET-0212, LC-INALL2): for every carton that has a label, is
     * not removed and whose shipment is not handed over (a carton in a shipment waiting at dispatch stays), its LPN (left)
     * and the code of its label at the latest version (right), in carton order.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LABEL_NOT_PRINTED} when no carton has a label
     */
    LabelSheetView labelSheet(UUID taskId, CurrentUser actor);

    /** What the print-all sheet says: the order, its warehouse and the rows. */
    record LabelSheetView(String orderNumber, String taskNumber, String warehouse, List<LabelSheetRow> rows) { }

    /** One row: the carton's LPN, the code its label carries, the SKU and the units. */
    record LabelSheetRow(String lpn, String labelBarcode, String sku, int quantity) { }

    // ------------------------------------------------------------------ views

    /**
     * @param cartonCount  the cartons the session holds, not removed
     * @param checkedCount of them, scanned (CHECKED or LABELED)
     * @param labeledCount of them, labelled
     * @param taskNumber   the task's human number {@code PK-yyyyMMdd-nnnn}
     * @param warehouseCode the code (prefix) of {@code warehouseId}; null only if the warehouse is unknown
     * @param warehouseName the name of {@code warehouseId}; null only if the warehouse is unknown
     * @param holdReason   why the order is on hold ({@code HoldReason} name) - the row is shown, dimmed, with only
     *                     start, scan, view, reprint and removing a damaged carton open (WF4-K2); null when not held, and for the
     *                     check reopened for replacement cartons (RTM-RTDCANCEL), where label and complete are open
     */
    record QueueRow(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, String status, Instant pickedAt,
                    String pickerName, UUID startedBy, String startedByName, Instant startedAt, int cartonCount,
                    int checkedCount, int labeledCount, int shipmentCount, String taskNumber, String warehouseCode,
                    String warehouseName, String holdReason) { }

    /**
     * One order line at the station, in units and cartons.
     *
     * @param wantedUnits  what the order still wants of it: its quantity less what was closed
     * @param labeledUnits units in its labelled cartons, shipped or not
     * @param missingUnits {@code wantedUnits - labeledUnits}, not below zero: what a partial completion leaves behind
     */
    record Line(UUID orderLineId, String sku, int wantedUnits, int cartons, int checkedCartons, int labeledCartons,
                int removedCartons, int shippedCartons, int labeledUnits, int missingUnits) { }

    /**
     * One shipping carton. {@code packageId} is null for a carton the task picked that the session has not received
     * yet (read before the session started).
     */
    record Carton(UUID packageId, int packageNo, String labelCode, String lpn, UUID pickLineId, UUID orderLineId,
                  String sku, String lotNumber, int quantity, String status, Instant checkedAt, Instant labeledAt,
                  int labelVersion, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg,
                  BigDecimal dimWeightKg, boolean rotatable, UUID shipmentId, String removalReason,
                  String removalNote, String labelBarcode, boolean labelVerified, Instant labelVerifiedAt,
                  boolean needsReprint, Instant labelPrintedAt) { }

    /** A print of the session's set: when, by whom (their display name, null if unknown) and how many labels. */
    record PrintSet(Instant printedAt, String printedByName, int count) { }

    record ShipmentSummary(UUID shipmentId, String code, String status, int packageCount, boolean partial,
                           String partialNote, Instant readyAt) { }

    /**
     * What the contract's installments due before delivery still owe (kltn-docs 15 BR-08) - or, for an order without a
     * contract, what its own terms want before the goods leave: the warning at the station (08 §4.4 step 9, BR-11). It
     * never blocks the check; the handover is refused until it is paid (09).
     */
    record PaymentDue(BigDecimal amount, String currency) { }

    /**
     * @param orderLocked            a carton of the order is LABELED (checked): it is no longer cancelled and its
     *                               delivery address does not change (08 BR-04)
     * @param skusWithoutCartonSpec  SKUs of cartons with no label yet whose carton spec has no size or weight: no label
     *                               prints for them until a manager completes it (08 BR-07)
     * @param labelsToPrint          cartons not removed that have no label yet: the client offers "print labels"
     * @param labelMatch             always {@code EXACT}: a scanned label must be the label of the carton just scanned
     *                               (owner decision LC-Q1)
     * @param printSet               the latest print of the session's set; null while it was never printed: "Đã kiểm
     *                               thùng" is refused (XUAT3-KT)
     * @param printSetCreated        the print that made the current set ("Tạo mẫu in", or "Tạo lại mẫu in" once it
     *                               was out of date); the prints after it are the same set printed again. Null while
     *                               the set was never printed or is out of date
     * @param printSetStale          the set was printed, and a carton was added, removed or given a new label version
     *                               since: "Đã kiểm thùng" is refused until it is made again (owner decision 05/12/2026)
     * @param printSetHistory        every print of the session's set, oldest first: who printed it, when, how many
     *                               labels
     */
    record Session(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId, String status, UUID startedBy,
                   String startedByName, Instant startedAt, Instant completedAt, boolean orderLocked,
                   List<Line> lines, List<Carton> cartons, List<ShipmentSummary> shipments, PaymentDue paymentDue,
                   List<String> skusWithoutCartonSpec, String holdReason, int labelsToPrint, String labelMatch,
                   PrintSet printSet, PrintSet printSetCreated, boolean printSetStale,
                   List<PrintSet> printSetHistory) { }
}
