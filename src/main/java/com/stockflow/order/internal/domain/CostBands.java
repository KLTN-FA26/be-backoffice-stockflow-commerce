package com.stockflow.order.internal.domain;

import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The price bands of a set of SKUs on one day, from one read (ADR-0021; KE-HOACH 3.3, 3.4, 5.2): each SKU's cost sheet
 * in force, its print product type and one {@link MarginPolicy} picture. What every reader of a band asks - the cost
 * sheet screen, the quote's price check and send (B2.3), the impact preview - so a tier is always read the same way:
 * the cost of the break at or below its cartons ({@link CostSheet#read}), then the pair of that break
 * ({@link MarginPolicy#resolve}), then the rounding ({@link PriceBand}).
 */
public final class CostBands {

    /** What one tier of {@code cartons} cartons of a SKU reads: its cost (or why none) and, with a cost, its band. */
    public record Reading(CostSheet.CostReading cost, PriceBand band, MarginPolicy.PrintProductTypeRef type) {

        public boolean priced() {
            return band != null;
        }
    }

    private final MarginPolicy policy;
    private final Map<String, CostSheet> sheetsBySku;
    private final Map<String, MarginPolicy.PrintProductTypeRef> typesBySku;
    private final LocalDate day;

    /**
     * @param sheetsBySku the SKUs' ACTIVE sheets, by SKU code as stored (a SKU absent has none)
     * @param typesBySku  their print product types (a SKU absent has none)
     * @param day         the Vietnam day the costs are read on
     */
    public CostBands(MarginPolicy policy, Map<String, CostSheet> sheetsBySku,
                     Map<String, MarginPolicy.PrintProductTypeRef> typesBySku, LocalDate day) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.sheetsBySku = Map.copyOf(sheetsBySku);
        this.typesBySku = Map.copyOf(typesBySku);
        this.day = Objects.requireNonNull(day, "day");
    }

    /** The reading of a tier of {@code cartons} cartons of {@code sku}. */
    public Reading read(String sku, int cartons) {
        return read(sku, cartons, policy);
    }

    /** The same under another picture of the policy - an unsaved change the impact preview measures. */
    public Reading read(String sku, int cartons, MarginPolicy under) {
        CostSheet sheet = sheetsBySku.get(sku);
        MarginPolicy.PrintProductTypeRef type = typesBySku.get(sku);
        CostSheet.CostReading cost = CostSheet.read(Optional.ofNullable(sheet), cartons, day);
        PriceBand band = cost.found() ? under.band(sheet.id(), cost.costBreak(), type) : null;
        return new Reading(cost, band, type);
    }

    /** The band of one break of {@code sheet} - the cost sheet screen's, whatever the day. */
    public PriceBand bandOf(CostSheet sheet, CostBreak costBreak) {
        return policy.band(sheet.id(), costBreak, typesBySku.get(sheet.sku()));
    }

    public MarginPolicy policy() { return policy; }
    public LocalDate day() { return day; }
    public Optional<CostSheet> sheetOf(String sku) { return Optional.ofNullable(sheetsBySku.get(sku)); }
    public Optional<MarginPolicy.PrintProductTypeRef> typeOf(String sku) {
        return Optional.ofNullable(typesBySku.get(sku));
    }
}
