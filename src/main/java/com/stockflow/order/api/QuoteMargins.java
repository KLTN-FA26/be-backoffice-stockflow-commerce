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
 * The margins quotes were sent at and deals were sold at, read from the band each price break was sent with
 * ({@code ordering.quote_price_tier}'s snapshot, B2.3; ADR-0021; THIET-KE k.7), never from the cost sheets or the margin
 * policy of today: a cost entered or a policy changed after the send moves no figure here (BR-Q12). Read only, for the
 * margin report of {@code reporting}; who the customers, salespeople, approvers and print product types are is the
 * caller's to ask their owners, by the ids given.
 *
 * <p><b>Every fact is dated by its own event, so a closed period never moves.</b> A row is one event of the period
 * (Asia/Ho_Chi_Minh days, the first day's 00:00 to the day after the last's):</p>
 * <ul>
 *   <li>{@link Basis#QUOTES}: a quote sent ({@code sent_at}) that is not a draft now - a standard quote, or a supplement
 *   of a converted order;</li>
 *   <li>{@link Basis#ORDERS}: a quote converted ({@code converted_at}) into an order not cancelled - the standard quote
 *   that made the order, or a supplement applied to it later - and a plate set the company bears made for an order not
 *   cancelled (its MADE history row, {@code changed_at}; {@link RowKind#PLATE}).</li>
 * </ul>
 * <p>A standard quote's row holds its banded lines. A supplement's row holds what it changes, so a deal's SKU is counted
 * once over all periods: its CHANGE and ADD lines, plus a <i>reversal</i> ({@link Line#reversal()}, amounts negative) of
 * the line of each SKU it changes or removes, as that line stood just before (the latest priced line of the SKU among
 * the order's quotes converted earlier, if the order still carried the SKU). A KEEP line changes nothing. Adding a
 * deal's rows over every period gives the lines in force.</p>
 *
 * <p>A quote sent is priced at the break its cartons fall in (the highest start not above them; below the lowest, the
 * lowest: what the quote shows); a quote converted at the price the customer accepted, against the band of the break
 * those cartons fell in. A line or break sent without a band (quotes sent before B2.3, KEEP lines) is not reported. A
 * quote sent and then reopened or withdrawn is back to a draft with its bands cleared ({@code Quote.clearBands}): it
 * leaves the quotes basis until it is sent again, and a revision cancelled from there never comes back - the report
 * shows what was sent with its frozen snapshot, and that snapshot is gone.</p>
 *
 * <p><b>The one rounding rule: every percent is on cost.</b> Amounts are whole dong (prices and costs are, so a sum of
 * price x units is exact). A margin percent is {@code (price - cost) x 100 / cost}, two decimals, half up
 * ({@link #onCost}) - the base of the policy's minimum and target markup shown beside it, so a price at the floor reads
 * the minimum (owner decision 15/12, QUYET-DINH-16-12 C2). Per unit for a break; over sums for a line, a row or a group,
 * worked out once from the summed amounts, never by averaging percents. Absent (null) where the cost is 0 or missing.</p>
 */
public interface QuoteMargins {

    /** What a row is an event of: a quote sent, or a deal sold. */
    enum Basis { QUOTES, ORDERS }

    /** Where a price fell against its band when it was sent (BR-Q10; {@code ordering.price_zone_of}). */
    enum Zone { AT_OR_ABOVE_SUGGESTED, DISCRETION, BELOW_FLOOR, BELOW_COST }

    /** The event a row is. */
    enum RowKind { STANDARD, SUPPLEMENT, PLATE }

    /**
     * What to report.
     *
     * @param from               first Vietnam day, inclusive
     * @param to                 last Vietnam day, inclusive
     * @param salesUserId        the quote's salesperson ({@code quote.sales_owner_id}, fixed at drafting); a plate row,
     *                           its order's live contract's ({@code sales_contract.sales_owner_id}); null: all
     * @param customerId         null: all
     * @param printProductTypeId the SKU's print product type when the band was taken: only lines of it, and only the
     *                           rows with one (a plate row: one of its SKUs banded with the type on the order); null: all
     * @param zone               only the rows with a break shown in this zone (a reversal does not count, a plate row
     *                           never matches); null: all
     * @param belowCostOnly      only the rows with a break shown below cost (same reading), or whose revision's price
     *                           was approved below cost - a plate fee below the plates' cost too ({@link Row#belowCost})
     */
    record Filter(Basis basis, LocalDate from, LocalDate to, UUID salesUserId, UUID customerId,
                  UUID printProductTypeId, Zone zone, boolean belowCostOnly) {

        public Filter {
            Objects.requireNonNull(basis, "basis");
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /** A price review of the quote revision a row reports (any outcome), in the order they were submitted. */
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
     * @param approval the approval of the revision, for a break BELOW_FLOOR or BELOW_COST of a line that is not a
     *                 reversal; null otherwise
     */
    record Tier(int minCartons, BigDecimal unitPrice, BigDecimal unitCost, BigDecimal floorUnitPrice,
                BigDecimal suggestedUnitPrice, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                String layer, Zone zone, boolean applied, Approval approval) {

        /** {@code unitPrice - unitCost}, per unit. */
        public BigDecimal marginAmount() {
            return unitPrice.subtract(unitCost);
        }

        /** {@link #onCost}: comparable with {@code minMarkupPercent} and {@code targetMarkupPercent}. */
        public BigDecimal marginOnCostPercent() {
            return onCost(marginAmount(), unitCost);
        }
    }

    /**
     * One banded line. {@code unitPrice} is what it is sold at: the applied break's price on a quote sent, the accepted
     * price on a quote converted; {@code unitCost} the applied break's cost. Quotes basis: every break offered; orders
     * basis and reversals: the applied break only.
     *
     * @param quoteId  the quote the line is of (a reversal: the earlier quote whose line it takes back)
     * @param role     null on a standard quote; CHANGE or ADD on a supplement (a reversal: the role of the line taken
     *                 back)
     * @param reversal the line in force before a supplement, taken back by it: its revenue and cost are negative
     */
    record Line(UUID quoteId, String quoteNumber, int lineNo, String sku, String role, UUID printProductTypeId,
                int cartons, int unitsPerCarton, BigDecimal unitPrice, BigDecimal unitCost, Zone zone,
                boolean reversal, List<Tier> tiers) {

        public Line {
            tiers = List.copyOf(tiers);
        }

        public long units() {
            return (long) cartons * unitsPerCarton;
        }

        private BigDecimal signedUnits() {
            return BigDecimal.valueOf(reversal ? -units() : units());
        }

        public BigDecimal revenue() {
            return unitPrice.multiply(signedUnits());
        }

        public BigDecimal cost() {
            return unitCost.multiply(signedUnits());
        }

        public Figures figures() {
            return new Figures(1, 1, revenue(), cost());
        }
    }

    /** Amounts added up. {@code rows} counts the rows with goods lines, {@code lines} every line shown. */
    record Figures(long rows, long lines, BigDecimal revenue, BigDecimal cost) {

        public static final Figures NONE = new Figures(0, 0, BigDecimal.ZERO, BigDecimal.ZERO);

        public BigDecimal marginAmount() {
            return revenue.subtract(cost);
        }

        /** {@link #onCost} of the sums: total margin / total cost. */
        public BigDecimal marginOnCostPercent() {
            return onCost(marginAmount(), cost);
        }

        public Figures plus(Figures other) {
            return new Figures(rows + other.rows, lines + other.lines, revenue.add(other.revenue),
                    cost.add(other.cost));
        }
    }

    /**
     * One row: an event of the period.
     *
     * <ul>
     *   <li>STANDARD or SUPPLEMENT: {@code rowId} is the quote's id, {@code quote*} the quote, {@code order*} the order
     *   it became or amends, if any; {@code plate*} null;</li>
     *   <li>PLATE: {@code rowId} is the MADE history row's id, {@code rowAt} the making, {@code plateSetId} and
     *   {@code plateCostBorneByCompany} the set and its cost (frozen once made), {@code quote*} the order's standard
     *   quote if it had one; no lines.</li>
     * </ul>
     */
    record Row(UUID rowId, RowKind kind, Instant rowAt, UUID quoteId, String quoteNumber, Integer revision,
               String quoteStatus, UUID customerId, UUID salesUserId, Instant sentAt, UUID orderId,
               String orderNumber, String orderStatus, Instant convertedAt, List<Line> lines, List<Review> reviews,
               UUID plateSetId, BigDecimal plateCostBorneByCompany) {

        public Row {
            lines = List.copyOf(lines);
            reviews = List.copyOf(reviews);
        }

        /** The row's lines added up ({@code rows} = 1 when it has any). */
        public Figures totals() {
            Figures sum = lines.stream().map(Line::figures).reduce(Figures.NONE, Figures::plus);
            return new Figures(lines.isEmpty() ? 0 : 1, sum.lines(), sum.revenue(), sum.cost());
        }

        /**
         * A break shown below cost, or a price review of the revision approved below cost - which a plate fee approved
         * below the plates' cost is too (SOAT-CODE-14 M4; a plate fee has no break here).
         */
        public boolean belowCost() {
            return lines.stream().filter(l -> !l.reversal()).flatMap(l -> l.tiers().stream())
                    .anyMatch(t -> t.zone() == Zone.BELOW_COST)
                    || reviews.stream().anyMatch(r -> "APPROVED".equals(r.outcome()) && r.belowCost());
        }
    }

    /**
     * The figures of every row of a filter, not of one page.
     *
     * @param total           every line, at the price it is sold at (reversals negative)
     * @param byZone          the lines by the zone of the break they are sold at
     * @param tiersByZone     how many breaks shown fall in each zone, reversals left out (quotes basis: every break
     *                        offered; orders basis: the break sold): {@code lines} = breaks, {@code rows} = rows
     * @param bySalesUser     the lines by salesperson (key null: none)
     * @param byProductType   the lines by print product type (key null: none)
     * @param plateCostBorneByCompany orders basis: the PLATE rows' costs added up; null on the quotes basis
     */
    record Summary(Figures total, Map<Zone, Figures> byZone, Map<Zone, Figures> tiersByZone,
                   Map<UUID, Figures> bySalesUser, Map<UUID, Figures> byProductType,
                   BigDecimal plateCostBorneByCompany) {
    }

    /**
     * How big the filter's report is, counted before anything is read: what an export checks against its limit.
     *
     * @param lines     goods lines shown, over every row
     * @param plateRows PLATE rows (a line each in an export)
     * @param tiers     breaks shown
     */
    record Size(long rows, long lines, long plateRows, long tiers) {
    }

    /**
     * {@code margin x 100 / cost}, two decimals, half up; null for a cost of 0 or none. The one place a margin percent
     * is rounded.
     */
    static BigDecimal onCost(BigDecimal margin, BigDecimal cost) {
        if (margin == null || cost == null || cost.signum() == 0) {
            return null;
        }
        return margin.multiply(BigDecimal.valueOf(100)).divide(cost, 2, RoundingMode.HALF_UP);
    }

    /**
     * A page of rows, the last event first, then by id: stable from page to page. One statement.
     *
     * @throws com.stockflow.common.error.BusinessException {@code UNSUPPORTED_PARAMETER} for a page below 0 or a size
     *         outside 1..200
     */
    PageResponse<Row> page(Filter filter, int page, int size);

    /** Every row of the filter in the page order, at most {@code limit}: what an export writes. One statement. */
    List<Row> all(Filter filter, int limit);

    /** The figures of every row of the filter. One statement. */
    Summary summary(Filter filter);

    /** How many rows, lines and breaks the filter has. One statement. */
    Size size(Filter filter);
}
