package com.stockflow.inventory.internal.controller;

import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.Await;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.warehouse.api.PutawayTasks;
import jakarta.persistence.EntityManager;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The trial packing of a bin, as the 3D view reads it (owner decision 2026-12-04): for a putaway task's suggested bin
 * with the task's carton drawn as INCOMING, and for a bin read alone. Through the real filter chain, permission aspect
 * and warehouse scope.
 */
@SecuredProductionReceiptTest
class BinPackingHttpTest {

    private static final String RECEIVING = "HCM-RCV01";
    private static final String TASKS = "/api/v1/putaway-tasks";
    private static final String BIN_PACKING = "/api/v1/inventory/stock-packages/bin-packing";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ProductionReceivables receivables;
    @Autowired PutawayTasks putawayTasks;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc mvc;
    private UUID clerk;
    private UUID task;
    private String lpn;
    private String suggested;

    @BeforeEach
    void setUp() throws Exception {
        mvc = new SecuredMvc(mockMvc, decoder);
        clerk = staff("WAREHOUSE_STAFF", WAREHOUSE_HCM);
        ProductionReceivables.Receivable goods = receivables.sent(WAREHOUSE_HCM, 2, 20);
        UUID receiptId = receivables.onTheDock(goods, RECEIVING, 2, clerk).receiptId();
        Await.until("two putaway tasks", Duration.ofSeconds(20),
                () -> putawayTasks.tasksOfReceipt(receiptId).size() >= 2);
        task = putawayTasks.tasksOfReceipt(receiptId).stream()
                .filter(t -> t.stockPackageId() != null).findFirst().orElseThrow().id();
        String body = mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(TASKS + "/" + task))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        lpn = JsonPath.read(body, "$.data.lpn");
        suggested = JsonPath.read(body, "$.data.suggestions[0].locationCode");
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

    private UUID outsider() {
        UUID elsewhere = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", elsewhere,
                "D" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(Locale.ROOT)));
        return staff("WAREHOUSE_STAFF", elsewhere);
    }

    @Test
    @DisplayName("a suggested bin draws the task's carton as INCOMING, placed, and is not refused")
    void suggestedBinDrawsTheIncomingCarton() throws Exception {
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(TASKS + "/" + task + "/suggestions/" + suggested + "/packing")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.locationCode").value(suggested))
                .andExpect(jsonPath("$.data.drawable").value(true))
                .andExpect(jsonPath("$.data.fits").value(true))
                .andExpect(jsonPath("$.data.refusal").doesNotExist())
                .andExpect(jsonPath("$.data.widthM").isNumber())
                .andExpect(jsonPath("$.data.placed[?(@.kind == 'INCOMING')].lpn").value(Matchers.contains(lpn)))
                .andExpect(jsonPath("$.data.placed[?(@.kind == 'INCOMING')].widthMm")
                        .value(Matchers.everyItem(Matchers.greaterThan(0))));
    }

    @Test
    @DisplayName("a bin too small for the carton draws it left with NO_SPACE and names the refusal")
    void tooSmallBinIsRefused() throws Exception {
        tx.executeWithoutResult(s -> jdbc.update(
                """
                UPDATE warehouse.bin SET width = 0.05, length = 0.05
                 WHERE location_id = (SELECT id FROM warehouse.storage_location WHERE location_code = ?)""",
                suggested));
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(TASKS + "/" + task + "/suggestions/" + suggested + "/packing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fits").value(false))
                .andExpect(jsonPath("$.data.refusal").isNotEmpty())
                .andExpect(jsonPath("$.data.left[?(@.kind == 'INCOMING')].reason").value(Matchers.contains("NO_SPACE")));
    }

    @Test
    @DisplayName("a bin read alone draws what stands in it and names no refusal")
    void binAlone() throws Exception {
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(BIN_PACKING).param("locationCode", suggested))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.locationCode").value(suggested))
                .andExpect(jsonPath("$.data.refusal").doesNotExist())
                .andExpect(jsonPath("$.data.placed[?(@.kind == 'INCOMING')]").isEmpty());
    }

    @Test
    @DisplayName("an area is not a bin: 404")
    void areaIsNotABin() throws Exception {
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(BIN_PACKING).param("locationCode", RECEIVING))
                .andExpect(status().isNotFound());
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(TASKS + "/" + task + "/suggestions/" + RECEIVING + "/packing"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("staff of another warehouse are refused both readings")
    void outsiderRefused() throws Exception {
        UUID stranger = outsider();
        mvc.asRole(Role.WAREHOUSE_STAFF, stranger, get(BIN_PACKING).param("locationCode", suggested))
                .andExpect(status().isForbidden());
        mvc.asRole(Role.WAREHOUSE_STAFF, stranger,
                        get(TASKS + "/" + task + "/suggestions/" + suggested + "/packing"))
                .andExpect(status().isForbidden());
    }
    @Test
    @DisplayName("a shelf's packing lists every bin of the shelf, the suggested one among them")
    void shelfListsItsBins() throws Exception {
        String shelfCode = suggested.split("-")[1];
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(BIN_PACKING + "/shelf")
                        .param("warehouseId", WAREHOUSE_HCM.toString()).param("shelfCode", shelfCode.toLowerCase()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bins[*].locationCode").value(Matchers.hasItem(suggested)))
                .andExpect(jsonPath("$.data.bins[*].locationCode")
                        .value(Matchers.everyItem(Matchers.startsWith(suggested.substring(0, suggested.indexOf('-'))
                                + "-" + shelfCode + "-"))))
                .andExpect(jsonPath("$.data.bins[*].countHidden").value(Matchers.everyItem(Matchers.is(false))))
                .andExpect(jsonPath("$.data.bins[*].refusal").isEmpty());
    }

    @Test
    @DisplayName("a warehouse's packing lists only bins holding something, every carton with its real size")
    void warehouseListsTheBinsHoldingSomething() throws Exception {
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(BIN_PACKING + "/warehouse")
                        .param("warehouseId", WAREHOUSE_HCM.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bins").isArray())
                .andExpect(jsonPath("$.data.bins[*].placed[*].widthMm")
                        .value(Matchers.everyItem(Matchers.greaterThan(0))))
                .andExpect(jsonPath("$.data.bins[?(@.placed.length() == 0 && @.left.length() == 0 "
                        + "&& @.countHidden == false)]").isEmpty());
    }

    @Test
    @DisplayName("an unknown shelf has no bins; staff of another warehouse are refused both batch readings")
    void batchEdges() throws Exception {
        mvc.asRole(Role.WAREHOUSE_STAFF, clerk, get(BIN_PACKING + "/shelf")
                        .param("warehouseId", WAREHOUSE_HCM.toString()).param("shelfCode", "ZZ9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bins").isEmpty());
        UUID stranger = outsider();
        mvc.asRole(Role.WAREHOUSE_STAFF, stranger, get(BIN_PACKING + "/warehouse")
                        .param("warehouseId", WAREHOUSE_HCM.toString()))
                .andExpect(status().isForbidden());
        mvc.asRole(Role.WAREHOUSE_STAFF, stranger, get(BIN_PACKING + "/shelf")
                        .param("warehouseId", WAREHOUSE_HCM.toString()).param("shelfCode", "A01"))
                .andExpect(status().isForbidden());
    }
}
