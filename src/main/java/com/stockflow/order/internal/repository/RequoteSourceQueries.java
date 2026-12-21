package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What "Báo giá lại" reads of an earlier order (B3.1; BR-Q23), in one statement: the order's head, its lines as ordered,
 * and the standard quote it was converted from - the quote names the design project, the delivery address and the
 * warehouse a new draft starts from. An order's lines are the lines in force: applying a supplementary quote rewrites
 * them ({@code Order.amend}), so they are what the customer agreed last. Read only: nothing of the order is locked
 * (KE-HOACH 5.2).
 */
@Repository
public class RequoteSourceQueries {

    /**
     * An order a quote is drawn up again from.
     *
     * @param quoteId       the standard quote converted into it; null for an order not placed from a quote
     * @param latestQuoteId the quote converted into it last - a supplement once one was applied, else the standard
     *                      quote; null for an order not placed from a quote
     * @param lines         its lines in force, in the order they were written
     */
    public record OrderSource(UUID orderId, String orderNumber, UUID customerId, String status, UUID quoteId,
                              UUID latestQuoteId, List<OrderLine> lines) {
    }

    /**
     * @param cartons   null on a line not counted in cartons (an order placed before 4B-2)
     * @param unitPrice the price of one piece agreed on the order
     */
    public record OrderLine(String sku, Integer cartons, BigDecimal unitPrice) {
    }

    private static final String ORDER = """
            SELECT o.id, o.order_number, o.customer_id, o.status,
                   (SELECT q.id FROM ordering.quote q
                     WHERE q.converted_order_id = o.id AND q.kind = 'STANDARD'
                     ORDER BY q.converted_at DESC NULLS LAST, q.id DESC LIMIT 1) AS quote_id,
                   (SELECT q.id FROM ordering.quote q
                     WHERE q.converted_order_id = o.id AND q.status = 'CONVERTED'
                     ORDER BY q.converted_at DESC NULLS LAST, q.id DESC LIMIT 1) AS latest_quote_id,
                   l.sku, l.cartons, l.unit_price
              FROM ordering.customer_order o
              LEFT JOIN ordering.order_line l ON l.order_id = o.id
             WHERE o.id = :orderId
             ORDER BY l.id""";

    private final NamedParameterJdbcTemplate jdbc;

    RequoteSourceQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The order, with its lines; empty for none. */
    public Optional<OrderSource> order(UUID orderId) {
        List<OrderLine> lines = new ArrayList<>();
        OrderSource[] head = new OrderSource[1];
        jdbc.query(ORDER, new MapSqlParameterSource("orderId", orderId), rs -> {
            if (head[0] == null) {
                head[0] = new OrderSource(rs.getObject("id", UUID.class), rs.getString("order_number"),
                        rs.getObject("customer_id", UUID.class), rs.getString("status"),
                        rs.getObject("quote_id", UUID.class), rs.getObject("latest_quote_id", UUID.class), lines);
            }
            String sku = rs.getString("sku");
            if (sku != null) {
                lines.add(new OrderLine(sku, (Integer) rs.getObject("cartons"), rs.getBigDecimal("unit_price")));
            }
        });
        return Optional.ofNullable(head[0]).map(found -> new OrderSource(found.orderId(), found.orderNumber(),
                found.customerId(), found.status(), found.quoteId(), found.latestQuoteId(), List.copyOf(lines)));
    }
}
