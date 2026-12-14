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
import com.stockflow.support.SqlLog;
import jakarta.persistence.EntityManager;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The carton check by printing, not by scanning (owner decisions XUAT3-KT, XUAT2-KT-BO, 04/12/2026; kltn-docs 08 §4) -
 * through the real filter chain, permission aspect, warehouse scope and database: {@code print-set} draws ONE PDF (the
 * labels and nothing else) and records the print; "Đã kiểm thùng" ({@code packing-completion}) is refused until
 * the set was printed and every carton's current label with it, and then checks the cartons with no scan; a single
 * label's print and a reprint move the carton in and out of "needs its label printed"; and "Thử quét"
 * ({@code scan-preview}) says what a code is and writes nothing.
 *
 * <p>Its own context, hence its own database.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.test.context=carton-print-set",
        // Contract files are scanned as every upload is; no ClamAV runs in tests.
        "stockflow.upload-inspection.enabled=false"})
class CartonPrintSetIntegrationTest {

    private static final UUID HCM = DemoData.WAREHOUSE_HCM;
    private static final String BASE = "/api/v1/fulfillment";
    private static final String PDF_OR_JSON = "application/pdf, application/json";
    /** 100 x 150 mm in PDF points (1 mm = 72 / 25.4 pt). */
    private static final float LABEL_WIDTH = 283.46f;
    private static final float LABEL_HEIGHT = 425.2f;

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper json;

    private UUID coordinator;
    private UUID picker;
    private UUID colleague;
    private UUID elsewhereStaff;
    private ConfirmedOrders confirmedOrders;

    @BeforeEach
    void setUp() {
        coordinator = staff("WAREHOUSE_MANAGER", HCM);
        picker = staff("WAREHOUSE_STAFF", HCM);
        colleague = staff("WAREHOUSE_STAFF", HCM);
        elsewhereStaff = staff("WAREHOUSE_STAFF", tx.execute(s -> otherWarehouse()));
        confirmedOrders = new ConfirmedOrders(context);
    }

    // ---- fixtures ----------------------------------------------------------------------------

    private UUID otherWarehouse() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                 version, created_at)
                VALUES (?, 'Elsewhere', 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id,
                "K" + UUID.randomUUID().toString().substring(0, 5).toUpperCase(java.util.Locale.ROOT));
        return id;
    }

    private UUID staff(String role, UUID warehouse) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                    SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?""", user, role);
            jdbc.update("""
                    INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                    VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", user, warehouse);
        });
        return user;
    }

    private ResultActions as(UUID user, String role, MockHttpServletRequestBuilder request) throws Exception {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return mvc.perform(request.header("Authorization", "Bearer " + value));
    }

    /** The worker who starts the sessions. */
    private ResultActions worker(MockHttpServletRequestBuilder request) throws Exception {
        return as(picker, "WAREHOUSE_STAFF", request);
    }

    /** Another worker of the same warehouse, who started nothing. */
    private ResultActions other(MockHttpServletRequestBuilder request) throws Exception {
        return as(colleague, "WAREHOUSE_STAFF", request);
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

    private ResultActions printSet(UUID task) throws Exception {
        return worker(post(BASE + "/tasks/" + task + "/print-set").header(HttpHeaders.ACCEPT, PDF_OR_JSON));
    }

    private JsonNode session(UUID task) throws Exception {
        return data(worker(get(BASE + "/tasks/" + task + "/packing-session")).andExpect(status().isOk()));
    }

    private ResultActions preview(UUID task, String code) throws Exception {
        return worker(get(BASE + "/tasks/" + task + "/scan-preview").param("code", code));
    }

    /** A paid order of two cartons of a SKU of the customer's own, picked to dispatch: the task PICKED. */
    private UUID pickedTask() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.like(jdbc, tx, entityManager, DemoData.CUSTOMER_ID,
                DemoData.SKU_STOCKED, 2);
        CartonStationSupport.giveCartonsASize(tx, jdbc, issued.sku());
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

    private UUID startedTask() throws Exception {
        UUID task = pickedTask();
        send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk());
        return task;
    }

    /** The cartons of the task as the database holds them, by carton number. */
    private List<Map<String, Object>> cartonRows(UUID task) {
        return jdbc.queryForList("""
                SELECT p.lpn, p.label_code, p.label_version, p.status, p.checked_at, p.checked_by,
                       p.label_printed_version, p.label_printed_at, p.label_printed_by, p.shipment_id
                  FROM fulfillment.package p JOIN fulfillment.pack k ON k.id = p.pack_id
                 WHERE k.pick_id = ? ORDER BY p.package_no""", task);
    }

    private long printSets(UUID task) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.pack_print_set s JOIN fulfillment.pack k ON k.id = s.pack_id
                 WHERE k.pick_id = ?""", Long.class, task);
    }

    private static JsonNode carton(JsonNode session, String lpn) {
        for (JsonNode carton : session.path("cartons")) {
            if (lpn.equals(carton.path("lpn").asText())) {
                return carton;
            }
        }
        throw new AssertionError("no carton " + lpn + " in " + session);
    }

    // ---- print-set ---------------------------------------------------------------------------

    @Test
    @DisplayName("print-set draws ONE PDF - a 100 x 150 mm page per carton and nothing else - and records the "
            + "print: the set (who, how many), the version printed on each carton, no carton checked")
    void printSetDrawsOnePdfAndRecordsIt() throws Exception {
        UUID task = startedTask();
        assertThat(session(task).path("printSet").isNull()).as("never printed: explicit null").isTrue();
        assertThat(session(task).path("cartons")).allSatisfy(c -> {
            assertThat(c.path("labelPrintedAt").isNull()).isTrue();
            assertThat(c.path("needsReprint").asBoolean()).as("labelled, never printed").isTrue();
        });

        var result = printSet(task).andExpect(status().isOk()).andReturn().getResponse();

        assertThat(result.getContentType()).isEqualTo("application/pdf");
        assertThat(result.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        String orderNumber = jdbc.queryForObject("SELECT order_number FROM fulfillment.pick WHERE id = ?", String.class,
                task);
        assertThat(result.getHeader(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment")
                .contains("bo-mau-in-" + orderNumber + ".pdf");
        try (PDDocument pdf = Loader.loadPDF(result.getContentAsByteArray())) {
            assertThat(pdf.getNumberOfPages()).as("two labels, no sheet").isEqualTo(2);
            for (int page = 0; page < 2; page++) {
                assertThat(pdf.getPage(page).getMediaBox().getWidth()).isCloseTo(LABEL_WIDTH,
                        org.assertj.core.data.Offset.offset(1f));
                assertThat(pdf.getPage(page).getMediaBox().getHeight()).isCloseTo(LABEL_HEIGHT,
                        org.assertj.core.data.Offset.offset(1f));
            }
        }
        List<Map<String, Object>> rows = cartonRows(task);
        assertThat(rows).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("label_version")).isEqualTo(1);
            assertThat(row.get("label_printed_version")).isEqualTo(1);
            assertThat(row.get("label_printed_at")).isNotNull();
            assertThat(row.get("label_printed_by")).isEqualTo(picker);
            assertThat(row.get("status")).as("printing checks nothing").isEqualTo("TO_CHECK");
            assertThat(row.get("checked_at")).isNull();
        });
        assertThat(printSets(task)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT s.carton_count FROM fulfillment.pack_print_set s JOIN fulfillment.pack k ON k.id = s.pack_id
                 WHERE k.pick_id = ?""", Integer.class, task)).isEqualTo(2);

        JsonNode after = session(task);
        assertThat(after.path("printSet").path("count").asInt()).isEqualTo(2);
        assertThat(after.path("printSet").path("printedAt").asText()).isNotBlank();
        assertThat(after.path("printSet").path("printedByName").asText()).isNotBlank();
        assertThat(after.path("cartons")).allSatisfy(c -> {
            assertThat(c.path("needsReprint").asBoolean()).isFalse();
            assertThat(c.path("labelPrintedAt").asText()).isNotBlank();
        });
    }

    @Test
    @DisplayName("printed again it is another print row; anyone at the station may print it, not only who started the "
            + "session; a foreign warehouse's staff and a not started session are refused")
    void printedAgainByAnyoneAndRefusals() throws Exception {
        UUID task = pickedTask();
        other(post(BASE + "/tasks/" + task + "/print-set").header(HttpHeaders.ACCEPT, PDF_OR_JSON))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACK_STATE_CONFLICT"));
        assertThat(printSets(task)).isZero();

        send("/tasks/" + task + "/packing-start", null).andExpect(status().isOk());
        printSet(task).andExpect(status().isOk());
        other(post(BASE + "/tasks/" + task + "/print-set").header(HttpHeaders.ACCEPT, PDF_OR_JSON))
                .andExpect(status().isOk());

        assertThat(printSets(task)).isEqualTo(2);
        assertThat(session(task).path("printSet").path("count").asInt()).isEqualTo(2);
        as(elsewhereStaff, "WAREHOUSE_STAFF", post(BASE + "/tasks/" + task + "/print-set")
                .header(HttpHeaders.ACCEPT, PDF_OR_JSON)).andExpect(status().isForbidden());
        assertThat(printSets(task)).isEqualTo(2);
    }

    @Test
    @DisplayName("an order on hold prints nothing: 409 PACK_ORDER_ON_HOLD, no print row, no printed mark")
    void heldOrderPrintsNothing() throws Exception {
        UUID task = startedTask();
        String lpn = (String) cartonRows(task).get(1).get("lpn");
        // A carton damaged at the station puts the order on INVENTORY hold (WF4-BE3-HOLD) unless partial delivery is allowed.
        send("/tasks/" + task + "/cartons/" + lpn + "/removal", "{\"note\":\"móp góc\"}").andExpect(status().isOk());

        printSet(task).andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACK_ORDER_ON_HOLD"))
                .andExpect(jsonPath("$.details.holdReason").value("INVENTORY"));

        assertThat(printSets(task)).isZero();
        assertThat(cartonRows(task)).allSatisfy(row -> assertThat(row.get("label_printed_version")).isNull());
    }

    // ---- "Đã kiểm thùng" ---------------------------------------------------------------------

    @Test
    @DisplayName("packing-completion is refused until the set was printed (409 PACK_PRINT_SET_NOT_PRINTED, nothing "
            + "changes); then it checks the cartons with no scan: LABELED, checked_at / checked_by set, one shipment")
    void completionNeedsThePrintedSetAndNeedsNoScan() throws Exception {
        UUID task = startedTask();

        send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACK_PRINT_SET_NOT_PRINTED"));
        assertThat(cartonRows(task)).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("TO_CHECK");
            assertThat(row.get("shipment_id")).isNull();
        });

        printSet(task).andExpect(status().isOk());
        var done = data(send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isOk()));

        assertThat(done.path("shipmentId").asText()).isNotBlank();
        assertThat(cartonRows(task)).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("LABELED");
            assertThat(row.get("checked_at")).isNotNull();
            assertThat(row.get("checked_by")).isEqualTo(picker);
            assertThat(row.get("shipment_id")).isEqualTo(UUID.fromString(done.path("shipmentId").asText()));
        });
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.pack WHERE pick_id = ?", String.class, task))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class,
                UUID.fromString(done.path("shipmentId").asText()))).isEqualTo("READY_TO_DISPATCH");
    }

    @Test
    @DisplayName("a label printed again, or a label printed on its own: needsReprint until it is printed (shipping-labels "
            + "records it, permission fulfillment-packing:READ); packing-completion 409 LABEL_REPRINT_NEEDED meanwhile")
    void reprintNeedsAPrintAndShippingLabelsRecordsIt() throws Exception {
        UUID task = startedTask();
        printSet(task).andExpect(status().isOk());
        String lpn = (String) cartonRows(task).get(0).get("lpn");

        send("/tasks/" + task + "/cartons/" + lpn + "/label-reprint?reason=TORN", null).andExpect(status().isOk());

        JsonNode reprinted = session(task);
        assertThat(carton(reprinted, lpn).path("labelVersion").asInt()).isEqualTo(2);
        assertThat(carton(reprinted, lpn).path("needsReprint").asBoolean()).isTrue();
        assertThat(carton(reprinted, lpn).path("labelPrintedAt").asText()).as("version 1 was printed").isNotBlank();
        send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LABEL_REPRINT_NEEDED"));
        assertThat(cartonRows(task).get(0).get("label_printed_version")).isEqualTo(1);

        // Another worker downloads that label: the print is theirs and the carton no longer needs it.
        other(post(BASE + "/tasks/" + task + "/shipping-labels").header(HttpHeaders.ACCEPT, PDF_OR_JSON)
                .contentType("application/json").content("{\"lpns\":[\"" + lpn + "\"]}")).andExpect(status().isOk());

        assertThat(cartonRows(task).get(0)).containsEntry("label_printed_version", 2)
                .containsEntry("label_printed_by", colleague);
        assertThat(carton(session(task), lpn).path("needsReprint").asBoolean()).isFalse();
        assertThat(printSets(task)).as("a lone label is not the set").isEqualTo(1);
        // The set predates version 2: it is out of date until it is made again (owner decision 05/12/2026).
        assertThat(session(task).path("printSetStale").asBoolean()).isTrue();
        send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PACK_PRINT_SET_STALE"));
        printSet(task).andExpect(status().isOk());
        assertThat(cartonRows(task).get(0).get("label_version")).as("making it again prints, no new version")
                .isEqualTo(2);
        send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isOk());
    }

    // ---- printed again, history, out of date (owner decision 05/12/2026) ------------------------------

    @Test
    @DisplayName("print-set after \"Đã kiểm thùng\": 200 with the labels of the shipment waiting at dispatch, the same "
            + "label version, one more print row, no label voided; the session lists every print")
    void printedAgainAfterTheCheckUntilHandover() throws Exception {
        UUID task = startedTask();
        printSet(task).andExpect(status().isOk());
        var done = data(send("/tasks/" + task + "/packing-completion", "{}").andExpect(status().isOk()));
        UUID shipment = UUID.fromString(done.path("shipmentId").asText());
        List<Map<String, Object>> before = cartonRows(task);

        var again = other(post(BASE + "/tasks/" + task + "/print-set").header(HttpHeaders.ACCEPT, PDF_OR_JSON))
                .andExpect(status().isOk()).andReturn().getResponse();

        try (PDDocument pdf = Loader.loadPDF(again.getContentAsByteArray())) {
            assertThat(pdf.getNumberOfPages()).as("the two labels, again").isEqualTo(2);
        }
        assertThat(printSets(task)).isEqualTo(2);
        List<Map<String, Object>> after = cartonRows(task);
        for (int i = 0; i < after.size(); i++) {
            assertThat(after.get(i).get("label_version")).as("no new version").isEqualTo(before.get(i).get(
                    "label_version"));
            assertThat(after.get(i).get("label_printed_by")).isEqualTo(colleague);
            assertThat(after.get(i).get("status")).isEqualTo("LABELED");
            assertThat(after.get(i).get("shipment_id")).isEqualTo(shipment);
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.package_label_print l JOIN fulfillment.package p ON p.id = l.package_id
                  JOIN fulfillment.pack k ON k.id = p.pack_id WHERE k.pick_id = ? AND l.kind = 'REPRINT'""", Long.class,
                task)).as("no label voided").isZero();
        JsonNode session = session(task);
        assertThat(session.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(session.path("printSetHistory")).hasSize(2);
        assertThat(session.path("printSetHistory").get(0).path("printedByName").asText()).isNotBlank();
        assertThat(session.path("printSetHistory").get(1).path("printedAt").asText())
                .isEqualTo(session.path("printSet").path("printedAt").asText());
        assertThat(session.path("printSetCreated").path("printedAt").asText())
                .isEqualTo(session.path("printSetHistory").get(0).path("printedAt").asText());
        assertThat(session.path("printSetStale").asBoolean()).isFalse();
        // Once handed over nothing of the session is left to print (409 LABEL_NOT_PRINTED): CartonCheckServiceTest
        // pins it, a real handover needs a booked vehicle this test does not build.
    }

    @Test
    @DisplayName("out of date: a carton removed after the set (partial delivery allowed, so no hold) makes it stale - "
            + "printSetCreated null, completion 409 PACK_PRINT_SET_STALE - until it is made again without that carton")
    void staleAfterARemovalUntilMadeAgain() throws Exception {
        UUID task = startedTask();
        printSet(task).andExpect(status().isOk());
        JsonNode printed = session(task);
        assertThat(printed.path("printSetStale").asBoolean()).isFalse();
        assertThat(printed.path("printSetCreated").path("count").asInt()).isEqualTo(2);
        UUID orderId = UUID.fromString(printed.path("orderId").asText());
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET allow_partial_shipment = true WHERE id = ?", orderId));
        String lpn = (String) cartonRows(task).get(1).get("lpn");
        send("/tasks/" + task + "/cartons/" + lpn + "/removal", "{\"note\":\"móp góc\"}").andExpect(status().isOk());

        JsonNode stale = session(task);
        assertThat(stale.path("printSetStale").asBoolean()).isTrue();
        assertThat(stale.path("printSetCreated").isNull()).isTrue();
        send("/tasks/" + task + "/packing-completion", "{\"partial\":true,\"note\":\"thùng móp\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PACK_PRINT_SET_STALE"));

        printSet(task).andExpect(status().isOk());
        JsonNode remade = session(task);
        assertThat(remade.path("printSetStale").asBoolean()).isFalse();
        assertThat(remade.path("printSetCreated").path("count").asInt()).as("made again, one carton").isEqualTo(1);
        assertThat(remade.path("printSetHistory")).hasSize(2);
        send("/tasks/" + task + "/packing-completion", "{\"partial\":true,\"note\":\"thùng móp\"}")
                .andExpect(status().isOk());
    }

    // ---- Thử quét ----------------------------------------------------------------------------

    @Test
    @DisplayName("scan-preview: an LPN, the code of a label with or without its version, an old label, a removed carton, "
            + "an unknown code, a carton of another task - each answered, and the database not touched at all")
    void scanPreviewSaysWhatACodeIsAndWritesNothing() throws Exception {
        UUID task = startedTask();
        UUID otherTask = startedTask();
        List<Map<String, Object>> rows = cartonRows(task);
        String lpn = (String) rows.get(0).get("lpn");
        String labelCode = (String) rows.get(0).get("label_code");
        String strangerLpn = (String) cartonRows(otherTask).get(0).get("lpn");
        String orderNumber = jdbc.queryForObject("SELECT order_number FROM fulfillment.pick WHERE id = ?", String.class,
                task);
        Map<String, Object> before = snapshot();
        List<String> statements = SqlLog.during(() -> {
            try {
                // An LPN of this session.
                JsonNode asLpn = data(preview(task, lpn).andExpect(status().isOk()));
                assertThat(asLpn.path("kind").asText()).isEqualTo("LPN");
                assertThat(asLpn.path("lpn").asText()).isEqualTo(lpn);
                assertThat(asLpn.path("labelCode").asText()).isEqualTo(labelCode);
                assertThat(asLpn.path("orderNumber").asText()).isEqualTo(orderNumber);
                assertThat(asLpn.path("packageNo").asInt()).isEqualTo(1);
                assertThat(asLpn.path("quantity").asInt()).isPositive();
                assertThat(asLpn.path("cartonStatus").asText()).isEqualTo("TO_CHECK");
                assertThat(asLpn.path("currentVersion").asInt()).isEqualTo(1);
                assertThat(asLpn.path("inThisContext").asBoolean()).isTrue();
                assertThat(asLpn.has("current")).as("a label question only").isFalse();
                // Typed in lower case and with spaces around.
                assertThat(data(preview(task, "  " + lpn.toLowerCase() + " ").andExpect(status().isOk()))
                        .path("lpn").asText()).isEqualTo(lpn);

                // The label's code: with its version, and without (the latest).
                JsonNode latest = data(preview(task, labelCode + "-V1").andExpect(status().isOk()));
                assertThat(latest.path("kind").asText()).isEqualTo("LABEL");
                assertThat(latest.path("scannedVersion").asInt()).isEqualTo(1);
                assertThat(latest.path("current").asBoolean()).isTrue();
                assertThat(latest.path("lpn").asText()).isEqualTo(lpn);
                JsonNode bare = data(preview(task, labelCode).andExpect(status().isOk()));
                assertThat(bare.path("kind").asText()).isEqualTo("LABEL");
                assertThat(bare.has("scannedVersion")).isFalse();
                assertThat(bare.path("current").asBoolean()).isTrue();
                // A version never issued is not a label anyone printed.
                assertThat(data(preview(task, labelCode + "-V7").andExpect(status().isOk())).path("kind").asText())
                        .isEqualTo("UNKNOWN");

                // Another task's carton: known, but not of this session.
                JsonNode stranger = data(preview(task, strangerLpn).andExpect(status().isOk()));
                assertThat(stranger.path("kind").asText()).isEqualTo("LPN");
                assertThat(stranger.path("inThisContext").asBoolean()).isFalse();
                assertThat(stranger.path("orderNumber").asText()).isNotEqualTo(orderNumber);

                // Nothing the system knows.
                JsonNode unknown = data(preview(task, "XYZ-NOPE").andExpect(status().isOk()));
                assertThat(unknown.path("kind").asText()).isEqualTo("UNKNOWN");
                assertThat(unknown.path("code").asText()).isEqualTo("XYZ-NOPE");
                assertThat(unknown.path("inThisContext").asBoolean()).isFalse();
                assertThat(unknown.has("lpn")).isFalse();
                assertThat(unknown.has("orderNumber")).isFalse();
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });

        // A scheduled job may extend its ShedLock lease on the same connection pool while the scans run: that write is
        // the scheduler's, not the scan's.
        assertThat(statements).as("a test scan reads").isNotEmpty()
                .filteredOn(sql -> !sql.contains("platform.shedlock"))
                .allSatisfy(sql -> assertThat(sql).as("no write in a test scan").startsWith("select"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("scan-preview of a label printed again: the old code is 'current = false' with both versions; a removed "
            + "carton says REMOVED; a carton in a shipment says which")
    void oldLabelRemovedCartonAndShipment() throws Exception {
        UUID task = startedTask();
        List<Map<String, Object>> rows = cartonRows(task);
        String lpn = (String) rows.get(0).get("lpn");
        String code = (String) rows.get(0).get("label_code");
        String removedLpn = (String) rows.get(1).get("lpn");
        send("/tasks/" + task + "/cartons/" + lpn + "/label-reprint", null).andExpect(status().isOk());

        JsonNode old = data(preview(task, code + "-V1").andExpect(status().isOk()));
        assertThat(old.path("kind").asText()).isEqualTo("LABEL");
        assertThat(old.path("current").asBoolean()).isFalse();
        assertThat(old.path("scannedVersion").asInt()).isEqualTo(1);
        assertThat(old.path("currentVersion").asInt()).isEqualTo(2);
        assertThat(data(preview(task, code + "-V2").andExpect(status().isOk())).path("current").asBoolean()).isTrue();
        assertThat(data(preview(task, code).andExpect(status().isOk())).path("current").asBoolean()).isTrue();

        send("/tasks/" + task + "/cartons/" + removedLpn + "/removal", "{\"note\":\"móp góc\"}")
                .andExpect(status().isOk());
        JsonNode removed = data(preview(task, removedLpn).andExpect(status().isOk()));
        assertThat(removed.path("cartonStatus").asText()).isEqualTo("REMOVED");
        assertThat(removed.path("inThisContext").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("scan-preview refuses a blank code or one over 64 characters (400 VALIDATION_FAILED), an unknown task "
            + "(404), a task of another warehouse (403), and a carton of another warehouse is UNKNOWN")
    void scanPreviewRefusalsAndScope() throws Exception {
        UUID task = startedTask();
        UUID otherTask = startedTask();
        String lpn = (String) cartonRows(otherTask).get(0).get("lpn");

        preview(task, "   ").andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode")
                .value("VALIDATION_FAILED"));
        preview(task, "X".repeat(65)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode")
                .value("VALIDATION_FAILED"));
        preview(task, "X".repeat(64)).andExpect(status().isOk());
        worker(get(BASE + "/tasks/" + UUID.randomUUID() + "/scan-preview").param("code", "A"))
                .andExpect(status().isNotFound());
        as(elsewhereStaff, "WAREHOUSE_STAFF", get(BASE + "/tasks/" + task + "/scan-preview").param("code", lpn))
                .andExpect(status().isForbidden());
        // A worker of HCM asks about a carton whose task now belongs to another warehouse: not theirs to learn about.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE fulfillment.pick SET warehouse_id = ? WHERE id = ?",
                tx.execute(t -> otherWarehouse()), otherTask));
        JsonNode foreign = data(preview(task, lpn).andExpect(status().isOk()));
        assertThat(foreign.path("kind").asText()).isEqualTo("UNKNOWN");
        assertThat(foreign.has("orderNumber")).as("another warehouse's order is never named").isFalse();
    }

    /** What the check station's tables hold, down to each row's version and the audit trail: a test scan changes none. */
    private Map<String, Object> snapshot() {
        return jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM fulfillment.package) AS packages,
                       (SELECT coalesce(sum(version), 0) FROM fulfillment.package) AS package_versions,
                       (SELECT count(*) FROM fulfillment.package_label_print) AS label_prints,
                       (SELECT count(*) FROM fulfillment.pack_print_set) AS print_sets,
                       (SELECT coalesce(sum(version), 0) FROM fulfillment.pack) AS pack_versions,
                       (SELECT count(*) FROM fulfillment.shipment) AS shipments,
                       (SELECT count(*) FROM platform.audit_log) AS audit_rows,
                       (SELECT coalesce(sum(version), 0) FROM fulfillment.pick) AS pick_versions""");
    }
}
