package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The producer the current route gives each order line drawn from a pricing request (quote rework 18/12, THIET-KE-BE
 * D7): the route of the line's own request - the order's, or the SUPPLEMENT request that added it. One statement for
 * any number of lines. {@code tg_production_order_route_producer} (V20270421003100) reads the same join.
 */
@Repository
public class RouteProducerQueries {

    private final NamedParameterJdbcTemplate jdbc;

    RouteProducerQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Order line id to the producer its request's current route gives it; a line with no route is left out. */
    public Map<UUID, UUID> producersOf(Collection<UUID> orderLineIds) {
        Map<UUID, UUID> producers = new HashMap<>();
        if (orderLineIds.isEmpty()) {
            return producers;
        }
        jdbc.query("""
                SELECT ol.id AS order_line_id, rl.producer_id
                  FROM ordering.order_line ol
                  JOIN ordering.pricing_request_line prl ON prl.id = ol.pricing_request_line_id
                  JOIN ordering.pricing_request pr ON pr.id = prl.pricing_request_id
                  JOIN ordering.pricing_request_route_line rl
                    ON rl.route_id = pr.current_route_id AND rl.pricing_request_line_id = prl.id
                 WHERE ol.id IN (:ids)""", new MapSqlParameterSource("ids", List.copyOf(orderLineIds)),
                rs -> {
                    producers.put(rs.getObject("order_line_id", UUID.class), rs.getObject("producer_id", UUID.class));
                });
        return producers;
    }
}
