package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.fulfillment.internal.domain.CarrierApiEnvironment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A carrier's booking API, as dispatch needs it (3-4; kltn-docs 09 §4.2 step 6, BR-29): create the order for a
 * vehicle, cancel it, list the carrier's truck services in a city. One implementation per carrier API; Ahamove's is
 * {@link AhamoveGateway}.
 *
 * <p>Called with no transaction open: a carrier answering in five seconds must not hold a load's row lock, nor a
 * database connection, for five seconds. Every call is written to the carrier's call log whatever its outcome.</p>
 */
public interface CarrierBookingGateway {

    /**
     * Whom the call is made as. {@code apiKey} is in clear for the length of the call only.
     *
     * @param bookingId the order being booked or cancelled, for the call log; null when there is none
     */
    record Caller(UUID carrierId, UUID bookingId, CarrierApiEnvironment environment, String account, String apiKey) {

        /** Never prints the key. */
        @Override
        public String toString() {
            return "Caller[carrierId=" + carrierId + ", bookingId=" + bookingId + ", environment=" + environment
                    + ", account=" + account + "]";
        }
    }

    /**
     * One point of the route: the pickup first, then each drop-off.
     *
     * @param trackingNumber our reference for the point (a shipment's code), echoed back in the carrier's events
     */
    /**
     * @param geo where the point is on the map, or null: the carrier then places it by its address (09 BR-29)
     */
    record Stop(String address, String name, String phone, String trackingNumber, GeoPoint geo) {
        /** A point the carrier places by its address alone. */
        Stop(String address, String name, String phone, String trackingNumber) {
            this(address, name, phone, trackingNumber, null);
        }
    }

    /**
     * @param pickupAt null: as soon as possible
     * @param remarks  shown to the driver; carries the internal load code (09 §4.1 step 3)
     */
    record Order(String serviceCode, Instant pickupAt, List<Stop> route, String remarks) { }

    /** What the carrier created: its order id - the load's waybill number - and the link it tracks the order at. */
    record Placed(String orderId, String trackingLink) { }

    /** A truck service the carrier sells in a city. */
    record ServiceOption(String id, String name, String cityId) { }

    /**
     * What a price estimate is asked for (kltn-docs 09 BR-30): the points the booking would send, every service code
     * to price, and the pickup time.
     *
     * @param orderTime null: as soon as possible
     */
    record EstimateRequest(Instant orderTime, List<Stop> route, List<String> serviceCodes) {
        public EstimateRequest {
            route = List.copyOf(route);
            serviceCodes = List.copyOf(serviceCodes);
        }
    }

    /**
     * The carrier's estimate for one service code: a price, or why there is none. The carrier keeps no quote; the
     * price is never a customer price (BR-30, 14 BR-20) - the booked price of an API booking is the planned vehicle's
     * estimate less its VAT (VC-11), recorded by the booking, not here.
     *
     * @param distance      as the carrier answers it; its unit is not documented (see {@link AhamoveGateway})
     * @param duration      as the carrier answers it; its unit is not documented
     * @param refusalCode   the carrier's error code when this code got no price (null when priced)
     * @param refusalReason the carrier's own words, or ours when it gave none
     */
    record ServiceEstimate(String serviceCode, BigDecimal totalPrice, BigDecimal distanceFee, BigDecimal requestFee,
                           BigDecimal stopFee, BigDecimal vatFee, BigDecimal discount, BigDecimal distance,
                           BigDecimal duration, String refusalCode, String refusalReason) {

        public static ServiceEstimate refused(String serviceCode, String code, String reason) {
            return new ServiceEstimate(serviceCode, null, null, null, null, null, null, null, null, code, reason);
        }

        public boolean priced() {
            return totalPrice != null;
        }
    }

    /**
     * @throws CarrierCallFailed when the carrier refused (with its reason) or did not answer
     */
    Placed place(Caller caller, Order order);

    /**
     * @throws CarrierCallFailed when the carrier refused - typically because the driver already picked up - or did not
     *         answer
     */
    void cancel(Caller caller, String orderId);

    /** @throws CarrierCallFailed when the carrier refused or did not answer */
    List<ServiceOption> services(Caller caller, String cityId);

    /**
     * An order as the carrier's API gives it now.
     *
     * @param status       the order's status, upper case ({@code ASSIGNING}, {@code IN PROCESS}, {@code COMPLETED},
     *                     {@code CANCELLED}, ...); null when the carrier gave none
     * @param subStatus    the order's sub-status, upper case; null when the carrier gave none
     * @param stopStatuses the status of each drop-off in the order they were booked in (the first drop-off first),
     *                     upper case, empty for one with none yet
     */
    record OrderState(String status, String subStatus, List<String> stopStatuses) {

        public OrderState {
            stopStatuses = stopStatuses == null ? List.of() : List.copyOf(stopStatuses);
        }

        /** The status of drop-off {@code stop} (1 = the first); null when the order has no such drop-off. */
        public String stopStatus(int stop) {
            return stop < 1 || stop > stopStatuses.size() ? null : stopStatuses.get(stop - 1);
        }
    }

    /**
     * Prices every service code of {@code request} in one call (09 BR-30): one entry per code asked, in the same order;
     * a code the carrier did not price comes back {@link ServiceEstimate#refused}. Creates nothing at the carrier.
     *
     * @throws CarrierCallFailed when the carrier refused the whole call, or did not answer
     */
    List<ServiceEstimate> estimate(Caller caller, EstimateRequest request);

    /**
     * The order as the carrier gives it now; empty only when the carrier says it knows no such order. Asked before a
     * final outcome an unsigned webhook reported is applied (WF-05 fix plan item 6).
     *
     * @throws CarrierCallFailed when the carrier refused, or did not answer - which includes being told to come back
     *         later (too many requests, a request timed out) and an answer with no order in it: none of those says
     *         anything about the order
     */
    java.util.Optional<OrderState> orderState(Caller caller, String orderId);

    /**
     * The status the carrier gives the order now ({@code ASSIGNING}, {@code CANCELLED}, ...); empty when it knows no
     * such order. Asked after a refused cancel, to tell an order already gone from one the driver picked up.
     *
     * @throws CarrierCallFailed when the carrier refused or did not answer
     */
    default java.util.Optional<String> orderStatus(Caller caller, String orderId) {
        return orderState(caller, orderId).map(OrderState::status);
    }

    /**
     * A call that did not do what was asked.
     *
     * @param answered false when the carrier's own answer did not come back - a timeout, a refused connection, a 5xx
     *                 (a proxy's error page, or the carrier failing after it may have acted): the carrier may or may
     *                 not have done what was asked
     * @param code     the carrier's error code when it gave one ({@code SERVICE_NOT_VALID_AT_PICKUP}, ...)
     */
    final class CarrierCallFailed extends RuntimeException {

        private final boolean answered;
        private final String code;

        public CarrierCallFailed(boolean answered, String code, String message) {
            super(message);
            this.answered = answered;
            this.code = code;
        }

        public boolean answered() {
            return answered;
        }

        public String code() {
            return code;
        }
    }
}
