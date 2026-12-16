package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * What the customer history card reads of this module (B3.2; THIET-KE k.5; BR-Q27), one statement per question over
 * schema {@code ordering} only, never a join into another module's schema, whatever the number of orders or SKUs.
 *
 * <p><b>Sold</b> means agreed in a signed contract, as {@code CustomerSalesHistoryAdapter} reads it: the order has a
 * contract signed and not cancelled, and is not cancelled itself.</p>
 */
@Repository
public class CustomerSalesHistoryQueries {

    /** At most this many SKUs a card lists when the reader names none: the ones sold most recently. */
    public static final int MAX_SKUS = 50;

    /** At most this many sales of one SKU the margins card lists, newest first. */
    public static final int MAX_SALES_PER_SKU = 20;

    /**
     * The customer's figures.
     *
     * @param signedOrders  orders sold (see the class)
     * @param revenue12m    their {@code net_amount} (goods and fees before VAT) for the contracts signed on or after
     *                      {@code since}
     * @param firstOrderAt  when the first of them was placed; null when none
     * @param latestOrderAt when the latest of them was placed; null when none
     * @param failedDeliveries every delivery failure case of the customer's orders
     * @param returns       the customer's return requests not rejected, cancelled or expired
     * @param recentSkus    the SKUs sold, the most recently signed first, at most {@link #MAX_SKUS}
     */
    public record Summary(long signedOrders, BigDecimal revenue12m, Instant firstOrderAt, Instant latestOrderAt,
                          long failedDeliveries, long returns, List<String> recentSkus) {
    }

    /**
     * One sale of a SKU: a quote converted into an order sold (see the class), the day its contract was signed, the
     * price of one piece the quote accepted, and the cost of the break in force at the accepted cartons as the quote was
     * sent with it ({@code quote_price_tier.unit_cost}; null for a quote sent before the snapshot was kept).
     */
    public record Sale(String sku, UUID orderId, String orderNumber, LocalDate soldOn, BigDecimal unitPrice,
                       BigDecimal unitCost) {
    }

    private static final String SUMMARY = """
            WITH signed AS (
                SELECT o.id, o.placed_at, o.net_amount, s.signed_on
                  FROM ordering.customer_order o
                  JOIN LATERAL (SELECT max(k.signed_on) AS signed_on
                                  FROM ordering.sales_contract k
                                 WHERE k.order_id = o.id AND k.signed_on IS NOT NULL
                                   AND k.status <> 'CANCELLED') s ON s.signed_on IS NOT NULL
                 WHERE o.customer_id = :customerId
                   AND o.status <> 'CANCELLED')
            SELECT (SELECT count(*) FROM signed) AS signed_orders,
                   (SELECT coalesce(sum(net_amount), 0) FROM signed WHERE signed_on >= :since) AS revenue_12m,
                   (SELECT min(placed_at) FROM signed) AS first_order_at,
                   (SELECT max(placed_at) FROM signed) AS latest_order_at,
                   (SELECT count(*)
                      FROM ordering.delivery_failure_case c
                      JOIN ordering.customer_order o ON o.id = c.order_id
                     WHERE o.customer_id = :customerId) AS failed_deliveries,
                   (SELECT count(*)
                      FROM ordering.return_request r
                     WHERE r.customer_id = :customerId
                       AND r.status NOT IN ('REJECTED', 'CANCELLED', 'EXPIRED')) AS returns,
                   ARRAY(SELECT l.sku
                           FROM signed s
                           JOIN ordering.order_line l ON l.order_id = s.id
                          GROUP BY l.sku
                          ORDER BY max(s.signed_on) DESC, l.sku
                          LIMIT :maxSkus) AS recent_skus""";

    private static final String SALES = """
            SELECT sku, order_id, order_number, signed_on, unit_price, unit_cost
              FROM (SELECT l.sku, o.id AS order_id, o.order_number, s.signed_on, l.accepted_unit_price AS unit_price,
                           t.unit_cost,
                           row_number() OVER (PARTITION BY l.sku
                                              ORDER BY s.signed_on DESC, o.placed_at DESC, o.id DESC, l.line_no) AS n
                      FROM ordering.quote q
                      JOIN ordering.customer_order o ON o.id = q.converted_order_id AND o.status <> 'CANCELLED'
                      JOIN LATERAL (SELECT max(k.signed_on) AS signed_on
                                      FROM ordering.sales_contract k
                                     WHERE k.order_id = o.id AND k.signed_on IS NOT NULL
                                       AND k.status <> 'CANCELLED') s ON s.signed_on IS NOT NULL
                      JOIN ordering.quote_line l ON l.quote_id = q.id
                      LEFT JOIN LATERAL (SELECT t.unit_cost
                                           FROM ordering.quote_price_tier t
                                          WHERE t.quote_line_id = l.id
                                            AND t.min_quantity <= coalesce(l.accepted_cartons, l.cartons)
                                          ORDER BY t.min_quantity DESC
                                          LIMIT 1) t ON TRUE
                     WHERE q.customer_id = :customerId
                       AND q.status = 'CONVERTED'
                       AND l.accepted_unit_price IS NOT NULL
                       AND l.sku IN (:skus)) x
             WHERE n <= :perSku
             ORDER BY sku, n""";

    private final NamedParameterJdbcTemplate jdbc;

    CustomerSalesHistoryQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The customer's figures, revenue counted from {@code since} (a Vietnam day, inclusive). */
    public Summary summary(UUID customerId, LocalDate since) {
        return jdbc.queryForObject(SUMMARY, new MapSqlParameterSource("customerId", customerId)
                .addValue("since", Date.valueOf(since)).addValue("maxSkus", MAX_SKUS), (rs, n) -> {
                    Timestamp first = rs.getTimestamp("first_order_at");
                    Timestamp latest = rs.getTimestamp("latest_order_at");
                    Array skus = rs.getArray("recent_skus");
                    return new Summary(rs.getLong("signed_orders"), rs.getBigDecimal("revenue_12m"),
                            first == null ? null : first.toInstant(), latest == null ? null : latest.toInstant(),
                            rs.getLong("failed_deliveries"), rs.getLong("returns"),
                            skus == null ? List.of() : List.copyOf(Arrays.asList((String[]) skus.getArray())));
                });
    }

    /**
     * The latest sales of each of {@code skus} to the customer - at most {@link #MAX_SALES_PER_SKU} each - by SKU, then
     * newest first. Empty in, empty out.
     */
    public List<Sale> sales(UUID customerId, Collection<String> skus) {
        if (skus.isEmpty()) {
            return List.of();
        }
        List<Sale> found = new ArrayList<>();
        jdbc.query(SALES, new MapSqlParameterSource("customerId", customerId).addValue("skus", List.copyOf(skus))
                .addValue("perSku", MAX_SALES_PER_SKU), rs -> {
                    found.add(new Sale(rs.getString("sku"), rs.getObject("order_id", UUID.class),
                            rs.getString("order_number"), rs.getDate("signed_on").toLocalDate(),
                            rs.getBigDecimal("unit_price"), rs.getBigDecimal("unit_cost")));
                });
        return List.copyOf(found);
    }
}
