package com.stockflow.fulfillment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The check session of one task (kltn-docs 08 §4-§5): the order's lines with what is checked and labelled of them, the
 * shipping cartons, the shipments completed so far, and the payment warning.
 *
 * @param status                {@code PENDING}, {@code IN_PROGRESS}, {@code COMPLETED} or {@code CANCELLED}
 * @param startedBy             who started the check: only they, or a warehouse manager, work it (08 BR-06)
 * @param orderLocked           the order is packed for good; no label locks an order (owner decision LC-KHOA2-0212)
 * @param paymentDue            what the installments due before delivery still owe: a warning, the handover is
 *                              refused until it is paid (08 BR-11). Absent when nothing is due
 * @param skusWithoutCartonSpec SKUs whose carton spec has no size or weight: their cartons get no label until a
 *                              warehouse manager completes it (08 BR-07)
 * @param holdReason            why the order is on hold ({@code HoldReason} name); absent when it is not. Labelling and
 *                              completing are refused with {@code PACK_ORDER_ON_HOLD} until Sales resolves the hold
 * @param labelsToPrint         cartons not removed that have no shipping label yet: the client offers "print labels"
 * @param labelMatch            always {@code EXACT}: the scanned label must be the label of the carton just scanned
 *                              (owner decision LC-Q1)
 */
public record CartonCheckSessionResponse(UUID taskId, UUID orderId, String orderNumber, UUID warehouseId,
                                         String status, UUID startedBy, String startedByName, Instant startedAt,
                                         Instant completedAt, boolean orderLocked, List<Line> lines,
                                         List<Carton> cartons, List<Shipment> shipments,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) PaymentDue paymentDue,
                                         List<String> skusWithoutCartonSpec,
                                         @JsonInclude(JsonInclude.Include.NON_NULL) String holdReason,
                                         int labelsToPrint, String labelMatch) {

    /**
     * @param wantedUnits  what the order still wants of the line
     * @param labeledUnits units in its labelled cartons, shipped or not
     * @param missingUnits what a completion now would leave behind: only with a partial completion the order allows
     */
    public record Line(UUID orderLineId, String sku, int wantedUnits, int cartons, int checkedCartons,
                       int labeledCartons, int removedCartons, int shippedCartons, int labeledUnits,
                       int missingUnits) { }

    /**
     * One shipping carton - the LPN carton the producer packed (08 BR-02).
     *
     * @param packageId    null for a carton the session has not received yet (read before it started)
     * @param status       {@code TO_CHECK}, {@code CHECKED}, {@code LABELED} or {@code REMOVED}
     * @param labelVersion 0 before its first label; a reprint goes up one and voids the old label (08 BR-08)
     * @param labelBarcode {@code <labelCode>-V<labelVersion>}, what the label's barcode and QR carry; null before a label
     * @param labelVerified the label it has now was scanned against it (the carton is "checked")
     * @param needsReprint labelled the old way and not handed over: its label is printed again first
     * @param dimWeightKg  volumetric weight, length x width x height / the configured divisor (08 BR-09)
     * @param removalReason {@code DAMAGED}, {@code ORDER_CANCELLED}, {@code REMAINDER_CLOSED} or
     *                      {@code SHIPMENT_CANCELLED} (good, out of a shipment cancelled before dispatch) for a removed
     *                      carton
     */
    public record Carton(UUID packageId, int packageNo, String labelCode, String lpn, UUID pickLineId,
                         UUID orderLineId, String sku, String lotNumber, int quantity, String status,
                         Instant checkedAt, Instant labeledAt, int labelVersion, BigDecimal lengthCm,
                         BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg, BigDecimal dimWeightKg,
                         boolean rotatable, UUID shipmentId, String removalReason, String removalNote,
                         @JsonInclude(JsonInclude.Include.ALWAYS) String labelBarcode, boolean labelVerified,
                         @JsonInclude(JsonInclude.Include.ALWAYS) Instant labelVerifiedAt, boolean needsReprint) { }

    public record Shipment(UUID shipmentId, String code, String status, int packageCount, boolean partial,
                           String partialNote, Instant readyAt) { }

    public record PaymentDue(BigDecimal amount, String currency) { }
}
