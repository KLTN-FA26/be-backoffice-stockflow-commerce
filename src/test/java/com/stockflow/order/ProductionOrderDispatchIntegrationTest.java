package com.stockflow.order;

import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.storage.Checksums;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.contracts.ProductionOrderSent;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.ProductionOrderDispatch;
import com.stockflow.common.id.Identifiers;
import com.stockflow.support.Await;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 4A-3 against the real database (kltn-docs 17 §4.3 steps 7, 12-13, BR-23; 00 §6): the coordinator sends a production
 * order - the slip drawn and kept, the receiving warehouse's managers told in-app - and nothing leaves the system.
 *
 * <p>The fixtures are {@link ProductionOrderIntegrationTest}'s - a confirmed order of a signed contract, its shipping
 * warehouse chosen, a customer SKU on a design the customer really confirmed - with the same property source and mocks,
 * so both share one context.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionOrderDispatchIntegrationTest extends ProductionOrderDispatchFixtures {

    @Autowired SellerProperties seller;

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("the demo producers a slip names carry no demo wording (a capstone's papers must read as real)")
    void demoProducersHavePlainNames() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.producer WHERE code LIKE 'DEMO-%'"
                + " OR name ILIKE '%(demo)%'", Long.class)).isZero();
        assertThat(jdbc.queryForList("SELECT code FROM ordering.producer WHERE code IN ('INDN', 'INLX')", String.class))
                .containsExactlyInAnyOrder("INDN", "INLX");
    }

    @Test
    @DisplayName("17 §4.3 step 7: sent by the coordinator - the slip kept, the warehouse told, nothing mailed")
    void sendingSendsIt() throws Exception {
        ProductionOrder sent = sent(producer);

        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.SENT);
        Map<String, Object> slip = jdbc.queryForMap(
                "SELECT * FROM ordering.production_order_slip WHERE production_order_id = ?", sent.id());
        assertThat((String) slip.get("storage_key")).startsWith("documents/");
        byte[] pdf = bytes((String) slip.get("storage_key"));
        assertThat(slip.get("sha256")).as("the digest is the stored object's").isEqualTo(Checksums.sha256Hex(pdf));
        assertThat(slip.get("size_bytes")).isEqualTo((long) pdf.length);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("PHIẾU ĐẶT HÀNG SẢN XUẤT", sent.code(), seller.name(),
                    "Cần hàng trước ngày", "Xưởng in thử", "Chị Lan - 0909123456 - " + producerEmail,
                    "Warehouse " + a.code(), "7 Kho Street", "Thùng 600 x 400 x 350 mm");
            assertThat(text.replaceAll("\\s+", "")).as("codes may wrap in their column")
                    .contains(sku.sku(), sku.snapshotId().toString(), sku.checksum());
            assertThat(text).as("a production paper: no customer, no money")
                    .doesNotContain("Dispatch Test Co", "Đơn giá", "VND");
        }

        Await.until("the warehouse manager is told", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND dedupe_key = ?""",
                Long.class, warehouseManager, "production-order-sent:" + sent.id()) == 1);
        Map<String, Object> notice = jdbc.queryForMap("""
                SELECT severity, title, body, link FROM notification.user_notification
                 WHERE recipient_id = ? AND dedupe_key = ?""", warehouseManager, "production-order-sent:" + sent.id());
        assertThat(notice).containsEntry("severity", "INFO").containsEntry("link", "/production/orders/" + sent.id());
        assertThat((String) notice.get("title")).contains(sent.code(), "Warehouse " + a.code());
        assertThat((String) notice.get("body")).as("cartons, volume (12 x 0.6 x 0.4 x 0.35 m), need-by date")
                .contains("12 thùng", "1.01 m³", sent.needByDate().format(java.time.format.DateTimeFormatter
                        .ofPattern("dd/MM/yyyy")));

        // The event delivered again (a redelivery, a restart's republication): nothing is sent twice.
        Await.until("the first deliveries complete", ASYNC, () -> pendingPublications(sent.id()) == 0);
        tx.executeWithoutResult(s -> events.publishEvent(new ProductionOrderSent(UUID.randomUUID(), sent.id(),
                sent.code(), a.id(), sent.needByDate(), 12, BigDecimal.ONE, sent.sentAt())));
        Await.until("the redelivery completes", ASYNC, () -> pendingPublications(sent.id()) == 0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.delivery_log WHERE operation_reference LIKE ?",
                Long.class, "production-order:" + sent.id() + "%")).as("nothing leaves the system").isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND dedupe_key = ?""",
                Long.class, warehouseManager, "production-order-sent:" + sent.id())).isEqualTo(1);

        handedOut(() -> dispatch.slipLink(sent.id()));
        tamper(slipKey(sent.id()), FileCategory.DOCUMENT);
        assertThatThrownBy(() -> dispatch.slipLink(sent.id())).as("a slip that changed in the store is not handed out")
                .extracting(ProductionOrderDispatchIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_SLIP_MISMATCH);
    }

    /** An ACTIVE user assigned to warehouse A whose only role holds just the given permissions (none: a bare role). */
    private UUID holderOf(String... permissions) {
        UUID user = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID role = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO identity.app_role (id, code, name, version, created_at) VALUES (?, ?, 'Arrival test', 0, NOW())",
                    role, "ARR_" + role.toString().replace("-", "").substring(12).toUpperCase());
            for (String code : permissions) {
                jdbc.update("""
                        INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at)
                        SELECT ?, ?, p.id, 0, NOW() FROM identity.permission p WHERE p.code = ?""",
                        Identifiers.newId(), role, code);
            }
            jdbc.update("INSERT INTO identity.user_role (id, user_id, role_id, version, created_at) VALUES (?, ?, ?, 0, NOW())",
                    Identifiers.newId(), user, role);
            jdbc.update("INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at) VALUES (?, ?, ?, 0, NOW())",
                    Identifiers.newId(), user, a.id());
        });
        return user;
    }

    @Test
    @DisplayName("F1: the arrival notice goes to whoever holds procurement-goods-receipts:CREATE at the warehouse, "
            + "not to a user of the same warehouse without it")
    void arrivalNoticeFollowsThePermission() {
        UUID holder = holderOf("procurement-goods-receipts:CREATE");
        UUID bystander = holderOf("procurement-goods-receipts:READ");

        ProductionOrder sent = sent(producer);

        String key = "production-order-sent:" + sent.id();
        Await.until("the permission holder is told", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND dedupe_key = ?",
                Long.class, holder, key) == 1);
        Await.until("the deliveries complete", ASYNC, () -> pendingPublications(sent.id()) == 0);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notification.user_notification WHERE recipient_id = ? AND dedupe_key = ?",
                Long.class, bystander, key)).as("a warehouse user without the permission").isZero();
    }

    @Test
    @DisplayName("17 §4.3 step 13: a production order cancelled before it was sent publishes nothing")
    void cancelledBeforeSent() {
        ProductionOrder draft = drafted(producer);

        productionOrders.cancel(draft.id(), draft.version(), "Hàng đã có", coordinator);

        assertThat(publications(com.stockflow.contracts.ProductionOrderStopped.class, draft.id())).isZero();
        assertThat(publications(ProductionOrderSent.class, draft.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.production_order_slip WHERE production_order_id = ?",
                Long.class, draft.id())).isZero();
    }

    @Test
    @DisplayName("a slip drawn for a send that does not commit is deleted from the store")
    void unadoptedSlipIsDeleted() throws Exception {
        ProductionOrder draft = drafted(producer);
        String key;
        try (ProductionOrderDispatch.PreparedSlip slip = dispatch.prepareSlip(reread(draft.id()),
                Instant.now())) {
            key = slip.storageKey();
            assertThat(storage.exists(key)).isTrue();
            try (PDDocument doc = Loader.loadPDF(bytes(key))) {
                assertThat(new PDFTextStripper().getText(doc)).contains(draft.code());
            }
        }
        assertThat(storage.exists(key)).as("never adopted by a committed send").isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.production_order_slip WHERE production_order_id = ?",
                Long.class, draft.id())).isZero();
    }

    @Test
    @DisplayName("a stale send is refused before any slip is drawn, and sends nothing")
    void failedSendSendsNothing() {
        ProductionOrder draft = drafted(producer);

        assertThatThrownBy(() -> productionOrders.send(draft.id(), draft.version() - 1, coordinator))
                .extracting(ProductionOrderDispatchIntegrationTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

        assertThat(reread(draft.id()).status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.production_order_slip WHERE production_order_id = ?",
                Long.class, draft.id())).isZero();
        assertThat(publications(ProductionOrderSent.class, draft.id())).isZero();
        assertThatThrownBy(() -> dispatch.slipLink(draft.id()))
                .extracting(ProductionOrderDispatchIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_SLIP_NOT_FOUND);
    }
}
