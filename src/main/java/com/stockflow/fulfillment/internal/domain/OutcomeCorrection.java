package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * <b>The warehouse manager corrects a delivery result</b> (kltn-docs 09 §4.3 step 10, §5.1, BR-28, BR-46, BR-50,
 * BR-52, BR-53; E17; delivery round P6, owner decisions impl-giao-p6-q1, q2 of 11/12/2026). Pure: the new result has the
 * shape a driver's record of it would have - {@link DeliveryRecording} checks it, the evidence files standing in for
 * the proofs of delivery or the failure photos - plus the rules of a correction:
 *
 * <pre>
 *   the shipment   has a result (DELIVERED, DELIVERED_WITH_EXCEPTIONS, DELIVERY_FAILED); not RETURNED (its goods are
 *                  back), not one still with the driver                      → DELIVERY_CORRECTION_NOT_ALLOWED
 *   the order      not completed nor closed (E17, q2)                         → DELIVERY_CORRECTION_ORDER_COMPLETED
 *   the direction  any of the three to another; DELIVERED_WITH_EXCEPTIONS to itself with other cartons; nothing
 *                  that leaves the result and its cartons as they are        → DELIVERY_CORRECTION_NOTHING_CHANGED
 *   why            a reason, at most 500 characters                          → VALIDATION_FAILED
 *   evidence       1-5 files: proofs of delivery when the new result has cartons received, else kept with the correction
 *   the cartons    as a record: every carton of the vehicle once with exceptions or a refusal of the whole; a refused
 *                  carton has a photo - a carton refused before for the same criterion keeps its own
 *   incidents      every missing or damaged carton in a standing incident of the trip, or one recorded with it (BR-53)
 *   returned       no carton received back on a confirmed return receipt is RECEIVED (q2)
 *                                                                            → DELIVERY_CORRECTION_RETURNED_CARTON
 * </pre>
 *
 * <p>Stated again in the database at commit: {@code tg_delivery_outcome_correction_check},
 * {@code tg_delivery_outcome_correction_complete}, {@code tg_delivery_outcome_correction_proof}.</p>
 */
public final class OutcomeCorrection {

    /** At most this long, the reason a result is corrected (as the old correction). */
    public static final int REASON_MOST = 500;

    /**
     * A correction as asked.
     *
     * @param outcome           DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED
     * @param evidenceUploadIds 1-5 files proving it
     */
    public record Request(ShipmentStatus outcome, String reason, List<UUID> evidenceUploadIds, String reservation,
                          DeliveryFailureReason failureReason, String failureNote,
                          List<DeliveryRecording.Carton> cartons, List<DeliveryRecording.Incident> incidents) {

        public Request {
            evidenceUploadIds = evidenceUploadIds == null ? List.of() : List.copyOf(evidenceUploadIds);
            cartons = cartons == null ? List.of() : List.copyOf(cartons);
            incidents = incidents == null ? List.of() : List.copyOf(incidents);
            reason = reason == null || reason.isBlank() ? null : reason.strip();
        }

        /** The new result as a driver's record of it: what {@link DeliveryRecording} checks. */
        public DeliveryRecording.Request asRecord() {
            boolean delivery = outcome != ShipmentStatus.DELIVERY_FAILED;
            return new DeliveryRecording.Request(result(outcome), delivery ? evidenceUploadIds : List.of(), reservation,
                    failureReason, failureNote, delivery ? List.of() : evidenceUploadIds, cartons, incidents);
        }
    }

    /** One carton's outcome in force. */
    public record CartonState(DeliveryRecording.CartonOutcome outcome, DeliveryRecording.RefusalReason refusalReason) { }

    /**
     * The result in force: the shipment's status and its carton rows not superseded.
     *
     * @param orderCorrectable the order is not completed nor closed
     */
    public record Current(ShipmentStatus status, Map<UUID, CartonState> cartons, boolean orderCorrectable) {

        public Current {
            cartons = cartons == null ? Map.of() : Map.copyOf(cartons);
        }
    }

    /**
     * What the correction comes to.
     *
     * @param cartonsChanged the carton rows in force change: the old set superseded, the new one written
     * @param receivedBefore the cartons received before; {@code receivedAfter} after
     */
    public record Checked(DeliveryRecording.Counts counts, boolean cartonsChanged, int receivedBefore,
                          int receivedAfter) { }

    private OutcomeCorrection() {
    }

    /**
     * @throws BusinessException {@code VALIDATION_FAILED} (field {@code outcome})
     */
    public static ShipmentStatus outcome(String raw) {
        String name = raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT);
        return switch (name) {
            case "DELIVERED" -> ShipmentStatus.DELIVERED;
            case "DELIVERED_WITH_EXCEPTIONS" -> ShipmentStatus.DELIVERED_WITH_EXCEPTIONS;
            case "DELIVERY_FAILED" -> ShipmentStatus.DELIVERY_FAILED;
            default -> throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown corrected outcome",
                    List.of(FieldError.of("outcome", "DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED")));
        };
    }

    /**
     * Checks the correction against the result in force, in the order the screen reads the refusals.
     *
     * @param onVehicle          the shipment's cartons on its trip's vehicle (every shipping carton of one on no trip)
     * @param inStandingIncident the cartons in a transport incident of the trip that is not cancelled
     * @param backInWarehouse    the cartons received back on a confirmed return receipt
     */
    public static Checked check(Request request, Current current, Collection<UUID> onVehicle,
                                Collection<UUID> inStandingIncident, Collection<UUID> backInWarehouse) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(current, "current");
        if (!current.status().result()) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_NOT_ALLOWED, ("The shipment is %s: only a "
                    + "delivery result is corrected (not one still with the driver, nor one whose goods came back)")
                    .formatted(current.status()));
        }
        if (!current.orderCorrectable()) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_ORDER_COMPLETED,
                    "The order is completed or closed: its delivery results are no longer corrected (E17)");
        }
        if (request.outcome() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Unknown corrected outcome",
                    List.of(FieldError.of("outcome", "DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED")));
        }
        if (request.reason() == null || request.reason().length() > REASON_MOST) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A correction says why the result was wrong",
                    List.of(FieldError.of("reason", "required, at most " + REASON_MOST + " characters")));
        }
        Set<UUID> vehicle = onVehicle == null ? Set.of() : new LinkedHashSet<>(onVehicle);
        Map<UUID, CartonState> after = cartonsOf(request);
        if (request.outcome() == current.status() && (request.outcome() != ShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                || after.equals(current.cartons()))) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_NOTHING_CHANGED, ("The shipment is %s already%s")
                    .formatted(current.status(), current.status() == ShipmentStatus.DELIVERY_FAILED
                            ? ": a failure's reason is corrected through the failure-reason correction" : ", with "
                            + "these cartons"));
        }
        if (request.evidenceUploadIds().isEmpty() || request.evidenceUploadIds().size() > DeliveryRecording.MOST_FILES) {
            throw new BusinessException(ErrorCode.DELIVERY_FILES_INVALID, "A correction takes 1 to "
                    + DeliveryRecording.MOST_FILES + " files proving it (09 BR-28)",
                    List.of(FieldError.of("evidenceUploadIds", "1 to " + DeliveryRecording.MOST_FILES + " files")),
                    Map.<String, Object>of("field", "evidenceUploadIds"));
        }
        // A carton refused before for the same criterion keeps the photos taken of it.
        Set<UUID> photographed = new HashSet<>();
        after.forEach((id, state) -> {
            CartonState before = current.cartons().get(id);
            if (state.outcome() == DeliveryRecording.CartonOutcome.REFUSED && state.equals(before)) {
                photographed.add(id);
            }
        });
        DeliveryRecording.Counts counts = DeliveryRecording.check(request.asRecord(), vehicle, inStandingIncident,
                photographed);
        Set<UUID> received = receivedOf(request.outcome(), after, vehicle);
        Set<UUID> back = backInWarehouse == null ? Set.of() : new HashSet<>(backInWarehouse);
        List<String> returned = received.stream().filter(back::contains).map(UUID::toString).sorted().toList();
        if (!returned.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_CORRECTION_RETURNED_CARTON, ("Cartons %s came back on a "
                    + "confirmed return receipt: they are in the warehouse, not received (q2 of P6)").formatted(returned),
                    List.of(), Map.<String, Object>of("packageIds", returned));
        }
        int receivedBefore = receivedOf(current.status(), current.cartons(), vehicle).size();
        return new Checked(counts, !after.equals(current.cartons()), receivedBefore, received.size());
    }

    /** The cartons received by a result: every carton of the vehicle delivered whole, the RECEIVED ones otherwise. */
    public static Set<UUID> receivedOf(ShipmentStatus status, Map<UUID, CartonState> cartons, Set<UUID> vehicle) {
        return switch (status) {
            case DELIVERED -> vehicle;
            case DELIVERED_WITH_EXCEPTIONS -> {
                Set<UUID> received = new LinkedHashSet<>();
                cartons.forEach((id, state) -> {
                    if (state.outcome() == DeliveryRecording.CartonOutcome.RECEIVED) {
                        received.add(id);
                    }
                });
                yield received;
            }
            default -> Set.of();
        };
    }

    private static Map<UUID, CartonState> cartonsOf(Request request) {
        Map<UUID, CartonState> cartons = new LinkedHashMap<>();
        request.cartons().forEach(c -> cartons.put(c.packageId(), new CartonState(c.outcome(), c.refusalReason())));
        return cartons;
    }

    private static DeliveryRecording.Result result(ShipmentStatus outcome) {
        if (outcome == null) {
            return null;
        }
        return switch (outcome) {
            case DELIVERED -> DeliveryRecording.Result.DELIVERED;
            case DELIVERED_WITH_EXCEPTIONS -> DeliveryRecording.Result.DELIVERED_WITH_EXCEPTIONS;
            case DELIVERY_FAILED -> DeliveryRecording.Result.FAILED;
            default -> throw new IllegalArgumentException("not a result: " + outcome);
        };
    }
}
