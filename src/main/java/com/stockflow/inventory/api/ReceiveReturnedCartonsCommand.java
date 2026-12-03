package com.stockflow.inventory.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Cartons of a return receipt to bring back into quarantine (team plan 4D-2; kltn-docs 03 §4.2 step 12).
 *
 * @param receiptId    the return receipt: every ledger line names it ({@code GOODS_RECEIPT})
 * @param orderId      the customer order the cartons were shipped on, named on each ledger line so the lot trace
 *                     reaches it
 * @param locationCode the receipt's QUARANTINE area; null when the cartons go back to their dispatch areas
 *                     ({@code dispatchOrigins})
 * @param lpns         the cartons, at least one, each once (normalised as {@link StockPackageView#normalLpns})
 * @param openedLpns   those of them the receipt found opened - fewer units inside than the label, down to none (WF-05
 *                     TH-4): they are not put into stock at all (WF-05 Q-18) - they stay CONSUMED, marked
 *                     {@code return_opened_at}, with no ledger line - so no stock is made from a label. Empty when
 *                     every carton came back sealed
 * @param returnRequestId the return request the receipt is against; null for a shipment the carrier brought back. A
 *                     sealed carton of a return request is in stock and in quarantine, but whose goods it is waits for
 *                     the return's refund decision (WF-05 Q-4, {@link CartonReturns#settleOwnership}): until then it is
 *                     neither released nor written off. A carrier's return is the company's goods outright
 * @param dispatchOrigins WF-05 redelivery (2026-12-02): for a carrier's return for a reason Sales decide, the DISPATCH
 *                     area each carton left from, by LPN - where it goes back to, AVAILABLE, instead of quarantine.
 *                     Empty for the quarantine path
 */
public record ReceiveReturnedCartonsCommand(UUID receiptId, UUID orderId, String locationCode, List<String> lpns,
                                            UUID actorId, Instant receivedAt, Set<String> openedLpns,
                                            UUID returnRequestId, Map<String, String> dispatchOrigins) {

    public ReceiveReturnedCartonsCommand {
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(orderId, "orderId");
        Objects.requireNonNull(receivedAt, "receivedAt");
        lpns = StockPackageView.normalLpns(lpns);
        openedLpns = openedLpns == null || openedLpns.isEmpty() ? Set.of()
                : Set.copyOf(StockPackageView.normalLpns(List.copyOf(openedLpns)));
        if (!lpns.containsAll(openedLpns)) {
            throw new IllegalArgumentException("An opened carton is one of the cartons received");
        }
        Map<String, String> origins = new java.util.HashMap<>();
        if (dispatchOrigins != null) {
            dispatchOrigins.forEach((lpn, area) -> origins.put(StockPackageView.normalLpn(lpn), area));
        }
        dispatchOrigins = Map.copyOf(origins);
        if (dispatchOrigins.isEmpty()) {
            Objects.requireNonNull(locationCode, "locationCode");
        } else if (locationCode != null || returnRequestId != null) {
            throw new IllegalArgumentException("A carrier's return goes back to its dispatch areas or into quarantine, "
                    + "not both; a return request's goods always go into quarantine");
        }
    }

    /** Into a QUARANTINE area, every carton. */
    public ReceiveReturnedCartonsCommand(UUID receiptId, UUID orderId, String locationCode, List<String> lpns,
                                         UUID actorId, Instant receivedAt, Set<String> openedLpns,
                                         UUID returnRequestId) {
        this(receiptId, orderId, locationCode, lpns, actorId, receivedAt, openedLpns, returnRequestId, Map.of());
    }

    /**
     * WF-05 redelivery (team decision 2026-12-02): a carrier's return for a reason Sales decide - each sealed carton back,
     * AVAILABLE, into the DISPATCH area it left from ({@code dispatchOrigins}, by LPN; every sealed carton has one).
     */
    public static ReceiveReturnedCartonsCommand toDispatchOrigins(UUID receiptId, UUID orderId, List<String> lpns,
                                                                 UUID actorId, Instant receivedAt,
                                                                 Set<String> openedLpns,
                                                                 Map<String, String> dispatchOrigins) {
        return new ReceiveReturnedCartonsCommand(receiptId, orderId, null, lpns, actorId, receivedAt, openedLpns, null,
                Objects.requireNonNull(dispatchOrigins, "dispatchOrigins"));
    }

    /** Whether the cartons go back to the dispatch areas they left from rather than into quarantine. */
    public boolean toDispatchOrigins() {
        return !dispatchOrigins.isEmpty();
    }

    /** Every carton sealed, of a carrier's return. */
    public ReceiveReturnedCartonsCommand(UUID receiptId, UUID orderId, String locationCode, List<String> lpns,
                                         UUID actorId, Instant receivedAt) {
        this(receiptId, orderId, locationCode, lpns, actorId, receivedAt, Set.of());
    }

    /** Of a carrier's return: the company's goods, no refund to wait for. */
    public ReceiveReturnedCartonsCommand(UUID receiptId, UUID orderId, String locationCode, List<String> lpns,
                                         UUID actorId, Instant receivedAt, Set<String> openedLpns) {
        this(receiptId, orderId, locationCode, lpns, actorId, receivedAt, openedLpns, null);
    }
}
