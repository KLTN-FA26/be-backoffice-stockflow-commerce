package com.stockflow.reporting;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.CartonRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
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

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens R-1: {@code GET /api/v1/reports/stock-summary/lines} through the real filter chain, permission aspect
 * and data scope - a summary row drills down to its ledger lines under the summary's own permission and warehouse
 * rule, and the lines of the row add up to its columns (in and out), a move inside the warehouse not among them.
 */
@SecuredIntegrationTest
class StockSummaryLinesHttpIntegrationTest {

    private static final String SUMMARY = "/api/v1/reports/stock-summary";
    private static final String LINES = SUMMARY + "/lines";
    private static final String BIN = "HCM-B01-1-A";
    private static final String RECEIVING = "HCM-RCV01";
    /** Units in one carton of the fixture's SKU. */
    private static final int PER_CARTON = 2;

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    private SecuredMvc mvc;
    private UUID accountant;
    private UUID salesManager;
    private UUID salesStaff;
    private UUID manager;
    private UUID managerElsewhere;
    private UUID otherWarehouse;
    private String otherArea;
    private String sku;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        mvc = new SecuredMvc(mockMvc, decoder);
        today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(entityManager));
        sku = CustomerSkuRows.issueOn(jdbc, tx, com.stockflow.support.DemoData.CUSTOMER_ID, product, PER_CARTON).sku();
        otherWarehouse = Identifiers.newId();
        String prefix = "L" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(Locale.ROOT);
        otherArea = prefix + "-QC01";
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                     version, created_at)
                    VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", otherWarehouse, prefix);
            UUID location = Identifiers.newId();
            jdbc.update("INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code,"
                    + " is_pickable, is_putaway_target, status) VALUES (?, ?, 'AREA', ?, FALSE, FALSE, 'ACTIVE')",
                    location, otherWarehouse, otherArea);
            jdbc.update("INSERT INTO warehouse.area (id, warehouse_id, location_id, code, type, name, x, y, width, length,"
                    + " rotation, is_obstacle, status) VALUES (?, ?, ?, 'QC01', 'QUARANTINE', 'QC01', 1, 1, 5, 5, 0,"
                    + " FALSE, 'ACTIVE')", Identifiers.newId(), otherWarehouse, location);
        });
        accountant = staff("ACCOUNTANT");
        salesManager = staff("SALES_MANAGER");
        salesStaff = staff("SALES_STAFF");
        manager = staff("WAREHOUSE_MANAGER", WAREHOUSE_HCM);
        managerElsewhere = staff("WAREHOUSE_MANAGER", otherWarehouse);

        // HCM: three cartons in by adjustment, one of them written off again, one moved from receiving to a bin
        // (a move inside HCM: in no column). The other warehouse: two cartons in.
        UUID[] in = cartons(BIN, 3);
        for (UUID carton : in) {
            line("ADJUSTMENT", null, BIN, "STOCK_ADJUSTMENT", carton);
        }
        line("ADJUSTMENT", BIN, null, "STOCK_ADJUSTMENT", in[0]);
        line("MOVE", RECEIVING, BIN, "PUTAWAY_TASK", in[1]);
        for (UUID carton : cartons(otherArea, 2)) {
            line("ADJUSTMENT", null, otherArea, "STOCK_ADJUSTMENT", carton);
        }
    }

    private UUID staff(String role, UUID... warehouses) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            for (UUID warehouse : warehouses) {
                jdbc.update("""
                        INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                        VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
            }
        });
        return user;
    }

    /** {@code count} cartons of {@link #PER_CARTON} units of the SKU standing at {@code location}. */
    private UUID[] cartons(String location, int count) {
        return tx.execute(s -> CartonRows.stock(jdbc, sku, location, count, PER_CARTON, null, Instant.now()).stream()
                .map(CartonRows.Carton::id).toArray(UUID[]::new));
    }

    /** One ledger line naming {@code carton}, now. */
    private void line(String type, String from, String to, String referenceType, UUID carton) {
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO inventory.stock_movement (id, movement_type, sku, lot_number, from_location_code,
                    to_location_code, to_status, reference_type, reference_id, occurred_at, version, created_at,
                    stock_package_id)
                VALUES (?, ?, ?, 'UNTRACED', ?, ?, CASE WHEN CAST(? AS text) IS NULL THEN NULL ELSE 'AVAILABLE' END, ?, ?, ?, 0,
                        NOW(), ?)""",
                Identifiers.newId(), type, sku, from, to, to, referenceType, Identifiers.newId(),
                OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC), carton));
    }

    private JsonNode data(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    @Test
    @DisplayName("R-1: the sum of units per column of all a row's lines is the summary row's column; a move inside "
            + "the warehouse is not a line")
    void linesSumToTheRow() throws Exception {
        JsonNode row = data(mvc.asRole(Role.WAREHOUSE_MANAGER, manager, get(SUMMARY).param("sku", sku)
                .param("warehouseId", WAREHOUSE_HCM.toString())).andExpect(status().isOk()))
                .path("rows").path("items").get(0);
        JsonNode lines = data(mvc.asRole(Role.WAREHOUSE_MANAGER, manager, get(LINES)
                .param("warehouseId", WAREHOUSE_HCM.toString()).param("sku", sku.toLowerCase(Locale.ROOT)))
                .andExpect(status().isOk()));

        Map<String, Integer> sums = new HashMap<>();
        lines.path("items").forEach(line -> sums.merge(line.path("column").asText(), line.path("units").asInt(),
                Integer::sum));
        Map<String, String> columns = Map.of("RECEIVED", "received", "RETURNED", "returned", "PUT_BACK", "putBack",
                "PICKED", "picked", "ADJUSTED_IN", "adjustedIn", "ADJUSTED_OUT", "adjustedOut", "OTHER_IN", "otherIn",
                "OTHER_OUT", "otherOut");
        columns.forEach((column, field) -> assertThat(sums.getOrDefault(column, 0)).as(column)
                .isEqualTo(row.path(field).path("units").asInt()));
        assertThat(sums).containsEntry("ADJUSTED_IN", 3 * PER_CARTON).containsEntry("ADJUSTED_OUT", PER_CARTON);
        assertThat(lines.path("totalElements").asInt()).as("3 in, 1 out; the move inside HCM is not a line")
                .isEqualTo(4);
        JsonNode out = null;
        for (JsonNode line : lines.path("items")) {
            assertThat(line.path("movementType").asText()).isNotEqualTo("MOVE");
            assertThat(line.path("lpn").asText()).isNotBlank();
            if (line.path("column").asText().equals("ADJUSTED_OUT")) {
                out = line;
            }
        }
        assertThat(out).isNotNull();
        assertThat(out.path("units").asInt()).as("positive in an out column too").isEqualTo(PER_CARTON);
        assertThat(out.path("fromLocation").asText()).isEqualTo(BIN);
        assertThat(out.has("toLocation")).isFalse();
        assertThat(out.path("referenceType").asText()).isEqualTo("STOCK_ADJUSTMENT");

        // The accountant and the Sales Manager read the report, so they read its lines; the other warehouse's own.
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", otherWarehouse.toString())
                        .param("sku", sku))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.items[0].column").value("ADJUSTED_IN"))
                .andExpect(jsonPath("$.data.items[0].toLocation").value(otherArea));
        mvc.asRole(Role.SALES_MANAGER, salesManager, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                .param("sku", sku)).andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(4));
    }

    @Test
    @DisplayName("R-1: a warehouse manager of another warehouse is 403; Sales staff (no reporting-stock-summary grant) "
            + "403; the summary's days and a missing or unknown warehouse are refused as the summary refuses them")
    void scopeAndRefusals() throws Exception {
        mvc.asRole(Role.WAREHOUSE_MANAGER, managerElsewhere, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                        .param("sku", sku))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("OUT_OF_DATA_SCOPE"));
        mvc.asRole(Role.SALES_STAFF, salesStaff, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                .param("sku", sku)).andExpect(status().isForbidden());

        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                        .param("sku", sku).param("from", today.minusDays(400).toString())
                        .param("to", today.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                .param("sku", sku).param("size", "101")).andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("sku", sku)).andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString()))
                .andExpect(status().isBadRequest());
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", UUID.randomUUID().toString())
                        .param("sku", sku))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("WAREHOUSE_NOT_FOUND"));
        mvc.asRole(Role.ACCOUNTANT, accountant, get(LINES).param("warehouseId", WAREHOUSE_HCM.toString())
                        .param("sku", sku).param("from", today.minusDays(7).toString())
                        .param("to", today.minusDays(1).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
    }
}
