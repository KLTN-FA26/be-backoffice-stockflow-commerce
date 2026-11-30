package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** What Sales send to decide a delivery failure case (WF-05 fix plan, section 2). */
public final class DeliveryFailureCaseRequests {

    private DeliveryFailureCaseRequests() {
    }

    /** (b) Cancel what was not delivered. */
    @Schema(name = "DeliveryFailureCancellationRequest", description = "Cancel what a failed delivery left "
            + "undelivered: the rest of the order is closed")
    public record Cancellation(

            @Schema(example = "Khách không nhận lại hàng; hai bên thống nhất huỷ phần chưa giao")
            @NotBlank(message = "note is required")
            @Size(max = 1000, message = "note is at most 1000 characters")
            String note,

            @Schema(description = "The amount agreed with the customer for the goods already made, at most their "
                    + "value: goods printed to the customer's design are not refunded by default. The money collected "
                    + "pays it first, the rest above the goods delivered is refundable, what it does not cover is "
                    + "owed on a fee item", nullable = true)
            @Valid
            CancellationFeeRequest agreedFee,

            @Schema(description = "Who bears the agreed fee (D46, D50): the customer is charged it, or the company bears it - the "
                    + "customer is charged nothing. Required with agreedFee, no default; refused without one", nullable = true)
            com.stockflow.order.api.CancellationFeeBearer feeBearer,

            @Schema(description = "The actual cause Sales found, as agreed with the customer (redelivery spec r2): "
                    + "CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS (the customer's), DAMAGED, LOST, OTHER (not the "
                    + "customer's). Required when the case is OPEN (400 VALIDATION_FAILED, field cause); ignored when a "
                    + "redelivery is withdrawn. Recorded on the case as decidedCause; the shipment's failureReason "
                    + "stays as the carrier gave it", nullable = true)
            com.stockflow.order.api.DeliveryFailureReason cause
    ) {

        /** Without a cause: a client written before r2. */
        public Cancellation(String note, CancellationFeeRequest agreedFee,
                            com.stockflow.order.api.CancellationFeeBearer feeBearer) {
            this(note, agreedFee, feeBearer, null);
        }
    }
}
