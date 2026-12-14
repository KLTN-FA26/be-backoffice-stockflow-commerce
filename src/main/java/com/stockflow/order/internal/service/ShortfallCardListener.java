package com.stockflow.order.internal.service;

import com.stockflow.contracts.DeliveryOutcomeCorrected;
import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Draws the "Giao thiếu N thùng" card up after the delivery is recorded (P7b; GT-28) and again after every correction
 * of it (P6, 17 §5.8): after the commit, so a card never holds the driver's record or the correction back; the
 * registry replays one that failed. {@link ShortfallCardService#redraw} is idempotent on the shipment's shortfall.
 */
@Component
class ShortfallCardListener {

    private final ShortfallCardService cards;

    ShortfallCardListener(ShortfallCardService cards) {
        this.cards = cards;
    }

    @ApplicationModuleListener
    public void on(ShipmentDeliveredWithExceptions event) {
        Map<UUID, List<String>> reasons = new LinkedHashMap<>();
        for (ShipmentDeliveredWithExceptions.Line line : event.lines()) {
            List<String> why = new ArrayList<>(line.refusedByCriterion().keySet().stream().sorted().toList());
            if (line.missingCartons() > 0) {
                why.add("MISSING");
            }
            reasons.put(line.orderLineId(), why);
        }
        cards.redraw(event.orderId(), event.shipmentId(), reasons);
    }

    @ApplicationModuleListener
    public void on(DeliveryOutcomeCorrected event) {
        cards.redraw(event.orderId(), event.shipmentId(), Map.of());
    }
}
