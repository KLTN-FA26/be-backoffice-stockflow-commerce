package com.stockflow.order.internal.controller.dto;

import com.stockflow.common.validation.ValidSku;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request bodies of the quote endpoints (SCRUM-448). Every change carries the version the caller read. */
public final class QuoteRequests {

    private QuoteRequests() {
    }

    @Schema(description = "4B-3: a fee line - PLATE_FEE for a SKU on the quote produced for the first time; whole VND, "
            + "a plate fee may be left without its amount for now. No SHIPPING_FEE: the unit cost carries the freight "
            + "(quote rework 18/12)")
    public record Fee(
            @NotNull(message = "kind is required") com.stockflow.order.api.FeeKind kind,
            @Schema(description = "The SKU the plate fee is for") @ValidSku String sku,
            @DecimalMin(value = "0", message = "amount is not negative")
            @Digits(integer = 15, fraction = 0, message = "amount is whole VND") BigDecimal amount,
            @Schema(description = "Pricing plan 2026-12-03 section 3: PLATE_FEE only - the plate fee's own VAT percent "
                    + "(0 up to 100, two decimals). Omitted: the STANDARD rate of the quote's delivery day (its last batch). An omitted amount starts "
                    + "from the plates' cost when the fee is required (B2.5), and follows it while left so",
                    example = "10")
            @DecimalMin(value = "0", message = "taxRate is not negative")
            @DecimalMax(value = "100", inclusive = false, message = "taxRate is under 100")
            @Digits(integer = 3, fraction = 2, message = "taxRate has at most two decimals") BigDecimal taxRate) {

        public Fee(com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount) {
            this(kind, sku, amount, null);
        }
    }

    @Schema(description = "HOP-DONG-API 6.2: one line of a quote drawn from a pricing request, priced. Its SKU, "
            + "cartons and batches are the request's")
    public record PricedLine(
            @Schema(description = "The quote line, or the pricing request line it prices")
            @NotNull(message = "lineId is required") UUID lineId,
            @Schema(description = "VND per carton, whole, divisible by the carton's pieces (else 400 "
                    + "QUOTE_CARTON_PRICE_NOT_DIVISIBLE)")
            @NotNull(message = "cartonPrice is required")
            @DecimalMin(value = "1", message = "cartonPrice is at least 1")
            @Digits(integer = 15, fraction = 0, message = "cartonPrice is whole VND") BigDecimal cartonPrice,
            @Schema(description = "\"Phụ phí\" per carton, 0 to 10 000 000; omitted for none")
            @DecimalMin(value = "0", message = "cartonSurchargePerCarton is not negative")
            @DecimalMax(value = "10000000", message = "cartonSurchargePerCarton is at most 10 000 000")
            @Digits(integer = 8, fraction = 0, message = "cartonSurchargePerCarton is whole VND")
            BigDecimal cartonSurchargePerCarton,
            @Schema(description = "Required with a surcharge")
            @Size(max = 200, message = "cartonSurchargeReason is at most 200 characters") String cartonSurchargeReason) {
    }

    @Schema(description = "HOP-DONG-API 6.2: the prices of a DRAFT quote drawn from a pricing request; lines, cartons, "
            + "batches, address and project are the request's (422 QUOTE_LINE_FROM_PRICING_REQUEST for a line not of "
            + "it, or left out)")
    public record Edit(
            @NotNull(message = "version is required") Long version,
            @NotNull(message = "validUntil is required") Instant validUntil,
            @Size(max = 2000, message = "terms are at most 2000 characters") String terms,
            @NotEmpty(message = "a quote needs at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid PricedLine> lines,
            @Schema(description = "PLATE_FEE lines only: the plate fee of a SKU produced for the first time")
            @Size(max = 50, message = "at most 50 fee lines")
            List<@Valid Fee> fees,
            @Schema(description = "Flow audit 2026-12-03 §6: on a supplementary quote only, the order lines it "
                    + "removes (QUOTE_SUPPLEMENT_LINE_INVALID when one is also a line, or is not the order's)")
            @Size(max = 50, message = "at most 50 removed lines")
            List<@NotNull(message = "a removed order line is required") UUID> removedOrderLineIds) {
    }

    @Schema(description = "HOP-DONG-API 6.1: draw the quote from a COSTED pricing request")
    public record Draw(@Schema(description = "Omit for 14 days from now") Instant validUntil) {
    }

    @Schema(description = "HOP-DONG-API 6.3: take a DRAFT quote onto a newer COSTED revision of its pricing request")
    public record Rebase(@NotNull(message = "version is required") Long version,
                         @NotNull(message = "pricingRequestId is required") UUID pricingRequestId) {
    }

    @Schema(description = "Flow audit 2026-12-03 §6.2: open the supplementary quote of the order a quote became; "
            + "idempotent on requestId")
    public record SupplementOpening(@NotNull(message = "requestId is required") UUID requestId,
                                    @Schema(description = "Omit for 14 days from now") Instant validUntil,
                                    @Schema(description = "Quote rework 18/12 (D16): the COSTED SUPPLEMENT pricing "
                                            + "request of the base quote's order (422 PRICING_REQUEST_SOURCE_INVALID "
                                            + "otherwise)")
                                    @NotNull(message = "pricingRequestId is required") UUID pricingRequestId) {
    }

    public record Version(@NotNull(message = "version is required") Long version) {
    }

    public record AcceptedLine(@NotNull(message = "lineId is required") UUID lineId,
                               @Min(value = 1, message = "cartons must be at least 1") int cartons) {
    }

    @Schema(description = "Accept the quote as sent. VC-16: the cartons are Sales'; a line named at other cartons than "
            + "offered is refused (409 QUOTE_ACCEPTANCE_CARTONS_FIXED) - ask for changes instead. lines may be omitted")
    public record Acceptance(@NotNull(message = "version is required") Long version,
                             @Size(max = 50, message = "at most 50 lines") List<@Valid AcceptedLine> lines) {
    }

    public record Feedback(@NotNull(message = "version is required") Long version,
                           @NotBlank(message = "feedback is required")
                           @Size(max = 2000, message = "feedback is at most 2000 characters") String feedback) {
    }

    /**
     * B2.3 (KE-HOACH 3.8): approving a quote's prices, which are measured again against the costs of the approval's
     * moment (owner decision D1, 16/12). {@code note} is required when a price is below cost then; {@code noteToSales}
     * shows it to Sales. Approving is for this quote alone: no price ever becomes a SKU's band from it (D2).
     */
    public record PriceApproval(@NotNull(message = "version is required") Long version,
                                @Size(max = 500, message = "note is at most 500 characters") String note,
                                Boolean noteToSales) {

        /** Approving with an optional note Sales do not read. */
        public PriceApproval(Long version, String note) {
            this(version, note, null);
        }
    }

    /** 14 BR-10: rejecting a quote's prices says why. */
    public record PriceRejection(@NotNull(message = "version is required") Long version,
                                 @NotBlank(message = "reason is required")
                                 @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    /** Flow audit 2026-12-03 §4.4: why Sales decline a customer's merge ask; the customer reads it. */
    @Schema(description = "Flow audit 2026-12-03 §4.4: why Sales decline the customer's merge ask; the customer reads "
            + "it")
    public record MergeDecline(@NotBlank(message = "reason is required")
                               @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    @Schema(description = "Flow audit 2026-12-03 §5: Sales take a SENT quote back to revise it; the reason is shown to "
            + "the customer")
    public record Withdrawal(@NotNull(message = "version is required") Long version,
                             @NotBlank(message = "reason is required")
                             @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    public record Cancellation(@NotNull(message = "version is required") Long version,
                               @NotBlank(message = "reason is required")
                               @Size(max = 500, message = "reason is at most 500 characters") String reason) {
    }

    @Schema(description = "VC-8: the order goes to the delivery address on the quote - shippingAddressId absent, or "
            + "that address (409 QUOTE_DELIVERY_ADDRESS_FIXED otherwise). A quote sent before it had an address needs "
            + "shippingAddressId (422 QUOTE_CONVERSION_ADDRESS_REQUIRED): no default address is taken. billingAddressId: "
            + "chosen, else the default BILLING address, else the shipping address")
    public record Conversion(@NotNull(message = "version is required") Long version,
                             UUID shippingAddressId, UUID billingAddressId) {
    }
}
