package com.stockflow.order.internal.service;

import com.stockflow.common.persistence.IdLists;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.FreightCharges;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The order module's answer to the freight P&L about what orders charged for shipping (VC-15; HOP-DONG-API §1.12): two
 * statements for any number of orders - the orders with their SHIPPING_FEE line and what of it was waived, then their
 * lines - so a report over a period never loads an order or asks once per order.
 *
 * <p><b>Only the SHIPPING_FEE line.</b> An address change's surcharge and a redelivery or failed trip's fee are other
 * money for other work (O-16), so they are not set against the vehicles booked for the delivery.</p>
 *
 * <p><b>The waiver without VAT.</b> What was waived because goods did not reach the customer (WF-05 Q-19) is kept with
 * VAT, on the shipments ({@code order_shipment.shipping_fee_waived}) and the closures of the rest
 * ({@code order_remainder_closure.shipping_fee_waived}), the sum {@code ShippingFeeWaivers.waivedOf} answers. The P&L
 * compares the fee without VAT with costs without VAT, so the waiver is scaled by the fee's own net-to-gross ratio
 * here; subtracting a gross figure from a net one would understate the revenue by the VAT of the waiver.</p>
 */
@Component
class FreightChargesService implements FreightCharges {

    private static final int SCALE = 4;

    private final NamedParameterJdbcTemplate jdbc;

    FreightChargesService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Charge> of(Collection<UUID> orderIds) {
        Set<UUID> ids = orderIds == null ? Set.of()
                : orderIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource("ids", IdLists.uuidArray(ids))
                .addValue("shippingFee", FeeKind.SHIPPING_FEE.name());

        Map<UUID, List<Line>> lines = new HashMap<>();
        jdbc.query("""
                        SELECT order_id, id, freight_budget_per_carton,
                               CASE WHEN units_per_carton IS NULL THEN 0
                                    ELSE (quantity - cancelled_quantity) / units_per_carton END AS net_cartons
                          FROM ordering.order_line
                         WHERE order_id = ANY(CAST(:ids AS uuid[]))
                         ORDER BY order_id, id""", params,
                rs -> {
                    lines.computeIfAbsent(rs.getObject("order_id", UUID.class), k -> new ArrayList<>())
                            .add(new Line(rs.getObject("id", UUID.class), rs.getBigDecimal("freight_budget_per_carton"),
                                    rs.getInt("net_cartons")));
                });

        Map<UUID, Charge> charges = new LinkedHashMap<>();
        jdbc.query("""
                        SELECT o.id, o.order_number, o.customer_id,
                               COALESCE(f.net, 0) AS fee_net,
                               COALESCE(f.gross, 0) AS fee_gross,
                               COALESCE((SELECT SUM(s.shipping_fee_waived) FROM ordering.order_shipment s
                                          WHERE s.order_id = o.id), 0)
                             + COALESCE((SELECT SUM(c.shipping_fee_waived) FROM ordering.order_remainder_closure c
                                          WHERE c.order_id = o.id), 0) AS waived_gross
                          FROM ordering.customer_order o
                          LEFT JOIN (SELECT order_id, SUM(amount) AS net, SUM(amount + tax_amount) AS gross
                                       FROM ordering.order_fee_line
                                      WHERE kind = :shippingFee AND order_id = ANY(CAST(:ids AS uuid[]))
                                      GROUP BY order_id) f ON f.order_id = o.id
                         WHERE o.id = ANY(CAST(:ids AS uuid[]))
                         ORDER BY o.id""", params,
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    BigDecimal net = rs.getBigDecimal("fee_net").setScale(SCALE, RoundingMode.HALF_UP);
                    charges.put(id, new Charge(id, rs.getString("order_number"),
                            rs.getObject("customer_id", UUID.class), net,
                            waivedNet(rs.getBigDecimal("waived_gross"), net, rs.getBigDecimal("fee_gross")),
                            List.copyOf(lines.getOrDefault(id, List.of()))));
                });
        return charges;
    }

    /** The waiver, kept with VAT, as the part of the fee without VAT it stands for; never above the fee. */
    static BigDecimal waivedNet(BigDecimal waivedGross, BigDecimal feeNet, BigDecimal feeGross) {
        if (waivedGross == null || waivedGross.signum() <= 0 || feeGross == null || feeGross.signum() <= 0) {
            return BigDecimal.ZERO.setScale(SCALE, RoundingMode.UNNECESSARY);
        }
        BigDecimal scaled = waivedGross.multiply(feeNet).divide(feeGross, SCALE, RoundingMode.HALF_UP);
        return scaled.min(feeNet);
    }
}
