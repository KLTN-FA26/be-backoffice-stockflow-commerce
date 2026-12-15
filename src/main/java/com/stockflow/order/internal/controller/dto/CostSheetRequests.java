package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * What the Accountant and the Sales Manager send to the cost sheets and the margin policy (ADR-0021; THIET-KE k.1,
 * k.1b). Only presence is checked here: the bounds of a cost, a break and a pair are the domain's
 * ({@code CostSheet}, {@code MarginPair}, {@code PricingPolicy}), which answer with the codes of the cost flow
 * ({@code COST_SHEET_BREAKS_INVALID}, {@code MARGIN_POLICY_INVALID}, ...), and the tables' a third time.
 */
public final class CostSheetRequests {

    private CostSheetRequests() {
    }

    @Schema(name = "CostBreakRequest", description = "From this many cartons, the cost of one unit")
    public record Break(
            @Schema(description = "Cartons, 1..1000000") Integer minCartons,
            @Schema(description = "VND per unit, whole dong, above 0") BigDecimal unitCost) {
    }

    @Schema(name = "CostSheetCreateRequest", description = "A new cost sheet for a customer SKU; it supersedes the one "
            + "in force")
    public record Enter(
            @Schema(description = "The customer SKU") @NotBlank(message = "sku is required") String sku,
            @Schema(description = "First Vietnam day; today when absent, never after today", nullable = true)
            LocalDate validFrom,
            @Schema(description = "Last Vietnam day; the first plus the policy's validity days when absent",
                    nullable = true) LocalDate validUntil,
            @Schema(description = "1 to 10 breaks, each at a different carton count")
            @NotNull(message = "breaks is required")
            List<@NotNull(message = "breaks has an empty entry") @Valid Break> breaks,
            @Schema(description = "The sheet copied into the form, if any", nullable = true) UUID sourceSheetId,
            @Schema(description = "A note kept with the sheet", nullable = true) @Size(max = 500) String note) {
    }

    @Schema(name = "MarginPairOfBreakRequest", description = "A SKU band's own pair for one break of its sheet")
    public record BreakPair(
            @Schema(description = "The break's carton count") Integer minCartons,
            @Schema(description = "Minimum markup on cost, percent") BigDecimal min,
            @Schema(description = "Target markup on cost, percent") BigDecimal target) {
    }

    @Schema(name = "MarginPolicyDefaultUpdateRequest", description = "Layer (a): the company's pair and the settings "
            + "of the cost flow, with the version read")
    public record DefaultUpdate(
            @NotNull(message = "version is required") Long version,
            @NotNull(message = "minMarkupPercent is required") BigDecimal minMarkupPercent,
            @NotNull(message = "targetMarkupPercent is required") BigDecimal targetMarkupPercent,
            @Schema(description = "1, 10, 50, 100, 500 or 1000 VND")
            @NotNull(message = "suggestedPriceStep is required") Integer suggestedPriceStep,
            @Schema(description = "1..365") @NotNull(message = "costValidityDays is required") Integer costValidityDays,
            @Schema(description = "1..60") @NotNull(message = "costExpiryNoticeDays is required")
            Integer costExpiryNoticeDays,
            @Schema(description = "The hour of the Sales Manager's digest", type = "string", example = "08:00")
            @NotNull(message = "costDigestTime is required") LocalTime costDigestTime,
            @Schema(description = "Working hours, 1..240") @NotNull(message = "costRequestDueHours is required")
            Integer costRequestDueHours,
            @Schema(description = "Working hours, 1..240") @NotNull(message = "priceReviewDueHours is required")
            Integer priceReviewDueHours,
            @Schema(nullable = true) @Size(max = 500) String note) {
    }

    @Schema(name = "MarginPolicyProductTypeRequest", description = "Layer (b): a print product type's pair; without a "
            + "version it is the type's first")
    public record ProductTypePair(
            @Schema(nullable = true) Long version,
            BigDecimal minMarkupPercent,
            BigDecimal targetMarkupPercent,
            @Schema(nullable = true) @Size(max = 500) String note) {
    }

    @Schema(name = "MarginOverrideRequest", description = "Layer (c): a band on a cost sheet in force, with a reason; "
            + "without a version it is the sheet's first. With keptFromOverrideId the band of the sheet it replaced is "
            + "copied and the pairs are not read")
    public record Override(
            @Schema(nullable = true) Long version,
            @Schema(nullable = true) BigDecimal minMarkupPercent,
            @Schema(nullable = true) BigDecimal targetMarkupPercent,
            @Schema(nullable = true) List<BreakPair> breaks,
            @Schema(description = "Why the SKU has a band of its own") String reason,
            @Schema(nullable = true) UUID keptFromOverrideId) {
    }

    @Schema(name = "MarginImpactRequest", description = "An unsaved change of one layer to measure against the drafts")
    public record Impact(
            @Schema(description = "DEFAULT, PRODUCT_TYPE or SKU") @NotBlank(message = "layer is required") String layer,
            @Schema(description = "The print product type (PRODUCT_TYPE) or the cost sheet (SKU)", nullable = true)
            UUID key,
            BigDecimal minMarkupPercent,
            BigDecimal targetMarkupPercent,
            @Schema(nullable = true) List<BreakPair> breaks,
            @Schema(nullable = true) Integer suggestedPriceStep) {
    }
}
