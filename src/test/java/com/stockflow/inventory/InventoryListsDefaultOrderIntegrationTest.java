package com.stockflow.inventory;

import com.stockflow.common.security.DataScope;
import com.stockflow.inventory.internal.service.CycleCounts;
import com.stockflow.inventory.internal.service.InventoryItems;
import com.stockflow.inventory.internal.service.StockPackageLookup;
import com.stockflow.inventory.internal.service.StockOperations;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RowClones;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Owner decision SORT-COL-0303 for the inventory lists that are not a lookup or a ledger: stock adjustments and cycle
 * counts come by the one changed last. (Inventory items by SKU, cartons by LPN, stock by location and the ledger keep their
 * order: SORT-DM-0303 is still open for the first two, the others are lookups and a ledger.) The {@code ORDER BY} each
 * sends to the database is read ({@link SqlLog}).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class InventoryListsDefaultOrderIntegrationTest {

    @Autowired StockOperations adjustments;
    @Autowired CycleCounts cycleCounts;
    @Autowired InventoryItems items;
    @Autowired StockPackageLookup cartons;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /inventory/adjustments and GET /cycle-counts: changed last first")
    void lists() {
        SqlLog.assertUpdatedFirst("inventory.stock_adjustment", () -> asAdmin(() -> adjustments.adjustments(null, null,
                null, 0, 20, null)));
        SqlLog.assertOrder("inventory.cycle_count", () -> asAdmin(() -> cycleCounts.list(null, null, null, true, 0, 20)),
                Pattern.compile("coalesce\\(c\\.last_modified_at, c\\.created_at\\) desc, c\\.id desc"));
    }

    @Test
    @DisplayName("cycle counts: the one changed last first, a never-modified one by its creation, a tie by id")
    void cycleCountOrder() {
        UUID template = jdbc.queryForObject("SELECT id FROM inventory.cycle_count ORDER BY id LIMIT 1", UUID.class);
        var ids = RowClones.five(jdbc, tx, "inventory.cycle_count", template);
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "inventory.cycle_count", ids);
        try {
            var listed = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> cycleCounts.list(null, null, null, true,
                    0, 50)).items().stream().map(com.stockflow.inventory.internal.service.CycleCountSummary::id).toList();
            UpdatedOrderProbe.assertDefault(five, listed);
        } finally {
            RowClones.delete(jdbc, tx, "inventory.cycle_count", ids);
        }
    }

    @Test
    @DisplayName("GET /inventory/items and /inventory/stock-packages (SORT-DM-0303): changed last first; a sort asked for "
            + "(a picker's sku, a lookup's lpn) wins")
    void itemsAndCartons() {
        SqlLog.assertUpdatedFirst("inventory.inventory_items", () -> asAdmin(() -> items.search(
                new InventoryItems.ItemQuery(null, null, null, null, null, null, 0, 20, false))));
        SqlLog.assertOrder("inventory.inventory_items", () -> asAdmin(() -> items.search(
                new InventoryItems.ItemQuery(null, null, null, null, null, "sku,asc", 0, 20, false))),
                Pattern.compile("i\\.sku asc nulls last, i\\.id asc"));
        SqlLog.assertOrder("inventory.stock_package", () -> asAdmin(() -> cartons.cartons(
                new StockPackageLookup.CartonQuery(null, null, java.util.List.of(), 0, 20, null))),
                Pattern.compile("coalesce\\(b\\.last_modified_at, b\\.created_at\\) desc, b\\.stock_package_id desc"));
        SqlLog.assertOrder("inventory.stock_package", () -> asAdmin(() -> cartons.cartons(
                new StockPackageLookup.CartonQuery(null, null, java.util.List.of(), 0, 20, "lpn,asc"))),
                Pattern.compile("b\\.lpn asc, b\\.stock_package_id asc"));
    }
}
