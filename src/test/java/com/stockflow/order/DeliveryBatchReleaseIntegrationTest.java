package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.WindowChangeReason;
import com.stockflow.order.internal.service.DeliveryBatchService;
import com.stockflow.order.internal.service.OrderReleases;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 4B-8 (kltn-docs 17 §4.2 step 3, §4.5, BR-03, BR-29): an order of a contract with two delivery batches is released batch
 * by batch - the next one only - at its shipping warehouse, and the schedule says where each batch stands. The batch
 * after the first is refused while the first is still in the warehouse ({@code DELIVERY_BATCH_NOT_NEXT}), whether it is
 * named or not; the first goes to READY_TO_FULFILL with only its own holds allocated and its release recorded.
 */
@IntegrationTest
@Import({PostgresContainer.class, com.stockflow.support.RedisContainer.class})
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class DeliveryBatchReleaseIntegrationTest {

    @Autowired OrderReleases releases;
    @Autowired DeliveryBatchService batches;
    @Autowired com.stockflow.identity.api.IdentityService identities;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    @Test
    void theNextBatchOnlyIsReleased() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID by = tx.execute(s -> ReferenceRows.user(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 8);
        UUID orderId = orders.pay(orders.signedInBatches(customer, 2, ConfirmedOrders.Line.cartons(sku, 4, 6_000)))
                .orderId();
        orders.ship(orderId, DemoData.WAREHOUSE_HCM);

        DeliveryBatchService.Schedule before = schedule(orderId);
        assertThat(before.batches()).extracting(DeliveryBatchService.BatchView::seq).containsExactly(1, 2);
        assertThat(before.batches()).extracting(b -> b.lines().getFirst().cartons()).containsExactly(2, 2);
        assertThat(before.batches()).allSatisfy(b -> assertThat(b.releasedAt()).isNull());
        UUID second = before.batches().get(1).batchId();

        Throwable early = catchThrowable(() -> as(() -> releases.release(orderId, DemoData.WAREHOUSE_HCM, second, by)));
        assertThat(((BusinessException) early).errorCode()).as("batch 2 named first")
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_NEXT);

        OrderSummary released = as(() -> releases.release(orderId, DemoData.WAREHOUSE_HCM, by));
        assertThat(released.status()).isEqualTo(OrderStatus.READY_TO_FULFILL);
        DeliveryBatchService.Schedule after = schedule(orderId);
        assertThat(after.batches().get(0).releasedAt()).as("batch 1's release is recorded").isNotNull();
        assertThat(after.batches().get(1).releasedAt()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_batch_release WHERE order_id = ?",
                Long.class, orderId)).isEqualTo(1L);

        Throwable again = catchThrowable(() -> as(() -> releases.release(orderId, DemoData.WAREHOUSE_HCM, by)));
        assertThat(((BusinessException) again).errorCode()).as("batch 2 while batch 1 is still in the warehouse")
                .isIn(ErrorCode.DELIVERY_BATCH_NOT_NEXT, ErrorCode.ORDER_INVALID_TRANSITION);
    }

    /**
     * BR-28 and review fixes R1 / R4: Sales moves batch 2's window with the customer's consent in chat - only a message
     * the customer sent in their own conversation, not taken back, counts; never into the past, never ahead of the batch before it,
     * with exactly one kind of evidence. The schedule shows the contract's window and the one in force with its history,
     * to the staff and to the customer who owns the order, to nobody else's customer. The evidence file's upload slot
     * reads the order under its lock in a read-write transaction (R1): it gets as far as the storage, which in the test
     * profile signs no browser upload (STORAGE_ERROR), instead of failing on {@code SELECT ... FOR UPDATE} in a read-only
     * transaction.
     */
    @Test
    void aWindowMovesWithTheCustomersConsent() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID stranger = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.pay(orders.signedInBatches(customer, 2, ConfirmedOrders.Line.cartons(sku, 4, 6_000)))
                .orderId();
        CurrentUser sales = orders.sales();
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        DeliveryBatchService.BatchView second = schedule(orderId).batches().get(1);
        UUID first = schedule(orderId).batches().get(0).batchId();
        assertThat(second.windowStart()).isEqualTo(today.plusDays(14)).isEqualTo(second.contractWindowStart());

        UUID agents = ChatRows.message(jdbc, tx, customer, orderId, "AGENT");
        UUID strangers = ChatRows.message(jdbc, tx, stranger, null, "CUSTOMER");
        UUID takenBack = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        ChatRows.takeBack(jdbc, tx, takenBack);
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        java.util.function.BiFunction<LocalDate, UUID, DeliveryBatchService.WindowChange> later = (start, message) ->
                new DeliveryBatchService.WindowChange(start, start.plusDays(2), WindowChangeReason.SELLER_DELAY,
                        "The producer is a week late", null, message);

        assertThat(refused(sales, orderId, second.batchId(), later.apply(today.plusDays(21), agents)))
                .as("R4: an agent's message is no consent").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, second.batchId(), later.apply(today.plusDays(21), strangers)))
                .as("R4: another customer's conversation").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, second.batchId(), later.apply(today.plusDays(21), takenBack)))
                .as("a message the customer took back").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, second.batchId(), later.apply(today.minusDays(1), consent)))
                .as("not into the past").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, first, later.apply(today.plusDays(20), consent)))
                .as("batch 1 would start after batch 2").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, second.batchId(), new DeliveryBatchService.WindowChange(today.plusDays(21),
                today.plusDays(23), WindowChangeReason.SELLER_DELAY, "late", null, null)))
                .as("no evidence").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, second.batchId(), new DeliveryBatchService.WindowChange(today.plusDays(21),
                today.plusDays(23), WindowChangeReason.SELLER_DELAY, "late", UUID.randomUUID(), consent)))
                .as("a file and a message at once").isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(sales, orderId, UUID.randomUUID(), later.apply(today.plusDays(21), consent)))
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_FOUND);
        Throwable noFile = catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL, () -> batches.changeWindow(
                sales, orderId, second.batchId(), new DeliveryBatchService.WindowChange(today.plusDays(21),
                        today.plusDays(23), WindowChangeReason.CUSTOMER_REQUEST, "asked by e-mail", UUID.randomUUID(),
                        null))));
        assertThat(noFile).as("a file nobody uploaded").isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.delivery_batch_window_change WHERE order_id = ?",
                Long.class, orderId)).as("nothing recorded by a refusal").isZero();

        Throwable slot = catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL, () ->
                batches.beginEvidenceUpload(sales, orderId, second.batchId(), new UploadSlotRequest("consent.pdf",
                        "application/pdf", 1024, "a".repeat(64)))));
        assertThat(slot).as("R1: as far as the storage").isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) slot).errorCode()).isEqualTo(ErrorCode.STORAGE_ERROR);

        DeliveryBatchService.Schedule moved = WithCurrentUser.call(sales, DataScope.ALL, () -> batches.changeWindow(
                sales, orderId, second.batchId(), later.apply(today.plusDays(21), consent)));
        DeliveryBatchService.BatchView now = moved.batches().get(1);
        assertThat(now.contractWindowStart()).as("the signed contract stays as signed").isEqualTo(today.plusDays(14));
        assertThat(now.windowStart()).isEqualTo(today.plusDays(21));
        assertThat(now.windowEnd()).isEqualTo(today.plusDays(23));
        assertThat(now.windowChanges()).singleElement().satisfies(c -> {
            assertThat(c.oldStart()).isEqualTo(today.plusDays(14));
            assertThat(c.newStart()).isEqualTo(today.plusDays(21));
            assertThat(c.reason()).isEqualTo(WindowChangeReason.SELLER_DELAY);
            assertThat(c.evidenceMessageId()).isEqualTo(consent);
            assertThat(c.evidenceFileName()).isNull();
            assertThat(c.changedBy()).isEqualTo(sales.userId());
            // 17 BR-28 history: who moved it, by name (resolved through identity :: api).
            assertThat(c.changedByName()).isNotBlank()
                    .isEqualTo(identities.displayNames(List.of(sales.userId())).get(sales.userId()));
        });
        assertThat(schedule(orderId).batches().get(1).windowChanges()).singleElement()
                .satisfies(c -> assertThat(c.changedByName()).as("the staff's read names the mover").isNotBlank());
        assertThat(now.state()).isEqualTo(DeliveryBatchService.BatchState.AWAITING_STOCK);
        assertThat(now.late()).isFalse();

        DeliveryBatchService.Schedule theirs = as(() -> batches.scheduleOfCustomer(customer, orderId));
        assertThat(theirs.batches().get(1).windowStart()).as("the customer sees the window in force")
                .isEqualTo(today.plusDays(21));
        assertThat(theirs.batches().get(1).windowChanges()).singleElement()
                .satisfies(c -> assertThat(c.changedByName()).as("no staff name for the customer").isNull());
        assertThat(theirs.contractNumber()).isNotBlank();
        Throwable notTheirs = catchThrowable(() -> as(() -> batches.scheduleOfCustomer(stranger, orderId)));
        assertThat(((BusinessException) notTheirs).errorCode()).as("another customer's order")
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    /**
     * BR-28 (the picker behind "tin nhắn của khách"): Sales is offered exactly what {@code changeWindow} accepts - the
     * customer's own words in any of their conversations, whatever order one was opened about, newest first, a message
     * taken back not among them - and the window's history then shows what that message said and when, not its id. The customer's
     * own read of the schedule carries the move (windows, reason, time) but no note, no consent, no mover.
     */
    @Test
    void theCustomersMessagesAreOfferedAndShownInTheHistory() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID stranger = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.pay(orders.signedInBatches(customer, 2, ConfirmedOrders.Line.cartons(sku, 4, 6_000)))
                .orderId();
        UUID elsewhere = orders.pay(orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 1, 6_000))).orderId();
        CurrentUser sales = orders.sales();
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID second = schedule(orderId).batches().get(1).batchId();
        java.time.Instant now = java.time.Instant.now();

        UUID oldest = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER", "Em dong y nhan hang som", now.minusSeconds(900));
        UUID takenBack = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER", "Nham don", now.minusSeconds(120));
        ChatRows.takeBack(jdbc, tx, takenBack);
        ChatRows.message(jdbc, tx, customer, orderId, "AGENT", "Da ghi nhan, em bao kho", now.minusSeconds(60));
        UUID aboutElsewhere = ChatRows.message(jdbc, tx, customer, elsewhere, "CUSTOMER", "Ve don khac",
                now.minusSeconds(30));
        // Written last of the customer's: one general conversation is open per customer (V20270301000800), and the
        // one of this message is assigned below while open.
        UUID general = ChatRows.message(jdbc, tx, customer, null, "CUSTOMER", "Cho em nhan dot 2 vao 28/11", now.minusSeconds(300));
        ChatRows.message(jdbc, tx, stranger, null, "CUSTOMER", "Khach khac", now.minusSeconds(10));

        List<DeliveryBatchService.ConsentMessageView> offered = WithCurrentUser.call(sales, DataScope.ALL,
                () -> batches.consentMessages(sales, orderId, second));
        assertThat(offered).extracting(DeliveryBatchService.ConsentMessageView::messageId)
                .as("the customer's own words in any of their conversations, newest first; no agent, no stranger, "
                        + "nothing taken back")
                .containsExactly(aboutElsewhere, general, oldest);
        assertThat(offered.get(1).text()).isEqualTo("Cho em nhan dot 2 vao 28/11");
        assertThat(offered.get(1).kind()).isEqualTo("TEXT");
        assertThat(offered.get(1).sentAt()).isNotNull();
        assertThat(offered.get(1).subject()).isEqualTo("Lich giao");
        assertThat(((BusinessException) catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL,
                () -> batches.consentMessages(sales, orderId, UUID.randomUUID())))).errorCode())
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_FOUND);
        assertThat(((BusinessException) catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL,
                () -> batches.consentMessages(sales, UUID.randomUUID(), second)))).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);

        // BE-2 review S2-2: another salesperson - not the owner, no cover, the customer owned by an active one - may
        // move the window but may not read this customer's chat: offered nothing. Assigned the open conversation of
        // the general message, they are offered that one only (the chat's own read rule, A1).
        com.stockflow.support.StaffFixtures staffRows = new com.stockflow.support.StaffFixtures(jdbc, tx,
                entityManager);
        UUID otherId = staffRows.staff("SALES_STAFF");
        CurrentUser other = new CurrentUser(otherId, "other-" + otherId, java.util.Set.of(
                com.stockflow.common.security.Role.SALES_STAFF), java.util.Set.of(), DataScope.ALL, java.util.Set.of(),
                java.util.Set.of());
        assertThat(WithCurrentUser.call(other, DataScope.ALL, () -> batches.consentMessages(other, orderId, second)))
                .as("not the customer's Sales: none of their words").isEmpty();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE chat.conversation SET status = 'ASSIGNED', "
                + "assigned_agent_id = ?, assigned_at = NOW() WHERE id = (SELECT conversation_id FROM chat.message "
                + "WHERE id = ?)", otherId, general));
        assertThat(WithCurrentUser.call(other, DataScope.ALL, () -> batches.consentMessages(other, orderId, second)))
                .extracting(DeliveryBatchService.ConsentMessageView::messageId)
                .as("the open conversation assigned to them, and nothing else").containsExactly(general);

        WithCurrentUser.call(sales, DataScope.ALL, () -> batches.changeWindow(sales, orderId, second,
                new DeliveryBatchService.WindowChange(today.plusDays(21), today.plusDays(23),
                        WindowChangeReason.CUSTOMER_REQUEST, "Khach xin nhan som qua chat", null, general)));

        DeliveryBatchService.WindowChangeView staff = schedule(orderId).batches().get(1).windowChanges().getFirst();
        assertThat(staff.evidenceMessageId()).isEqualTo(general);
        assertThat(staff.evidenceMessage()).isNotNull().satisfies(m -> {
            assertThat(m.kind()).isEqualTo("TEXT");
            assertThat(m.text()).as("what the customer said, not its id").isEqualTo("Cho em nhan dot 2 vao 28/11");
            assertThat(m.sentAt()).isNotNull();
            assertThat(m.deleted()).isFalse();
        });
        assertThat(staff.note()).isEqualTo("Khach xin nhan som qua chat");

        // BE-2 review S2-5: a window moved on consent on file keeps that file from the orphaned-file sweep. The row as
        // a file consent would leave it, written by hand (the history is append-only; an upload is another test's),
        // then put back as it was for the rest of the test.
        String consentFile = "documents/window-consent-" + orderId + ".pdf";
        UUID changeRow = jdbc.queryForObject("SELECT id FROM ordering.delivery_batch_window_change "
                + "WHERE delivery_batch_id = ? AND evidence_message_id = ?", UUID.class, second, general);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_batch_window_change SET evidence_message_id = NULL, "
                    + "evidence_file_key = ?, evidence_file_name = 'dong-y.pdf' WHERE id = ?", consentFile, changeRow);
        });
        assertThat(ShippingAddressChangeIntegrationTest.documentsKept(context,
                java.util.Set.of(consentFile, "documents/nobody-" + orderId + ".pdf")))
                .as("the sweep keeps the consent file, and only what a row names").containsExactly(consentFile);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.delivery_batch_window_change SET evidence_file_key = NULL, "
                    + "evidence_file_name = NULL, evidence_message_id = ? WHERE id = ?", general, changeRow);
        });

        DeliveryBatchService.WindowChangeView theirs = as(() -> batches.scheduleOfCustomer(customer, orderId))
                .batches().get(1).windowChanges().getFirst();
        assertThat(theirs.newStart()).isEqualTo(today.plusDays(21));
        assertThat(theirs.reason()).isEqualTo(WindowChangeReason.CUSTOMER_REQUEST);
        assertThat(theirs.changedAt()).isNotNull();
        assertThat(theirs.note()).as("the Sale's note is internal").isNull();
        assertThat(theirs.evidenceMessageId()).isNull();
        assertThat(theirs.evidenceMessage()).isNull();
        assertThat(theirs.evidenceFileName()).isNull();
        assertThat(theirs.changedBy()).as("no staff id for the customer").isNull();
        assertThat(theirs.changedByName()).isNull();

        ChatRows.takeBack(jdbc, tx, general);
        assertThat(schedule(orderId).batches().get(1).windowChanges().getFirst().evidenceMessage())
                .as("taken back since: the time stays, the text is gone")
                .satisfies(m -> {
                    assertThat(m.text()).isNull();
                    assertThat(m.deleted()).isTrue();
                    assertThat(m.sentAt()).isNotNull();
                });
    }

    /**
     * BR-28 since one general conversation per customer (V20270301000800): a conversation lives long and its order is
     * only the one it was opened about, so the customer's consent for order B given in their general conversation
     * opened about order A is offered and accepted for B. Another customer's message stays refused, by the service and
     * by {@code ordering.check_delivery_batch_of_order} when the row is written past it.
     */
    @Test
    void consentInTheGeneralConversationOpenedAboutAnotherOrderCounts() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID stranger = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.pay(orders.signedInBatches(customer, 2, ConfirmedOrders.Line.cartons(sku, 4, 6_000)))
                .orderId();
        UUID orderA = orders.pay(orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 1, 6_000))).orderId();
        CurrentUser sales = orders.sales();
        LocalDate today = LocalDate.now(ConfirmedOrders.VIETNAM);
        UUID second = schedule(orderId).batches().get(1).batchId();

        UUID strangers = ChatRows.message(jdbc, tx, stranger, null, "CUSTOMER", "Dong y doi lich",
                java.time.Instant.now());
        UUID consent = ChatRows.message(jdbc, tx, customer, orderA, "CUSTOMER", "Don sau cho em nhan dot 2 muon hon",
                java.time.Instant.now());
        assertThat(jdbc.queryForObject("SELECT c.order_id FROM chat.conversation c JOIN chat.message m "
                + "ON m.conversation_id = c.id WHERE m.id = ?", UUID.class, consent))
                .as("the general conversation was opened about order A").isEqualTo(orderA);

        assertThat(WithCurrentUser.call(sales, DataScope.ALL, () -> batches.consentMessages(sales, orderId, second)))
                .extracting(DeliveryBatchService.ConsentMessageView::messageId)
                .as("offered for order B too; not the stranger's").containsExactly(consent);
        java.util.function.Function<UUID, DeliveryBatchService.WindowChange> moveTo21 = message ->
                new DeliveryBatchService.WindowChange(today.plusDays(21), today.plusDays(23),
                        WindowChangeReason.CUSTOMER_REQUEST, "Khach xin doi qua chat", null, message);
        assertThat(refused(sales, orderId, second, moveTo21.apply(strangers)))
                .as("another customer's message").isEqualTo(ErrorCode.VALIDATION_FAILED);

        Throwable trigger = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.delivery_batch_window_change (id, delivery_batch_id, order_id, old_window_start,
                    old_window_end, new_window_start, new_window_end, reason_code, note, evidence_message_id,
                    changed_by, changed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'CUSTOMER_REQUEST', 'past the service', ?, ?, NOW())""",
                Identifiers.newId(), second, orderId, today.plusDays(14), today.plusDays(14), today.plusDays(21),
                today.plusDays(23), strangers, sales.userId())));
        assertThat(trigger).as("the database refuses another customer's message as well")
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("is not the customer's own word");

        DeliveryBatchService.Schedule moved = WithCurrentUser.call(sales, DataScope.ALL,
                () -> batches.changeWindow(sales, orderId, second, moveTo21.apply(consent)));
        assertThat(moved.batches().get(1).windowStart()).isEqualTo(today.plusDays(21));
        assertThat(moved.batches().get(1).windowChanges()).singleElement()
                .satisfies(c -> assertThat(c.evidenceMessageId()).isEqualTo(consent));
    }

    private ErrorCode refused(CurrentUser sales, UUID orderId, UUID batchId, DeliveryBatchService.WindowChange change) {
        Throwable thrown = catchThrowable(() -> WithCurrentUser.call(sales, DataScope.ALL,
                () -> batches.changeWindow(sales, orderId, batchId, change)));
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BS3, BE-2 review m3: the batches of an order closed before they were delivered "
            + "are CLOSED with no delivery - what payment's installment lists read as \"đã đóng\", not \"chưa giao\"; an "
            + "open order's batches are neither")
    void batchesOfAnOrderClosedBeforeDeliveryReadClosed() {
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.signedInBatches(customer, 2, ConfirmedOrders.Line.cartons(sku, 4, 6_000)).orderId();
        List<UUID> batchIds = schedule(orderId).batches().stream().map(DeliveryBatchService.BatchView::batchId).toList();
        com.stockflow.payment.api.BatchDeliveries deliveries = context.getBean(
                com.stockflow.payment.api.BatchDeliveries.class);
        assertThat(batchIds).hasSize(2);
        assertThat(deliveries.of(batchIds)).as("open: neither delivered nor closed").isEmpty();

        // The order's rest closed with nothing delivered, as the closure leaves the order row - written by hand: the
        // closure's money is another test's.
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.customer_order SET status = 'CLOSED', closed_at = NOW() WHERE id = ?",
                    orderId);
        });

        assertThat(schedule(orderId).batches()).extracting(DeliveryBatchService.BatchView::state)
                .containsOnly(DeliveryBatchService.BatchState.CLOSED);
        assertThat(deliveries.of(batchIds)).containsOnlyKeys(batchIds).allSatisfy((batch, state) -> {
            assertThat(state.closed()).isTrue();
            assertThat(state.deliveredAt()).isNull();
        });
        assertThat(deliveries.deliveredAt(batchIds)).as("nothing delivered").isEmpty();
    }

    private DeliveryBatchService.Schedule schedule(UUID orderId) {
        return as(() -> batches.schedule(orderId));
    }

    private <T> T as(java.util.function.Supplier<T> call) {
        return WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, call);
    }
}
