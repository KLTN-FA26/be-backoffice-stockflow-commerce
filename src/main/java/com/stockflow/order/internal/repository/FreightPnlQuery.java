package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The freight P&L report's reads over this module's own tables (owner decision 2026-12-04): which orders fall in the
 * period, their totals and one page of them - one statement each, never one per order. Per order it reads what the
 * order's freight margin compares: the SHIPPING_FEE fee lines, the standard quote it was converted from (the newest
 * conversion, as {@code QuoteSearch.quoteConvertedInto}) and that quote's newest SENT budget row.
 *
 * <p><b>The period.</b> An order belongs to the month its contract was signed ({@code sales_contract.signed_on}); an
 * order whose contract was redrawn and signed again stays in the month of its first signing, so a report of a closed
 * month does not change when a later revision is signed. An order with no signed contract is in no period.</p>
 */
@Repository
public class FreightPnlQuery {

    private static final String PNL = """
            WITH signed AS (
                SELECT c.order_id, min(c.signed_on) AS signed_on
                  FROM ordering.sales_contract c
                 WHERE c.signed_on IS NOT NULL
                 GROUP BY c.order_id),
            pnl AS (
                SELECT o.id AS order_id, o.order_number, s.signed_on, q.id AS quote_id,
                       COALESCE((SELECT sum(f.amount) FROM ordering.order_fee_line f
                                  WHERE f.order_id = o.id AND f.kind = 'SHIPPING_FEE'), 0) AS charged,
                       e.estimated_cost, e.budget
                  FROM ordering.customer_order o
                  JOIN signed s ON s.order_id = o.id
                  LEFT JOIN LATERAL (
                       SELECT x.id FROM ordering.quote x
                        WHERE x.converted_order_id = o.id AND x.kind = 'STANDARD'
                        ORDER BY x.converted_at DESC NULLS LAST LIMIT 1) q ON true
                  LEFT JOIN LATERAL (
                       SELECT y.estimated_cost, y.budget FROM ordering.quote_shipping_estimate y
                        WHERE y.quote_id = q.id AND y.kind = 'SENT' AND y.method = 'BUDGET'
                        ORDER BY y.computed_at DESC, y.id DESC LIMIT 1) e ON true
                 WHERE s.signed_on >= :from AND s.signed_on < :until
                   AND (CAST(:customer AS uuid) IS NULL OR o.customer_id = CAST(:customer AS uuid)))
            """;

    /** The sortable columns, by the report's names: a whitelist, so nothing the caller types reaches the SQL. */
    private static final Map<String, String> COLUMNS = Map.of(
            "margin", "(charged - budget)",
            "marginPercent", "(CASE WHEN budget > 0 THEN (charged - budget) * 100 / budget END)",
            "shippingFeeCharged", "charged",
            "vehicleBudget", "budget",
            "contractSignedOn", "signed_on",
            "orderNumber", "order_number");

    private final NamedParameterJdbcTemplate jdbc;

    public FreightPnlQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param charged the SHIPPING_FEE of every order; {@code cost} the vehicles of every order that has them;
     *                {@code budget} and {@code margin} over the orders with a budget only (a null margin is not summed)
     */
    public record Totals(long orders, BigDecimal charged, BigDecimal cost, BigDecimal budget, BigDecimal margin) {
    }

    /** One order of a page: what its margin is read from. */
    public record Ref(UUID orderId, UUID quoteId, LocalDate signedOn) {
    }

    /** One property to sort by, as the report names it, and its direction. */
    public record SortBy(String property, boolean ascending) {
    }

    public Totals totals(LocalDate from, LocalDate until, UUID customerId) {
        return jdbc.queryForObject(PNL + """
                        SELECT count(*) AS orders, COALESCE(sum(charged), 0) AS charged,
                               COALESCE(sum(estimated_cost), 0) AS cost, sum(budget) AS budget,
                               sum(charged - budget) AS margin
                          FROM pnl""", params(from, until, customerId),
                (rs, n) -> new Totals(rs.getLong("orders"), rs.getBigDecimal("charged"), rs.getBigDecimal("cost"),
                        rs.getBigDecimal("budget"), rs.getBigDecimal("margin")));
    }

    /** One page of the period's orders, in the order asked; nulls last whichever the direction, then by order id. */
    public List<Ref> page(LocalDate from, LocalDate until, UUID customerId, List<SortBy> sort, long offset,
                          int limit) {
        StringBuilder orderBy = new StringBuilder();
        for (SortBy by : sort) {
            String column = COLUMNS.get(by.property());
            if (column == null) {
                throw new IllegalArgumentException("Not a sort of the freight P&L report: " + by.property());
            }
            orderBy.append(column).append(by.ascending() ? " ASC" : " DESC").append(" NULLS LAST, ");
        }
        orderBy.append("order_id");
        MapSqlParameterSource params = params(from, until, customerId).addValue("offset", offset)
                .addValue("limit", limit);
        return jdbc.query(PNL + " SELECT order_id, quote_id, signed_on FROM pnl ORDER BY " + orderBy
                        + " LIMIT :limit OFFSET :offset", params,
                (rs, n) -> new Ref(rs.getObject("order_id", UUID.class), rs.getObject("quote_id", UUID.class),
                        rs.getObject("signed_on", LocalDate.class)));
    }

    private static MapSqlParameterSource params(LocalDate from, LocalDate until, UUID customerId) {
        return new MapSqlParameterSource("from", from).addValue("until", until)
                .addValue("customer", customerId, java.sql.Types.OTHER);
    }
}
