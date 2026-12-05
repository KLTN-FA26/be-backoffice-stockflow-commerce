package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The cartons of a delivery paper grouped by <b>carton type</b> (kltn-docs 09 BR-37/38/39, WF04 document set
 * 05/12/2026): a SKU has one carton specification - the pieces in a whole carton, its size, its gross weight - so the
 * type is the SKU, and the handover record, the delivery note and the stock-issue voucher each write one row per type
 * with its number of cartons, pieces, weight and volume instead of one row per carton. A part carton does not exist
 * (08 B24, 03 BR-13), so every carton of a type holds the same pieces; should data ever disagree, the cartons that
 * differ are a type of their own rather than being averaged away.
 *
 * <p>Weights and volumes are rounded once per row (kg to two decimals, m³ to three) and the totals add the rounded
 * rows, so the figures printed in a column always add up to the figure printed under it. A carton with no weight or
 * no size recorded gives its row no weight or no volume - nothing is invented - and a total over such a row is not
 * printed either.</p>
 */
final class CartonTypes {

    /** One carton as the papers read it. {@code weightKg}, the sides and {@code lot} may be null (not recorded). */
    record Carton(String sku, String lot, int units, BigDecimal weightKg, BigDecimal lengthCm, BigDecimal widthCm,
                  BigDecimal heightCm) {
    }

    /**
     * A carton type and how many cartons of it there are.
     *
     * @param name the catalogue's name of the SKU; null when it has none
     * @param lots the lots of the cartons, in order
     */
    record Type(String sku, String name, List<String> lots, int unitsPerCarton, BigDecimal cartonKg,
                BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, int cartons) {

        Type withName(String named) {
            return new Type(sku, named, lots, unitsPerCarton, cartonKg, lengthCm, widthCm, heightCm, cartons);
        }

        /** The name the paper prints: the catalogue's, or the code when the catalogue has none. */
        String label() {
            return DocumentParts.filled(name) ? name : sku;
        }

        long units() {
            return (long) unitsPerCarton * cartons;
        }

        /** Gross weight of all the cartons of the type, two decimals; null when a carton's weight is not recorded. */
        BigDecimal kg() {
            return cartonKg == null ? null
                    : cartonKg.multiply(BigDecimal.valueOf(cartons)).setScale(2, RoundingMode.HALF_UP);
        }

        /** Volume of all the cartons of the type in cubic metres, three decimals; null without the three sides. */
        BigDecimal m3() {
            if (lengthCm == null || widthCm == null || heightCm == null) {
                return null;
            }
            return lengthCm.multiply(widthCm).multiply(heightCm).multiply(BigDecimal.valueOf(cartons))
                    .movePointLeft(6).setScale(3, RoundingMode.HALF_UP);
        }

        /** "48×38×58 cm", or empty when a side is not recorded. */
        String size() {
            if (lengthCm == null || widthCm == null || heightCm == null) {
                return "";
            }
            return number(lengthCm) + "×" + number(widthCm) + "×" + number(heightCm) + " cm";
        }

        /** "48×38×58 cm · 11,5 kg/thùng": the carton's own size and gross weight, whatever is recorded. */
        String carton(ResourceBundle t) {
            List<String> parts = new ArrayList<>();
            if (!size().isEmpty()) {
                parts.add(size());
            }
            if (cartonKg != null) {
                parts.add(t.getString("carton.perCartonKg").formatted(number(cartonKg)));
            }
            return String.join(" · ", parts);
        }

        /** "1.000 cái/thùng". */
        String perCarton(ResourceBundle t) {
            return t.getString("carton.perCarton").formatted(DocumentFormats.number(unitsPerCarton));
        }
    }

    /** What a column of types adds up to; a weight or volume is null when any row of the column has none. */
    record Totals(int cartons, long units, BigDecimal kg, BigDecimal m3) {
    }

    private CartonTypes() {
    }

    /** The cartons grouped by type: by SKU, then the pieces in a carton (more first), size and weight. */
    static List<Type> group(List<Carton> cartons) {
        Map<List<Object>, List<Carton>> grouped = new LinkedHashMap<>();
        cartons.stream().sorted(Comparator.comparing(Carton::sku).thenComparing(Comparator.comparingInt(Carton::units)
                .reversed())).forEach(c -> grouped.computeIfAbsent(List.of(c.sku(), c.units(),
                key(c.weightKg()), key(c.lengthCm()), key(c.widthCm()), key(c.heightCm())),
                k -> new ArrayList<>()).add(c));
        List<Type> types = new ArrayList<>();
        grouped.values().forEach(of -> {
            Carton first = of.getFirst();
            types.add(new Type(first.sku(), null, of.stream().map(Carton::lot).filter(DocumentParts::filled)
                    .collect(Collectors.toCollection(TreeSet::new)).stream().toList(), first.units(),
                    first.weightKg(), first.lengthCm(), first.widthCm(), first.heightCm(), of.size()));
        });
        return types;
    }

    /** {@code types} with the catalogue's names ({@code names} by SKU; a SKU absent from it keeps none). */
    static List<Type> named(List<Type> types, Map<String, String> names) {
        return types.stream().map(type -> type.withName(names.get(type.sku()))).toList();
    }

    static Totals total(List<Type> types) {
        int cartons = 0;
        long units = 0;
        BigDecimal kg = BigDecimal.ZERO;
        BigDecimal m3 = BigDecimal.ZERO;
        for (Type type : types) {
            cartons += type.cartons();
            units += type.units();
            kg = kg == null || type.kg() == null ? null : kg.add(type.kg());
            m3 = m3 == null || type.m3() == null ? null : m3.add(type.m3());
        }
        return new Totals(cartons, units, kg, m3);
    }

    /**
     * "1.000 cái/thùng × 12 thùng", the types of one SKU joined by " + " in the unusual case that cartons of one SKU
     * differ.
     */
    static String packed(ResourceBundle t, List<Type> ofSku) {
        return ofSku.stream().map(type -> t.getString("carton.packed").formatted(
                DocumentFormats.number(type.unitsPerCarton()), DocumentFormats.number(type.cartons())))
                .collect(Collectors.joining(" + "));
    }

    /** A weight as the papers write it: at most two decimals, a decimal comma; empty when not recorded. */
    static String kg(BigDecimal kg) {
        return kg == null ? "" : number(kg.setScale(2, RoundingMode.HALF_UP));
    }

    /** A volume in cubic metres, three decimals ("1,270"); empty when not recorded. */
    static String m3(BigDecimal m3) {
        return m3 == null ? "" : m3.setScale(3, RoundingMode.HALF_UP).toPlainString().replace('.', ',');
    }

    private static String number(BigDecimal value) {
        BigDecimal stripped = value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
        return (stripped.scale() < 0 ? stripped.setScale(0) : stripped).toPlainString().replace('.', ',');
    }

    private static String key(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }
}
