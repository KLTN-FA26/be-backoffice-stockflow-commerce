package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * How many delivery failure cases {@code GET /api/v1/orders/delivery-failures} would list under the same filters (role
 * screens Q-7). The list is capped, so a work-queue tile cannot count it by its length: this counts with no cap.
 */
@Schema(name = "CountResponse")
public record DeliveryFailureCountResponse(
        @Schema(description = "The number of cases the filters keep", example = "3")
        long count
) {
}
