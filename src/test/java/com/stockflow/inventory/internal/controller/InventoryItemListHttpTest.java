package com.stockflow.inventory.internal.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.common.security.RoleMatrixView;
import com.stockflow.identity.api.UpdateRolePermissionsCommand;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.SecuredProductionReceiptTest;
import com.stockflow.support.ThreadStatements;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #555: the inventory item list with its stock, through the real filter chain, permission aspect and data scope. The
 * fixture is two cartons of 1000 received into HCM's receiving area: in stock, INBOUND, so on hand and not available.
 */
@SecuredProductionReceiptTest
@TestPropertySource(properties = ThreadStatements.PROPERTY)
class InventoryItemListHttpTest {

    private static final String RECEIVING = "HCM-RCV01";
    private static final String ITEMS = "/api/v1/inventory/items";
    /** The role whose grants a test rewrites; restored afterwards, as InventoryItemSecurityIntegrationTest does. */
    private static final String REWRITTEN_ROLE = "ACCOUNTANT";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ProductionReceivables receivables;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired IdentityService identity;
    @Autowired ObjectMapper json;

    private SecuredMvc mvc;
    private UUID manager;
    private String sku;
    private List<String> originalPermissions;

    @BeforeEach
    void setUp() {
        mvc = new SecuredMvc(mockMvc, decoder);
        // The grants first: a fixture below that throws must not leave the restore with nothing to write back.
        originalPermissions = identity.roleMatrix(REWRITTEN_ROLE).groups().stream()
                .flatMap(group -> group.resources().stream())
                .flatMap(resource -> resource.actions().stream()
                        .filter(RoleMatrixView.ActionChip::granted)
                        .map(action -> resource.code() + ":" + action.action().name()))
                .toList();
        manager = staff("WAREHOUSE_MANAGER", WAREHOUSE_HCM);
        UUID clerk = staff("WAREHOUSE_STAFF", WAREHOUSE_HCM);
        ProductionReceivables.Receivable goods = receivables.sent(WAREHOUSE_HCM, 2, 1000);
        sku = goods.sku();
        receivables.onTheDock(goods, RECEIVING, 2, clerk);
    }

    /**
     * Skipped when {@link #setUp} failed before reading the grants: a null list is an empty one to
     * {@code updateRolePermissions}, which would strip every declared grant of the role for every later test of the
     * shared context (the 403s of a whole build once a fixture broke).
     */
    @AfterEach
    void restorePermissions() {
        if (originalPermissions == null) {
            return;
        }
        identity.updateRolePermissions(new UpdateRolePermissionsCommand(
                REWRITTEN_ROLE, identity.roleMatrix(REWRITTEN_ROLE).version(), originalPermissions));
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

    private UUID warehouseOfItsOwn() {
        UUID elsewhere = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", elsewhere,
                "D" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(Locale.ROOT)));
        return elsewhere;
    }

    private ResultActions asManager(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.asRole(Role.WAREHOUSE_MANAGER, manager, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .path("data");
    }

    @Test
    @DisplayName("each figure is the sum of the SKU's own levels (GET /stock-levels), for the same caller")
    void figuresAreTheLevelsSummed() throws Exception {
        JsonNode levels = data(asManager(get("/api/v1/inventory/stock-levels").param("sku", sku)));
        JsonNode row = data(asManager(get(ITEMS).param("sku", sku))).path("items").get(0);

        for (String figure : List.of("onHand", "available", "reserved", "allocated", "atp", "onHandCartons",
                "availableCartons", "atpCartons")) {
            int summed = 0;
            for (JsonNode level : levels) {
                summed += level.path(figure).asInt();
            }
            assertThat(row.path(figure).asInt()).as(figure).isEqualTo(summed);
        }
        assertThat(row.path("onHand").asInt()).isEqualTo(2000);
        assertThat(row.path("byStatus").path("INBOUND").asInt()).isEqualTo(2000);
        assertThat(row.path("warehouses").get(0).path("code").asText()).isEqualTo("HCM");
        assertThat(row.path("lotCount").asInt()).isEqualTo(1);
        assertThat(row.hasNonNull("lastMovementAt")).isTrue();
        assertThat(row.hasNonNull("productName")).isTrue();
        // The fields of before #555 keep their names.
        assertThat(row.hasNonNull("id")).isTrue();
        assertThat(row.path("unitOfMeasure").isMissingNode()).isFalse();
    }

    @Test
    @DisplayName("inStock and hasHeld filter on the stock of the warehouses shown")
    void filters() throws Exception {
        asManager(get(ITEMS).param("sku", sku).param("inStock", "true"))
                .andExpect(jsonPath("$.data.totalElements").value(1));
        asManager(get(ITEMS).param("sku", sku).param("inStock", "false"))
                .andExpect(jsonPath("$.data.totalElements").value(0));
        asManager(get(ITEMS).param("sku", sku).param("hasHeld", "true"))
                .andExpect(jsonPath("$.data.totalElements").value(0));
        asManager(get(ITEMS).param("sku", sku).param("hasHeld", "false"))
                .andExpect(jsonPath("$.data.totalElements").value(1));
        asManager(get(ITEMS).param("sku", sku).param("sort", "onHand,desc")).andExpect(status().isOk());
        asManager(get(ITEMS).param("sort", "atp,desc")).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BR-SEC-002: another warehouse is 403; its staff see the SKU with nothing in stock")
    void scope() throws Exception {
        UUID elsewhere = warehouseOfItsOwn();
        String prefix = jdbc.queryForObject("SELECT prefix FROM warehouse.warehouse WHERE id = ?", String.class,
                elsewhere);
        asManager(get(ITEMS).param("warehouse", prefix)).andExpect(status().isForbidden());

        UUID outsider = staff("WAREHOUSE_MANAGER", elsewhere);
        JsonNode row = data(mvc.asRole(Role.WAREHOUSE_MANAGER, outsider, get(ITEMS).param("sku", sku)))
                .path("items").get(0);
        assertThat(row.path("onHand").asInt()).isZero();
        assertThat(row.path("warehouses").size()).isZero();
        assertThat(row.hasNonNull("lastMovementAt")).isFalse();
    }

    @Test
    @DisplayName("reading items is not reading stock: without inventory-stock-items:READ the stock is null")
    void stockNeedsItsOwnPermission() throws Exception {
        identity.updateRolePermissions(new UpdateRolePermissionsCommand(REWRITTEN_ROLE,
                identity.roleMatrix(REWRITTEN_ROLE).version(), List.of("inventory-inventory-items:READ")));
        UUID reader = staff(REWRITTEN_ROLE, WAREHOUSE_HCM);

        JsonNode row = data(mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS).param("sku", sku)))
                .path("items").get(0);
        assertThat(row.path("sku").asText()).isEqualTo(sku);
        assertThat(row.hasNonNull("onHand")).isFalse();
        assertThat(row.hasNonNull("warehouses")).isFalse();
        mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS).param("inStock", "true")).andExpect(status().isForbidden());
        mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS).param("sort", "onHand,desc"))
                .andExpect(status().isForbidden());
        mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS).param("sort", "sku,desc")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("#571: the item and its row name the customer owning the SKU, with inventory-inventory-items:READ alone")
    void ownerNeedsNoMorePermission() throws Exception {
        identity.updateRolePermissions(new UpdateRolePermissionsCommand(REWRITTEN_ROLE,
                identity.roleMatrix(REWRITTEN_ROLE).version(), List.of("inventory-inventory-items:READ")));
        UUID reader = staff(REWRITTEN_ROLE, WAREHOUSE_HCM);
        var owner = jdbc.queryForMap("""
                SELECT s.id AS sku_id, s.product_id, c.id AS customer_id, c.full_name
                  FROM product.customer_skus s JOIN customer.customer c ON c.id = s.customer_id
                 WHERE s.sku = ?""", sku);

        JsonNode row = data(mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS).param("sku", sku))).path("items").get(0);
        JsonNode item = data(mvc.asRole(Role.ACCOUNTANT, reader, get(ITEMS + "/" + row.path("id").asText())));

        for (JsonNode shown : List.of(row, item)) {
            assertThat(shown.path("customerSkuId").asText()).isEqualTo(owner.get("sku_id").toString());
            assertThat(shown.path("productId").asText()).isEqualTo(owner.get("product_id").toString());
            assertThat(shown.path("ownerCustomerId").asText()).isEqualTo(owner.get("customer_id").toString());
            assertThat(shown.path("ownerCustomerName").asText()).isEqualTo(owner.get("full_name"));
            assertThat(shown.hasNonNull("ownerCustomerCode")).isTrue();
            assertThat(shown.hasNonNull("productName")).isTrue();
        }
    }

    @Test
    @DisplayName("a page costs a fixed number of statements, however many rows it has")
    void statementsDoNotGrowWithRows() throws Exception {
        UUID clerk = staff("WAREHOUSE_STAFF", WAREHOUSE_HCM);
        for (int i = 0; i < 2; i++) {
            receivables.onTheDock(receivables.sent(WAREHOUSE_HCM, 1, 1000), RECEIVING, 1, clerk);
        }
        long one = statements(() -> get(ITEMS).param("inStock", "true").param("size", "1"));
        long three = statements(() -> get(ITEMS).param("inStock", "true").param("size", "3"));

        // Both pages are full, so both count. The names may take one more read when a page mixes a customer's SKUs
        // with catalogue variants (SkuNamesAdapter reads the second table only for codes the first did not know).
        assertThat(three).isBetween(one, one + 1);
    }

    /** Statements of the request, the second time it runs: the first warms the caches and resolves the token. */
    private long statements(Supplier<MockHttpServletRequestBuilder> request) throws Exception {
        asManager(request.get()).andExpect(status().isOk());
        ThreadStatements.reset();
        asManager(request.get()).andExpect(status().isOk());
        return ThreadStatements.count();
    }
}
