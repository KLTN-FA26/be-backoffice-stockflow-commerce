package com.stockflow.product.internal.controller;

import com.stockflow.product.internal.service.PublicPrintFacts;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** The storefront's print facts: what can be printed, how many colours, and the method's own minimum and lead time. */
@Schema(name = "PublicPrintFacts")
record PublicPrintFactsResponse(List<ProductType> productTypes, List<Method> methods) {

    record ProductType(String code, String name,
                       @Schema(description = "CUP, BAG, BOX, ... - the kind of surface printed") String shape) { }

    record Offer(@Schema(description = "A productTypes[].code") String productTypeCode,
                 @Schema(description = "ONE_SIDE, TWO_SIDES or FULL_WRAP") String layout,
                 @Schema(description = "Most colours on this type in this layout") int maxColours) { }

    record Method(String code, String name,
                  @Schema(description = "The short note shown to customers, or null", nullable = true) String customerNote,
                  @Schema(description = "Most colours the method prints at all") int maxColours,
                  @Schema(description = "Whether it can print white ink") boolean whiteInk,
                  @Schema(description = "The minimum order the method declares, in units; null when it declares none",
                          nullable = true) Integer minOrderQuantity,
                  @Schema(description = "The standard lead time the method declares, in days; null when none",
                          nullable = true) Integer leadTimeDays,
                  @Schema(description = "The product types and layouts it prints, active types only") List<Offer> offers) { }

    static PublicPrintFactsResponse of(PublicPrintFacts.Facts facts) {
        return new PublicPrintFactsResponse(
                facts.productTypes().stream().map(t -> new ProductType(t.code(), t.name(), t.shape())).toList(),
                facts.methods().stream().map(m -> new Method(m.code(), m.name(), m.customerNote(), m.maxColours(),
                        m.whiteInk(), m.minOrderQuantity(), m.leadTimeDays(), m.offers().stream()
                        .map(o -> new Offer(o.productTypeCode(), o.layout().name(), o.maxColours())).toList()))
                        .toList());
    }
}
