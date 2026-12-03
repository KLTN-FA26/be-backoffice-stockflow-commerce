package com.stockflow.warehouse;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.warehouse.internal.service.ListWarehousesQuery;
import com.stockflow.warehouse.internal.service.WarehouseLayoutService;
import com.stockflow.warehouse.internal.service.WarehouseSummary;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision SORT-DM-0303: the warehouse list - an admin catalog page - comes by
 * {@code coalesce(last_modified_at, created_at) DESC, id DESC}, not by prefix. The pickers that need the names in order
 * already ask for {@code sort=name,asc}.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class WarehouseListDefaultOrderIntegrationTest {

    @Autowired WarehouseLayoutService warehouses;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private List<WarehouseSummary> listed(String term, String sort) {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> warehouses.list(
                new ListWarehousesQuery(0, 100, term, null, sort))).items();
    }

    @Test
    @DisplayName("warehouses: the one changed last first, a never-modified one by its creation, a tie by id; a sort asked "
            + "for wins")
    void warehouseOrder() {
        String token = "SORTWH" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        List<UUID> ids = new ArrayList<>();
        Map<UUID, String> prefixes = new java.util.HashMap<>();
        for (int i = 0; i < 5; i++) {
            UUID id = Identifiers.newId();
            String prefix = ReferenceRows.warehousePrefix("S");
            ids.add(id);
            prefixes.put(id, prefix);
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                     version, created_at)
                    VALUES (?, ?, 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id, token + " " + prefix, prefix));
        }
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "warehouse.warehouse", ids);
        try {
            UpdatedOrderProbe.assertDefault(five, listed(token, null).stream().map(WarehouseSummary::id).toList());
            UpdatedOrderProbe.assertAscending(five, listed(token, "lastModifiedAt,asc").stream()
                    .map(WarehouseSummary::id).toList());
            List<UUID> byPrefix = ids.stream().sorted(Comparator.comparing(prefixes::get)).toList();
            assertThat(listed(token, "prefix,asc").stream().map(WarehouseSummary::id).toList())
                    .as("a sort asked for replaces the default").isEqualTo(byPrefix);
            SqlLog.assertUpdatedFirst("warehouse.warehouse", () -> listed(token, null));
        } finally {
            five.restore();
            tx.executeWithoutResult(s -> ids.forEach(id -> jdbc.update("DELETE FROM warehouse.warehouse WHERE id = ?", id)));
        }
    }
}
