package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Owner decision PICK-LPN-0303 (kltn-docs 07 §4.2 step 5): a pick line is confirmed by the carton's LPN alone. The bin
 * is guidance - the pick sheet and the route still show it - so {@code locationCode} in the body is optional, never
 * validated and never stored; the line records its own location. The carton check (BR-10) and idempotency are
 * unchanged, through the real filter chain, permission aspect and database.
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.test.context=pick-lpn-only", "stockflow.upload-inspection.enabled=false"})
class PickLpnOnlyConfirmationIntegrationTest {

    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String BASE = "/api/v1/fulfillment";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID picker;
    private ConfirmedOrders confirmedOrders;

    @BeforeEach
    void setUp() {
        coordinator = staff("WAREHOUSE_MANAGER");
        picker = staff("WAREHOUSE_STAFF");
        confirmedOrders = new ConfirmedOrders(context);
    }

    // ---- fixtures ----------------------------------------------------------------------------

    private UUID staff(String role) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            jdbc.update("""
                    INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                    VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, HCM);
        });
        return user;
    }

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return mvc.perform(request.header("Authorization", "Bearer " + value));
    }

    private ResultActions worker(String path, String body) throws Exception {
        var request = post(BASE + path);
        return as(picker, "WAREHOUSE_STAFF", body == null ? request : request.contentType("application/json")
                .content(body));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    /** A paid order of two cartons of a SKU of the customer's own, its pick task started: two OPEN lines. */
    private UUID startedTask() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID,
                DemoData.SKU_STOCKED, 2);
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 4);
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(issued, 2, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, coordinator);
        UUID task = UUID.fromString(data(as(coordinator, "WAREHOUSE_MANAGER", post(BASE + "/tasks")
                .contentType("application/json").content("{\"orderId\":\"" + order.orderId()
                        + "\",\"assignedUserId\":\"" + picker + "\"}")).andExpect(status().isCreated()))
                .path("taskId").asText());
        worker("/tasks/" + task + "/picking-start", null).andExpect(status().isOk());
        return task;
    }

    private List<Map<String, Object>> lines(UUID task) {
        return jdbc.queryForList("""
                SELECT id, location_code, lpn, status, scanned_location_code, scanned_code
                  FROM fulfillment.pick_line WHERE pick_id = ? ORDER BY sequence_no""", task);
    }

    private ResultActions confirm(UUID task, Object line, String body) throws Exception {
        return worker("/tasks/" + task + "/pick-lines/" + line + "/confirmation", body);
    }

    private static String lpnOnly(Object lpn) {
        return "{\"lpn\":\"" + lpn + "\"}";
    }

    private static String withBin(Object bin, Object lpn) {
        return "{\"locationCode\":\"" + bin + "\",\"lpn\":\"" + lpn + "\"}";
    }

    private int ledgerRows(Object line) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM inventory.stock_movement
                 WHERE reference_type = 'PICK_LINE' AND reference_id = ?::uuid""", Integer.class, line.toString());
    }

    // ---- tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("the carton's LPN alone confirms the line: picked, deducted once, and the line's own bin recorded")
    void lpnAloneConfirms() throws Exception {
        UUID task = startedTask();
        Map<String, Object> first = lines(task).get(0);

        confirm(task, first.get("id"), lpnOnly(first.get("lpn")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PICKED"));

        Map<String, Object> after = lines(task).get(0);
        assertThat(after.get("status")).isEqualTo("PICKED");
        assertThat(after.get("scanned_code")).isEqualTo(first.get("lpn"));
        assertThat(after.get("scanned_location_code")).as("the line's own location, nothing was scanned")
                .isEqualTo(first.get("location_code"));
        assertThat(ledgerRows(first.get("id"))).isEqualTo(1);
    }

    @Test
    @DisplayName("a locationCode in the body - the line's, another, or lower case - is accepted and ignored")
    void theBinIsIgnored() throws Exception {
        UUID task = startedTask();
        Map<String, Object> first = lines(task).get(0);
        Map<String, Object> second = lines(task).get(1);

        confirm(task, first.get("id"), withBin("NOT-A-BIN-AT-ALL", first.get("lpn")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PICKED"));
        confirm(task, second.get("id"), withBin(second.get("location_code").toString().toLowerCase(),
                second.get("lpn").toString().toLowerCase()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PICKED"));

        assertThat(lines(task)).allSatisfy(line -> {
            assertThat(line.get("status")).isEqualTo("PICKED");
            assertThat(line.get("scanned_location_code")).as("never the scanned value").isEqualTo(
                    line.get("location_code"));
        });
    }

    @Test
    @DisplayName("a wrong carton is PICK_ITEM_MISMATCH with or without a bin, naming the carton to take; nothing is written")
    void wrongCartonIsRefused() throws Exception {
        UUID task = startedTask();
        Map<String, Object> first = lines(task).get(0);
        Map<String, Object> second = lines(task).get(1);

        for (String body : new String[] {lpnOnly(second.get("lpn")), withBin(first.get("location_code"),
                second.get("lpn")), lpnOnly(first.get("location_code")), lpnOnly("NO-SUCH-LPN")}) {
            confirm(task, first.get("id"), body)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("PICK_ITEM_MISMATCH"))
                    .andExpect(jsonPath("$.details.expectedLpn").value(first.get("lpn")));
        }
        confirm(task, first.get("id"), "{\"locationCode\":\"" + first.get("location_code") + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("lpn"));

        assertThat(lines(task)).allSatisfy(line -> assertThat(line.get("status")).isEqualTo("OPEN"));
        assertThat(ledgerRows(first.get("id"))).isZero();
    }

    @Test
    @DisplayName("a retry of the same carton answers 200 with the line as it is, however it is sent, and deducts nothing twice")
    void retryIsIdempotent() throws Exception {
        UUID task = startedTask();
        Map<String, Object> first = lines(task).get(0);

        confirm(task, first.get("id"), lpnOnly(first.get("lpn"))).andExpect(status().isOk());
        for (String retry : new String[] {lpnOnly(first.get("lpn")), withBin(first.get("location_code"),
                first.get("lpn")), withBin("ELSEWHERE", first.get("lpn"))}) {
            confirm(task, first.get("id"), retry)
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PICKED"));
        }
        // Another carton on a picked line is still refused: the line is not open any more.
        confirm(task, first.get("id"), lpnOnly(lines(task).get(1).get("lpn")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PICK_LINE_NOT_OPEN"));

        assertThat(ledgerRows(first.get("id"))).isEqualTo(1);
    }

    @Test
    @DisplayName("a short pick still names the bin: another bin is PICK_LOCATION_MISMATCH and the line stays open")
    void shortPickStillChecksTheBin() throws Exception {
        UUID task = startedTask();
        Map<String, Object> first = lines(task).get(0);

        worker("/tasks/" + task + "/pick-lines/" + first.get("id") + "/short",
                "{\"locationCode\":\"NOT-THE-BIN\",\"reason\":\"NOT_FOUND\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PICK_LOCATION_MISMATCH"))
                .andExpect(jsonPath("$.details.expectedLocationCode").value(first.get("location_code")));

        assertThat(lines(task).get(0).get("status")).isEqualTo("OPEN");
    }
}
