package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.Role;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.ShipmentRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HOP-DONG-API-2 §C6 (BS1-BS3) against the real database and security chain: a contract of two delivery batches, each
 * with its own installment before delivery and batch 1 with one after delivery. Sales read on the schedule what holds
 * each batch's handover back - exactly what the handover checks - and when a batch was delivered; the customer reads
 * their schedule without the cartons held or the money; the accountant reads beside an installment the batch it is tied
 * to and when that batch was delivered.
 *
 * <p>The goods: 4 cartons of 50 at 2,000, no VAT (400,000), two cartons a batch. The plan: 20% on signing (paid),
 * 30% before batch 1, 30% before batch 2, 20% ten days after batch 1.</p>
 */
@SecuredIntegrationTest
// Contracts are signed with a scanned PDF, inspected as every upload is; no ClamAV runs in tests.
@org.springframework.test.context.TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class DeliveryBatchPaymentHttpTest {

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;

    private UUID orderId;

    @AfterEach
    void putTheStockBack() {
        if (orderId == null) {
            return;
        }
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> jdbc.queryForList(
                "SELECT id FROM inventory.stock_reservation WHERE order_id = ? AND status = 'HELD'", UUID.class,
                orderId).forEach(reservation -> inventory.release(reservation, "MANUAL_OVERRIDE")));
    }

    private JsonNode read(SecuredMvc mvc, Role role, UUID user, String path) throws Exception {
        String body = mvc.asRole(role, user, get(path)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        return json.readTree(body).get("data");
    }

    private Map<String, Object> installment(int seq) {
        return jdbc.queryForMap("SELECT id, delivery_batch_id, amount FROM payment.installment WHERE order_id = ? AND "
                + "seq = ?", orderId, seq);
    }

    @Test
    @DisplayName("BS1-BS3: the batch's payment block is dueBeforeHandover; deliveredAt on the schedule and the "
            + "installments; the customer's schedule carries no cartons held and no payment")
    void batchesAndInstallmentsSayTheSame() throws Exception {
        SecuredMvc mvc = new SecuredMvc(mockMvc, decoder);
        ConfirmedOrders confirmedOrders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID customerUser = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID staff = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID accountant = confirmedOrders.accountant();
        confirmedOrders.legalProfile(customer);
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", customerUser, customer);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                         approved_at)
                    VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant);
        });
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 4 * 50);
        UUID draft = confirmedOrders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 4, 2_000)));
        orderId = confirmedOrders.pay(confirmedOrders.sign(draft, List.of(
                new SalesContracts.Installment("On signing", "ON_SIGNING", null, new BigDecimal("20"), 0, null),
                new SalesContracts.Installment("Before batch 1", "BEFORE_DELIVERY", null, new BigDecimal("30"), null,
                        1),
                new SalesContracts.Installment("Before batch 2", "BEFORE_DELIVERY", null, new BigDecimal("30"), null,
                        2),
                new SalesContracts.Installment("After batch 1", "AFTER_DELIVERY", null, new BigDecimal("20"), 10,
                        1)), 2)).orderId();
        UUID sales = confirmedOrders.sales().userId();
        String staffSchedule = "/api/v1/orders/" + orderId + "/delivery-batches";

        // BS1: each batch's block is exactly what the handover checks, read in one call for the schedule.
        JsonNode schedule = read(mvc, Role.SALES_STAFF, sales, staffSchedule);
        assertThat(schedule.get("batches")).hasSize(2);
        for (JsonNode batch : schedule.get("batches")) {
            UUID batchId = UUID.fromString(batch.get("batchId").asText());
            assertThat(batch.get("payment").get("dueBeforeHandover").decimalValue()).as("batch %s", batchId)
                    .isEqualByComparingTo(payments.dueBeforeHandover(orderId, batchId));
            assertThat(batch.get("payment").get("blocksHandover").asBoolean()).isTrue();
            assertThat(batch.get("payment").get("currency").asText()).isEqualTo("VND");
            assertThat(batch.has("deliveredAt")).as("nothing delivered yet").isFalse();
        }
        JsonNode first = schedule.get("batches").get(0);
        UUID firstId = UUID.fromString(first.get("batchId").asText());
        assertThat(first.get("payment").get("dueBeforeHandover").decimalValue()).isEqualByComparingTo("120000");
        assertThat(first.get("payment").get("installments")).hasSize(1).first()
                .satisfies(i -> {
                    assertThat(i.get("seq").asInt()).isEqualTo(2);
                    assertThat(i.get("milestone").asText()).isEqualTo("BEFORE_DELIVERY");
                    assertThat(i.get("deliveryBatchId").asText()).isEqualTo(firstId.toString());
                    assertThat(i.get("outstanding").decimalValue()).isEqualByComparingTo("120000");
                });
        assertThat(first.get("lines").get(0).has("heldCartons")).as("staff still read the cartons held").isTrue();

        // BE-2 review S2-4: a reader of the schedule who may not read installments (the production coordinator holds
        // sales-order-delivery-batches:READ, not payment-installments:READ) sees what the handover checks, not the
        // installments behind it - their ids, amounts and due days. Not a refusal.
        UUID coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        JsonNode theirSchedule = read(mvc, Role.PRODUCTION_COORDINATOR, coordinator, staffSchedule);
        assertThat(theirSchedule.get("batches")).hasSize(2).allSatisfy(batch -> {
            assertThat(batch.get("payment").get("dueBeforeHandover").decimalValue())
                    .isEqualByComparingTo(payments.dueBeforeHandover(orderId,
                            UUID.fromString(batch.get("batchId").asText())));
            assertThat(batch.get("payment").get("blocksHandover").asBoolean()).isTrue();
            assertThat(batch.get("payment").has("installments")).as("no installment figures").isFalse();
        });

        // BS2: the customer's schedule - no cartons held, no payment.
        String customerBody = mvc.asCustomer(customerUser, get("/api/v1/orders/me/" + orderId + "/delivery-batches"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode theirs = json.readTree(customerBody).get("data");
        assertThat(theirs.get("batches")).hasSize(2).allSatisfy(batch -> {
            assertThat(batch.has("payment")).isFalse();
            assertThat(batch.has("state")).isTrue();
            assertThat(batch.get("lines").get(0).has("heldCartons")).isFalse();
            assertThat(batch.get("lines").get(0).get("cartons").asInt()).isEqualTo(2);
        });
        assertThat(customerBody).doesNotContain("heldCartons").doesNotContain("dueBeforeHandover");

        // Batch 1: released, its installment paid, handed over and delivered.
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        confirmedOrders.pay(customer, (UUID) installment(2).get("id"), new BigDecimal("120000"));
        orders.startPicking(orderId, staff);
        orders.markPacked(orderId, staff);
        OrderSummary order = orders.findById(orderId).orElseThrow();
        UUID shipment = ShipmentRows.ready(jdbc, tx, orderId, UUID.randomUUID());
        orders.recordHandover(orderId, new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(order.lines().getFirst().lineId(), 2 * 50)), Instant.now(), staff));
        orders.recordShipmentDelivered(orderId, shipment, staff);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);

        JsonNode after = read(mvc, Role.SALES_STAFF, sales, staffSchedule).get("batches");
        assertThat(after.get(0).get("state").asText()).isEqualTo("DELIVERED");
        Instant deliveredAt = Instant.parse(after.get(0).get("deliveredAt").asText());
        assertThat(after.get(0).get("payment").get("blocksHandover").asBoolean()).isFalse();
        assertThat(after.get(1).has("deliveredAt")).isFalse();
        assertThat(after.get(1).get("payment").get("dueBeforeHandover").decimalValue())
                .isEqualByComparingTo(payments.dueBeforeHandover(orderId, UUID.fromString(
                        after.get(1).get("batchId").asText())));

        // BS3: the accountant reads the batch beside the installment, and when it was delivered.
        JsonNode rows = read(mvc, Role.ACCOUNTANT, accountant, "/api/v1/installments?orderId=" + orderId + "&size=50")
                .get("items");
        Map<Integer, JsonNode> bySeq = new HashMap<>();
        rows.forEach(row -> bySeq.put(row.get("seq").asInt(), row));
        assertThat(bySeq.get(4).get("deliveryBatchId").asText()).isEqualTo(firstId.toString());
        assertThat(Instant.parse(bySeq.get(4).get("deliveryBatchDeliveredAt").asText())).isEqualTo(deliveredAt);
        assertThat(bySeq.get(3).get("deliveryBatchId").asText())
                .isEqualTo(installment(3).get("delivery_batch_id").toString());
        assertThat(bySeq.get(3).has("deliveryBatchDeliveredAt")).as("batch 2 not delivered").isFalse();
        assertThat(bySeq.get(1).has("deliveryBatchId")).as("tied to no batch").isFalse();
        JsonNode ofOrder = read(mvc, Role.ACCOUNTANT, accountant, "/api/v1/installments/orders/" + orderId);
        assertThat(ofOrder.get("installments")).anySatisfy(row -> {
            assertThat(row.get("seq").asInt()).isEqualTo(4);
            assertThat(Instant.parse(row.get("deliveryBatchDeliveredAt").asText())).isEqualTo(deliveredAt);
        });
    }

    @Test
    @DisplayName("the endpoints that answer the batch and installment status keep their guards")
    void theBatchStatusEndpointsNeedTheirPermissions() {
        Map<String, RequiresPermission> byKey = new HashMap<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            RequiresPermission rp = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(),
                    RequiresPermission.class);
            String method = info.getMethodsCondition().getMethods().isEmpty() ? "GET"
                    : info.getMethodsCondition().getMethods().iterator().next().name();
            info.getPathPatternsCondition().getPatternValues().forEach(p -> byKey.put(method + " " + p, rp));
        });
        Map<String, String> expected = Map.of(
                "GET /api/v1/orders/{orderId}/delivery-batches", "sales-order-delivery-batches:READ",
                "GET /api/v1/orders/me/{orderId}/delivery-batches", "sales-orders:READ",
                "GET /api/v1/installments", "payment-installments:READ",
                "GET /api/v1/installments/{installmentId}", "payment-installments:READ",
                "GET /api/v1/installments/orders/{orderId}", "payment-installments:READ",
                "GET /api/v1/installments/me", "payment-installments:READ",
                "GET /api/v1/installments/me/orders/{orderId}", "payment-installments:READ",
                "GET /api/v1/installments/me/{installmentId}", "payment-installments:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key);
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
        for (String own : List.of("GET /api/v1/orders/me/{orderId}/delivery-batches", "GET /api/v1/installments/me",
                "GET /api/v1/installments/me/orders/{orderId}", "GET /api/v1/installments/me/{installmentId}")) {
            assertThat(byKey.get(own).scope()).as(own).isEqualTo(DataScope.OWN);
        }
    }
}
