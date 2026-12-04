package com.stockflow.fulfillment.internal.controller.dto;

import java.util.UUID;

/**
 * An order on a load: one of the orders whose shipments are on the load's manifest now.
 *
 * @param orderNumber the order's number as the warehouse sees it (the picking task's); null only for a shipment that has
 *                    no picking task, which no flow produces
 */
public record LoadOrderResponse(UUID orderId, String orderNumber) {
}
