package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Sales change an order's delivery address to one of the customer's shipping addresses (WF04 G2; kltn-docs 17 BR-16).
 * Once the contract is signed (HOP-DONG-API-2 AC3; QUYET-DINH C3) the change also carries a note, the customer's
 * consent - one uploaded file or one chat message of theirs - and the shipping surcharge agreed, before VAT.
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
        UUID evidenceMessageId,

        @Schema(description = "Signed contract: the shipping surcharge agreed with the customer, BEFORE VAT, whole VND, "
                + "0 for none; the VAT is added as on the order's shipping fee line. Absent before signing")
        @DecimalMin(value = "0", message = "surcharge is not negative")
        @DecimalMax(value = "999999999999", message = "surcharge is at most 999 999 999 999")
        @Digits(integer = 12, fraction = 0, message = "surcharge is whole VND")
        BigDecimal surcharge
) {

    /** A change of a DRAFT order's address: no consent, no surcharge. */
    public ShippingAddressChangeRequest(UUID shippingAddressId) {
        this(shippingAddressId, null, null, null, null);
    }
}
