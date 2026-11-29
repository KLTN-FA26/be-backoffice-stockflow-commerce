package com.stockflow.order;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.Role;
import com.stockflow.order.api.CancellationFee;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.FeeBearer;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HOP-DONG-API-2 §C7 (kltn-docs 15 §4.6 steps 18-19, 17 §4.8 steps 30, 33; D46, D50) against the real database and the
 * real security chain: who bears a cancellation or closure fee. Sales must say it with every fee (no default); the
 * company bearing it settles the customer as with no fee - no fee item, everything collected above the goods refundable
 * - and keeps the agreed amount as the company's cost, labelled for the accountant, filtered on in the order list and
 * never shown to the customer.
 */
@SecuredIntegrationTest
// Contracts are signed with a scanned PDF, inspected as every upload is; no ClamAV runs in tests.
@org.springframework.test.context.TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class CompanyBorneFeeIntegrationTest {

    private static final String ORDERS = "/api/v1/orders";

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired OrderService orders;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired com.stockflow.inventory.api.InventoryService inventory;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private SecuredMvc mvc;
    private ConfirmedOrders confirmedOrders;
    private UUID customer;
    private UUID customerUser;
    private UUID staff;
    private CustomerSkuRows.Issued sku;
    private UUID heldOrder;

    @BeforeEach
    void aCustomerWithCredit() {
        mvc = new SecuredMvc(mockMvc, decoder);
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        customerUser = tx.execute(s -> ReferenceRows.user(entityManager));
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID accountant = confirmedOrders.accountant();
        confirmedOrders.legalProfile(customer);
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", customerUser, customer);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                         approved_at)
                    VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant);
        });
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
    }

    @AfterEach
    void putTheStockBack() {
        if (heldOrder == null) {
            return;
        }
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, () -> jdbc.queryForList(
                "SELECT id FROM inventory.stock_reservation WHERE order_id = ? AND status = 'HELD'", UUID.class,
                heldOrder).forEach(reservation -> inventory.release(reservation, "MANUAL_OVERRIDE")));
    }

    /** 17 BR-11: the first production order entered In Production - the one fact a fee before printing reads. */
    private void printingStarted(UUID orderId) {
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET printing_started_at = NOW() WHERE id = ?", orderId));
    }

    private UUID sales() {
        return confirmedOrders.sales().userId();
    }

    private static String fee(String bearer, String percent) {
        return """
                {"reasonCode": "CUSTOMER_REQUEST", "note": "Khach huy", %s%s
                 "agreedFee": {"amount": 300000, "reason": "In hong", "detail": "300 ly in theo mau cua khach"}}"""
                .formatted(bearer == null ? "" : "\"feeBearer\": \"" + bearer + "\", ",
                        percent == null ? "" : "\"retainedPercent\": " + percent + ", ");
    }

    @Test
    @DisplayName("cancel with the company bearing the fee: no fee item, all collected refundable, the amount kept as the "
            + "company's - labelled for staff, filtered on, hidden from the customer; a missing bearer is 400")
    void theCompanyBearsACancellationFee() throws Exception {
        ConfirmedOrders.Confirmed order = confirmedOrders.confirmed(customer,
                ConfirmedOrders.Line.cartons(sku, 4, 2_000));
        UUID orderId = order.orderId();
        BigDecimal collected = order.total();
        printingStarted(orderId);
        String cancel = ORDERS + "/" + orderId + "/admin-cancellation";

        // D46: required whenever a fee is given, with no default; refused before anything moves.
        mvc.asRole(Role.SALES_STAFF, sales(), post(cancel).contentType(MediaType.APPLICATION_JSON).content(fee(null,
                        null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("CANCELLATION_FEE_BEARER_REQUIRED"));
        mvc.asRole(Role.SALES_STAFF, sales(), post(cancel).contentType(MediaType.APPLICATION_JSON).content("""
                        {"reasonCode": "CUSTOMER_REQUEST", "retainedPercent": 10}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("CANCELLATION_FEE_BEARER_REQUIRED"));
        mvc.asRole(Role.SALES_STAFF, sales(), post(cancel).contentType(MediaType.APPLICATION_JSON).content("""
                        {"reasonCode": "CUSTOMER_REQUEST", "feeBearer": "CUSTOMER"}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        mvc.asRole(Role.SALES_STAFF, sales(), post(cancel).contentType(MediaType.APPLICATION_JSON).content("""
                        {"reasonCode": "CUSTOMER_REQUEST", "feeBearer": "COMPANY", "retainedPercent": 10}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);

        mvc.asRole(Role.SALES_STAFF, sales(), post(cancel).contentType(MediaType.APPLICATION_JSON)
                        .content(fee("COMPANY", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.cancellation.feeBearer").value("COMPANY"))
                .andExpect(jsonPath("$.data.companyBorneFee").value(300000));

        // Payment settled the customer as with no fee: no fee item, everything collected to refund.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.installment WHERE order_id = ? AND seq > 20",
                Long.class, orderId)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT fee_amount::bigint || '/' || company_fee_amount::bigint || '/' || fee_bearer || '/'
                       || refundable_amount::bigint || '/' || fee_reason
                  FROM payment.order_settlement WHERE order_id = ?""", String.class, orderId))
                .isEqualTo("0/300000/COMPANY/" + collected.longValue() + "/In hong");
        assertThat(jdbc.queryForObject("SELECT cancellation_fee_bearer FROM ordering.customer_order WHERE id = ?",
                String.class, orderId)).isEqualTo("COMPANY");

        // The accountant's label: the refund's settlement says who bore it.
        mvc.asRole(Role.SALES_STAFF, sales(), get("/api/v1/refunds/orders/" + orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.settlements[0].feeBearer").value("COMPANY"))
                .andExpect(jsonPath("$.data.settlements[0].companyBorneFee").value(300000))
                .andExpect(jsonPath("$.data.settlements[0].fee").value(0))
                .andExpect(jsonPath("$.data.refundable").value(collected.longValue()));

        // The order list's filter (D50).
        mvc.asRole(Role.SALES_STAFF, sales(), get(ORDERS).param("customerId", customer.toString())
                        .param("companyBorneFee", "true").param("size", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.orderId == '" + orderId + "')]").isNotEmpty())
                .andExpect(jsonPath("$.data.items[?(@.orderId == '" + orderId + "')].companyBorneFee")
                        .value(300000));
        mvc.asRole(Role.SALES_STAFF, sales(), get(ORDERS).param("customerId", customer.toString())
                        .param("companyBorneFee", "false").param("size", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.orderId == '" + orderId + "')]").isEmpty());

        // The customer reads nothing of it: no bearer, no company amount, no reason, no amount.
        mvc.asCustomer(customerUser, get(ORDERS + "/" + orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companyBorneFee").doesNotExist())
                .andExpect(jsonPath("$.data.cancellation.feeBearer").doesNotExist())
                .andExpect(jsonPath("$.data.cancellation.feeReason").doesNotExist())
                .andExpect(jsonPath("$.data.cancellation.feeAmount").doesNotExist());
        mvc.asCustomer(customerUser, get("/api/v1/refunds/me/orders/" + orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.settlements[0].feeBearer").doesNotExist())
                .andExpect(jsonPath("$.data.settlements[0].companyBorneFee").value(0))
                .andExpect(jsonPath("$.data.settlements[0].feeReason").doesNotExist())
                .andExpect(jsonPath("$.data.refundable").value(collected.longValue()));
    }

    @Test
    @DisplayName("close the rest with the company bearing the fee: the closure keeps it and its bearer, payment keeps "
            + "nothing of the customer's for it; the closure without a bearer is 400")
    void theCompanyBearsAClosureFee() throws Exception {
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 4 * 50);
        ConfirmedOrders.Confirmed order = confirmedOrders.pay(confirmedOrders.signedInBatches(customer, 2,
                ConfirmedOrders.Line.cartons(sku, 4, 2_000)));
        UUID orderId = order.orderId();
        heldOrder = orderId;
        // Batch 1 released, handed over and delivered: the order is PARTIALLY_FULFILLED, batch 2 never leaves.
        confirmedOrders.release(orderId, DemoData.WAREHOUSE_HCM, staff);
        orders.startPicking(orderId, staff);
        orders.markPacked(orderId, staff);
        OrderSummary summary = orders.findById(orderId).orElseThrow();
        UUID shipment = ShipmentRows.ready(jdbc, tx, orderId, UUID.randomUUID());
        orders.recordHandover(orderId, new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(summary.lines().getFirst().lineId(), 2 * 50)), Instant.now(), staff));
        orders.recordShipmentDelivered(orderId, shipment, staff);
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.PARTIALLY_FULFILLED);
        printingStarted(orderId);

        mvc.asRole(Role.SALES_STAFF, sales(), post(ORDERS + "/" + orderId + "/remainder-closure")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"reasonCode": "CUSTOMER_REQUEST", "note": "Khach khong lay dot 2",
                                 "agreedFee": {"amount": 100000, "reason": "In hong", "detail": "Dot 2 da in"}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("CANCELLATION_FEE_BEARER_REQUIRED"));

        orders.closeRemainder(orderId, CancellationReasonCode.CUSTOMER_REQUEST, "Khach khong lay dot 2",
                new CancellationFee(BigDecimal.valueOf(100_000), "In hong", "Dot 2 da in", FeeBearer.COMPANY), staff);

        assertThat(jdbc.queryForObject("""
                SELECT fee_amount::bigint || '/' || fee_bearer FROM ordering.order_remainder_closure
                 WHERE order_id = ? AND fee_bearer IS NOT NULL""", String.class, orderId))
                .isEqualTo("100000/COMPANY");
        assertThat(jdbc.queryForObject("""
                SELECT fee_amount::bigint || '/' || company_fee_amount::bigint || '/' || fee_bearer || '/'
                       || (fee_installment_id IS NULL) || '/' || (refundable_amount = surplus_amount)
                  FROM payment.order_settlement WHERE order_id = ? AND kind = 'REMAINDER_CLOSED'""", String.class,
                orderId)).as("as with no fee: what was paid above the goods kept is all refundable")
                .isEqualTo("0/100000/COMPANY/true/true");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.installment WHERE order_id = ? AND seq > 20",
                Long.class, orderId)).isZero();
        assertThat(orders.feeBearers(List.of(orderId)).get(orderId))
                .isEqualTo(new FeeBearer.OfOrder(null, BigDecimal.valueOf(100_000)));
        mvc.asRole(Role.SALES_STAFF, sales(), get(ORDERS + "/" + orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.companyBorneFee").value(100000));
    }

    @Test
    @DisplayName("the endpoints that take a fee bearer keep their guards")
    void theFeeBearerEndpointsNeedTheirPermissions() {
        Map<String, RequiresPermission> byKey = new HashMap<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            RequiresPermission rp = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(),
                    RequiresPermission.class);
            String method = info.getMethodsCondition().getMethods().isEmpty() ? "GET"
                    : info.getMethodsCondition().getMethods().iterator().next().name();
            info.getPathPatternsCondition().getPatternValues().forEach(p -> byKey.put(method + " " + p, rp));
        });
        Map<String, String> expected = Map.of(
                "POST /api/v1/orders/{orderId}/admin-cancellation", "sales-order-cancellations:UPDATE",
                "POST /api/v1/orders/{orderId}/cancellation-requests/{requestId}/approval",
                "sales-order-cancellations:UPDATE",
                "POST /api/v1/orders/{orderId}/remainder-closure", "sales-order-cancellations:UPDATE",
                "POST /api/v1/orders/{orderId}/delivery-failures/{caseId}/cancellation",
                "sales-order-cancellations:UPDATE",
                "POST /api/v1/orders/{orderId}/delivery-failures/cancellation", "sales-order-cancellations:UPDATE",
                "GET /api/v1/orders", "sales-orders:READ");
        expected.forEach((key, code) -> {
            assertThat(byKey).as(key).containsKey(key);
            RequiresPermission rp = byKey.get(key);
            assertThat(rp).as(key + " is guarded").isNotNull();
            assertThat(PermissionCode.of(rp.resource(), rp.action())).as(key).isEqualTo(PermissionCode.parse(code));
        });
        assertThat(byKey.get("GET /api/v1/orders").scope()).isEqualTo(DataScope.ALL);
    }
}
