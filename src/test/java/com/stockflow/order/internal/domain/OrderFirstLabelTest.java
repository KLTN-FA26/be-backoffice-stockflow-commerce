package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The first shipping label locks the order (team plan 4C-6; kltn-docs 08 BR-04, 17 BR-12): from then it is not cancelled
 * on any path, and a cancelled order is never labelled. {@code V20261113000700} says the same in the database.
 */
class OrderFirstLabelTest {

    private static final Instant NOW = Instant.parse("2026-11-13T03:00:00Z");
    private static final UUID HCM = UUID.randomUUID();
    private static final UUID STAFF = UUID.randomUUID();

    private static Order picking() {
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 13), 7), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
        order.lines().forEach(line -> order.attachReservations(line.id(), List.of(UUID.randomUUID())));
        order.sendContract(STAFF, NOW);
        order.contractSigned(false, false, STAFF, NOW);
        order.chooseShippingWarehouse(HCM, true, STAFF, NOW);
        order.release(HCM, "HCM", STAFF, NOW);
        order.startPicking(STAFF, NOW);
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("an order nobody labelled is cancelled by staff as before")
    void unlabelledOrderCancels() {
        Order order = picking();
        assertThat(order.firstLabeledAt()).isNull();
        assertThat(order.packedForGood()).isFalse();
        order.requireNotPacked();
        order.cancel(CancellationReasonCode.OUT_OF_STOCK, null, null, STAFF, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("the first label is recorded once: true the first time, then false and the first time is kept")
    void firstLabelOnce() {
        Order order = picking();
        assertThat(order.recordFirstLabel(NOW)).isTrue();
        assertThat(order.firstLabeledAt()).isEqualTo(NOW);
        assertThat(order.recordFirstLabel(NOW.plusSeconds(600))).isFalse();
        assertThat(order.firstLabeledAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("LC-HUY: a labelled order is still cancelled - the label locks nothing")
    void labelledOrderIsStillCancelled() {
        Order order = picking();
        order.recordFirstLabel(NOW);
        assertThat(order.packedForGood()).isFalse();
        order.requireNotPacked();
        order.cancel(CancellationReasonCode.CUSTOMER_REQUEST, null, null, STAFF, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("LC-HUY: a packed order not loaded yet is cancelled (PACKED -> CANCELLED)")
    void packedOrderNotLoadedIsCancelled() {
        Order order = picking();
        order.markPacked(NOW, STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.PACKED);
        assertThat(order.packedForGood()).isFalse();
        order.cancel(CancellationReasonCode.CUSTOMER_REQUEST, null, null, STAFF, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("LC-HUY / LC-SAUXEP: from the first carton on a truck the order is not cancelled - ORDER_ALREADY_LOADING; "
            + "recorded once, kept")
    void orderOnATruckIsNotCancelled() {
        Order order = picking();
        order.markPacked(NOW, STAFF);
        assertThat(order.recordLoadingStarted(NOW)).isTrue();
        assertThat(order.recordLoadingStarted(NOW.plusSeconds(60))).isFalse();
        assertThat(order.loadingStartedAt()).isEqualTo(NOW);
        assertThat(order.packedForGood()).isTrue();
        assertThat(code(catchThrowable(order::requireNotPacked))).isEqualTo(ErrorCode.ORDER_ALREADY_LOADING);
        assertThat(code(catchThrowable(() -> order.cancel(CancellationReasonCode.CUSTOMER_REQUEST, null, null, STAFF,
                NOW)))).isEqualTo(ErrorCode.ORDER_ALREADY_LOADING);
        assertThat(order.status()).isEqualTo(OrderStatus.PACKED);
    }

    @Test
    @DisplayName("a cancelled order is not loaded: ORDER_CANCELLED, nothing recorded")
    void cancelledOrderIsNotLoaded() {
        Order order = picking();
        order.cancel(CancellationReasonCode.OUT_OF_STOCK, null, null, STAFF, NOW);
        assertThat(code(catchThrowable(() -> order.recordLoadingStarted(NOW)))).isEqualTo(ErrorCode.ORDER_CANCELLED);
        assertThat(order.loadingStartedAt()).isNull();
    }

    @Test
    @DisplayName("a cancelled order is never labelled: ORDER_CANCELLED, and nothing is recorded")
    void cancelledOrderIsNotLabelled() {
        Order order = picking();
        order.cancel(CancellationReasonCode.OUT_OF_STOCK, null, null, STAFF, NOW);
        assertThat(code(catchThrowable(() -> order.recordFirstLabel(NOW)))).isEqualTo(ErrorCode.ORDER_CANCELLED);
        assertThat(order.firstLabeledAt()).isNull();
    }

    @Test
    @DisplayName("an order put on hold (a wrong address) is not labelled: the check runs under the order's lock, so a hold "
            + "placed after the station's own read still stops the label that would lock the address (review L3)")
    void heldOrderIsNotLabelled() {
        Order order = picking();
        order.putOnHold(com.stockflow.order.api.HoldReason.ADDRESS, "street number missing", STAFF, NOW);
        var refusal = catchThrowable(() -> order.recordFirstLabel(NOW));
        assertThat(code(refusal)).isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);
        // WF4-K2: the refusal names the reason, for the station to say why and who unblocks it
        assertThat(((com.stockflow.common.error.BusinessException) refusal).details()).containsEntry("holdReason",
                "ADDRESS");
        assertThat(order.firstLabeledAt()).isNull();
        assertThat(order.packedForGood()).isFalse();

        order.resolveHold("address corrected", STAFF, NOW.plusSeconds(60));
        assertThat(order.status()).isEqualTo(OrderStatus.PICKING);
        assertThat(order.recordFirstLabel(NOW.plusSeconds(120))).isTrue();
    }

    @Test
    @DisplayName("only a released, picking or partly shipped order is labelled: one not released yet, or packed already, "
            + "is PACK_STATE_CONFLICT under the lock and nothing is recorded")
    void onlyWhileTheWarehouseWorksOnIt() {
        Order confirmed = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 13), 8), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), NOW);
        confirmed.lines().forEach(line -> confirmed.attachReservations(line.id(), List.of(UUID.randomUUID())));
        confirmed.sendContract(STAFF, NOW);
        confirmed.contractSigned(false, false, STAFF, NOW);
        assertThat(confirmed.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(code(catchThrowable(() -> confirmed.recordFirstLabel(NOW)))).isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
        assertThat(confirmed.firstLabeledAt()).isNull();

        Order packed = picking();
        packed.markPacked(NOW, STAFF);
        assertThat(code(catchThrowable(() -> packed.recordFirstLabel(NOW)))).isEqualTo(ErrorCode.PACK_STATE_CONFLICT);
        assertThat(packed.firstLabeledAt()).isNull();
    }

    @Test
    @DisplayName("RTM-RTDCANCEL: a packed order whose shipment was cancelled before dispatch has its replacement cartons "
            + "labelled: locked by its first label already, it answers false and keeps the first time")
    void packedOrderLabelsItsReplacements() {
        Order order = picking();
        order.recordFirstLabel(NOW);
        order.markPacked(NOW.plusSeconds(60), STAFF);
        assertThat(order.status()).isEqualTo(OrderStatus.PACKED);
        assertThat(order.recordFirstLabel(NOW.plusSeconds(600))).isFalse();
        assertThat(order.firstLabeledAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("RTM-RTDCANCEL (QA case 13): a labelled order held for stock (INVENTORY) has its replacements labelled - "
            + "false, nothing recorded; held for anything else it is still refused")
    void heldForStockLabelsItsReplacements() {
        Order stock = picking();
        stock.recordFirstLabel(NOW);
        stock.markPacked(NOW.plusSeconds(60), STAFF);
        stock.putOnHold(com.stockflow.order.api.HoldReason.INVENTORY, "shipment cancelled", STAFF, NOW.plusSeconds(90));
        assertThat(stock.recordFirstLabel(NOW.plusSeconds(600))).isFalse();
        assertThat(stock.firstLabeledAt()).isEqualTo(NOW);

        Order other = picking();
        other.recordFirstLabel(NOW);
        other.putOnHold(com.stockflow.order.api.HoldReason.OTHER, "checking", STAFF, NOW.plusSeconds(90));
        assertThat(code(catchThrowable(() -> other.recordFirstLabel(NOW.plusSeconds(600)))))
                .isEqualTo(ErrorCode.PACK_ORDER_ON_HOLD);
    }

    @Test
    @DisplayName("rehydration restores the first label (history) and the loading lock without recording them again")
    void rehydration() {
        Order order = picking();
        order.restoreFirstLabeled(NOW.minusSeconds(60));
        assertThat(order.firstLabeledAt()).isEqualTo(NOW.minusSeconds(60));
        assertThat(order.recordFirstLabel(NOW)).isFalse();
        assertThat(order.packedForGood()).as("a label locks nothing").isFalse();
        order.restoreLoadingStarted(NOW.minusSeconds(30));
        assertThat(order.recordLoadingStarted(NOW)).isFalse();
        assertThat(order.loadingStartedAt()).isEqualTo(NOW.minusSeconds(30));
        assertThat(order.packedForGood()).isTrue();
    }

    @Test
    @DisplayName("a null time is a programming error")
    void nullTime() {
        assertThat(catchThrowable(() -> picking().recordFirstLabel(null))).isInstanceOf(NullPointerException.class);
    }
}
