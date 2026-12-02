package com.stockflow.order.spi;

import com.stockflow.common.domain.GeoPoint;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Asks the module that plans truckloads and books carriers what the vehicles of a quote's delivery batches would cost
 * (shipping fee plan 2026-12-01, HOP-DONG-API §1.3, §4.1). Sales put a budget on the shipping of an offer before any
 * order exists (VC-4): for each batch, how many vehicles of which type, and the price of one, excluding VAT. The vehicle
 * types, the load planner, the carriers, their pickup points and service codes are fulfillment's, and fulfillment
 * already depends on {@code order :: api}; a dependency the other way would be a cycle. So the order declares the
 * question here and fulfillment implements it, as it does {@link QuoteShippingEstimator}.
 *
 * <p><b>Since 2026-12-02 (owner decision CAR-Q13, no carrier integration) no carrier is asked</b>: every batch is priced
 * by the vehicle type's rental price ({@link PriceSource#RENTAL_PRICE}), and the carrier fields of {@link BatchPrice}
 * and {@link Answer} are null - they, {@link PriceSource#AHAMOVE_ESTIMATE} and {@link CarrierPriceMissing} stay so that
 * estimates stored before still read and the contract does not move. The paragraph below describes what they meant.</p>
 *
 * <p>The price came from the carrier's own estimate when the route allowed it - intra-province, a vehicle type mapped to
 * a service code, a pickup point at the origin warehouse - and from the vehicle type's rental price otherwise (VC-5);
 * every batch says which, and why not the carrier. A carrier that refuses or does not answer is not an error: the batch
 * falls back to the rental price and records the reason (O-19), so Sales are never blocked by a carrier.</p>
 *
 * <p>An estimate, not a booking: nothing is held at the carrier, whose price moves (the contingency of VC-4 covers
 * that). It plans for seconds and may call the carrier over the network, so the caller holds no transaction while it
 * runs.</p>
 */
public interface QuoteFreightPricing {

    /**
     * Where the goods would travel.
     *
     * @param originWarehouseId    the warehouse Sales expect the goods to leave from (VC-9), for the route only
     * @param deliveryProvinceCode the province delivered to; with {@code dropOff}, the address's own
     * @param dropOff              null: priced by province only (a draft without an address, VC-7), so no carrier price
     * @param reference            what the carrier is told the estimate is for: the quote number, or {@code QUOTE-DRAFT}
     */
    record Route(UUID originWarehouseId, String deliveryProvinceCode, DropOff dropOff, String reference) { }

    /**
     * The delivery address as the carrier wants it: one line ({@code line1, line2, ward, province}), the recipient,
     * the phone and the point, the shape fulfillment's booking route already builds.
     *
     * @param geo null when the address was never placed on the map
     */
    record DropOff(String addressLine, String recipientName, String phone, GeoPoint geo) { }

    /**
     * One delivery batch (VC-10); carton refs (SKUs) unique within it.
     *
     * @param batchNo 1-based, as the quote numbers its batches
     */
    record Batch(int batchNo, List<QuoteShippingEstimator.Carton> cartons) { }

    /** Where the price of one vehicle came from; always recorded (VC-5). */
    enum PriceSource { AHAMOVE_ESTIMATE, RENTAL_PRICE }

    /**
     * Why the carrier did not price the chosen vehicle (VC-5): no address, no carrier with a booking API, no pickup point
     * at the origin warehouse, a route across provinces (Ahamove runs within one, E24), the vehicle type not mapped to a
     * service code, the carrier refused the code, or did not answer.
     */
    enum CarrierPriceMissing { NO_ADDRESS, NO_API_CARRIER, NO_PICKUP_POINT, INTER_PROVINCE, NO_SERVICE_CODE,
        CARRIER_REFUSED, CARRIER_NO_ANSWER }

    /**
     * Why a batch has no price at all: every vehicle type's plan timed out - or the call's deadline passed, or the shared
     * estimator pool turned the plan away - (TIMED_OUT), no complete option had a price, the batch is above the
     * planner's 3000 cartons, no vehicle type is active, or the call asked for more distinct batch compositions than one
     * call may plan (TOO_MANY_COMPOSITIONS, review fix 2026-12-01: the pool is shared by every salesperson).
     */
    enum NotPriced { TIMED_OUT, NO_PRICED_VEHICLE, TOO_MANY_CARTONS, NO_VEHICLE_TYPE, TOO_MANY_COMPOSITIONS }

    /**
     * What is known of the route (VC-5, E24): within one province, across provinces, a province alone (a draft without
     * an address), or UNKNOWN - an address, but no carrier with a booking API picks up at the origin warehouse, so the
     * pickup's province is not on record (review fix 2026-12-01; it used to be written INTER_PROVINCE).
     */
    enum RouteKind { INTRA_PROVINCE, INTER_PROVINCE, PROVINCE_ONLY, UNKNOWN }

    /** The vehicle type chosen for a batch and how many of it (the planner's option). */
    record Chosen(UUID vehicleTypeId, String code, String name, int vehicles, int lastVehicleFillPercent) { }

    /**
     * The price of one batch. {@code chosen}, {@code priceSource} and the prices are null exactly when {@code notPriced}
     * is set. Prices are of one vehicle; {@code costExclVat} = vehicles x {@code unitPriceExclVat}. Ahamove's price
     * includes VAT, so it is split ({@code unitPriceExclVat = unitPriceInclVat - unitVat}, VC-4); a rental price is
     * taken as excluding VAT (O-5), its VAT fields null.
     *
     * @param options             the planner's answer for the batch, in its order (the cheapest complete first, B9)
     * @param carrierPriceMissing why the carrier did not price the chosen vehicle; null when it did
     * @param carrierCode         the carrier asked, when one was
     * @param carrierEnvironment  the carrier's mode as configured (a fake gateway prices by its own formula)
     * @param carrierRefusalCode  the carrier's code when it refused
     * @param serviceCode         the carrier's service code of the chosen vehicle type, when mapped
     */
    record BatchPrice(int batchNo, List<QuoteShippingEstimator.VehicleOption> options, Chosen chosen,
                      PriceSource priceSource, CarrierPriceMissing carrierPriceMissing, String carrierCode,
                      String carrierEnvironment, String carrierRefusalCode, String serviceCode,
                      BigDecimal unitPriceInclVat, BigDecimal unitVat, BigDecimal unitPriceExclVat,
                      BigDecimal costExclVat, NotPriced notPriced) { }

    /**
     * The prices of every batch asked, in the order asked.
     *
     * @param routeKind          a {@link RouteKind} name
     * @param pickupProvinceCode the province of the carrier's pickup point at the origin warehouse; null without one
     * @param carrierOrderTime   the order time the carrier was asked for (tomorrow 09:00 Asia/Ho_Chi_Minh, O-3); null
     *                           when no carrier was asked
     */
    record Answer(String routeKind, String pickupProvinceCode, Instant carrierOrderTime, List<BatchPrice> batches) { }

    /**
     * Prices the batches. No transaction may be open: it plans for seconds and may call the carrier. Never throws for a
     * carrier failure - the batch falls back to the rental price with its reason.
     */
    Answer price(Route route, List<Batch> batches);
}
