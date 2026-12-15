package com.stockflow.order.api;

import com.stockflow.common.api.PageResponse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The margins quotes were sent at and orders were sold at, read from the band each price break was sent with
 * ({@code ordering.quote_price_tier}'s snapshot, B2.3; ADR-0021; THIET-KE k.7), never from the cost sheets or the margin
 * policy of today: a cost entered or a policy changed after the send moves no figure here (BR-Q12). Read only, for the
 * margin report of {@code reporting}; who the customers, salespeople, approvers and print product types are is the
 * caller's to ask their owners, by the ids given.
 *
 * <p><b>Two bases.</b> {@link Basis#QUOTES}: every quote sent in the period (Vietnam days of {@code sent_at}) that is no
 * longer a draft - sent, answered, accepted, expired, converted or cancelled after it was sent - one row per quote, each
 * banded line with every break it offered; the line is priced at the break its own cartons fall in (the break with the
 * highest start not above them, the lowest below the lowest start: what the quote shows). {@link Basis#ORDERS}: every
 * order not cancelled whose standard quote was converted in the period, one row per order, each line at the price the
 * customer accepted ({@code quote_line.accepted_unit_price}) against the band of the break that price came from (the
 * break of the accepted cartons). An order's lines are the lines in force: a supplement converted later that prices a
 * SKU again (CHANGE, ADD) replaces the earlier line of that SKU, a SKU the latest converted quote of the order no longer
 * carries is gone, and a KEEP line - priced by an earlier quote, with no band of its own - is that earlier line. A line
 * or break sent without a band (quotes sent before B2.3, KEEP lines) is not reported, and a row with none is absent.</p>
 *
 * <p><b>The one rounding rule.</b> Every amount is whole dong (prices and costs are, so a sum of price x units is exact).
 * A margin percent is {@code (price - cost) x 100 / price}, to two decimals, half up - per unit for a break
 * ({@link #percentOf}, the same reading as the price review's "margin on the price"), and over sums for a line, a row or
 * a group: worked out once from the summed amounts, never by averaging percents. Null where the price is 0.</p>
 */
public interface QuoteMargins {

    /** What a row is: a quote sent, or an order sold. */
    enum Basis { QUOTES, ORDERS }

    /** Where a price fell against its band when it was sent (BR-Q10; {@code ordering.price_zone_of}). */
    enum Zone { AT_OR_ABOVE_SUGGESTED, DISCRETION, BELOW_FLOOR, BELOW_COST }

    /**
     * What to report.
     *
     * @param from               first Vietnam day, inclusive (of the send, or of the standard quote's conversion)
     * @param to                 last Vietnam day, inclusive
     * @param salesUserId        the quote's salesperson ({@code quote.sales_owner_id}, fixed at drafting); null: all
     * @param customerId         null: all
     * @param printProductTypeId the SKU's print product type when the band was taken: only lines of it, and only the
     *                           rows with one; null: all
     * @param zone               only the rows with a break shown in this zone; null: all
     * @param belowCostOnly      only the rows with a break shown below cost
     */
    record Filter(Basis basis, LocalDate from, LocalDate to, UUID salesUserId, UUID customerId,
                  UUID printProductTypeId, Zone zone, boolean belowCostOnly) {

        public Filter {
            Objects.requireNonNull(basis, "basis");
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /** A price review of the quote revision reported (any outcome), in the order they were submitted. */
    record Review(UUID reviewId, UUID quoteId, String outcome, UUID submittedBy, Instant submittedAt, UUID decidedBy,
                  Instant decidedAt, boolean belowCost, String reason) {
    }

    /** Who approved a price below the floor, when, and why ({@code quote_price_review.reason}). */
    record Approval(UUID approvedBy, Instant approvedAt, String reason) {
    }

    /**
     * One price break as it was sent: per unit, whole dong.
     *
     * @param applied  the break the line is priced at
     * @param approval the approval of the revision, for a break BELOW_FLOOR or BELOW_COST; null otherwise
     */
    record Tier(int minCartons, BigDecimal unitPrice, BigDecimal unitCost, BigDecimal floorUnitPrice,
                BigDecimal suggestedUnitPrice, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                String layer, Zone zone, boolean applied, Approval approval) {

        /** {@code unitPrice - unitCost}, per unit. */
        public BigDecimal marginAmount() {
            return unitPrice.subtract(unitCost);
        }

        /** {@link #percentOf} the break's price. */
        public BigDecimal marginPercent() {
            return percentOf(marginAmount(), unitPrice);
        }
    }

    /**
     * One banded line. {@code unitPrice} is what it is sold at: the applied break's price on a quote, the accepted price
     * on an order; {@code unitCost} the applied break's cost. Quotes basis: every break offered; orders basis: the
     * applied break only.
     *
     * @param quoteId the quote the line is of (on an order, the standard quote or the supplement that priced it)
     * @param role    null on a standard quote; CHANGE or ADD on a supplement
     */
    record Line(UUID quoteId, String quoteNumber, int lineNo, String sku, String role, UUID printProductTypeId,
                int cartons, int unitsPerCarton, BigDecimal unitPrice, BigDecimal unitCost, Zone zone,
                List<Tier> tiers) {

        public Line {
            tiers = List.copyOf(tiers);
        }

        public long units() {
            return (long) cartons * unitsPerCarton;
        }

        public BigDecimal revenue() {
            return unitPrice.multiply(BigDecimal.valueOf(units()));
        }

        public BigDecimal cost() {
            return unitCost.multiply(BigDecimal.valueOf(units()));
        }

        public Figures figures() {
            return new Figures(1, 1, revenue(), cost());
        }
    }

    /**
     * Amounts added up. {@code rows} and {@code lines} count what makes them.
     */
    record Figures(long rows, long lines, BigDecimal revenue, BigDecimal cost) {

        public static final Figures NONE = new Figures(0, 0, BigDecimal.ZERO, BigDecimal.ZERO);

        public BigDecimal marginAmount() {
            return revenue.subtract(cost);
        }

        /** {@link #percentOf} the revenue: worked out from the sums. */
        public BigDecimal marginPercent() {
            return percentOf(marginAmount(), revenue);
        }

        /** Both added up, the rows and lines counted as {@code rows} and {@code lines}. */
        public Figures plus(Figures other) {
            return new Figures(rows + other.rows, lines + other.lines, revenue.add(other.revenue),
                    cost.add(other.cost));
        }
    }

    /**
     * One row: a quote ({@link Basis#QUOTES}; {@code rowId} is the quote's id, {@code order*} the order it became, if
     * any) or an order ({@link Basis#ORDERS}; {@code rowId} is the order's id, {@code quote*} its standard quote).
     *
     * @param rowAt                    the moment the period reads: the send, or the standard quote's conversion
     * @param plateCostBorneByCompany  orders basis: what the plate sets the company bears (a remake the workshop damaged
     *                                 or lost, new plates at another producer, a remake of plates expired after the quote
     *                                 was agreed) cost, for the sets made by a production order of this order for a SKU
     *                                 of its lines; 0 when none. Null on the quotes basis
     */
    record Row(UUID rowId, Instant rowAt, UUID quoteId, String quoteNumber, int revision, String quoteStatus,
               String quoteKind, UUID customerId, UUID salesUserId, Instant sentAt, UUID orderId, String orderNumber,
               String orderStatus, Instant convertedAt, List<Line> lines, List<Review> reviews,
               BigDecimal plateCostBorneByCompany) {

        public Row {
            lines = List.copyOf(lines);
            reviews = List.copyOf(reviews);
        }

        /** The row's lines added up ({@code rows} = 1). */
        public Figures totals() {
            Figures sum = lines.stream().map(Line::figures).reduce(Figures.NONE, Figures::plus);
            return new Figures(1, sum.lines(), sum.revenue(), sum.cost());
        }

        public boolean belowCost() {
            return lines.stream().flatMap(l -> l.tiers().stream()).anyMatch(t -> t.zone() == Zone.BELOW_COST);
        }
    }

    /**
     * The figures of every row of a filter, not of one page.
     *
     * @param total           every line, at the price it is sold at
     * @param byZone          the lines by the zone of the break they are sold at
     * @param tiersByZone     how many breaks shown fall in each zone (quotes basis: every break offered; orders
     *                        basis: the break sold), with how many rows have one
     * @param bySalesUser     the lines by the quote's salesperson (key null: none)
     * @param byProductType   the lines by print product type (key null: none)
     * @param plateCostBorneByCompany orders basis: the rows' {@link Row#plateCostBorneByCompany} added up; null on the
     *                        quotes basis
     */
    record Summary(Figures total, Map<Zone, Figures> byZone, Map<Zone, Figures> tiersByZone,
                   Map<UUID, Figures> bySalesUser, Map<UUID, Figures> byProductType,
                   BigDecimal plateCostBorneByCompany) {
    }

    /**
     * {@code margin x 100 / price}, two decimals, half up; null for a price of 0. The one place a margin percent is
     * rounded.
     */
    static BigDecimal percentOf(BigDecimal margin, BigDecimal price) {
        if (price == null || price.signum() == 0) {
            return null;
        }
        return margin.multiply(BigDecimal.valueOf(100)).divide(price, 2, RoundingMode.HALF_UP);
    }

    /**
     * A page of rows, the last sent (or converted) first, then by id: stable from page to page. One statement.
     *
     * @throws com.stockflow.common.error.BusinessException {@code UNSUPPORTED_PARAMETER} for a page below 0 or a size
     *         outside 1..200
     */
    PageResponse<Row> page(Filter filter, int page, int size);

    /** Every row of the filter in the page order, at most {@code limit}: what an export writes. One statement. */
    List<Row> all(Filter filter, int limit);

    /** The figures of every row of the filter. One statement. */
    Summary summary(Filter filter);
}
