package com.stockflow.product.internal.controller;

import com.stockflow.product.internal.service.PublicPrintFacts;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;

/**
 * The storefront's print facts: what can be printed, how many colours, the method's own minimum and lead time, and
 * the print areas in millimetres as the system stores them (a cell's frame, real templates' areas).
 */
@Schema(name = "PublicPrintFacts")
record PublicPrintFactsResponse(List<ProductType> productTypes, List<Method> methods) {

    record Area(@Schema(description = "BODY (a cup's wall); FRONT, BACK, LEFT or RIGHT (a bag); those four, TOP and "
                        + "BOTTOM (a box)") String code,
                String name,
                @Schema(description = "Width of the area's flat bounding box, mm") BigDecimal widthMm,
                @Schema(description = "Height of the area's flat bounding box, mm") BigDecimal heightMm,
                @Schema(description = "rect, or annular-sector (a tapered cup wall unrolled)", nullable = true)
                String shape) { }

    record Template(@Schema(description = "The template's name as customers see it") String name,
                    @Schema(description = "Its variant's name: the size as sold") String variantName,
                    List<Area> printAreas) { }

    record ProductType(String code, String name,
                       @Schema(description = "CUP, BAG, BOX, ... - the kind of surface printed") String shape,
                       @Schema(description = "Up to four real published templates of this type with their print "
                               + "areas; empty when none is published") List<Template> templates) { }

    record Offer(@Schema(description = "A productTypes[].code") String productTypeCode,
                 @Schema(description = "ONE_SIDE, TWO_SIDES or FULL_WRAP") String layout,
                 @Schema(description = "Most colours on this type in this layout") int maxColours,
                 @Schema(description = "Width of each frame, mm; null when the layout has no frame (all round, a bag, "
                         + "a box)", nullable = true) BigDecimal frameWidthMm,
                 @Schema(description = "Height of the frame, mm; null when it is as tall as the template's printable "
                         + "band, or there is no frame", nullable = true) BigDecimal frameHeightMm) { }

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
                facts.productTypes().stream().map(t -> new ProductType(t.code(), t.name(), t.shape(),
                        t.templates().stream().map(PublicPrintFactsResponse::template).toList())).toList(),
                facts.methods().stream().map(m -> new Method(m.code(), m.name(), m.customerNote(), m.maxColours(),
                        m.whiteInk(), m.minOrderQuantity(), m.leadTimeDays(), m.offers().stream()
                        .map(o -> new Offer(o.productTypeCode(), o.layout().name(), o.maxColours(), o.frameWidthMm(),
                                o.frameHeightMm())).toList()))
                        .toList());
    }

    private static Template template(PublicPrintFacts.Template t) {
        return new Template(t.name(), t.variantName(), t.printAreas().stream()
                .map(a -> new Area(a.code(), a.name(), a.widthMm(), a.heightMm(), a.shape())).toList());
    }
}
