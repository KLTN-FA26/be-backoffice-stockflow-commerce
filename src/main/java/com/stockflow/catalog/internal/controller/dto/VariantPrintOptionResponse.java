package com.stockflow.catalog.internal.controller.dto;

import com.stockflow.product.api.PrintOption;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * One way a variant may be printed, as a guest reads it on the variant's page. The rule's technical values, its ids and
 * its fingerprint stay with the studio's {@code customization}, which needs a sign-in.
 */
public record VariantPrintOptionResponse(
        String methodCode,
        String methodName,
        @Schema(description = "The method's short note for customers, or null", nullable = true) String customerNote,
        @Schema(description = "ONE_SIDE, TWO_SIDES or FULL_WRAP") String printLayout,
        @Schema(description = "Most colours one design may use on this variant in this layout") int maxColours,
        @Schema(description = "The method's minimum order, in pieces; null when it declares none", nullable = true)
        Integer minOrderQuantity,
        @Schema(description = "The method's lead time, in working days; null when it declares none", nullable = true)
        Integer leadTimeDays) {

    public static VariantPrintOptionResponse of(PrintOption option) {
        return new VariantPrintOptionResponse(option.methodCode(), option.methodName(), option.customerNote(),
                option.printLayout(), option.maxColours(), option.minOrderQuantity(), option.leadTimeDays());
    }
}
