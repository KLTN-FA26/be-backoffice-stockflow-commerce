package com.stockflow.inventory;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.inventory.api.AllocateStockCommand;
import com.stockflow.inventory.api.AllocateStockResult;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.MoveReference;
import com.stockflow.inventory.api.ReclassifyStockPackagesCommand;
import com.stockflow.inventory.api.StockDisposition;
import com.stockflow.inventory.consumption.PickConsumption;
import com.stockflow.inventory.internal.domain.LotTrace;
import com.stockflow.inventory.internal.service.LotTraces;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.support.DemoData;
import com.stockflow.support.Holds;
import com.stockflow.support.ProductionReceiptTest;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens L-1: the lot list filtered by order, from inventory's own rows (it may not ask the order module). Three
 * production orders' lots of three SKUs put away at HCM; one order is allocated cartons of two of them and picks one
 * carton, another order is allocated the third: filtering by the first order lists the lot picked for it and the lot
 * only held for it, never the other order's lot - and keeps a clerk of another warehouse out.
 */
@ProductionReceiptTest
@AutoConfigureMockMvc
class LotTraceOrderFilterIntegrationTest {

    private static final String BIN = "HCM-B01-1-A";
    private static final String RECEIVING = "HCM-RCV01";

    @Autowired ProductionReceivables receivables;
    @Autowired InventoryService inventory;
    @Autowired PickConsumption consumption;
    @Autowired LotTraces traces;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc mvc;

    private UUID clerk;

    @BeforeEach
    void setUp() {
        clerk = tx.execute(s -> ReferenceRows.user(entityManager));
    }

    /** Two cartons of two units of a SKU of its own, received at HCM and put away: the lot of its production order. */
    private ProductionReceivables.Receivable stocked() {
        ProductionReceivables.Receivable goods = receivables.sent(DemoData.WAREHOUSE_HCM, 2, 2);
        GoodsReceipts.ReceiptView receipt = receivables.received(goods, RECEIVING, 2, clerk);
        List<String> lpns = receipt.lines().getFirst().packages().stream().map(GoodsReceipts.PackageView::lpn)
                .toList();
        tx.executeWithoutResult(s -> inventory.reclassifyStockPackages(new ReclassifyStockPackagesCommand(lpns, BIN,
                StockDisposition.AVAILABLE, MoveReference.PUTAWAY_TASK, Identifiers.newId(), clerk, "putaway")));
        return goods;
    }

    private UUID lotOf(ProductionReceivables.Receivable goods) {
        return jdbc.queryForObject("SELECT id FROM inventory.stock_lot WHERE production_order_id = ?", UUID.class,
                goods.productionOrderId());
    }

    private UUID order() {
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                                                     currency, placed_at, version, created_at)
                VALUES (?, ?, ?, ?, 'PENDING_PAYMENT', 1000, 'VND', NOW(), 0, NOW())""",
                order, "SO-20991228-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)),
                DemoData.CUSTOMER_ID, UUID.randomUUID()));
        return order;
    }

    /** {@code units} of each SKU held for the order and allocated to its cartons: the allocations, per SKU. */
    private List<AllocateStockResult.Allocation> allocated(UUID order, int units, String... skus) {
        tx.executeWithoutResult(s -> {
            for (String sku : skus) {
                Holds.units(inventory, order, sku, "HCM", units);
            }
        });
        return tx.execute(s -> inventory.allocate(new AllocateStockCommand(order, "HCM"))).allocations();
    }

    private List<UUID> lotsOf(UUID order, String sku) {
        return traces.lots(new LotTraces.Query(sku, null, null, null, null, order, 0, 20)).items().stream()
                .map(LotTrace.Summary::lotId).toList();
    }

    @Test
    @DisplayName("L-1: lots picked for the order and lots only held for it are listed, others not")
    void lotsOfAnOrder() throws Exception {
        ProductionReceivables.Receivable picked = stocked();
        ProductionReceivables.Receivable held = stocked();
        ProductionReceivables.Receivable other = stocked();
        UUID order = order();
        UUID otherOrder = order();

        List<AllocateStockResult.Allocation> allocations = allocated(order, 2, picked.sku(), held.sku());
        assertThat(allocations).flatExtracting(AllocateStockResult.Allocation::holds).as("one carton of each")
                .hasSize(2);
        UUID pick = allocations.stream().filter(a -> a.sku().equalsIgnoreCase(picked.sku())).findFirst().orElseThrow()
                .holds().getFirst().reservationId();
        tx.executeWithoutResult(s -> consumption.consumeForPick(pick, Identifiers.newId(), clerk));
        allocated(otherOrder, 2, other.sku());

        assertThat(lotsOf(order, null)).containsExactlyInAnyOrder(lotOf(picked), lotOf(held));
        assertThat(lotsOf(otherOrder, null)).containsExactly(lotOf(other));
        assertThat(lotsOf(order, other.sku())).as("the other order's SKU").isEmpty();
        assertThat(lotsOf(order, held.sku())).containsExactly(lotOf(held));
        assertThat(lotsOf(UUID.randomUUID(), null)).as("an order with no allocation and no ledger line").isEmpty();
        assertThat(traces.lots(new LotTraces.Query(null, null, null, null, null, order, 0, 20)).totalElements())
                .isEqualTo(2);

        // A clerk of another warehouse sees none of them; an HCM clerk sees both.
        CurrentUser elsewhere = new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_STAFF), Set.of(),
                DataScope.WAREHOUSE, Set.of("ZZZ"), Set.of(UUID.randomUUID()));
        CurrentUser hcm = new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_STAFF), Set.of(),
                DataScope.WAREHOUSE, Set.of("HCM"), Set.of(DemoData.WAREHOUSE_HCM));
        assertThat(WithCurrentUser.call(elsewhere, DataScope.WAREHOUSE, () -> lotsOf(order, null))).isEmpty();
        assertThat(WithCurrentUser.call(hcm, DataScope.WAREHOUSE, () -> lotsOf(order, null))).hasSize(2);

        // The HTTP API takes the order as a parameter.
        mvc.perform(get("/api/v1/inventory/lots").param("orderId", order.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2));
        mvc.perform(get("/api/v1/inventory/lots").param("orderId", otherOrder.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].lotId").value(lotOf(other).toString()));
    }
}
