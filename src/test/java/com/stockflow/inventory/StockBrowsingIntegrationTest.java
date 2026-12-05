package com.stockflow.inventory;

import com.stockflow.support.StockedSkus;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.internal.domain.ReservationStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.service.StockBrowsing;
import com.stockflow.support.DemoData;
import com.stockflow.support.Holds;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * SCRUM-462: the holds and the stock of a warehouse, read page by page in any status, and only within
 * the caller's warehouses (BR-SEC-002).
 */
@IntegrationTest
@Import(PostgresContainer.class)
class StockBrowsingIntegrationTest {

    @Autowired StockBrowsing browsing;
    @Autowired com.stockflow.inventory.internal.service.LotTraces lotTraces;
    @Autowired InventoryService inventory;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private String sku;
    private UUID order;
    private String orderNumber;

    private static final CurrentUser HCM_CLERK = clerkOf(DemoData.WAREHOUSE_HCM, "HCM");
    private static final CurrentUser OTHER_CLERK = clerkOf(UUID.randomUUID(), "ZZZ");

    /** As a login resolves a clerk: the warehouses they are assigned to, by id and by prefix. */
    private static CurrentUser clerkOf(UUID warehouse, String prefix) {
        return new CurrentUser(UUID.randomUUID(), "kho", Set.of(Role.WAREHOUSE_STAFF), Set.of(), DataScope.WAREHOUSE,
                Set.of(prefix), Set.of(warehouse));
    }

    @BeforeEach
    void stockAndAHold() {
        sku = "BROWSE-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        order = Identifiers.newId();
        orderNumber = "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000));
        tx.executeWithoutResult(s -> {
            UUID product = Identifiers.newId();
            jdbc.update("insert into product.products(id,code,name) values (?,?,?)", product, sku,
                    "Browse fixture");
            StockedSkus.customerSkuOn(jdbc, product, sku, "Browse fixture");
            // Two sealed cartons of 3: the older one is allocated whole, the other stays free.
            com.stockflow.support.CartonRows.stock(jdbc, sku, "HCM-A01-1-B", 1, 3, null,
                    java.time.Instant.parse("2026-01-01T00:00:00Z"));
            com.stockflow.support.CartonRows.stock(jdbc, sku, "HCM-A01-1-A", 1, 3, null,
                    java.time.Instant.parse("2026-02-01T00:00:00Z"));
            // A quarantined carton of 4, and a carton that left stock long ago (it holds nothing: listed only on request).
            com.stockflow.support.CartonRows.carton(jdbc, sku, "HCM-A02-2-A", 4, null,
                    java.time.Instant.parse("2026-01-15T00:00:00Z"), "QUARANTINE");
            emptied("HCM-A01-2-B");
            jdbc.update("""
                    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                                                         currency, placed_at, version, created_at)
                    VALUES (?, ?, ?, ?, 'PENDING_PAYMENT', 1000, 'VND', NOW(), 0, NOW())""",
                    order, orderNumber,
                    DemoData.CUSTOMER_ID, UUID.randomUUID());
        });
        // Sales holds the SKU at HCM (4B-7); releasing the order to HCM puts the hold on the oldest whole carton.
        UUID reservation = tx.execute(s -> Holds.units(inventory, order, sku, "HCM", 3));
        softReservation = reservation;
        tx.executeWithoutResult(s -> inventory.allocate(
                new com.stockflow.inventory.api.AllocateStockCommand(order, "HCM")));
    }

    private UUID softReservation;

    /** A carton consumed long ago at {@code location}: out of stock, so it stands for no unit (ADR-0011). */
    private void emptied(String location) {
        UUID carton = com.stockflow.support.CartonRows.unitOf(jdbc, sku, 3);
        UUID id = com.stockflow.support.CartonRows.stockOfUnit(jdbc, sku, carton, location, 1, null,
                java.time.Instant.parse("2025-12-01T00:00:00Z"), "AVAILABLE").getFirst().id();
        jdbc.update("UPDATE inventory.stock_package SET status = 'CONSUMED', stock_status = NULL, closed_at = NOW()"
                + " WHERE id = ?", id);
    }

    private static ErrorCode codeOf(Throwable thrown) {
        return ((BusinessException) thrown).errorCode();
    }

    private StockBrowsing.ReservationQuery byOrder(List<ReservationStatus> statuses, String warehouse) {
        return new StockBrowsing.ReservationQuery(order, null, statuses, warehouse, 0, 20);
    }

    @Test
    @DisplayName("holds by order, status and warehouse; one hold by id; a clerk of another warehouse sees none")
    void reservations() {
        // The SKU reservation the checkout made stays on record, ALLOCATED, on no location.
        assertThat(browsing.reservations(byOrder(List.of(ReservationStatus.ALLOCATED), null)).items())
                .singleElement().satisfies(soft -> {
                    assertThat(soft.reservationId()).isEqualTo(softReservation);
                    assertThat(soft.locationCode()).isNull();
                    assertThat(soft.quantity()).isEqualTo(3);
                });
        var page = browsing.reservations(byOrder(List.of(ReservationStatus.HELD), null));
        assertThat(page.items()).singleElement().satisfies(hold -> {
            assertThat(hold.sku()).isEqualTo(sku);
            assertThat(hold.locationCode()).isEqualTo("HCM-A01-1-B");
            assertThat(hold.quantity()).isEqualTo(3);
            assertThat(hold.status()).isEqualTo(ReservationStatus.HELD);
        });
        UUID holdId = page.items().get(0).reservationId();
        assertThat(browsing.reservations(byOrder(List.of(ReservationStatus.RELEASED), null)).items()).isEmpty();
        assertThat(browsing.reservations(byOrder(null, "hcm")).items()).hasSize(1);
        assertThat(browsing.reservations(new StockBrowsing.ReservationQuery(null, sku, List.of(ReservationStatus.HELD),
                null, 0, 20)).items()).hasSize(1);
        assertThat(browsing.reservation(holdId).orderId()).isEqualTo(order);
        // The order's number, snapshotted on the hold by the database, so the list need not depend on order
        assertThat(browsing.reservation(holdId).orderNumber()).isEqualTo(orderNumber);
        assertThat(page.items().get(0).orderNumber()).isEqualTo(orderNumber);
        assertThat(codeOf(catchThrowable(() -> browsing.reservation(UUID.randomUUID()))))
                .isEqualTo(ErrorCode.RESERVATION_NOT_FOUND);

        assertThat(WithCurrentUser.call(HCM_CLERK, HCM_CLERK.scope(),
                () -> browsing.reservations(byOrder(null, null))).items()).hasSize(1);   // not the SKU reservation
        assertThat(codeOf(catchThrowable(() -> WithCurrentUser.call(HCM_CLERK, HCM_CLERK.scope(),
                () -> browsing.reservation(softReservation))))).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        assertThat(WithCurrentUser.call(OTHER_CLERK, OTHER_CLERK.scope(),
                () -> browsing.reservations(byOrder(null, null))).items()).isEmpty();
        assertThat(codeOf(catchThrowable(() -> WithCurrentUser.call(OTHER_CLERK, OTHER_CLERK.scope(),
                () -> browsing.reservation(holdId))))).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        assertThat(codeOf(catchThrowable(() -> WithCurrentUser.call(OTHER_CLERK, OTHER_CLERK.scope(),
                () -> browsing.reservations(byOrder(null, "HCM")))))).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
    }

    @Test
    @DisplayName("LIST-CONLAI: holds are listed changed last first - closed_at, else reserved_at - not by reserved_at alone")
    void holdsAreListedChangedLastFirst() {
        var all = new StockBrowsing.ReservationQuery(order, null, null, null, 0, 20);
        var hold = browsing.reservations(byOrder(List.of(ReservationStatus.HELD), null)).items().getFirst();
        // The hold was made an hour after the SKU reservation, which closed at its own reserved_at: the hold is newer.
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE inventory.stock_reservation SET closed_at = reserved_at WHERE id = ?", softReservation);
            jdbc.update("UPDATE inventory.stock_reservation SET reserved_at = (SELECT reserved_at + INTERVAL '1 hour'"
                    + " FROM inventory.stock_reservation WHERE id = ?) WHERE id = ?", softReservation,
                    hold.reservationId());
        });
        assertThat(browsing.reservations(all).items()).extracting(StockBrowsing.Reservation::reservationId)
                .as(jdbc.queryForList("select id, status, reserved_at, closed_at from inventory.stock_reservation"
                        + " where order_id = ?", order).toString() + " soft=" + softReservation)
                .containsExactly(hold.reservationId(), softReservation);
        // Closing the SKU reservation after that puts it on top: it is what changed last, though made first.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.stock_reservation SET closed_at = reserved_at +"
                + " INTERVAL '2 hours' WHERE id = ?", softReservation));
        assertThat(browsing.reservations(all).items()).extracting(StockBrowsing.Reservation::reservationId)
                .containsExactly(softReservation, hold.reservationId());
    }

    @Test
    @DisplayName("LIST-CONLAI: lots are listed changed last first (modifiedOrCreatedAt), not by the day they were received")
    void lotsAreListedChangedLastFirst() {
        String early = "LOT-E-" + sku;
        String late = "LOT-L-" + sku;
        // `late` was received later, but `early`'s row is the one made last: the order follows the row, not the receipt.
        tx.executeWithoutResult(s -> com.stockflow.support.CartonRows.stock(jdbc, sku, "HCM-A01-1-A", 1, 3, late,
                java.time.Instant.parse("2026-03-01T00:00:00Z")));
        tx.executeWithoutResult(s -> com.stockflow.support.CartonRows.stock(jdbc, sku, "HCM-A01-1-B", 1, 3, early,
                java.time.Instant.parse("2026-01-01T00:00:00Z")));
        java.util.function.Supplier<List<String>> listed = () -> lotTraces.lots(
                new com.stockflow.inventory.internal.service.LotTraces.Query(sku, null, null, null, null, 0, 50))
                .items().stream().map(com.stockflow.inventory.internal.domain.LotTrace.Summary::lotNumber)
                .filter(n -> n.equals(early) || n.equals(late)).toList();
        assertThat(listed.get()).as(jdbc.queryForList("select lot_number, received_at, created_at, last_modified_at from"
                + " inventory.stock_lot where sku = ?", sku).toString()).containsExactly(early, late);
        // Changing the older-made one's row puts it on top.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.stock_lot SET last_modified_at = now() + INTERVAL"
                + " '1 minute' WHERE lot_number = ?", late));
        assertThat(listed.get()).containsExactly(late, early);
    }

    private StockBrowsing.StockQuery query(String location, List<StockStatus> statuses, boolean includeEmpty) {
        return new StockBrowsing.StockQuery(location, sku, null, statuses, includeEmpty, 0, 50, null);
    }

    @Test
    @DisplayName("every carton in stock of a warehouse in any status, the ones out of stock on request, available only when sellable")
    void warehouseStock() {
        var rows = browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query(null, null, false)).items();
        assertThat(rows).extracting(StockBrowsing.StockRow::locationCode)
                .containsExactly("HCM-A01-1-A", "HCM-A01-1-B", "HCM-A02-2-A");
        assertThat(rows).extracting(StockBrowsing.StockRow::available).containsExactly(3, 0, 0);
        assertThat(rows).extracting(StockBrowsing.StockRow::reserved).containsExactly(0, 3, 0);

        assertThat(browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query(null, null, true)).items()).hasSize(4);
        assertThat(browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query(null, List.of(StockStatus.QUARANTINE), false))
                .items()).extracting(StockBrowsing.StockRow::locationCode).containsExactly("HCM-A02-2-A");
        assertThat(browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query("hcm-a01", null, true)).items())
                .extracting(StockBrowsing.StockRow::locationCode)
                .containsExactly("HCM-A01-1-A", "HCM-A01-1-B", "HCM-A01-2-B");
        assertThat(codeOf(catchThrowable(() -> browsing.warehouseStock(DemoData.WAREHOUSE_HCM,
                query("HN-A01", null, false))))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(codeOf(catchThrowable(() -> browsing.warehouseStock(UUID.randomUUID(), query(null, null, false)))))
                .isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);

        assertThat(WithCurrentUser.call(HCM_CLERK, HCM_CLERK.scope(),
                () -> browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query(null, null, false))).items()).hasSize(3);
        assertThat(codeOf(catchThrowable(() -> WithCurrentUser.call(OTHER_CLERK, OTHER_CLERK.scope(),
                () -> browsing.warehouseStock(DemoData.WAREHOUSE_HCM, query(null, null, false))))))
                .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
    }
}
