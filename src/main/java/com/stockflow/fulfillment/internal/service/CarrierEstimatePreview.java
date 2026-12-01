package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.i18n.Messages;
import com.stockflow.fulfillment.internal.domain.CarrierConnectionType;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The price table of the booking dialog (kltn-docs 09 BR-30, WF04): for a PLANNED load and an API carrier, the
 * carrier's estimate for every vehicle type mapped to a service code in the pickup's province, with exactly the points
 * the booking would send ({@link BookingRoutes}). The planned vehicle type's row is flagged: it is the one booked; the
 * others are for comparison, and changing the type means going back to the load plan.
 *
 * <p>Writes nothing but the carrier's call log. Never an error for the carrier's sake: what would make the booking
 * fail (no pickup point, a drop-off out of area, the load not PLANNED, no key), a refused call or no answer at all comes
 * back as "not available" with its reason, in the reader's language and saying who fixes it, so the dispatcher sees it
 * before pressing "Tạo đơn ở hãng". A carrier booked outside the system has no estimate.</p>
 *
 * <p>The booking through the API reads its price here too, with the same arguments (VC-11, HOP-DONG-API §1.10;
 * {@link FreightOverrunReviews#carrierPrice}): the estimate's cache then answers the figure the dispatcher saw, and that
 * is the price checked against the trip's budget and recorded.</p>
 */
@Service
public class CarrierEstimatePreview {

    /** Our reason codes for what the carrier does not name. */
    static final String NOT_PRICED = "NOT_PRICED";
    static final String NO_ANSWER = "NO_ANSWER";

    private static final Logger log = LoggerFactory.getLogger(CarrierEstimatePreview.class);

    private final CarrierJpaRepository carriers;
    private final DispatchLoadJpaRepository loads;
    private final CarrierServiceCodeJpaRepository serviceCodes;
    private final VehicleTypeJpaRepository vehicleTypes;
    private final BookingRoutes routes;
    private final CarrierEstimates estimates;
    private final Messages messages;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    CarrierEstimatePreview(CarrierJpaRepository carriers, DispatchLoadJpaRepository loads,
                           CarrierServiceCodeJpaRepository serviceCodes, VehicleTypeJpaRepository vehicleTypes,
                           BookingRoutes routes, CarrierEstimates estimates, Messages messages,
                           TransactionOperations tx, Clock clock) {
        this.carriers = carriers;
        this.loads = loads;
        this.serviceCodes = serviceCodes;
        this.vehicleTypes = vehicleTypes;
        this.routes = routes;
        this.estimates = estimates;
        this.messages = messages;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * @param available false: no table - {@code reasonCode} / {@code reason} say why
     * @param reason    the reason in the reader's language, saying who fixes it; also set when the table is there but
     *                  the carrier refused the call with every code and only the planned one could be priced alone, or
     *                  the planned vehicle type has no service code
     */
    public record Preview(Instant takenAt, boolean available, String reasonCode, String reason,
                          UUID plannedVehicleTypeId, List<Row> rows) { }

    /**
     * One mapped vehicle type. A price, or why there is none ({@code refusalCode} / {@code refusal} /
     * {@code refusalDetail}, the carrier's own words).
     */
    public record Row(UUID vehicleTypeId, String vehicleTypeCode, String vehicleTypeName, String serviceCode,
                      boolean planned, BigDecimal totalPrice, BigDecimal distanceFee, BigDecimal requestFee,
                      BigDecimal stopFee, BigDecimal vatFee, BigDecimal discount, BigDecimal distance,
                      BigDecimal duration, String refusalCode, String refusal, String refusalDetail) { }

    private record Asked(CarrierJpaEntity carrier, BookingRoutes.PlannedVehicle planned,
                         List<CarrierBookingGateway.Stop> points, List<CarrierServiceCodeJpaEntity> mapped,
                         Map<UUID, VehicleTypeJpaEntity> types) { }

    /**
     * @param pickupAt        null: as soon as possible
     * @param stopShipmentIds the drop-offs in the dispatcher's order; null: the manifest's
     * @throws BusinessException 404 for an unknown load or carrier - nothing else
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Preview preview(UUID loadId, UUID carrierId, Instant pickupAt, List<UUID> stopShipmentIds) {
        Instant takenAt = clock.instant();
        Asked asked;
        try {
            asked = tx.execute(s -> read(loadId, carrierId, stopShipmentIds));
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.LOAD_NOT_FOUND || refused.errorCode() == ErrorCode.CARRIER_NOT_FOUND) {
                throw refused;
            }
            return unavailable(takenAt, refused.errorCode().name(), reasonOf(refused));
        }
        if (asked == null) {
            return unavailable(takenAt, ErrorCode.CARRIER_NOT_API_BOOKING.name(),
                    messages.forCode(ErrorCode.CARRIER_NOT_API_BOOKING));
        }
        UUID plannedType = asked.planned().vehicleTypeId();
        String plannedCode = asked.mapped().stream().filter(m -> m.getVehicleTypeId().equals(plannedType))
                .map(CarrierServiceCodeJpaEntity::getServiceCode).findFirst().orElse(null);
        CarrierEstimates.Result result;
        try {
            result = estimates.estimate(asked.carrier(), asked.points(),
                    asked.mapped().stream().map(CarrierServiceCodeJpaEntity::getServiceCode).toList(), pickupAt,
                    plannedCode);
        } catch (BusinessException noKey) {
            return unavailable(takenAt, noKey.errorCode().name(), reasonOf(noKey));
        }
        if (!result.available()) {
            CarrierBookingGateway.CarrierCallFailed failed = result.callFailed();
            if (failed == null) {
                // An answer with no estimate at all and no failure: nothing priced, said as such - the booking now
                // reads its price here (VC-11), so this must answer rather than fail.
                return unavailable(takenAt, NOT_PRICED, refusalReason(NOT_PRICED));
            }
            String code = failed.answered() ? failed.code() : NO_ANSWER;
            return unavailable(takenAt, code == null ? NOT_PRICED : code, callReason(failed));
        }
        Map<String, CarrierBookingGateway.ServiceEstimate> byCode = result.estimates().stream().collect(
                Collectors.toMap(CarrierBookingGateway.ServiceEstimate::serviceCode, Function.identity(), (a, b) -> a));
        List<Row> rows = new ArrayList<>();
        for (CarrierServiceCodeJpaEntity m : asked.mapped()) {
            VehicleTypeJpaEntity type = asked.types().get(m.getVehicleTypeId());
            CarrierBookingGateway.ServiceEstimate e = byCode.get(m.getServiceCode());
            boolean priced = e != null && e.priced();
            String refusalCode = priced ? null : e == null || e.refusalCode() == null ? NOT_PRICED : e.refusalCode();
            rows.add(new Row(m.getVehicleTypeId(), type == null ? null : type.getCode(),
                    type == null ? null : type.getName(), m.getServiceCode(), m.getVehicleTypeId().equals(plannedType),
                    priced ? e.totalPrice() : null, priced ? e.distanceFee() : null, priced ? e.requestFee() : null,
                    priced ? e.stopFee() : null, priced ? e.vatFee() : null, priced ? e.discount() : null,
                    priced ? e.distance() : null, priced ? e.duration() : null, refusalCode,
                    priced ? null : refusalReason(refusalCode), priced || e == null ? null : e.refusalReason()));
        }
        log.info("Estimate for load {} at carrier {}: {} of {} vehicle type(s) priced", loadId,
                asked.carrier().getCode(), rows.stream().filter(r -> r.totalPrice() != null).count(), rows.size());
        String reasonCode = null;
        String reason = null;
        if (plannedCode == null) {
            reasonCode = ErrorCode.CARRIER_SERVICE_NOT_CONFIGURED.name();
            reason = messages.forCode(ErrorCode.CARRIER_SERVICE_NOT_CONFIGURED);
        } else if (result.callFailed() != null) {
            CarrierBookingGateway.CarrierCallFailed failed = result.callFailed();
            reasonCode = failed.code() == null ? NOT_PRICED : failed.code();
            reason = callReason(failed);
        }
        return new Preview(takenAt, true, reasonCode, reason, plannedType, rows);
    }

    /** Null for a carrier booked outside the system: it has no estimate. */
    private Asked read(UUID loadId, UUID carrierId, List<UUID> stopShipmentIds) {
        CarrierJpaEntity carrier = carriers.findById(carrierId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CARRIER_NOT_FOUND));
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        if (!CarrierConnectionType.API_BOOKING.name().equals(carrier.getConnectionType())) {
            return null;
        }
        BookingRoutes.PlannedVehicle planned = routes.plannedVehicle(header, carrier);
        String province = planned.pickup().getProvinceCode();
        List<CarrierServiceCodeJpaEntity> mapped = serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(
                carrier.getId()).stream().filter(m -> province.equals(m.getProvinceCode())).toList();
        if (mapped.isEmpty()) {
            throw new BusinessException(ErrorCode.CARRIER_SERVICE_NOT_CONFIGURED, ("Carrier %s has no service code in "
                    + "province %s").formatted(carrier.getCode(), province));
        }
        BookingRoutes.Route route = routes.route(header, carrier, planned.pickup(), stopShipmentIds);
        Map<UUID, VehicleTypeJpaEntity> types = vehicleTypes.findAllById(mapped.stream()
                .map(CarrierServiceCodeJpaEntity::getVehicleTypeId).distinct().toList()).stream()
                .collect(Collectors.toMap(VehicleTypeJpaEntity::getId, Function.identity()));
        return new Asked(carrier, planned, route.points(), mapped, types);
    }

    private Preview unavailable(Instant takenAt, String code, String reason) {
        return new Preview(takenAt, false, code, reason, null, List.of());
    }

    private String reasonOf(BusinessException refused) {
        return refused.messageKey() != null
                ? messages.refusal(refused.messageKey(), messages.forCode(refused.errorCode()),
                        refused.messageArguments())
                : messages.forCode(refused.errorCode());
    }

    /** The carrier's whole-call failure in the reader's words: the code's message, else a plain one. */
    private String callReason(CarrierBookingGateway.CarrierCallFailed failed) {
        if (!failed.answered()) {
            return messages.get("carrier.estimate.NO_ANSWER", "The carrier did not answer the price request now. "
                    + "Try again in a moment; the booking itself is not blocked by this.");
        }
        return refusalReason(failed.code() == null ? NOT_PRICED : failed.code());
    }

    private String refusalReason(String code) {
        String key = NOT_PRICED.equals(code) ? null : CarrierRefusals.keyOf(code);
        String plain = messages.get("carrier.estimate.NOT_PRICED", "The carrier gave no price for this vehicle type.");
        return key == null ? plain : messages.get(key, plain);
    }
}
