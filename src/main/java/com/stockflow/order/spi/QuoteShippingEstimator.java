package com.stockflow.order.spi;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Asks the module that plans truckloads how many vehicles a quote's cartons would fill (HOP-DONG-API-2 SE2): Sales put
 * a figure on the shipping of an offer before any order exists. The vehicle types and the load planner are
 * fulfillment's, and fulfillment already depends on {@code order :: api}; a dependency the other way would be a cycle.
 * So the order declares the question here and fulfillment implements it ({@code allowedDependencies} names
 * {@code "order :: spi"}).
 *
 * <p>An estimate, not a plan: a short search per vehicle type, every type at once, and no vehicle booked. The caller
 * holds no transaction while it runs - the search takes seconds - and labels what it answers as an estimate.</p>
 */
public interface QuoteShippingEstimator {

    /**
     * Identical cartons of one quote line.
     *
     * @param ref      what the cartons are, unique in one call (the line's SKU); handed back by nothing, it keeps the
     *                 cartons of a line apart
     * @param weightKg one carton, positive
     * @param count    how many such cartons, positive
     */
    record Carton(String ref, int lengthMm, int widthMm, int heightMm, BigDecimal weightKg, int count) {
    }

    /**
     * How the cartons load on vehicles of one type.
     *
     * @param vehicles               vehicles of the type used
     * @param lastVehicleFillPercent how full the last of them is, 0..100: the larger of its volume and weight fill,
     *                               the one that decides whether a smaller type would have done
     * @param unplacedCartons        cartons the type could not take (too big or heavy for it, or more than the vehicles
     *                               of the type the catalogue allows)
     * @param rentalPrice            the type's reference rental price for one vehicle, whole VND, or null
     * @param currency               {@code VND} with a price, else null
     * @param budgetExhausted        the search ran out of its time before it was done: the count may be above the best
     *                               (with no carton left out, still a complete option)
     * @param timedOut               the type's plan did not come back in time (or failed): nothing was planned, every
     *                               carton is left out and the option says nothing about the type
     */
    record VehicleOption(UUID vehicleTypeId, String code, String name, int vehicles, int lastVehicleFillPercent,
                         int unplacedCartons, BigDecimal rentalPrice, String currency, boolean budgetExhausted,
                         boolean timedOut) {
    }

    /**
     * One option per vehicle type tried - the few active types likely to cost least for these cartons - the cheapest
     * first: complete options (every carton placed, even when the search ran out of its budget) before the others,
     * then by vehicles x rental price, a type with no price after the priced ones, then fewer vehicles, the lighter
     * payload, the code and the id - a total order, so the same cartons answer in the same order. The first option,
     * when complete and priced, is the suggestion: the business hires its own vehicles, so the estimate leads with
     * what costs it least.
     *
     * @throws com.stockflow.common.error.BusinessException {@code QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE} when no
     *         vehicle type is active; {@code QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS} above 3000 cartons in all,
     *         before anything is planned
     */
    List<VehicleOption> estimate(List<Carton> cartons);
}
