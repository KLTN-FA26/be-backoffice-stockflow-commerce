package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Every price break of a quote measured against its band (ADR-0021; KE-HOACH 3.5 - 3.7; BR-Q10, BR-Q11, BR-Q15): what
 * the send decides by, what the quote shows while it is a draft, and what the price check answers the form. Replaces the
 * check against a reference price and a threshold under it (14 BR-10 as it was; the threshold is gone with B2.3).
 *
 * <p>Each break is read at its own first carton - its own cost break and its own pair ({@link CostBands#read}): a tier
 * from 50 cartons may cost less a unit than one from 10. A line not priced yet is read at its cartons, so the form can
 * say whether a cost is there to price it from. What is measured: the carton lines of the offer, except a KEEP line of a
 * supplement (the order line it continues was priced when it was sold) and a line drafted before 4B-2 (never sent).</p>
 *
 * <pre>
 *   AT_OR_ABOVE_SUGGESTED, DISCRETION     sent at once; the zone is kept on the break
 *   BELOW_FLOOR, BELOW_COST               the quote waits for the Sales Manager (BELOW_COST: approved with a reason)
 *   NO_COST, COST_EXPIRED,
 *   BELOW_LOWEST_BREAK                    the draft saves; the send is refused, QUOTE_PRICING_NOT_READY
 *   NOT_PRICED                            a line with no price yet but a cost to price it from
 * </pre>
 *
 * <p>Pure: the costs and the policy come in one {@link CostBands} picture, so two breaks of one quote are never measured
 * against two policies. Rounds nothing itself - every figure is the {@link PriceBand}'s.</p>
 */
public final class QuoteFloorCheck {

    /** What a break reads: a zone, why it has no band, or that it has no price yet. */
    public enum Verdict {
        AT_OR_ABOVE_SUGGESTED, DISCRETION, BELOW_FLOOR, BELOW_COST, NO_COST, COST_EXPIRED, BELOW_LOWEST_BREAK,
        NOT_PRICED;

        static Verdict of(PriceZone zone) {
            return Verdict.valueOf(zone.name());
        }

        static Verdict of(CostSheet.MissingCost missing) {
            return Verdict.valueOf(missing.name());
        }

        /** The verdict as a Sales user may read it: BELOW_COST is BELOW_FLOOR ({@link PriceZone#forSales}). */
        public Verdict forSales() {
            return this == BELOW_COST ? BELOW_FLOOR : this;
        }

        /** Whether a break with this verdict has no band to measure it by (the send is refused). */
        public boolean notReady() {
            return this == NO_COST || this == COST_EXPIRED || this == BELOW_LOWEST_BREAK;
        }
    }

    /**
     * One break as measured.
     *
     * @param cartons      where the break starts (the line's cartons for a line not priced yet)
     * @param unitPrice    its price of one unit; null for a line not priced yet
     * @param reading      the cost read and, with one, the band
     * @param ownBreakPair whether the pair is the SKU band's own for the cost break read (layer SKU_BREAK)
     */
    public record TierCheck(UUID lineId, int lineNo, String sku, int unitsPerCarton, int cartons, BigDecimal unitPrice,
                            CostBands.Reading reading, boolean ownBreakPair, Verdict verdict) {

        public PriceBand band() {
            return reading.band();
        }

        /** The zone of a priced break with a band; null otherwise. */
        public PriceZone zone() {
            return switch (verdict) {
                case AT_OR_ABOVE_SUGGESTED, DISCRETION, BELOW_FLOOR, BELOW_COST -> PriceZone.valueOf(verdict.name());
                default -> null;
            };
        }

        public boolean needsApproval() {
            return verdict == Verdict.BELOW_FLOOR || verdict == Verdict.BELOW_COST;
        }

        /** The last day of the cost read; null without a sheet in force. */
        public LocalDate costValidUntil() {
            return reading.cost().sheet() == null ? null : reading.cost().sheet().validUntil();
        }

        /** The band this break is sent with, taken {@code at}. */
        public BandSnapshot snapshot(Instant at) {
            if (unitPrice == null || band() == null) {
                throw new IllegalStateException("Line " + lineNo + " from " + cartons + " cartons has no band to take");
            }
            return BandSnapshot.of(reading.cost().sheet().id(), reading.cost().costBreak().minCartons(), band(),
                    ownBreakPair, reading.type() == null ? null : reading.type().id(), unitPrice, at);
        }
    }

    /** A break the send cannot price: the line, the SKU, the break's cartons and why there is no cost. */
    public record NotReady(int lineNo, String sku, int cartons, CostSheet.MissingCost reason) {
    }

    /** The breaks of a quote, in line order then break order. */
    public record Result(List<TierCheck> tiers) {

        public Result {
            tiers = List.copyOf(tiers);
        }

        /** Whether a priced break is below its floor: the quote waits for the Sales Manager (BR-Q11). */
        public boolean needsApproval() {
            return tiers.stream().anyMatch(TierCheck::needsApproval);
        }

        /** Whether a priced break is below its cost: approving it needs a reason, never a SKU band (BR-Q15). */
        public boolean belowCost() {
            return tiers.stream().anyMatch(t -> t.verdict() == Verdict.BELOW_COST);
        }

        /** The breaks with no cost to measure them by, in order: the send is refused while there is one. */
        public List<NotReady> notReady() {
            return tiers.stream().filter(t -> t.verdict().notReady())
                    .map(t -> new NotReady(t.lineNo(), t.sku(), t.cartons(), t.reading().cost().missing())).toList();
        }

        /** The breaks of {@code lineNo}. */
        public List<TierCheck> ofLine(int lineNo) {
            return tiers.stream().filter(t -> t.lineNo() == lineNo).toList();
        }

        /**
         * The bands the breaks are sent with, by line id then by first carton ({@link Quote#takeBands}).
         *
         * @throws IllegalStateException while a break has no band or a line no price: the send checks first
         */
        public Map<UUID, Map<Integer, BandSnapshot>> snapshots(Instant at) {
            Map<UUID, Map<Integer, BandSnapshot>> byLine = new LinkedHashMap<>();
            for (TierCheck tier : tiers) {
                byLine.computeIfAbsent(tier.lineId(), id -> new LinkedHashMap<>())
                        .put(tier.cartons(), tier.snapshot(at));
            }
            return byLine;
        }
    }

    private QuoteFloorCheck() {
    }

    /** The lines of an offer measured against {@code bands}. */
    public static Result of(List<QuoteLine> lines, CostBands bands) {
        Objects.requireNonNull(bands, "bands");
        List<TierCheck> checked = new ArrayList<>();
        for (QuoteLine line : lines) {
            if (!measured(line)) {
                continue;
            }
            String sku = line.sku().code();
            if (line.tiers().isEmpty()) {
                checked.add(check(line, sku, line.quantity(), null, bands));
                continue;
            }
            for (PriceTier tier : line.tiers()) {
                checked.add(check(line, sku, tier.minQuantity(), tier.unitPrice().amount(), bands));
            }
        }
        return new Result(checked);
    }

    /** One break of {@code sku} from {@code cartons} cartons at {@code unitPrice} (null: not priced). */
    public static TierCheck check(UUID lineId, int lineNo, String sku, int unitsPerCarton, int cartons,
                                  BigDecimal unitPrice, CostBands bands) {
        CostBands.Reading reading = bands.read(sku, cartons);
        boolean own = false;
        Verdict verdict;
        if (!reading.priced()) {
            verdict = Verdict.of(reading.cost().missing());
        } else {
            SkuMarginBand skuBand = bands.policy().bandOf(reading.cost().sheet().id());
            own = reading.band().layer() == MarginLayer.SKU && skuBand != null
                    && skuBand.breakPairs().containsKey(reading.cost().costBreak().minCartons());
            verdict = unitPrice == null ? Verdict.NOT_PRICED : Verdict.of(reading.band().zoneOf(unitPrice));
        }
        return new TierCheck(lineId, lineNo, sku, unitsPerCarton, cartons, unitPrice, reading, own, verdict);
    }

    /** Whether the send measures {@code line}: a carton line, not a supplement's KEEP line. */
    public static boolean measured(QuoteLine line) {
        return !line.legacy() && (line.amendment() == null
                || line.amendment().role() != QuoteLine.LineRole.KEEP);
    }

    private static TierCheck check(QuoteLine line, String sku, int cartons, BigDecimal unitPrice, CostBands bands) {
        return check(line.id(), line.lineNo(), sku, line.unitsPerCarton(), cartons, unitPrice, bands);
    }
}
