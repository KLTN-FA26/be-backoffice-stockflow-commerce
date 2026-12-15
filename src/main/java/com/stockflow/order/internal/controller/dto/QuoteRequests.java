package com.stockflow.order.internal.controller.dto;

import com.stockflow.common.validation.ValidSku;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Request bodies of the quote endpoints (SCRUM-448). Every change carries the version the caller read. */
public final class QuoteRequests {

    private QuoteRequests() {
    }

    @Schema(description = "A price break: from minQuantity cartons up, unitPrice VND per piece (whole dong)")
    public record Tier(
            @Min(value = 1, message = "minQuantity must be at least 1") int minQuantity,
            @NotNull(message = "unitPrice is required") @DecimalMin(value = "1", message = "unitPrice must be positive")
            @Digits(integer = 15, fraction = 0, message = "unitPrice is whole VND") BigDecimal unitPrice) {
    }

    @Schema(description = "Cartons of one of the customer's own SKUs (kltn-docs 14 BR-04, BR-08)")
    public record Line(
            @Schema(example = "LY12OZ-0312345678-01") @NotBlank(message = "sku is required") @ValidSku String sku,
            @Min(value = 1, message = "cartons must be at least 1") int cartons,
            @Schema(description = "Omit to start from the customer's own price for the SKU (13 BR-05)")
            @Size(max = 20, message = "at most 20 tiers")
            List<@Valid Tier> tiers,
            @Schema(description = "VC-10: the cartons in each planned delivery batch, one figure per batch, adding up "
                    + "to cartons; omit for the even split")
            @Size(min = 1, max = 20, message = "batchCartons has 1 to 20 figures")
            List<@NotNull(message = "a batch figure is required") @Min(value = 0, message = "a batch figure is not "
                    + "negative") Integer> batchCartons,
            @Schema(description = "VC-2: the shipping surcharge per carton, whole VND 0..10 000 000; required on every "
                    + "line to send. The SHIPPING_FEE line is the sum of surcharge x cartons")
            @DecimalMin(value = "0", message = "shippingSurchargePerCarton is not negative")
            @DecimalMax(value = "10000000", message = "shippingSurchargePerCarton is at most 10 000 000")
            @Digits(integer = 8, fraction = 0, message = "shippingSurchargePerCarton is whole VND")
            BigDecimal shippingSurchargePerCarton,
            @Schema(description = "F3: the price of one carton, whole VND - sent instead of tiers. Stored as one tier "
                    + "from the line's cartons at cartonPrice / unitsPerCarton per piece; a price that does not divide "
                    + "is refused (400 QUOTE_CARTON_PRICE_NOT_DIVISIBLE, the two nearest that do in details.lines)")
            @DecimalMin(value = "1", message = "cartonPrice must be positive")
            @Digits(integer = 15, fraction = 0, message = "cartonPrice is whole VND")
            BigDecimal cartonPrice,
            @Schema(description = "Flow audit 2026-12-03 §6: on a supplementary quote only, the order line this line "
                    + "changes; omitted on a line the supplement adds. A line of a supplement not sent stays as the "
                    + "order has it (KEEP)")
            UUID amendsOrderLineId,
            @Schema(description = "Pricing plan 2026-12-03 section 4: a surcharge per carton (whole VND, 1..10 000 000) "
                    + "the customer pays on this line, e.g. for a small run; with cartonSurchargeReason, which the "
                    + "customer reads. No approval. The system adds a CARTON_SURCHARGE fee line per SKU = surcharge x "
                    + "cartons, at the line's VAT rate; omit both for none. On a supplementary quote's line that "
                    + "changes an order line, omitted keeps the surcharge agreed and 0 removes it; 0 is refused "
                    + "anywhere else")
            @DecimalMin(value = "0", message = "cartonSurchargePerCarton is not negative")
            @DecimalMax(value = "10000000", message = "cartonSurchargePerCarton is at most 10 000 000")
            @Digits(integer = 8, fraction = 0, message = "cartonSurchargePerCarton is whole VND")
            BigDecimal cartonSurchargePerCarton,
            @Schema(description = "Pricing plan section 4: why the surcharge, shown to the customer; required with "
                    + "cartonSurchargePerCarton", example = "Small run: under 20 cartons")
            @Size(max = 200, message = "cartonSurchargeReason is at most 200 characters")
            String cartonSurchargeReason) {

        /** A line without a carton surcharge. */
        public Line(String sku, int cartons, List<Tier> tiers, List<Integer> batchCartons,
                    BigDecimal shippingSurchargePerCarton, BigDecimal cartonPrice, UUID amendsOrderLineId) {
            this(sku, cartons, tiers, batchCartons, shippingSurchargePerCarton, cartonPrice, amendsOrderLineId, null,
                    null);
        }

        /** A line of a quote that is not a supplement. */
        public Line(String sku, int cartons, List<Tier> tiers, List<Integer> batchCartons,
                    BigDecimal shippingSurchargePerCarton, BigDecimal cartonPrice) {
            this(sku, cartons, tiers, batchCartons, shippingSurchargePerCarton, cartonPrice, null);
        }

        /** A line without its shipping (an even split, no surcharge). */
        public Line(String sku, int cartons, List<Tier> tiers) {
            this(sku, cartons, tiers, null, null, null);
        }

        /** A line priced by tiers (before F3). */
        public Line(String sku, int cartons, List<Tier> tiers, List<Integer> batchCartons,
                    BigDecimal shippingSurchargePerCarton) {
            this(sku, cartons, tiers, batchCartons, shippingSurchargePerCarton, null);
        }
    }

    @Schema(description = "4B-3: a fee line - PLATE_FEE for a SKU on the quote produced for the first time, or "
            + "SHIPPING_FEE; whole VND, a plate fee may be left without its amount for now. A SHIPPING_FEE is refused "
            + "(400 QUOTE_SHIPPING_FEE_DERIVED) once a line carries shippingSurchargePerCarton: the fee is then theirs")
    public record Fee(
            @NotNull(message = "kind is required") com.stockflow.order.api.FeeKind kind,
            @Schema(description = "PLATE_FEE: the SKU it is for; empty for SHIPPING_FEE") @ValidSku String sku,
            @DecimalMin(value = "0", message = "amount is not negative")
            @Digits(integer = 15, fraction = 0, message = "amount is whole VND") BigDecimal amount,
            @Schema(description = "Pricing plan 2026-12-03 section 3: PLATE_FEE only - the plate fee's own VAT percent "
                    + "(0 up to 100, two decimals). Omitted: the default plate fee's own rate, else the SKU's product "
                    + "class rate. An omitted amount starts from the default plate fee of the SKU's product",
                    example = "10")
            @DecimalMin(value = "0", message = "taxRate is not negative")
            @DecimalMax(value = "100", inclusive = false, message = "taxRate is under 100")
            @Digits(integer = 3, fraction = 2, message = "taxRate has at most two decimals") BigDecimal taxRate) {

        public Fee(com.stockflow.order.api.FeeKind kind, String sku, BigDecimal amount) {
            this(kind, sku, amount, null);
        }
    }

    public record Create(
            @NotNull(message = "requestId is required") UUID requestId,
            @NotNull(message = "customerId is required") UUID customerId,
            @NotNull(message = "validUntil is required") Instant validUntil,
            @Size(max = 2000, message = "terms are at most 2000 characters") String terms,
            @Schema(description = "SCRUM-502: the date the customer asks to receive the goods, not in the past; "
                    + "optional. It is copied onto the print lines of the order this quote becomes")
            LocalDate requestedDeliveryDate,
            @NotEmpty(message = "a quote needs at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid Line> lines,
            @Schema(description = "4B-3: fee lines. A plate fee (PLATE_FEE, its sku, amount) prices the one the system adds "
                    + "for a SKU produced for the first time; one SHIPPING_FEE with its amount, if the customer pays it")
            @Size(max = 51, message = "at most 51 fee lines")
            List<@Valid Fee> fees,
            @Schema(description = "QF: in how many deliveries the goods are expected to go, 1 to 20; optional. Advice for "
                    + "the contract's schedule, which may differ")
            @Min(value = 1, message = "plannedDeliveryBatches is 1 to 20")
            @Max(value = 20, message = "plannedDeliveryBatches is 1 to 20")
            Integer plannedDeliveryBatches,
            @Schema(description = "QF: the province the goods are expected to go to, its code; with deliveryProvinceName, "
                    + "both or neither")
            @Size(max = 20, message = "deliveryProvinceCode is at most 20 characters")
            String deliveryProvinceCode,
            @Schema(description = "QF: the name of deliveryProvinceCode")
            @Size(max = 120, message = "deliveryProvinceName is at most 120 characters")
            String deliveryProvinceName,
            @Schema(description = "VC-7: one of the customer's SHIPPING addresses (recipient, phone and ward required), "
                    + "snapshotted on the quote; the province is then the address's. Required to send")
            UUID deliveryAddressId,
            @Schema(description = "VC-9: the ACTIVE warehouse the goods are expected to leave from: the route the "
                    + "shipping is priced on, and the warehouse the order ships from - chosen for it when it is "
                    + "confirmed, unless Sales change it then (owner decision 2026-12-06). Required to send")
            UUID originWarehouseId,
            @Schema(description = "Flow audit 2026-12-03 §2: the customer's design project the quote is drawn up for; "
                    + "every line's SKU must be of a design in it (409 QUOTE_LINE_OUTSIDE_PROJECT). Required on "
                    + "POST (400 QUOTE_PROJECT_REQUIRED); on PUT only to bind a project to a legacy draft that has "
                    + "none (another than the quote's: 409 QUOTE_PROJECT_FIXED), omitted keeps the quote's")
            UUID projectId) {
    }

    public record Edit(
            @NotNull(message = "version is required") Long version,
            @NotNull(message = "validUntil is required") Instant validUntil,
            @Size(max = 2000, message = "terms are at most 2000 characters") String terms,
            @Schema(description = "SCRUM-502: the date the customer asks to receive the goods, not in the past; "
                    + "optional. It is copied onto the print lines of the order this quote becomes")
            LocalDate requestedDeliveryDate,
            @NotEmpty(message = "a quote needs at least one line") @Size(max = 50, message = "at most 50 lines")
            List<@Valid Line> lines,
            @Schema(description = "4B-3: fee lines. A plate fee (PLATE_FEE, its sku, amount) prices the one the system adds "
                    + "for a SKU produced for the first time; one SHIPPING_FEE with its amount, if the customer pays it")
            @Size(max = 51, message = "at most 51 fee lines")
            List<@Valid Fee> fees,
            @Schema(description = "QF: in how many deliveries the goods are expected to go, 1 to 20; optional. Advice for "
                    + "the contract's schedule, which may differ")
            @Min(value = 1, message = "plannedDeliveryBatches is 1 to 20")
            @Max(value = 20, message = "plannedDeliveryBatches is 1 to 20")
            Integer plannedDeliveryBatches,
            @Schema(description = "QF: the province the goods are expected to go to, its code; with deliveryProvinceName, "
                    + "both or neither")
            @Size(max = 20, message = "deliveryProvinceCode is at most 20 characters")
            String deliveryProvinceCode,
            @Schema(description = "QF: the name of deliveryProvinceCode")
            @Size(max = 120, message = "deliveryProvinceName is at most 120 characters")
            String deliveryProvinceName,
            @Schema(description = "VC-7: one of the customer's SHIPPING addresses (recipient, phone and ward required), "
                    + "snapshotted on the quote; the province is then the address's. Required to send")
            UUID deliveryAddressId,
            @Schema(description = "VC-9: the ACTIVE warehouse the goods are expected to leave from: the route the "
                    + "shipping is priced on, and the warehouse the order ships from - chosen for it when it is "
                    + "confirmed, unless Sales change it then (owner decision 2026-12-06). Required to send")
            UUID originWarehouseId,
            @Schema(description = "Flow audit 2026-12-03 §2: the customer's design project the quote is drawn up for; "
                    + "every line's SKU must be of a design in it (409 QUOTE_LINE_OUTSIDE_PROJECT). Required on "
                    + "POST (400 QUOTE_PROJECT_REQUIRED); on PUT only to bind a project to a legacy draft that has "
                    + "none (another than the quote's: 409 QUOTE_PROJECT_FIXED), omitted keeps the quote's")
            UUID projectId,
            @Schema(description = "Flow audit 2026-12-03 §6: on a supplementary quote only, the order lines it "
                    + "removes (QUOTE_SUPPLEMENT_LINE_INVALID when one is also a line, or is not the order's)")
            @Size(max = 50, message = "at most 50 removed lines")
            List<@NotNull(message = "a removed order line is required") UUID> removedOrderLineIds) {
    }

    @Schema(description = "Flow audit 2026-12-03 §6.2: open the supplementary quote of the order a quote became; "
            + "idempotent on requestId")
    public record SupplementOpening(@NotNull(message = "requestId is required") UUID requestId,
                                    @Schema(description = "Omit for 14 days from now") Instant validUntil) {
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
     * B2.3 (KE-HOACH 3.8, 3.10 c): approving a quote's prices. {@code note} is required when a price is below cost or
     * {@code setSkuBand} is given; {@code noteToSales} shows it to Sales; {@code setSkuBand} keeps the approved prices as
     * the SKUs' bands, with the target typed (null keeps each break's).
     */
    public record PriceApproval(@NotNull(message = "version is required") Long version,
                                @Size(max = 500, message = "note is at most 500 characters") String note,
                                Boolean noteToSales, @Valid SetSkuBand setSkuBand) {

        /** Approving with an optional note Sales do not read. */
        public PriceApproval(Long version, String note) {
            this(version, note, null, null);
        }
    }

    /** B2.3: the target markup the SKU's band is given; null keeps each break's. */
    public record SetSkuBand(@DecimalMin(value = "0", message = "targetMarkupPercent is at least 0")
                             @DecimalMax(value = "1000", message = "targetMarkupPercent is at most 1000")
                             @Digits(integer = 4, fraction = 2,
                                     message = "targetMarkupPercent has at most two decimals")
                             BigDecimal targetMarkupPercent) {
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
