package com.stockflow.reporting;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.fulfillment.api.FreightCosts;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.ShippedCartons;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The freight P&L through the real filter chain, permission aspect and database (VC-15; HOP-DONG-API §1.12, §3.5):
 * the loads of a period read in Vietnam time, an unpriced load counted and adding no cost, a vehicle shared by the
 * room each order took, and who may read it (V20270204000130: the Sales Manager, the accountant, the administrator).
 *
 * <p>The world, for a customer of its own (every figure is asked for that customer, so loads other tests dispatched on
 * the same days do not count): order 1 has line A, five cartons of 20 at a budget of 1,000 a carton, and line B, two
 * cartons of 10 at 2,000 (W_total 9,000), and a shipping fee of 900,000 excluding VAT; order 2 has two cartons of A,
 * no budget and no fee. Every carton is 60 x 40 x 40 cm except order 2's first, 60 x 40 x 20.</p>
 * <ul>
 *   <li>L1, dispatched 15/12 23:30 (+07) at 1,100,000: order 1's five A cartons (480,000 cm³) and order 2's small
 *       carton (48,000 cm³) - shares 10/11 and 1/11. A carton of order 2 scanned on and taken off before L1 left does
 *       not count;</li>
 *   <li>L2, dispatched 16/12 00:10 (+07) at 500,000: order 1's two B cartons - the 16th in Vietnam, the 15th in UTC;</li>
 *   <li>L3, dispatched 15/12 08:00 (+07) with no booked price: order 2's other carton.</li>
 * </ul>
 * The loads are written as rows, triggers off for their one transaction (the dispatch itself is
 * {@code DispatchService}'s tests' subject); the orders through the order repository and the cartons with
 * {@link ShippedCartons}.
 */
@SecuredIntegrationTest
class FreightPnlReportIntegrationTest {

    private static final AtomicLong ORDER_NUMBERS = new AtomicLong(760_000 + ThreadLocalRandom.current().nextInt(15_000));
    private static final ZoneOffset VN = ZoneOffset.ofHours(7);
    private static final String URL = "/api/v1/reports/freight-pnl";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired OrderRepository orderRepository;
    @Autowired FreightCosts costs;

    private SecuredMvc mvc;
    private UUID salesManager;
    private UUID accountant;
    private UUID salesStaff;
    private UUID customerId;

    private record World(UUID order1, UUID lineA, UUID lineB, UUID order2, UUID line2, UUID l1, UUID l2, UUID l3,
                         UUID carrier, UUID clerk, CustomerSkuRows.Issued skuA) {
    }

    @BeforeEach
    void setUp() {
        mvc = new SecuredMvc(mockMvc, decoder);
        salesManager = staff("SALES_MANAGER");
        accountant = staff("ACCOUNTANT");
        salesStaff = staff("SALES_STAFF");
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, full_name, email, tax_code, status, version, created_at)
                VALUES (?, 'Cong ty Van Tai Lai Lo', ?, ?, 'ACTIVE', 0, NOW())""", customerId,
                "pnl-" + customerId + "@example.com", "03" + (10_000_000 + ThreadLocalRandom.current()
                        .nextInt(89_999_999))));
    }

    private UUID staff(String role) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role));
        return user;
    }

    private World world() {
        UUID clerk = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID carrier = tx.execute(s -> ReferenceRows.truckCarrier(entityManager, "Xe tai PnL"));
        CustomerSkuRows.Issued skuA = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 20);
        CustomerSkuRows.Issued skuB = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10);
        UUID lineA = Identifiers.newId();
        UUID lineB = Identifiers.newId();
        UUID line2 = Identifiers.newId();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        UUID order1 = tx.execute(s -> orderRepository.save(Order.draft(OrderNumber.of(today,
                ORDER_NUMBERS.incrementAndGet()), customerId, Identifiers.newId(), List.of(
                cartons(lineA, skuA, 5, 20).withFreightBudgetPerCarton(new BigDecimal("1000")),
                cartons(lineB, skuB, 2, 10).withFreightBudgetPerCarton(new BigDecimal("2000"))),
                Instant.now())).id().value());
        UUID order2 = tx.execute(s -> orderRepository.save(Order.draft(OrderNumber.of(today,
                ORDER_NUMBERS.incrementAndGet()), customerId, Identifiers.newId(), List.of(
                cartons(line2, skuA, 2, 20)), Instant.now())).id().value());
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, currency)
                VALUES (?, ?, 'SHIPPING_FEE', NULL, 900000, 8, 72000, 'VND')""", Identifiers.newId(), order1));

        String lot = "LOT-PNL-" + order1.toString().substring(0, 8);
        ShippedCartons.Shipped a = ShippedCartons.ship(jdbc, tx, order1, lineA, skuA.sku(), 5, 20, lot + "A",
                "DELIVERED", clerk);
        ShippedCartons.Shipped b = ShippedCartons.ship(jdbc, tx, order1, lineB, skuB.sku(), 2, 10, lot + "B",
                "DELIVERED", clerk);
        ShippedCartons.Shipped small = ShippedCartons.ship(jdbc, tx, order2, line2, skuA.sku(), 1, 20, lot + "C",
                "DELIVERED", clerk);
        ShippedCartons.Shipped other = ShippedCartons.ship(jdbc, tx, order2, line2, skuA.sku(), 1, 20, lot + "D",
                "DELIVERED", clerk);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE fulfillment.package SET height_cm = 20 WHERE shipment_id = ?", small.shipmentId());
        });

        OffsetDateTime l1At = OffsetDateTime.of(2026, 12, 15, 23, 30, 0, 0, VN);
        UUID l1 = load(carrier, clerk, l1At, new BigDecimal("1100000"), a, small);
        // Scanned onto L1 and taken off before it left: not on the vehicle at dispatch.
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO fulfillment.dispatch_load_package (id, load_id, package_id, shipment_id, scan_id,
                        loaded_at, loaded_by, active, removed_at, removed_by)
                    SELECT gen_random_uuid(), ?, p.id, p.shipment_id, gen_random_uuid(), ?, ?, FALSE, ?, ?
                      FROM fulfillment.package p WHERE p.shipment_id = ?""",
                    l1, l1At.minusHours(3), clerk, l1At.minusHours(2), clerk, other.shipmentId());
        });
        UUID l2 = load(carrier, clerk, OffsetDateTime.of(2026, 12, 16, 0, 10, 0, 0, VN), new BigDecimal("500000"), b);
        UUID l3 = load(carrier, clerk, OffsetDateTime.of(2026, 12, 15, 8, 0, 0, 0, VN), null, other);
        return new World(order1, lineA, lineB, order2, line2, l1, l2, l3, carrier, clerk, skuA);
    }

    private static OrderLine cartons(UUID id, CustomerSkuRows.Issued sku, int cartons, int perCarton) {
        return Order.line(id, new Sku(sku.sku()), cartons * perCarton, Money.vnd(1_000), null)
                .withCartons(sku.uomConversionId(), cartons, perCarton);
    }

    /**
     * A load DISPATCHED at {@code at} carrying every carton of {@code shipments}, scanned on an hour before; priced as
     * a dispatcher's booking (no budget: the check was skipped) unless {@code price} is null.
     */
    private UUID load(UUID carrier, UUID by, OffsetDateTime at, BigDecimal price, ShippedCartons.Shipped... shipments) {
        UUID id = Identifiers.newId();
        String code = "LD-PNL-" + id.toString().replace("-", "").substring(20).toUpperCase(Locale.ROOT);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            int cartons = 0;
            for (ShippedCartons.Shipped shipped : shipments) {
                cartons += shipped.cartons().size();
            }
            jdbc.update("""
                    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, vehicle_plate,
                        driver_name, waybill_no, status, booked_at, booked_by, loading_started_at, loading_started_by,
                        dispatched_at, dispatched_by, carrier_representative, shipment_count, package_count, version,
                        created_at)
                    VALUES (?, ?, ?, ?, ?, '51C-12345', 'Tai xe', ?, 'DISPATCHED', ?, ?, ?, ?, ?, ?, 'Nguoi ky', ?, ?, 0,
                            NOW())""", id, code, Identifiers.newId(), DemoData.WAREHOUSE_HCM, carrier, code,
                    at.minusHours(3), by, at.minusHours(2), by, at, by, shipments.length, cartons);
            for (ShippedCartons.Shipped shipped : shipments) {
                jdbc.update("""
                        INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at,
                            added_by) VALUES (?, ?, ?, TRUE, ?, ?)""", Identifiers.newId(), id, shipped.shipmentId(),
                        at.minusHours(2), by);
                jdbc.update("""
                        INSERT INTO fulfillment.dispatch_load_package (id, load_id, package_id, shipment_id, scan_id,
                            loaded_at, loaded_by, active)
                        SELECT gen_random_uuid(), ?, p.id, p.shipment_id, gen_random_uuid(), ?, ?, TRUE
                          FROM fulfillment.package p WHERE p.shipment_id = ?""", id, at.minusHours(1), by,
                        shipped.shipmentId());
            }
        });
        if (price != null) {
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE fulfillment.dispatch_load SET booked_price = ?, booked_price_source = 'DISPATCHER',
                           booked_price_at = ?, freight_budget_status = 'NONE', overrun_threshold_percent = 10
                     WHERE id = ?""", price, at.minusHours(3), id));
        }
        return id;
    }

    @Test
    @DisplayName("FreightCosts: the loads of [from, to) in instants, each order's share of the room, cartons by line")
    void freightCostsShares() {
        World w = world();
        Instant from = OffsetDateTime.of(2026, 12, 15, 0, 0, 0, 0, VN).toInstant();
        Instant to = OffsetDateTime.of(2026, 12, 16, 0, 0, 0, 0, VN).toInstant();

        List<FreightCosts.LoadShare> shares = costs.dispatchedBetween(from, to, customerId);

        assertThat(shares).extracting(FreightCosts.LoadShare::loadId).containsOnly(w.l1(), w.l3());
        FreightCosts.LoadShare first = only(shares, w.l1(), w.order1());
        assertThat(first.bookedPrice()).isEqualByComparingTo("1100000");
        assertThat(first.share().doubleValue()).isCloseTo(10.0 / 11, within(1e-12));
        assertThat(first.shareByCount()).isFalse();
        assertThat(first.cartonsByOrderLine()).isEqualTo(Map.of(w.lineA(), 5));
        assertThat(first.dispatchedAt()).isEqualTo(OffsetDateTime.of(2026, 12, 15, 23, 30, 0, 0, VN).toInstant());
        FreightCosts.LoadShare small = only(shares, w.l1(), w.order2());
        assertThat(small.share().doubleValue()).as("the carton taken off before dispatch is not on the vehicle")
                .isCloseTo(1.0 / 11, within(1e-12));
        assertThat(small.cartonsByOrderLine()).isEqualTo(Map.of(w.line2(), 1));
        FreightCosts.LoadShare unpriced = only(shares, w.l3(), w.order2());
        assertThat(unpriced.bookedPrice()).isNull();
        assertThat(unpriced.share()).isEqualByComparingTo(BigDecimal.ONE);

        assertThat(costs.dispatchedBetween(from, to, DemoData.CUSTOMER_ID))
                .as("another customer's filter leaves these orders out")
                .noneMatch(s -> s.orderId().equals(w.order1()) || s.orderId().equals(w.order2()));
        assertThat(costs.dispatchedBetween(from, to, null)).extracting(FreightCosts.LoadShare::loadId)
                .contains(w.l1(), w.l3()).doesNotContain(w.l2());
    }

    private static FreightCosts.LoadShare only(List<FreightCosts.LoadShare> shares, UUID load, UUID order) {
        return shares.stream().filter(s -> s.loadId().equals(load) && s.orderId().equals(order)).findFirst()
                .orElseThrow();
    }

    @Test
    @DisplayName("Period in Vietnam time: 23:30 on the 15th is in to=15/12, 00:10 on the 16th is not; unpriced counted")
    void periodBoundariesInVietnamTime() throws Exception {
        World w = world();
        mvc.asRole(Role.SALES_MANAGER, salesManager, get(URL).param("from", "2026-12-01").param("to", "2026-12-15")
                        .param("customerId", customerId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.from").value("2026-12-01"))
                .andExpect(jsonPath("$.data.to").value("2026-12-15"))
                .andExpect(jsonPath("$.data.totals.orders").value(2))
                .andExpect(jsonPath("$.data.totals.loads").value(2))
                .andExpect(jsonPath("$.data.totals.unpricedLoads").value(1))
                .andExpect(jsonPath("$.data.totals.feeAllocated").value(500000))
                .andExpect(jsonPath("$.data.totals.cost").value(1100000))
                .andExpect(jsonPath("$.data.totals.margin").value(-600000))
                .andExpect(jsonPath("$.data.totals.marginPercent").value(-120.0))
                .andExpect(jsonPath("$.data.rows.totalElements").value(2))
                // Worst margin first.
                .andExpect(jsonPath("$.data.rows.items[0].orderId").value(w.order1().toString()))
                .andExpect(jsonPath("$.data.rows.items[0].customerId").value(customerId.toString()))
                .andExpect(jsonPath("$.data.rows.items[0].customerName").value("Cong ty Van Tai Lai Lo"))
                .andExpect(jsonPath("$.data.rows.items[0].fee").value(900000))
                // 900,000 x (5 x 1,000) / 9,000: B's two cartons left on the 16th.
                .andExpect(jsonPath("$.data.rows.items[0].feeAllocated").value(500000))
                .andExpect(jsonPath("$.data.rows.items[0].cost").value(1000000))
                .andExpect(jsonPath("$.data.rows.items[0].margin").value(-500000))
                .andExpect(jsonPath("$.data.rows.items[0].marginPercent").value(-100.0))
                .andExpect(jsonPath("$.data.rows.items[0].loads").value(1))
                .andExpect(jsonPath("$.data.rows.items[0].cartons").value(5))
                .andExpect(jsonPath("$.data.rows.items[0].unpricedLoads").value(0))
                .andExpect(jsonPath("$.data.rows.items[0].weightBasis").value("BUDGET"))
                .andExpect(jsonPath("$.data.rows.items[0].shareBasis").value("VOLUME"))
                .andExpect(jsonPath("$.data.rows.items[1].orderId").value(w.order2().toString()))
                .andExpect(jsonPath("$.data.rows.items[1].cost").value(100000))
                .andExpect(jsonPath("$.data.rows.items[1].feeAllocated").value(0))
                .andExpect(jsonPath("$.data.rows.items[1].marginPercent").doesNotExist())
                .andExpect(jsonPath("$.data.rows.items[1].loads").value(2))
                .andExpect(jsonPath("$.data.rows.items[1].unpricedLoads").value(1))
                .andExpect(jsonPath("$.data.rows.items[1].weightBasis").value("CARTONS"));

        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("from", "2026-12-16").param("to", "2026-12-16")
                        .param("customerId", customerId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.orders").value(1))
                .andExpect(jsonPath("$.data.totals.loads").value(1))
                .andExpect(jsonPath("$.data.totals.unpricedLoads").value(0))
                .andExpect(jsonPath("$.data.rows.items[0].orderId").value(w.order1().toString()))
                .andExpect(jsonPath("$.data.rows.items[0].feeAllocated").value(400000))
                .andExpect(jsonPath("$.data.rows.items[0].cost").value(500000))
                .andExpect(jsonPath("$.data.rows.items[0].margin").value(-100000))
                .andExpect(jsonPath("$.data.rows.items[0].marginPercent").value(-25.0))
                .andExpect(jsonPath("$.data.rows.items[0].cartons").value(2));

        mvc.asRole(Role.SALES_MANAGER, salesManager, get(URL).param("from", "2026-12-15").param("to", "2026-12-16")
                        .param("customerId", customerId.toString()).param("sort", "margin,desc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totals.loads").value(3))
                .andExpect(jsonPath("$.data.rows.items[0].orderId").value(w.order2().toString()))
                .andExpect(jsonPath("$.data.rows.items[1].feeAllocated").value(900000))
                .andExpect(jsonPath("$.data.rows.items[1].cost").value(1500000));
    }

    /**
     * Order 1's five A cartons brought back and delivered again on a load of their own, dispatched {@code at} at
     * 300,000: a second shipment whose cartons a redelivery pick picked ({@code pick.redelivery_case_id}). The pick is
     * written as a row, triggers off (the redelivery itself is {@code RedeliveryIntegrationTest}'s subject).
     */
    private UUID redelivered(World w, OffsetDateTime at) {
        ShippedCartons.Shipped again = ShippedCartons.ship(jdbc, tx, w.order1(), w.lineA(), w.skuA().sku(), 5, 20,
                "LOT-PNL-R-" + w.order1().toString().substring(0, 8), "DELIVERED", w.clerk());
        UUID pick = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                    INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at,
                                                  redelivery_case_id)
                    SELECT ?, order_id, order_number, warehouse_id, status, NOW(), ? FROM fulfillment.pick
                     WHERE order_id = ? LIMIT 1""", pick, Identifiers.newId(), w.order1());
            jdbc.update("""
                    UPDATE fulfillment.pick_line SET pick_id = ?
                     WHERE id IN (SELECT pick_line_id FROM fulfillment.package WHERE shipment_id = ?)""",
                    pick, again.shipmentId());
        });
        return load(w.carrier(), w.clerk(), at, new BigDecimal("300000"), again);
    }

    @Test
    @DisplayName("review fix 2026-12-01: a redelivery's cartons earn no second share of the fee - in the period of the "
            + "first trip and in the next one - while its truck is a cost")
    void aRedeliveryEarnsNoSecondShare() throws Exception {
        World w = world();
        UUID l4 = redelivered(w, OffsetDateTime.of(2026, 12, 16, 12, 0, 0, 0, VN));

        FreightCosts.LoadShare second = only(costs.dispatchedBetween(
                OffsetDateTime.of(2026, 12, 16, 0, 0, 0, 0, VN).toInstant(),
                OffsetDateTime.of(2026, 12, 17, 0, 0, 0, 0, VN).toInstant(), customerId), l4, w.order1());
        assertThat(second.cartonsByOrderLine()).isEqualTo(Map.of(w.lineA(), 5));
        assertThat(second.redeliveredByOrderLine()).isEqualTo(Map.of(w.lineA(), 5));
        assertThat(costs.firstDeliveredBefore(OffsetDateTime.of(2026, 12, 16, 0, 0, 0, 0, VN).toInstant(),
                List.of(w.order1()))).isEqualTo(Map.of(w.order1(), Map.of(w.lineA(), 5)));

        // The next period: B's two cartons earn 400,000; the redelivered A cartons nothing, their truck 300,000.
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("from", "2026-12-16").param("to", "2026-12-16")
                        .param("customerId", customerId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.items[0].orderId").value(w.order1().toString()))
                .andExpect(jsonPath("$.data.rows.items[0].feeAllocated").value(400000))
                .andExpect(jsonPath("$.data.rows.items[0].cost").value(800000))
                .andExpect(jsonPath("$.data.rows.items[0].loads").value(2))
                .andExpect(jsonPath("$.data.rows.items[0].cartons").value(7));

        // Both trips in one period: the whole fee once, every truck a cost.
        mvc.asRole(Role.SALES_MANAGER, salesManager, get(URL).param("from", "2026-12-15").param("to", "2026-12-16")
                        .param("customerId", customerId.toString()).param("sort", "orderNumber"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.items[0].orderId").value(w.order1().toString()))
                .andExpect(jsonPath("$.data.rows.items[0].feeAllocated").value(900000))
                .andExpect(jsonPath("$.data.rows.items[0].cost").value(1800000));
    }

    @Test
    @DisplayName("Read by the Sales Manager and the accountant; not by Sales staff (no grant)")
    void permissions() throws Exception {
        mvc.asRole(Role.SALES_MANAGER, salesManager, get(URL)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.to").value(LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).toString()));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL)).andExpect(status().isOk());
        mvc.asRole(Role.SALES_STAFF, salesStaff, get(URL)).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Refused: more than 366 days (400), an unknown customer (404), a sort outside the list (400)")
    void refusals() throws Exception {
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("from", "2025-01-01").param("to", "2026-12-15"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("from", "2026-12-15").param("to", "2026-12-01"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("customerId", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_FOUND"));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(URL).param("sort", "fee"))
                .andExpect(status().isBadRequest());
    }
}
