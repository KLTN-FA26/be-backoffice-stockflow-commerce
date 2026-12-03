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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The shipping labels are issued by the server when the check session starts (owner decisions LC-IN-0212,
 * LC-MOBPHAT-0212; kltn-docs 08 §4.3) - from the web station or the mobile app alike - through the real filter chain,
 * permission aspect and database: {@code packing-start} gives every carton its version 1 label; a second start, and
 * {@code carton-labels} after it, change nothing; the mobile flow (start, LPN, label) needs no label call; an unmeasured
 * carton spec starts the session without labels and the next start issues them once it is measured.
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.test.context=carton-labels-at-start",
        // Contract files are scanned as every upload is; no ClamAV runs in tests.
        "stockflow.upload-inspection.enabled=false"})
class CartonLabelsAtStartIntegrationTest {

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

    private ResultActions worker(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    private ResultActions manager(MockHttpServletRequestBuilder request) throws Exception {
        return as(coordinator, "WAREHOUSE_MANAGER", request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private ResultActions send(String path, String body) throws Exception {
        var request = post(BASE + path);
        return worker(body == null ? request : request.contentType("application/json").content(body));
    }

    /** A paid order of two cartons of a SKU of the customer's own, picked to dispatch: the task PICKED. */
    private UUID pickedTask() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID,
                DemoData.SKU_STOCKED, 2);
        CartonStationSupport.giveCartonsASize(tx, jdbc, issued.sku());
        return pickedTask(issued);
    }

    private UUID pickedTask(CustomerSkuRows.Issued issued) throws Exception {
        CustomerSkuRows.stock(jdbc, tx, issued.sku(), 4);
        ConfirmedOrders.Signed signed = confirmedOrders.signed(DemoData.CUSTOMER_ID, ConfirmedOrders.paidOnSigning(),
                ConfirmedOrders.Line.cartons(issued, 2, 6_000_000));
        OrderSummary order = confirmedOrders.release(confirmedOrders.pay(signed).orderId(), HCM, coordinator);
        UUID task = UUID.fromString(data(manager(post(BASE + "/tasks").contentType("application/json")
                .content("{\"orderId\":\"" + order.orderId() + "\",\"assignedUserId\":\"" + picker + "\"}"))
                .andExpect(status().isCreated())).path("taskId").asText());
        send("/tasks/" + task + "/picking-start", null).andExpect(status().isOk());
        for (Map<String, Object> line : jdbc.queryForList(
                "SELECT id, location_code, lpn AS scan FROM fulfillment.pick_line WHERE pick_id = ?", task)) {
            send("/tasks/" + task + "/pick-lines/" + line.get("id") + "/confirmation", "{\"locationCode\":\""
                    + line.get("location_code") + "\",\"lpn\":\"" + line.get("scan") + "\"}")
                    .andExpect(status().isOk());
        }
        send("/tasks/" + task + "/picking-completion", null).andExpect(status().isOk());
        return task;
    }

    /** The label of every carton of the task as the database holds it: lpn, code, version, when, who; and the prints. */
    private List<Map<String, Object>> labelRows(UUID task) {
        return jdbc.queryForList("""
                SELECT p.lpn, p.label_code, p.label_version, p.labeled_at, p.labeled_by, p.status,
                       (SELECT count(*) FROM fulfillment.package_label_print h WHERE h.package_id = p.id) AS prints
                  FROM fulfillment.package p JOIN fulfillment.pack k ON k.id = p.pack_id
                 WHERE k.pick_id = ? ORDER BY p.package_no""", task);
    }

    private static List<String> barcodes(JsonNode session) {
        List<String> out = new ArrayList<>();
        session.path("cartons").forEach(c -> out.add(c.path("labelBarcode").asText()));
        return out;
    }

    // ---- tests -------------------------------------------------------------------------------

    @Test
    @DisplayName("packing-start issues version 1 labels for every carton in the same call; a second start and "
            + "carton-labels after it change nothing")
    void startIssuesTheLabelsAndEverythingAfterIsANoOp() throws Exception {
        UUID task = pickedTask();

        JsonNode started = data(send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk()));

        assertThat(started.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(started.path("cartons")).hasSize(2).allSatisfy(c -> {
            assertThat(c.path("labelVersion").asInt()).isEqualTo(1);
            assertThat(c.path("labelBarcode").asText()).matches(".+-C\\d+-V1");
            assertThat(c.path("status").asText()).isEqualTo("TO_CHECK");
        });
        assertThat(started.path("labelsToPrint").asInt()).isZero();
        assertThat(started.path("skusWithoutCartonSpec")).isEmpty();
        List<Map<String, Object>> issued = labelRows(task);
        assertThat(issued).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("label_version")).isEqualTo(1);
            assertThat(row.get("prints")).isEqualTo(1L);
            assertThat(row.get("status")).isEqualTo("TO_CHECK");
        });

        JsonNode again = data(send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk()));
        assertThat(barcodes(again)).containsExactlyElementsOf(barcodes(started));
        assertThat(labelRows(task)).isEqualTo(issued);

        JsonNode labelled = data(send("/tasks/" + task + "/carton-labels", null).andExpect(status().isOk()));
        assertThat(barcodes(labelled)).containsExactlyElementsOf(barcodes(started));
        assertThat(labelRows(task)).isEqualTo(issued);
    }

    @Test
    @DisplayName("the mobile flow - packing-start, carton-checks, carton-label-scans - reaches LABELED without "
            + "carton-labels, and the web can print the labels afterwards")
    void mobileFlowNeedsNoLabelCall() throws Exception {
        UUID task = pickedTask();
        JsonNode started = data(send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk()));

        for (JsonNode carton : started.path("cartons")) {
            String lpn = carton.path("lpn").asText();
            send("/tasks/" + task + "/carton-checks", "{\"lpn\":\"" + lpn + "\"}").andExpect(status().isOk());
            send("/tasks/" + task + "/carton-label-scans", "{\"lpn\":\"" + lpn + "\",\"labelCode\":\""
                    + carton.path("labelBarcode").asText() + "\"}").andExpect(status().isOk());
        }

        assertThat(labelRows(task)).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("LABELED");
            assertThat(row.get("label_version")).isEqualTo(1);
            assertThat(row.get("prints")).isEqualTo(1L);
        });
        // Web prints afterwards: the labels the mobile app never printed.
        worker(post(BASE + "/tasks/" + task + "/shipping-labels").header("Accept", "application/pdf, application/json"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("a carton spec with no size starts the session without labels; carton-labels says why (422); once "
            + "the spec is measured the next start issues them")
    void unmeasuredSpecStartsWithoutLabels() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID,
                DemoData.SKU_STOCKED, 2);
        CartonStationSupport.clearCartonSize(tx, jdbc, issued.sku());
        UUID task = pickedTask(issued);

        JsonNode started = data(send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk()));

        assertThat(started.path("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(started.path("cartons")).hasSize(2).allSatisfy(c ->
                assertThat(c.path("labelVersion").asInt()).isZero());
        assertThat(started.path("skusWithoutCartonSpec")).extracting(JsonNode::asText).containsExactly(issued.sku());
        assertThat(started.path("labelsToPrint").asInt()).isEqualTo(2);
        assertThat(labelRows(task)).allSatisfy(row -> assertThat(row.get("prints")).isEqualTo(0L));
        send("/tasks/" + task + "/carton-labels", null).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("CARTON_SPEC_UNMEASURED"));

        CartonStationSupport.giveCartonsASize(tx, jdbc, issued.sku());
        JsonNode restarted = data(send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk()));

        assertThat(restarted.path("cartons")).allSatisfy(c -> assertThat(c.path("labelVersion").asInt()).isEqualTo(1));
        assertThat(restarted.path("labelsToPrint").asInt()).isZero();
    }
}
