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
            BigDecimal cartonPrice) {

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
            @Digits(integer = 15, fraction = 0, message = "amount is whole VND") BigDecimal amount) {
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
            @Schema(description = "VC-9: the ACTIVE warehouse the goods are expected to leave from, for the route the "
                    + "shipping is priced on. Required to send")
            UUID originWarehouseId) {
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
            @Schema(description = "VC-9: the ACTIVE warehouse the goods are expected to leave from, for the route the "
                    + "shipping is priced on. Required to send")
            UUID originWarehouseId) {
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

    /** 14 BR-10: approving a quote's prices, with an optional note for Sales. */
    public record PriceApproval(@NotNull(message = "version is required") Long version,
                                @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** 14 BR-10: rejecting a quote's prices says why. */
    public record PriceRejection(@NotNull(message = "version is required") Long version,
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
