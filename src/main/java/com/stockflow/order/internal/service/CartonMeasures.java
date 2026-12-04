package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.Line;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.LineTotal;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.Missing;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.MissingReason;
import com.stockflow.order.internal.service.QuoteShippingEstimateService.Totals;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.product.api.CustomerSkus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * How many cartons of what size and weight some SKUs make (HOP-DONG-API-2 SE; WF-05 redelivery spec §3.9.1): the one
 * definition the Sales shipping estimate of a quote and the redelivery fee suggestion share, so the two never measure
 * the same cartons twice two ways.
 *
 * <p><b>Cartons from the catalogue, never from the client.</b> Each SKU's carton is its one carton unit
 * ({@link UomConversion#cartonOf}) as {@link UomConversionService#conversionsOf} answers it - which works for a
 * customer's SKU no order has named yet. A line that cannot be measured is kept with its reason ({@code UNKNOWN_SKU},
 * {@code NO_CARTON}, {@code NO_CARTON_SIZE}); the planner is handed only the others.</p>
 *
 * <p>A plain class, not a bean: each service builds one from the two catalogues it is given, so their constructors -
 * and their tests - stay as they were.</p>
 */
final class CartonMeasures {

    /** A line with its carton measured, or why it could not be. */
    record Measured(String sku, int cartons, UomConversion carton, MissingReason missing) {
    }

    private final UomConversionService units;
    private final CustomerSkus customerSkus;

    CartonMeasures(UomConversionService units, CustomerSkus customerSkus) {
        this.units = units;
        this.customerSkus = customerSkus;
    }

    /**
     * Each line's carton, in two reads for all lines: the cartons of every SKU, then - only for SKUs with none - whether
     * the SKU is a customer's at all. A SKU that is not even well formed is unknown.
     */
    List<Measured> measure(List<Line> lines) {
        List<String> codes = lines.stream().map(l -> code(l.sku())).toList();
        List<Sku> known = codes.stream().filter(Objects::nonNull).distinct().map(Sku::new).toList();
        Map<String, List<UomConversion>> declared = known.isEmpty() ? Map.of() : units.conversionsOf(known);
        List<String> without = known.stream().map(Sku::code).filter(c -> !declared.containsKey(c)).toList();
        Set<String> customers = without.isEmpty() ? Set.of() : customerSkus.findAll(without).keySet();
        List<Measured> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String code = codes.get(i);
            String sku = code != null ? code : Objects.requireNonNullElse(lines.get(i).sku(), "");
            int cartons = lines.get(i).cartons();
            if (code == null || !declared.containsKey(code) && !customers.contains(code)) {
                out.add(new Measured(sku, cartons, null, MissingReason.UNKNOWN_SKU));
                continue;
            }
            UomConversion carton = UomConversion.cartonOf(declared.getOrDefault(code, List.of())).orElse(null);
            if (carton == null) {
                out.add(new Measured(sku, cartons, null, MissingReason.NO_CARTON));
            } else if (!measured(carton)) {
                out.add(new Measured(sku, cartons, null, MissingReason.NO_CARTON_SIZE));
            } else {
                out.add(new Measured(sku, cartons, carton, null));
            }
        }
        return out;
    }

    /** The planner's cartons of the measured lines: millimetres, the weight of one, the count. */
    static List<QuoteShippingEstimator.Carton> cartons(List<Measured> lines) {
        return lines.stream().map(m -> new QuoteShippingEstimator.Carton(m.sku(), mm(m.carton().lengthCm()),
                mm(m.carton().widthCm()), mm(m.carton().heightCm()), m.carton().weightKg(), m.cartons())).toList();
    }

    /** The figures of the lines that can be measured: m³ to three decimals, kg to one; the rest named as missing. */
    static Totals totalsOf(List<Measured> measured) {
        long cartons = 0;
        BigDecimal volume = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        List<LineTotal> lines = new ArrayList<>();
        List<Missing> missing = new ArrayList<>();
        for (Measured m : measured) {
            if (m.missing() != null) {
                lines.add(new LineTotal(m.sku(), m.cartons(), null, null, false));
                missing.add(new Missing(m.sku(), m.missing()));
                continue;
            }
            BigDecimal v = volumeM3(m);
            BigDecimal w = m.carton().weightKg().multiply(BigDecimal.valueOf(m.cartons()));
            lines.add(new LineTotal(m.sku(), m.cartons(), v.setScale(3, RoundingMode.HALF_UP),
                    w.setScale(1, RoundingMode.HALF_UP), true));
            cartons += m.cartons();
            volume = volume.add(v);
            weight = weight.add(w);
        }
        return new Totals(cartons, volume.setScale(3, RoundingMode.HALF_UP), weight.setScale(1, RoundingMode.HALF_UP),
                List.copyOf(lines), List.copyOf(missing));
    }

    private static int mm(BigDecimal cm) {
        return cm.movePointRight(1).setScale(0, RoundingMode.HALF_UP).intValueExact();
    }

    /** The SKU as the catalogue keeps it, or null when it is no SKU at all. */
    private static String code(String sku) {
        try {
            return sku == null ? null : new Sku(sku).code();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** Every size and the weight, positive: what the planner needs of a carton. */
    private static boolean measured(UomConversion c) {
        return positive(c.lengthCm()) && positive(c.widthCm()) && positive(c.heightCm()) && positive(c.weightKg())
                && c.lengthCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0
                && c.widthCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0
                && c.heightCm().movePointRight(1).setScale(0, RoundingMode.HALF_UP).signum() > 0;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /**
     * Pricing round 2 item 10: the m³ of the lines that can be measured, unrounded - what a fee is priced on. The
     * totals above round to three decimals for showing; pricing on that would move a fee by a rounding.
     */
    static BigDecimal volumeOf(List<Measured> measured) {
        return measured.stream().filter(m -> m.missing() == null).map(CartonMeasures::volumeM3)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** A line's m³: its carton's cm³ over a million, times its cartons, unrounded. */
    private static BigDecimal volumeM3(Measured m) {
        UomConversion c = m.carton();
        return c.lengthCm().multiply(c.widthCm()).multiply(c.heightCm()).multiply(BigDecimal.valueOf(m.cartons()))
                .movePointLeft(6);
    }
}
