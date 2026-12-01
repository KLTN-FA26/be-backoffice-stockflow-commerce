package com.stockflow.order.internal.service;

import com.stockflow.order.api.FreightCharges;
import com.stockflow.order.api.ShippingFeeWaivers;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What the order module answers the freight P&L (VC-15; HOP-DONG-API §1.12, §4.1), over the demo seed's WF-02 orders
 * (one carton line each: 60 cartons of 1,000 cups): the SHIPPING_FEE line without VAT, the waiver without VAT (a
 * shipment brought back and a closure of the rest, as payment waived them with VAT), the lines' net cartons after units
 * were closed - two statements for any number of orders. Each test writes its rows in a transaction it rolls back, so
 * the demo rows stay as seeded.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class FreightChargesServiceIntegrationTest {

    private static final UUID ORDER = DemoData.demoId("demo:wf02:order");
    private static final UUID LINE = DemoData.demoId("demo:wf02:order-line");
    private static final UUID OTHER_ORDER = DemoData.demoId("demo:wf02b:order");

    @Autowired FreightCharges charges;
    @Autowired ShippingFeeWaivers waivers;
    @Autowired NamedParameterJdbcTemplate named;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @Test
    @DisplayName("VC-15, O-16: the fee without VAT, the waivers without VAT, net cartons after a closure; two statements")
    void charges() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            // A shipping fee of 2,000,000 at 8 %: 2,160,000 with VAT.
            jdbc.update("INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, "
                    + "currency) VALUES (?, ?, 'SHIPPING_FEE', NULL, 2000000, 8, 160000, 'VND')", UUID.randomUUID(),
                    ORDER);
            // Ten of the 60 cartons closed out of the line.
            jdbc.update("UPDATE ordering.order_line SET cancelled_quantity = 10000, freight_budget_per_carton = 7333.3333"
                    + " WHERE id = ?", LINE);
            // Payment waived a quarter of the fee, then a twentieth, with two closures of the rest (the shipments'
            // waivers are the other source: shipmentWaiversCount).
            for (int waived : new int[] {540000, 108000}) {
                jdbc.update("INSERT INTO ordering.order_remainder_closure (id, order_id, closure_id, reason_code, "
                        + "closed_at, shipping_fee_waived) VALUES (?, ?, ?, 'CUSTOMER_REQUEST', NOW(), ?)",
                        UUID.randomUUID(), ORDER, UUID.randomUUID(), waived);
            }
            assertThat(waivers.waivedOf(ORDER)).as("payment's waiver, with VAT").isEqualByComparingTo("648000");

            Map<UUID, FreightCharges.Charge> found = charges.of(List.of(ORDER, OTHER_ORDER, UUID.randomUUID()));
            assertThat(found).containsOnlyKeys(ORDER, OTHER_ORDER);

            FreightCharges.Charge charged = found.get(ORDER);
            assertThat(charged.orderNumber()).isEqualTo("SO-20261120-900001");
            assertThat(charged.customerId()).isEqualTo(DemoData.CUSTOMER_ID);
            assertThat(charged.shippingFeeExclVat()).as("the SHIPPING_FEE line only, not the plate")
                    .isEqualByComparingTo("2000000");
            assertThat(charged.waived()).as("648,000 with VAT is 600,000 of the fee without VAT")
                    .isEqualByComparingTo("600000");
            assertThat(charged.lines()).singleElement().satisfies(line -> {
                assertThat(line.orderLineId()).isEqualTo(LINE);
                assertThat(line.perCartonBudget()).isEqualByComparingTo("7333.3333");
                assertThat(line.netCartons()).isEqualTo(50);
            });

            FreightCharges.Charge none = found.get(OTHER_ORDER);
            assertThat(none.shippingFeeExclVat()).as("no SHIPPING_FEE line").isEqualByComparingTo("0");
            assertThat(none.waived()).isEqualByComparingTo("0");
            assertThat(none.lines()).singleElement().satisfies(line -> {
                assertThat(line.perCartonBudget()).isNull();
                assertThat(line.netCartons()).isEqualTo(60);
            });

            assertThat(charges.of(List.of())).isEmpty();
            NamedParameterJdbcTemplate counted = Mockito.spy(named);
            new FreightChargesService(counted).of(List.of(ORDER, OTHER_ORDER, UUID.randomUUID()));
            verify(counted, times(2)).query(anyString(), any(SqlParameterSource.class), any(RowCallbackHandler.class));
        });
    }

    @Test
    @DisplayName("WF-05 Q-19: a shipment brought back waives its share too, counted without VAT")
    void shipmentWaiversCount() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            // A delivered shipment of a demo order that has a shipping fee, brought back instead.
            Map<String, Object> row = jdbc.queryForMap("""
                    SELECT s.id, s.order_id, f.amount AS net, f.amount + f.tax_amount AS gross
                      FROM ordering.order_shipment s
                      JOIN ordering.order_fee_line f ON f.order_id = s.order_id AND f.kind = 'SHIPPING_FEE'
                     WHERE s.status = 'DELIVERED' AND s.units_closed_at IS NULL
                     ORDER BY s.id LIMIT 1""");
            UUID order = (UUID) row.get("order_id");
            BigDecimal net = (BigDecimal) row.get("net");
            BigDecimal gross = (BigDecimal) row.get("gross");
            BigDecimal before = charges.of(List.of(order)).get(order).waived();
            BigDecimal waived = gross.divide(BigDecimal.valueOf(4), 0, java.math.RoundingMode.DOWN);
            jdbc.update("UPDATE ordering.order_shipment SET status = 'RETURNED', units_closed_at = NOW(), "
                    + "closed_goods_value = 0, shipping_fee_waived = ? WHERE id = ?", waived, row.get("id"));

            BigDecimal after = charges.of(List.of(order)).get(order).waived();
            // Each figure is rounded to 4 decimals on its own, so their difference may be off by one in the last.
            assertThat(after.subtract(before)).isCloseTo(
                    waived.multiply(net).divide(gross, 4, java.math.RoundingMode.HALF_UP),
                    org.assertj.core.api.Assertions.within(new BigDecimal("0.0001")));
        });
    }

    @Test
    @DisplayName("The waiver without VAT is the fee's own net share of it, never above the fee")
    void waivedNet() {
        assertThat(FreightChargesService.waivedNet(new BigDecimal("540000"), new BigDecimal("2000000"),
                new BigDecimal("2160000"))).isEqualByComparingTo("500000");
        assertThat(FreightChargesService.waivedNet(new BigDecimal("1000"), new BigDecimal("3"), new BigDecimal("3.24")))
                .as("bounded by the fee").isEqualByComparingTo("3");
        assertThat(FreightChargesService.waivedNet(BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO)).isZero();
        assertThat(FreightChargesService.waivedNet(null, BigDecimal.TEN, BigDecimal.TEN)).isZero();
    }
}
