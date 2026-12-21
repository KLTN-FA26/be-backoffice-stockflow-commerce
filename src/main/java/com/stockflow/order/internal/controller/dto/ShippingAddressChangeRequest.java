package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Sales change an order's delivery address to one of the customer's shipping addresses (WF04 G2; kltn-docs 17 BR-16).
 * Once the contract is signed (HOP-DONG-API-2 AC3; QUYET-DINH C3) the change also carries a note, the customer's
 * consent - one uploaded file or one chat message of theirs. No surcharge (owner decision 18/12/2026): the Accountant
 * enters it afterwards ({@code POST /orders/{orderId}/address-changes/{changeId}/surcharge}).
 */
@Schema(description = "Change the delivery address of an order to one of its customer's shipping addresses")
public record ShippingAddressChangeRequest(

        @Schema(description = "A SHIPPING address of the order's customer (GET /customers/{id}/addresses)")
        @NotNull(message = "shippingAddressId is required")
        UUID shippingAddressId,

        @Schema(description = "What was agreed with the customer; required once the contract is signed, optional before")
        @Size(max = 1000, message = "note is at most 1000 characters")
        String note,

        @Schema(description = "Signed contract: the customer's consent as a file uploaded through "
                + "POST .../shipping-address/evidence/uploads; exactly one of this and evidenceMessageId. Absent before "
                + "signing")
        UUID evidenceUploadId,

        @Schema(description = "Signed contract: the customer's consent as one of their chat messages "
                + "(GET .../shipping-address/evidence/messages); exactly one of this and evidenceUploadId. Absent "
                + "before signing")
        UUID evidenceMessageId
) {

    /** A change of a DRAFT order's address: no consent. */
    public ShippingAddressChangeRequest(UUID shippingAddressId) {
        this(shippingAddressId, null, null, null);
    }
}
