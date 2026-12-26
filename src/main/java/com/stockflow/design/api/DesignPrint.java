package com.stockflow.design.api;

import com.stockflow.product.api.BoxModel;

import java.util.List;

/**
 * What an approved design is printed with, as its snapshot froze it (design-3d-print plan §5.2, §5.3, §10.1 V8): the
 * descriptive facts a quote, an order, a production order and its slip show beside the SKU. Never a price: the colour
 * count tells Sales why a price was raised and the coordinator what to tell Accounting, nothing computes from it.
 *
 * @param methodCode      the print method the design was approved for ({@code design_snapshot.print_method_code})
 * @param methodName      that method's display name now; the code when the method is gone from the catalogue
 * @param layout          {@code ONE_SIDE}, {@code TWO_SIDES} or {@code FULL_WRAP}
 * @param colourCount     the colours the Production Coordinator confirmed at approval - not the machine count the
 *                        customer's technical spec prints (V8)
 * @param plateCount      the plates or screens those colours take, white and underbase included
 * @param overLimitReason why a design over the method's colour limit was approved anyway; null within the limit
 * @param inks            the inks of the approved layout ({@code print.inks}), in its order; empty for a layout drawn
 *                        before inks were declared, and for a snapshot with no layout
 * @param minOrderQuantity the method's default minimum order quantity in pieces now, like {@code methodName} not
 *                         frozen: a term of the method, not of the design. Null when the method declares none or is
 *                         gone. Shown and flagged, never priced or enforced
 * @param leadTimeDays     the method's default lead time in working days now; null when not declared
 * @param modelKind        the kind of product the design was approved on ({@code parametric-box}), from the template
 *                         its snapshot froze: which faces a layout prints depends on it. Null for a snapshot with no
 *                         template
 */
public record DesignPrint(String methodCode, String methodName, String layout, int colourCount, int plateCount,
                          String overLimitReason, List<Ink> inks, Integer minOrderQuantity, Integer leadTimeDays,
                          String modelKind) {

    public DesignPrint {
        inks = inks == null ? List.of() : List.copyOf(inks);
    }

    /** The print of a design whose method declares neither figure, on a product of a kind not said. */
    public DesignPrint(String methodCode, String methodName, String layout, int colourCount, int plateCount,
                       String overLimitReason, List<Ink> inks) {
        this(methodCode, methodName, layout, colourCount, plateCount, overLimitReason, inks, null, null, null);
    }

    /** The bundle key of the layout's words on a paper: {@link #layoutKey(String, String)} of this design. */
    public String layoutKey() {
        return layoutKey(modelKind, layout);
    }

    /**
     * The bundle key of a layout's words on a paper. A box's layouts are named by the faces they print: "one side"
     * would not tell the workshop that it is the lid, nor "full wrap" that the lid and the base are printed too.
     */
    public static String layoutKey(String modelKind, String layout) {
        return "print.layout." + (BoxModel.KIND.equals(modelKind) ? "box." : "") + layout;
    }

    /**
     * One ink of the approved layout, as the customer declared it.
     *
     * @param hex     {@code #RRGGBB}
     * @param name    what the customer called it, or null
     * @param ref     a reference such as a Pantone code, or null
     * @param white   a white ink (counted by the method's white rule, not as a colour)
     * @param spot    a spot ink rather than a process build
     * @param special a metallic or fluorescent ink the coordinator reviews
     */
    public record Ink(String hex, String name, String ref, boolean white, boolean spot, boolean special) {

        /** The ink as one phrase on a paper: its name, hex and reference, whichever it has ("Red #D82C35 PMS 186 C"). */
        public String phrase() {
            StringBuilder phrase = new StringBuilder();
            if (name != null) {
                phrase.append(name).append(' ');
            }
            phrase.append(hex);
            if (ref != null) {
                phrase.append(' ').append(ref);
            }
            return phrase.toString();
        }
    }
}
