package com.stockflow.order.internal.service;

import com.stockflow.contracts.ShortageProductionOrdersAffected;
import com.stockflow.order.api.ShortageCards;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ShortageCard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * UNH-R2-1129: what "Giảm số thùng" does to the open production orders that were making the dropped cartons - the
 * decisions; the database is {@code ProductionOrderIntegrationTest} and {@code tools/db/qa/21_production_orders.sql}.
 */
class ShortageProductionOrdersTest {

    private static final Instant NOW = Instant.parse("2026-11-29T03:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID BATCH = UUID.randomUUID();
    private static final UUID LINE = UUID.randomUUID();
    private static final UUID OTHER_LINE = UUID.randomUUID();
    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final UUID SALES = UUID.randomUUID();

    private final ProductionOrderRepository productionOrders = mock(ProductionOrderRepository.class);
    private final ProductionOrderService service = mock(ProductionOrderService.class);
    private final OrderEventPublisher events = mock(OrderEventPublisher.class);
    private final ShortageProductionOrders follower = new ShortageProductionOrders(productionOrders, service, events,
            Clock.fixed(NOW, ZoneOffset.UTC));

    /** A card that dropped {@code missing} cartons of {@code LINE} from {@code BATCH}. */
    private static ShortageCard card(int missing) {
        return ShortageCard.send(UUID.randomUUID(), "TT-20261129-0001", ORDER, BATCH, UUID.randomUUID(),
                List.of(new ShortageCard.Line(UUID.randomUUID(), LINE, "LY-GIAY-12OZ", "Ly giấy 12oz", 10, 10 - missing,
                        missing, 1000)),
                List.of(ShortageCards.Option.reduce(BigDecimal.TEN)), null, null, null, SALES, NOW);
    }

    private static ProductionOrder production(String code, ProductionOrderStatus status, UUID batch, int cartons) {
        boolean started = status == ProductionOrderStatus.IN_PRODUCTION || status == ProductionOrderStatus.PARTIALLY_RECEIVED;
        boolean sent = status != ProductionOrderStatus.DRAFT;
        return new ProductionOrder(UUID.randomUUID(), code, ORDER, batch, UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), LocalDate.of(2026, 12, 1), status, false, false, null, null, UUID.randomUUID(),
                null, null, null, null, sent ? NOW : null, sent ? SALES : null, started ? NOW : null, null, null, null,
                null, null, null,
                List.of(new ProductionOrder.Line(UUID.randomUUID(), LINE, "LY-GIAY-12OZ", cartons, 1000, UUID.randomUUID(),
                        "a".repeat(64), null, 0)), 3L);
    }

    private void stored(ProductionOrder... all) {
        when(productionOrders.ofSalesOrder(ORDER)).thenReturn(List.of(all));
    }

    private ShortageProductionOrdersAffected published() {
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(events).publish(event.capture());
        return (ShortageProductionOrdersAffected) event.getValue();
    }

    @Test
    @DisplayName("a legacy PENDING_APPROVAL production order is left unchanged and told to the coordinators, never failing the card")
    void aLegacyPendingApprovalOrderIsLeftToTheCoordinator() {
        ProductionOrder legacy = production("PRD-20261129-0009", ProductionOrderStatus.PENDING_APPROVAL, BATCH, 5);
        stored(legacy);

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verify(service, never()).reduceCartons(any(), any());
        verify(service, never()).cancel(any(), anyLong(), anyString(), any());
        assertThat(published().decideCodes()).containsExactly("PRD-20261129-0009");
    }

    @Test
    @DisplayName("a draft production order makes exactly the dropped cartons less; the coordinators are told")
    void aDraftProductionOrderIsLoweredByExactlyTheDroppedCartons() {
        ProductionOrder sent = production("PRD-20261129-0001", ProductionOrderStatus.DRAFT, BATCH, 5);
        stored(sent);

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verify(service).reduceCartons(sent.id(), Map.of(LINE, 2));
        verify(service, never()).cancel(any(), anyLong(), anyString(), any());
        ShortageProductionOrdersAffected event = published();
        assertThat(event.loweredCodes()).containsExactly("PRD-20261129-0001");
        assertThat(event.decideCodes()).isEmpty();
        assertThat(event.droppedCartons()).isEqualTo(2);
        assertThat(event.shippingWarehouseId()).isEqualTo(WAREHOUSE);
    }

    @Test
    @DisplayName("a production order that made only the dropped cartons is cancelled, as a cancellation stops it")
    void aProductionOrderLeftWithNothingIsCancelled() {
        ProductionOrder draft = production("PRD-20261129-0002", ProductionOrderStatus.DRAFT, BATCH, 2);
        stored(draft);

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verify(service).cancel(eq(draft.id()), eq(3L), anyString(), eq(SALES));
        verify(service, never()).reduceCartons(any(), any());
        assertThat(published().loweredCodes()).containsExactly("PRD-20261129-0002");
    }

    @Test
    @DisplayName("UNH-R2-SENT: sent, accepted or awaiting a sample is no draft - nothing is changed, the coordinator decides")
    void aSentProductionOrderIsLeftToTheCoordinator() {
        for (ProductionOrderStatus status : List.of(ProductionOrderStatus.SENT, ProductionOrderStatus.ACCEPTED,
                ProductionOrderStatus.SAMPLE_PENDING)) {
            org.mockito.Mockito.clearInvocations(events, service);
            stored(production("PRD-20261129-0011", status, BATCH, 5));

            follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

            verifyNoInteractions(service);
            assertThat(published().decideCodes()).as(status.name()).containsExactly("PRD-20261129-0011");
        }
    }

    @Test
    @DisplayName("already in production: nothing is changed, the coordinator is told to decide")
    void aProductionOrderInProductionIsLeftToTheCoordinator() {
        ProductionOrder printing = production("PRD-20261129-0003", ProductionOrderStatus.IN_PRODUCTION, BATCH, 5);
        stored(printing);

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verifyNoInteractions(service);
        ShortageProductionOrdersAffected event = published();
        assertThat(event.loweredCodes()).isEmpty();
        assertThat(event.decideCodes()).containsExactly("PRD-20261129-0003");
    }

    @Test
    @DisplayName("one already in production covering the line: the whole line is the coordinator's, no guess about which "
            + "order's cartons were dropped")
    void anInProductionOrderHoldsBackTheLineWholly() {
        ProductionOrder printing = production("PRD-20261129-0004", ProductionOrderStatus.IN_PRODUCTION, BATCH, 3);
        ProductionOrder draft = production("PRD-20261129-0005", ProductionOrderStatus.DRAFT, BATCH, 2);
        stored(printing, draft);

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verifyNoInteractions(service);
        assertThat(published().decideCodes()).containsExactly("PRD-20261129-0004");
    }

    @Test
    @DisplayName("what is not the batch's, not open or not the card's SKU is left alone, and nobody is told")
    void otherProductionOrdersAreNotTouched() {
        stored(production("PRD-20261129-0006", ProductionOrderStatus.SENT, UUID.randomUUID(), 5),
                production("PRD-20261129-0007", ProductionOrderStatus.RECEIVED, BATCH, 5),
                production("PRD-20261129-0008", ProductionOrderStatus.CANCELLED, BATCH, 5));

        follower.follow(card(2), "SO-20261129-000001", WAREHOUSE, SALES);

        verifyNoInteractions(service);
        verify(events, never()).publish(any());
    }

    @Test
    @DisplayName("several drafts: each is lowered in turn, by at most what it still makes")
    void theDroppedCartonsComeOffInTurn() {
        ProductionOrder first = production("PRD-20261129-0009", ProductionOrderStatus.DRAFT, BATCH, 1);
        ProductionOrder second = production("PRD-20261129-0010", ProductionOrderStatus.DRAFT, BATCH, 4);
        stored(first, second);

        follower.follow(card(3), "SO-20261129-000001", WAREHOUSE, SALES);

        verify(service).cancel(eq(first.id()), eq(3L), anyString(), eq(SALES));
        verify(service).reduceCartons(second.id(), Map.of(LINE, 2));
        assertThat(published().loweredCodes()).containsExactly("PRD-20261129-0009", "PRD-20261129-0010");
    }
}
