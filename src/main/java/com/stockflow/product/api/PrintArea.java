package com.stockflow.product.api;

/**
 * One printable surface of a customization template, in millimetres on the flat template: where the customer's artwork
 * may sit. No bleed and no safe margin - the printer adds what the press needs (kltn-docs 01 §4.10, owner decision
 * 2026-12-01).
 *
 * @param code         {@code BODY} (a cup's wall); {@code FRONT}, {@code BACK}, {@code LEFT}, {@code RIGHT} (a bag);
 *                     the same four with {@code TOP}, the lid, and {@code BOTTOM}, the base (a box)
 * @param name         what the customer is shown
 * @param xMm          left of the area's flat bounding box
 * @param yMm          top of the area's flat bounding box
 * @param widthMm      width of the area's flat bounding box: a bag side's or a box face's width, a straight cup
 *                     wall's circumference, a conical wall's unrolled band
 * @param heightMm     height of the area's flat bounding box
 * @param shape        the flat outline of the area
 * @param meshPart     the part of the 3D model this area is wrapped on
 */
public record PrintArea(String code, String name, double xMm, double yMm, double widthMm, double heightMm,
                        PrintAreaShape shape, String meshPart) {
}
