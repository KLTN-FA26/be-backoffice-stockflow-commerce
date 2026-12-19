package com.stockflow.order;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.internal.service.ContractPaperService;
import com.stockflow.order.internal.service.CustomerOrders;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingAddressChanges;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * HOP-DONG-API-2 AC (QUYET-DINH C3; kltn-docs 17 BR-16, BR-28): after signing, Sales changes the delivery address with a
 * note and the customer's consent - here one of their chat messages about the order, picked from AC2's list - and the
 * surcharge agreed, 0 here; the address changes at once, the change row keeps all of it, the contract's appendix states
 * the place as signed beside the new one, and the customer's order says when it changed. A DRAFT order changes as
 * before, and refuses evidence or a surcharge. (A surcharge above 0 needs payment's fee item: the integration tests of
 * §C3.3 cover it.)
 */
@IntegrationTest
@Import({PostgresContainer.class, com.stockflow.support.RedisContainer.class})
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class ShippingAddressChangeIntegrationTest {

    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired OrderOperations operations;
    @Autowired ShippingAddressChanges changes;
    @Autowired SalesContracts contracts;
    @Autowired ContractPaperService papers;
    @Autowired CustomerOrders customerOrders;
    @Autowired CustomerService customers;
    @Autowired com.stockflow.order.api.OrderService orderService;

    @Test
    @DisplayName("signed: consent from the customer's own message, the address changes at once, the appendix states it, "
            + "the customer reads when")
    void aSignedOrdersAddressChangesWithConsentOnRecord() throws Exception {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 2, 6_000)).orderId();
        CurrentUser sales = orders.sales();
        // The place the contract was signed for.
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.customer_order SET shipping_recipient_name = 'Kho A', shipping_phone = '0901234567',
                       shipping_line1 = '1 Le Loi', shipping_ward_code = '26734', shipping_ward_name = 'Ben Nghe',
                       shipping_province_code = '79', shipping_province_name = 'Ho Chi Minh',
                       shipping_country_code = 'VN' WHERE id = ?""", orderId));
        UUID moved = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Kho B",
                "0907654321", "9 Hai Ba Trung", null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();

        UUID agents = ChatRows.message(jdbc, tx, customer, orderId, "AGENT");
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        List<DeliveryBatchService.ConsentMessageView> offered = as(sales, () -> changes.consentMessages(sales,
                orderId));
        assertThat(offered).extracting(DeliveryBatchService.ConsentMessageView::messageId).contains(consent)
                .doesNotContain(agents);

        assertThat(refused(sales, orderId, new ShippingAddressChanges.AddressChange(moved)))
                .as("signed: no consent").isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED);
        assertThat(refused(sales, orderId, new ShippingAddressChanges.AddressChange(moved, "ok", null, agents)))
                .as("an agent's message is no consent").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(count(orderId)).as("nothing recorded by a refusal").isZero();

        as(sales, () -> operations.changeShippingAddress(sales, orderId, new ShippingAddressChanges.AddressChange(moved,
                "Khach xin doi kho nhan", null, consent)));

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM ordering.order_address_change WHERE order_id = ?",
                orderId);
        assertThat(row.get("contract_signed")).isEqualTo(true);
        assertThat(row.get("note")).isEqualTo("Khach xin doi kho nhan");
        assertThat(row.get("evidence_message_id")).isEqualTo(consent);
        assertThat(row.get("surcharge")).as("owner decision 18/12/2026: pending, for the Accountant").isNull();
        assertThat(row.get("surcharge_entered_at")).isNull();
        assertThat(row.get("surcharge_tax_rate")).isNull();
        assertThat(row.get("fee_installment_id")).isNull();
        UUID changeId = (UUID) row.get("id");
        assertThat(changes.surchargesPending(200)).extracting(ShippingAddressChanges.SurchargeView::changeId)
                .as("on Accounting's worklist").contains(changeId);
        assertThat(jdbc.queryForObject("SELECT shipping_line1 FROM ordering.customer_order WHERE id = ?", String.class,
                orderId)).as("at once, no pending state").isEqualTo("9 Hai Ba Trung");

        // The same address again: nothing more recorded.
        as(sales, () -> operations.changeShippingAddress(sales, orderId, new ShippingAddressChanges.AddressChange(moved,
                "Khach xin doi kho nhan", null, consent)));
        assertThat(count(orderId)).isEqualTo(1L);

        // The Accountant enters 0, once; the table takes that one update and no other.
        UUID accountant = sales.userId();
        ShippingAddressChanges.SurchargeView entered = as(() -> changes.enterSurcharge(orderId, changeId,
                BigDecimal.ZERO, accountant));
        assertThat(entered.pending()).isFalse();
        assertThat(entered.surcharge()).isEqualByComparingTo("0");
        assertThat(entered.feeInstallmentId()).isNull();
        assertThat(jdbc.queryForObject("SELECT surcharge_entered_by FROM ordering.order_address_change WHERE id = ?",
                UUID.class, changeId)).isEqualTo(accountant);
        Throwable twice = catchThrowable(() -> as(() -> changes.enterSurcharge(orderId, changeId, BigDecimal.ONE,
                accountant)));
        assertThat(((BusinessException) twice).errorCode())
                .isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_SURCHARGE_ALREADY_ENTERED);
        assertThat(changes.surchargesPending(200)).extracting(ShippingAddressChanges.SurchargeView::changeId)
                .doesNotContain(changeId);
        assertThatThrownBy(() -> tx.executeWithoutResult(st -> jdbc.update(
                "UPDATE ordering.order_address_change SET note = 'rewritten' WHERE id = ?", changeId)))
                .as("still append-only otherwise").isInstanceOf(org.springframework.dao.DataAccessException.class);

        assertThat(as(() -> contracts.get(orderId)).appendixAvailable()).isTrue();
        String appendix = text(as(() -> papers.appendix(orderId)).content());
        assertThat(appendix).containsSubsequence("Địa điểm giao hàng", "1 Le Loi", "9 Hai Ba Trung");
        assertThat(customerOrders.myOrder(customer, orderId).shippingAddressChangedAt()).isNotNull();

        // BE-2 review S2-5: consent on file is a document the orphaned-file sweep must keep. The row as a file
        // consent would leave it - written by hand: the history is append-only, and an upload is another test's.
        String consentFile = "documents/consent-" + orderId + ".pdf";
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.order_address_change SET evidence_message_id = NULL, evidence_file_key = ?, "
                    + "evidence_file_name = 'dong-y.pdf' WHERE order_id = ?", consentFile, orderId);
        });
        assertThat(documentsKept(context, java.util.Set.of(consentFile, "documents/nobody-" + orderId + ".pdf")))
                .as("the sweep keeps the consent file, and only what a row names").containsExactly(consentFile);
    }

    /** What the references of the documents category keep of {@code keys}, as the orphaned-file sweep asks them. */
    static java.util.Set<String> documentsKept(ApplicationContext context, java.util.Set<String> keys) {
        java.util.Set<String> kept = new java.util.HashSet<>();
        context.getBeansOfType(com.stockflow.common.storage.StoredFileReferences.class).values().stream()
                .filter(r -> r.categories().contains(com.stockflow.common.storage.FileCategory.DOCUMENT))
                .forEach(r -> kept.addAll(r.referenced(com.stockflow.common.storage.FileCategory.DOCUMENT, keys)));
        return kept;
    }

    @Test
    @DisplayName("AC2 reads the customer's chat, so it answers by the chat's read rule (BE-2 review S2-2): another "
            + "salesperson - not the owner, no cover, the customer owned by an active one - who may change the address "
            + "is offered none of the customer's words; the owner is offered them")
    void anotherSalespersonIsOfferedNoMessages() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 2, 6_000)).orderId();
        CurrentUser owner = orders.sales();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        UUID general = ChatRows.message(jdbc, tx, customer, null, "CUSTOMER");
        UUID otherId = new com.stockflow.support.StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        CurrentUser other = new CurrentUser(otherId, "other-" + otherId,
                java.util.Set.of(com.stockflow.common.security.Role.SALES_STAFF), java.util.Set.of(), DataScope.ALL,
                java.util.Set.of(), java.util.Set.of());

        assertThat(as(other, () -> changes.consentMessages(other, orderId))).as("not the customer's Sales").isEmpty();
        assertThat(as(owner, () -> changes.consentMessages(owner, orderId)))
                .extracting(DeliveryBatchService.ConsentMessageView::messageId).contains(consent, general);
    }

    @Test
    @DisplayName("DRAFT: as before - no evidence; the change is not one after signing")
    void aDraftOrdersAddressChangesAsBefore() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 2, 6_000)));
        CurrentUser sales = orders.sales();
        UUID moved = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Kho B",
                "0907654321", "9 Hai Ba Trung", null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");

        assertThat(refused(sales, orderId, new ShippingAddressChanges.AddressChange(moved, "ok", null, consent)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        as(sales, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(moved)));
        assertThat(jdbc.queryForObject("SELECT contract_signed FROM ordering.order_address_change WHERE order_id = ?",
                Boolean.class, orderId)).isFalse();
        assertThat(changes.signedChanges(orderId)).isEmpty();
    }

    @Test
    @DisplayName("14 BR-24, 17 BR-32: a change copies the new address's point from the address book, or none for an "
            + "address typed by hand; the change row keeps both sides; booking reads the point from the order")
    void theDeliveryAddressCarriesItsPoint() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 2, 6_000)));
        CurrentUser sales = orders.sales();
        GeoPoint quangMinh = new GeoPoint(new BigDecimal("21.180561"), new BigDecimal("105.76239"),
                GeoPoint.Source.GOONG);
        UUID placed = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Kho Me Linh", "0907654321", "Lo CN3 KCN Quang Minh", null, "10507", "Quang Minh", "01", "Ha Noi",
                "VN", null, false, null, quangMinh)).addressId();
        assertThat(customers.listAddresses(customer, sales.userId(), true)).filteredOn(a -> a.addressId().equals(placed))
                .singleElement().extracting(a -> a.geo()).as("the address book keeps it").isEqualTo(quangMinh);
        UUID typed = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Kho B",
                "0907654321", "9 Hai Ba Trung", null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();

        as(sales, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(placed)));
        assertThat(orderService.findById(orderId).orElseThrow().shippingAddress().geo())
                .as("what booking reads (09 BR-29)").isEqualTo(quangMinh);
        assertThat(jdbc.queryForObject("SELECT shipping_geo_source FROM ordering.customer_order WHERE id = ?",
                String.class, orderId)).isEqualTo("GOONG");

        as(sales, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(typed)));
        assertThat(orderService.findById(orderId).orElseThrow().shippingAddress().geo())
                .as("a hand-typed address replaces the point with none").isNull();
        Map<String, Object> last = jdbc.queryForMap("SELECT previous_latitude, previous_geo_source, new_latitude, "
                + "new_geo_source FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", orderId);
        assertThat((BigDecimal) last.get("previous_latitude")).isEqualByComparingTo("21.180561");
        assertThat(last.get("previous_geo_source")).isEqualTo("GOONG");
        assertThat(last.get("new_latitude")).isNull();
        assertThat(last.get("new_geo_source")).isNull();
    }

    @Test
    @DisplayName("2026-12-04: an address placed by dragging the map pin keeps PIN, in the book, on the order and in the "
            + "change row")
    void aDraggedPinTravelsWithTheAddress() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.draft(customer, List.of(ConfirmedOrders.Line.cartons(sku, 2, 6_000)));
        CurrentUser sales = orders.sales();
        GeoPoint gate = new GeoPoint(new BigDecimal("21.181234"), new BigDecimal("105.765432"), GeoPoint.Source.PIN);
        UUID pinned = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Kho Me Linh", "0907654321", "Lo CN3 KCN Quang Minh", null, "10507", "Quang Minh", "01", "Ha Noi",
                "VN", null, false, null, gate)).addressId();
        assertThat(jdbc.queryForObject("SELECT geo_source FROM customer.address WHERE id = ?", String.class, pinned))
                .isEqualTo("PIN");
        assertThat(customers.listAddresses(customer, sales.userId(), true)).filteredOn(a -> a.addressId().equals(pinned))
                .singleElement().extracting(a -> a.geo()).isEqualTo(gate);

        as(sales, () -> operations.changeShippingAddress(sales, orderId,
                new ShippingAddressChanges.AddressChange(pinned)));
        assertThat(orderService.findById(orderId).orElseThrow().shippingAddress().geo()).isEqualTo(gate);
        assertThat(jdbc.queryForObject("SELECT shipping_geo_source FROM ordering.customer_order WHERE id = ?",
                String.class, orderId)).isEqualTo("PIN");
        assertThat(jdbc.queryForObject("SELECT new_geo_source FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", String.class, orderId)).isEqualTo("PIN");
    }

    private long count(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.order_address_change WHERE order_id = ?", Long.class,
                orderId);
    }

    private ErrorCode refused(CurrentUser sales, UUID orderId, ShippingAddressChanges.AddressChange change) {
        Throwable thrown = catchThrowable(() -> as(sales, () -> operations.changeShippingAddress(sales, orderId,
                change)));
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    private static String text(byte[] pdf) throws java.io.IOException {
        try (var document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    private <T> T as(Supplier<T> call) {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, call);
    }

    private <T> T as(CurrentUser user, Supplier<T> call) {
        return WithCurrentUser.call(user, DataScope.ALL, call);
    }
}
