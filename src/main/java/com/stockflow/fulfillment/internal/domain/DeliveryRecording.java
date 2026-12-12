package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.ArrayList;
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
 * <b>Recording a shipment's delivery</b> (kltn-docs 09 §4.3 steps 1-5, 9, §5.1; BR-28, BR-46, BR-50, BR-52, BR-53;
 * XR-3, XR-5; delivery round P5, owner decisions q1-q3 of 11/12/2026). Pure: the rules of one delivery record, the same
 * for the driver on the app and for the warehouse manager entering it from the paper on the driver's behalf (GT-16).
 *
 * <pre>
 *   the trip     DISPATCHED, DEPARTED; the shipment on its manifest, still HANDED_OVER (once per shipment - q2),
 *                ARRIVED (the driver's; on behalf the milestone is entered with the record)
 *   DELIVERED    1-5 proofs of delivery (the signed delivery note), a reservation optional; no carton, no incident
 *   DELIVERED_WITH_EXCEPTIONS
 *                1-5 proofs of delivery; every carton of the shipment on the vehicle, once: RECEIVED, REFUSED (a
 *                criterion of the contract and 1-5 photos) or MISSING; at least one RECEIVED and one REFUSED or
 *                MISSING (every carton refused is a failure, REFUSED)
 *   FAILED       a reason of today (CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, VEHICLE_ISSUE, OTHER with a note -
 *                LOST / DAMAGED are of before), 1-5 photos; REFUSED: every carton refused, each with its criterion
 *                and photos; any other reason no carton
 *   incidents    every MISSING carton, and every one refused WET / TORN / CRUSHED, is in a transport incident - one
 *                recorded with this delivery or one of the trip still standing (BR-53)
 *   files        every upload named once in the whole record
 * </pre>
 *
 * <p>Stated again in the database, checked when the record's transaction commits: {@code tg_delivery_record_check},
 * {@code tg_delivery_record_complete}, {@code tg_shipment_outcome_recorded}, {@code tg_shipment_failure_reason_retired}.
 * </p>
 */
public final class DeliveryRecording {

    /** At most this many proofs of delivery, failure photos, or photos of one carton (BR-28: "1 đến 5 file"). */
    public static final int MOST_FILES = 5;

    /** What the driver recorded. */
    public enum Result {
        DELIVERED, DELIVERED_WITH_EXCEPTIONS, FAILED;

        /** The shipment status the result leaves. */
        public ShipmentStatus shipmentStatus() {
            return switch (this) {
                case DELIVERED -> ShipmentStatus.DELIVERED;
                case DELIVERED_WITH_EXCEPTIONS -> ShipmentStatus.DELIVERED_WITH_EXCEPTIONS;
                case FAILED -> ShipmentStatus.DELIVERY_FAILED;
            };
        }
    }

    /** What became of one carton (09 §4.3 step 4). */
    public enum CartonOutcome { RECEIVED, REFUSED, MISSING }

    /** The criteria a carton is refused by (BR-52); no CUSTOMER_OTHER (GT-15). */
    public enum RefusalReason {
        WET, TORN, CRUSHED, WRONG_ITEM;

        /** Damaged on the way: a transport incident is required (BR-53). */
        public boolean damage() {
            return this != WRONG_ITEM;
        }
    }

    /** What a transport incident was (BR-53). */
    public enum IncidentType { LOST, DAMAGED, OTHER }

    /** What the driver said of one carton. */
    public record Carton(UUID packageId, CartonOutcome outcome, RefusalReason refusalReason, List<UUID> photoUploadIds,
                         String note) {

        public Carton {
            photoUploadIds = photoUploadIds == null ? List.of() : List.copyOf(photoUploadIds);
            note = blankToNull(note);
        }

        /** It needs a transport incident (BR-53): missing, or refused for damage. */
        public boolean needsIncident() {
            return outcome == CartonOutcome.MISSING
                    || outcome == CartonOutcome.REFUSED && refusalReason != null && refusalReason.damage();
        }
    }

    /** A transport incident recorded with the delivery, or on its own on the road. */
    public record Incident(IncidentType type, String cause, List<UUID> packageIds, List<UUID> photoUploadIds) {

        public Incident {
            cause = blankToNull(cause);
            packageIds = packageIds == null ? List.of() : List.copyOf(packageIds);
            photoUploadIds = photoUploadIds == null ? List.of() : List.copyOf(photoUploadIds);
        }
    }

    /**
     * One delivery record as asked.
     *
     * @param reservation what the customer wrote as a reservation on the delivery note (deliveries only)
     */
    public record Request(Result result, List<UUID> podUploadIds, String reservation,
                          DeliveryFailureReason failureReason, String failureNote, List<UUID> evidenceUploadIds,
                          List<Carton> cartons, List<Incident> incidents) {

        public Request {
            podUploadIds = podUploadIds == null ? List.of() : List.copyOf(podUploadIds);
            evidenceUploadIds = evidenceUploadIds == null ? List.of() : List.copyOf(evidenceUploadIds);
            cartons = cartons == null ? List.of() : List.copyOf(cartons);
            incidents = incidents == null ? List.of() : List.copyOf(incidents);
            reservation = blankToNull(reservation);
            failureNote = blankToNull(failureNote);
        }

        /** Every upload the record names, in the order given. */
        public List<UUID> allUploads() {
            List<UUID> all = new ArrayList<>(podUploadIds);
            all.addAll(evidenceUploadIds);
            cartons.forEach(c -> all.addAll(c.photoUploadIds()));
            incidents.forEach(i -> all.addAll(i.photoUploadIds()));
            return all;
        }
    }

    /**
     * The trip and the shipment as they stand under the trip's lock.
     *
     * @param onTrip   the shipment is on the trip's manifest
     * @param arrived  it has its ARRIVED milestone
     */
    public record Stop(String loadCode, LoadStatus loadStatus, boolean departed, String shipmentCode,
                       ShipmentStatus shipmentStatus, boolean onTrip, boolean arrived) { }

    /** The cartons of the record by outcome. */
    public record Counts(int received, int refused, int missing) { }

    private DeliveryRecording() {
    }

    // ---- reading what was sent ------------------------------------------------------------------------------------

    /** @throws BusinessException {@code VALIDATION_FAILED} (field {@code result}) */
    public static Result result(String raw) {
        return parse(Result.class, raw, "result", true);
    }

    /**
     * A failure reason of today.
     *
     * @throws BusinessException {@code DELIVERY_REASON_RETIRED} for LOST, DAMAGED, LATE; {@code VALIDATION_FAILED}
     *         for another unknown one
     */
    public static DeliveryFailureReason failureReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String name = raw.strip().toUpperCase(Locale.ROOT);
        if ("LATE".equals(name)) {
            throw retired(name);
        }
        DeliveryFailureReason reason = parse(DeliveryFailureReason.class, name, "failureReason", false);
        if (reason.retired()) {
            throw retired(name);
        }
        return reason;
    }

    /** @throws BusinessException {@code VALIDATION_FAILED} (field {@code cartons.outcome}) */
    public static CartonOutcome cartonOutcome(String raw) {
        return parse(CartonOutcome.class, raw, "cartons.outcome", true);
    }

    /** @throws BusinessException {@code VALIDATION_FAILED} (field {@code cartons.refusalReason}); null for none */
    public static RefusalReason refusalReason(String raw) {
        return parse(RefusalReason.class, raw, "cartons.refusalReason", false);
    }

    /** @throws BusinessException {@code VALIDATION_FAILED} (field {@code type}) */
    public static IncidentType incidentType(String raw) {
        return parse(IncidentType.class, raw, "type", true);
    }

    // ---- the rules ------------------------------------------------------------------------------------------------

    /**
     * Whether the delivery of the stop may be recorded now, in the order the app reads the refusals.
     *
     * @param arrivalRequired the driver's record: ARRIVED tapped first; on behalf it is entered with the record
     * @throws BusinessException {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRIP_NOT_DEPARTED} (the driver's
     *         record); {@code SHIPMENT_NOT_ON_TRIP}; {@code SHIPMENT_ALREADY_SETTLED}; {@code SHIPMENT_STATE_CONFLICT}
     *         (not handed over yet); {@code SHIPMENT_NOT_ARRIVED}
     */
    public static void requireRecordable(Stop stop, boolean arrivalRequired) {
        Objects.requireNonNull(stop, "stop");
        if (stop.loadStatus() != LoadStatus.DISPATCHED) {
            throw new BusinessException(ErrorCode.TRACKING_MILESTONE_LOAD_NOT_DISPATCHED, ("Load %s is %s: a delivery is "
                    + "recorded while the vehicle is out on its trip (DISPATCHED)").formatted(stop.loadCode(),
                    stop.loadStatus()));
        }
        if (arrivalRequired && !stop.departed()) {
            throw new BusinessException(ErrorCode.TRIP_NOT_DEPARTED, "Load %s has not departed: a delivery comes after "
                    .formatted(stop.loadCode()) + "DEPARTED");
        }
        if (!stop.onTrip()) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ON_TRIP, "Shipment %s is not on load %s"
                    .formatted(stop.shipmentCode(), stop.loadCode()));
        }
        if (stop.shipmentStatus() != ShipmentStatus.HANDED_OVER) {
            throw new BusinessException(Journey.awaitsOutcome(stop.shipmentStatus()) ? ErrorCode.SHIPMENT_STATE_CONFLICT
                    : ErrorCode.SHIPMENT_ALREADY_SETTLED, ("Shipment %s is %s: its delivery is recorded once, while it "
                    + "is with the driver (09 BR-50)").formatted(stop.shipmentCode(), stop.shipmentStatus()));
        }
        if (arrivalRequired && !stop.arrived()) {
            throw new BusinessException(ErrorCode.SHIPMENT_NOT_ARRIVED, ("Shipment %s: tap \"Đã tới nơi\" (ARRIVED) "
                    + "before recording its delivery").formatted(stop.shipmentCode()));
        }
    }

    /**
     * Checks the record against the cartons the vehicle carried for the shipment.
     *
     * @param onVehicle         the shipment's cartons on the trip's vehicle
     * @param inStandingIncident the cartons already in a transport incident of the trip that is not cancelled
     * @return the cartons by outcome
     * @throws BusinessException {@code VALIDATION_FAILED}; {@code DELIVERY_FILES_INVALID} ({@code details.field});
     *         {@code DELIVERY_CARTONS_INCOMPLETE} ({@code details.missingPackageIds}, {@code details.unknownPackageIds});
     *         {@code DELIVERY_EXCEPTION_SHAPE}; {@code DELIVERY_INCIDENT_REQUIRED} ({@code details.packageIds})
     */
    public static Counts check(Request request, Collection<UUID> onVehicle, Collection<UUID> inStandingIncident) {
        return check(request, onVehicle, inStandingIncident, Set.of());
    }

    /**
     * As {@link #check(Request, Collection, Collection)} for a correction (P6, {@link OutcomeCorrection}): a carton
     * refused already for the same criterion keeps the photos taken of it ({@code photographed}) and needs none again.
     */
    public static Counts check(Request request, Collection<UUID> onVehicle, Collection<UUID> inStandingIncident,
                               Set<UUID> photographed) {
        Objects.requireNonNull(request, "request");
        if (request.result() == null) {
            throw invalid("result", "required: DELIVERED, DELIVERED_WITH_EXCEPTIONS or FAILED");
        }
        Set<UUID> vehicle = onVehicle == null ? Set.of() : new LinkedHashSet<>(onVehicle);
        requireFields(request);
        requireFiles(request, photographed == null ? Set.of() : photographed);
        requireCartons(request, vehicle);
        Counts counts = counts(request.cartons());
        requireShape(request, counts);
        requireIncidents(request, vehicle, inStandingIncident == null ? Set.of() : new HashSet<>(inStandingIncident));
        return counts;
    }

    /**
     * A transport incident recorded on its own (on the road, or by the warehouse manager): its cartons are of the trip
     * (of {@code shipmentCartons} when it names a shipment).
     *
     * @throws BusinessException {@code VALIDATION_FAILED}; {@code DELIVERY_CARTONS_INCOMPLETE}
     *         ({@code details.unknownPackageIds}); {@code DELIVERY_FILES_INVALID}
     */
    public static void checkIncident(Incident incident, Collection<UUID> cartonsOfTrip) {
        Objects.requireNonNull(incident, "incident");
        requireIncidentFields(incident, "");
        Set<UUID> known = cartonsOfTrip == null ? Set.of() : new HashSet<>(cartonsOfTrip);
        List<UUID> unknown = incident.packageIds().stream().filter(id -> !known.contains(id)).distinct().toList();
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_CARTONS_INCOMPLETE, "Cartons %s are not on this trip"
                    .formatted(unknown), List.of(), Map.<String, Object>of("missingPackageIds", List.of(),
                    "unknownPackageIds", unknown.stream().map(UUID::toString).toList()));
        }
        requireDistinctUploads(incident.photoUploadIds());
        if (incident.photoUploadIds().size() > MOST_FILES) {
            throw files("photoUploadIds", "at most " + MOST_FILES + " photos");
        }
    }

    private static void requireFields(Request request) {
        if (request.reservation() != null && request.reservation().length() > 1000) {
            throw invalid("reservation", "size must be at most 1000");
        }
        if (request.failureNote() != null && request.failureNote().length() > 500) {
            throw invalid("failureNote", "size must be at most 500");
        }
        switch (request.result()) {
            case DELIVERED, DELIVERED_WITH_EXCEPTIONS -> {
                if (request.failureReason() != null || request.failureNote() != null) {
                    throw invalid("failureReason", "only with FAILED");
                }
                if (request.result() == Result.DELIVERED && (!request.cartons().isEmpty()
                        || !request.incidents().isEmpty())) {
                    throw invalid("cartons", "a delivery of every carton records none (DELIVERED_WITH_EXCEPTIONS "
                            + "does)");
                }
            }
            case FAILED -> {
                if (request.failureReason() == null) {
                    throw invalid("failureReason", "required with FAILED");
                }
                if (request.failureReason().retired()) {
                    throw retired(request.failureReason().name());
                }
                if (request.failureReason() == DeliveryFailureReason.OTHER && request.failureNote() == null) {
                    throw invalid("failureNote", "required with OTHER");
                }
                if (request.reservation() != null) {
                    throw invalid("reservation", "only with a delivery");
                }
                if (request.failureReason() != DeliveryFailureReason.REFUSED && !request.cartons().isEmpty()) {
                    throw invalid("cartons", "only when the customer refused the whole shipment (REFUSED)");
                }
            }
        }
        for (int i = 0; i < request.cartons().size(); i++) {
            Carton c = request.cartons().get(i);
            if (c.packageId() == null || c.outcome() == null) {
                throw invalid("cartons[" + i + "]", "packageId and outcome are required");
            }
            if ((c.outcome() == CartonOutcome.REFUSED) != (c.refusalReason() != null)) {
                throw invalid("cartons[" + i + "].refusalReason", "required with REFUSED, and only then");
            }
            if (c.note() != null && c.note().length() > 500) {
                throw invalid("cartons[" + i + "].note", "size must be at most 500");
            }
        }
        for (int i = 0; i < request.incidents().size(); i++) {
            requireIncidentFields(request.incidents().get(i), "incidents[" + i + "].");
        }
    }

    private static void requireIncidentFields(Incident incident, String prefix) {
        if (incident.type() == null) {
            throw invalid(prefix + "type", "required: LOST, DAMAGED or OTHER");
        }
        if (incident.cause() == null || incident.cause().length() > 1000) {
            throw invalid(prefix + "cause", "required, at most 1000 characters");
        }
        if (incident.packageIds().isEmpty() || incident.packageIds().stream().anyMatch(Objects::isNull)) {
            throw invalid(prefix + "packageIds", "at least one carton");
        }
    }

    private static void requireFiles(Request request, Set<UUID> photographed) {
        requireDistinctUploads(request.allUploads());
        boolean delivery = request.result() != Result.FAILED;
        requireBetween("podUploadIds", request.podUploadIds().size(), delivery ? 1 : 0, delivery ? MOST_FILES : 0);
        requireBetween("evidenceUploadIds", request.evidenceUploadIds().size(), delivery ? 0 : 1,
                delivery ? 0 : MOST_FILES);
        for (int i = 0; i < request.cartons().size(); i++) {
            Carton c = request.cartons().get(i);
            boolean refused = c.outcome() == CartonOutcome.REFUSED;
            requireBetween("cartons[" + i + "].photoUploadIds", c.photoUploadIds().size(),
                    refused && !photographed.contains(c.packageId()) ? 1 : 0, refused ? MOST_FILES : 0);
        }
        for (int i = 0; i < request.incidents().size(); i++) {
            requireBetween("incidents[" + i + "].photoUploadIds", request.incidents().get(i).photoUploadIds().size(),
                    0, MOST_FILES);
        }
    }

    private static void requireCartons(Request request, Set<UUID> vehicle) {
        boolean everyCarton = request.result() == Result.DELIVERED_WITH_EXCEPTIONS
                || request.result() == Result.FAILED && request.failureReason() == DeliveryFailureReason.REFUSED;
        if (!everyCarton) {
            return;
        }
        Map<UUID, Integer> seen = new LinkedHashMap<>();
        request.cartons().forEach(c -> seen.merge(c.packageId(), 1, Integer::sum));
        List<String> unknown = seen.entrySet().stream()
                .filter(e -> !vehicle.contains(e.getKey()) || e.getValue() > 1)
                .map(e -> e.getKey().toString()).toList();
        List<String> missing = vehicle.stream().filter(id -> !seen.containsKey(id)).map(UUID::toString).toList();
        if (!unknown.isEmpty() || !missing.isEmpty() || vehicle.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_CARTONS_INCOMPLETE, ("The record names %d carton(s) of the "
                    + "%d the vehicle carried for the shipment: missing %s, unknown or named twice %s").formatted(
                    seen.size(), vehicle.size(), missing, unknown), List.of(),
                    Map.<String, Object>of("missingPackageIds", missing, "unknownPackageIds", unknown));
        }
    }

    private static void requireShape(Request request, Counts counts) {
        if (request.result() == Result.DELIVERED_WITH_EXCEPTIONS && (counts.received() == 0
                || counts.refused() + counts.missing() == 0)) {
            throw new BusinessException(ErrorCode.DELIVERY_EXCEPTION_SHAPE, ("A delivery with exceptions has at least "
                    + "one carton received and one refused or missing (here %d received, %d refused, %d missing); "
                    + "every carton refused is a failed delivery, REFUSED").formatted(counts.received(),
                    counts.refused(), counts.missing()));
        }
        if (request.result() == Result.FAILED && request.failureReason() == DeliveryFailureReason.REFUSED
                && counts.refused() != request.cartons().size()) {
            throw new BusinessException(ErrorCode.DELIVERY_EXCEPTION_SHAPE, "The customer refused the whole shipment: "
                    + "every carton is REFUSED, with its reason and photo (09 §4.3 step 5)");
        }
    }

    private static void requireIncidents(Request request, Set<UUID> vehicle, Set<UUID> standing) {
        Set<UUID> covered = new HashSet<>(standing);
        for (Incident incident : request.incidents()) {
            List<String> unknown = incident.packageIds().stream().filter(id -> !vehicle.contains(id)).distinct()
                    .map(UUID::toString).toList();
            if (!unknown.isEmpty()) {
                throw new BusinessException(ErrorCode.DELIVERY_CARTONS_INCOMPLETE, "An incident names cartons %s not "
                        .formatted(unknown) + "on the vehicle for this shipment", List.of(),
                        Map.<String, Object>of("missingPackageIds", List.of(), "unknownPackageIds", unknown));
            }
            covered.addAll(incident.packageIds());
        }
        List<String> uncovered = request.cartons().stream().filter(Carton::needsIncident)
                .map(Carton::packageId).filter(id -> !covered.contains(id)).map(UUID::toString).toList();
        if (!uncovered.isEmpty()) {
            throw new BusinessException(ErrorCode.DELIVERY_INCIDENT_REQUIRED, ("Missing or damaged cartons %s are in no "
                    + "transport incident (09 BR-53)").formatted(uncovered), List.of(),
                    Map.<String, Object>of("packageIds", uncovered));
        }
    }

    private static Counts counts(List<Carton> cartons) {
        int received = 0;
        int refused = 0;
        int missing = 0;
        for (Carton c : cartons) {
            switch (c.outcome()) {
                case RECEIVED -> received++;
                case REFUSED -> refused++;
                case MISSING -> missing++;
            }
        }
        return new Counts(received, refused, missing);
    }

    private static void requireDistinctUploads(List<UUID> uploads) {
        if (uploads.stream().anyMatch(Objects::isNull) || new HashSet<>(uploads).size() != uploads.size()) {
            throw files("uploadIds", "each upload once, in one place");
        }
    }

    private static void requireBetween(String field, int count, int least, int most) {
        if (count < least || count > most) {
            throw files(field, most == 0 ? "none here" : "%d to %d files".formatted(least, most));
        }
    }

    private static BusinessException files(String field, String rule) {
        return new BusinessException(ErrorCode.DELIVERY_FILES_INVALID, "Files of the delivery, " + field + ": " + rule,
                List.of(FieldError.of(field, rule)), Map.<String, Object>of("field", field));
    }

    private static BusinessException invalid(String field, String rule) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, field + ": " + rule,
                List.of(FieldError.of(field, rule)));
    }

    private static BusinessException retired(String reason) {
        return new BusinessException(ErrorCode.DELIVERY_REASON_RETIRED, ("%s is a reason of before (09 §4.3 step 5): "
                + "record the cartons and a transport incident").formatted(reason),
                List.of(FieldError.of("failureReason", "CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, VEHICLE_ISSUE or "
                        + "OTHER")));
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String raw, String field, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw invalid(field, "required");
            }
            return null;
        }
        try {
            return Enum.valueOf(type, raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw invalid(field, "one of " + java.util.Arrays.toString(type.getEnumConstants()));
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
