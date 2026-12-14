package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7c (17 §4.16 steps 72-74; GT-12, GT-20): a card carried out as a make-up delivery - from the warehouse the order ships
 * from, with the batch it rides with or on its own; released once, then named on the shipment it left on.
 * {@code ck_delivery_shortfall_card_make_up} and {@code check_delivery_shortfall_card} say it again.
 */
class ShortfallCardMakeUpTest {

    private static final Instant AT = Instant.parse("2026-12-12T03:00:00Z");
    private static final LocalDate DELIVERED = LocalDate.of(2026, 12, 12);
    private static final UUID USER = UUID.randomUUID();
    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final UUID NEXT_BATCH = UUID.randomUUID();

    private static ShortfallCard chosen(ShortfallCard.Choice choice) {
        ShortfallCard card = ShortfallCard.drawUp(UUID.randomUUID(), "SO-1-GT1", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), DELIVERED, 100, List.of(new ShortfallCard.Line(UUID.randomUUID(), "SKU-1", 20, 15, 5,
                        List.of("MISSING"))), 2, 7, AT);
        card.chooseForSales(choice, USER, NEXT_BATCH, "{}", AT);
        return card;
    }

    @Test
    @DisplayName("a separate make-up ships from the warehouse given, on its own, waiting for its release")
    void separate() {
        ShortfallCard card = chosen(ShortfallCard.Choice.MAKE_UP_SEPARATE);
        card.executeMakeUp(WAREHOUSE, NEXT_BATCH, USER, false, AT);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.EXECUTED);
        assertThat(card.makeUpWarehouseId()).isEqualTo(WAREHOUSE);
        assertThat(card.makeUpTravelsWithBatchId()).as("on its own whatever batch is offered").isNull();
        assertThat(card.makeUpAwaitingRelease()).isTrue();
        assertThat(card.makeUpReleased()).isFalse();
    }

    @Test
    @DisplayName("step 72: with the next batch it rides with the batch given")
    void withNextBatch() {
        ShortfallCard card = chosen(ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH);
        card.executeMakeUp(WAREHOUSE, NEXT_BATCH, USER, true, AT);
        assertThat(card.makeUpRidesWith(NEXT_BATCH)).isTrue();
        assertThat(card.makeUpSwitchedToSeparate()).isFalse();
        assertThat(card.onBehalf()).isTrue();
    }

    @Test
    @DisplayName("owner 12/12/2026: with the next batch and none left unreleased - carried out on its own, switched")
    void withNextBatchNoneLeft() {
        ShortfallCard card = chosen(ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH);
        card.executeMakeUp(WAREHOUSE, null, USER, false, AT);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.EXECUTED);
        assertThat(card.makeUpTravelsWithBatchId()).isNull();
        assertThat(card.makeUpSwitchedToSeparate()).isTrue();
        assertThat(card.makeUpAwaitingRelease()).isTrue();
    }

    @Test
    @DisplayName("a REDUCE card is not carried out as a make-up")
    void reduceIsNotAMakeUp() {
        ShortfallCard card = chosen(ShortfallCard.Choice.REDUCE);
        assertThatThrownBy(() -> card.executeMakeUp(WAREHOUSE, null, USER, false, AT))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE));
    }

    @Test
    @DisplayName("released once, then handed over: the card names the make-up shipment")
    void releasedThenHandedOver() {
        ShortfallCard card = chosen(ShortfallCard.Choice.MAKE_UP_SEPARATE);
        assertThatThrownBy(() -> card.makeUpHandedOver(UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
        card.executeMakeUp(WAREHOUSE, null, USER, false, AT);
        card.releaseMakeUp(USER, AT.plusSeconds(60));
        assertThat(card.makeUpReleased()).isTrue();
        assertThat(card.makeUpAwaitingRelease()).isFalse();
        assertThatThrownBy(() -> card.releaseMakeUp(USER, AT.plusSeconds(120)))
                .isInstanceOf(BusinessException.class);
        UUID shipment = UUID.randomUUID();
        card.makeUpHandedOver(shipment);
        assertThat(card.makeUpShipmentId()).isEqualTo(shipment);
        assertThat(card.makeUpReleased()).as("handed over: no longer on its way out").isFalse();
    }

    @Test
    @DisplayName("owner 12/12/2026: a make-up not handed over is cancelled once; one handed over is not")
    void cancelledWithTheRest() {
        ShortfallCard card = chosen(ShortfallCard.Choice.MAKE_UP_SEPARATE);
        card.executeMakeUp(WAREHOUSE, null, USER, false, AT);
        card.releaseMakeUp(USER, AT.plusSeconds(60));
        assertThat(card.makeUpToCome()).isTrue();
        card.cancelMakeUp(AT.plusSeconds(120));
        assertThat(card.makeUpCancelledAt()).isEqualTo(AT.plusSeconds(120));
        assertThat(card.makeUpToCome()).isFalse();
        assertThat(card.makeUpReleased()).isFalse();
        assertThatThrownBy(() -> card.cancelMakeUp(AT.plusSeconds(180))).isInstanceOf(IllegalStateException.class);

        ShortfallCard gone = chosen(ShortfallCard.Choice.MAKE_UP_SEPARATE);
        gone.executeMakeUp(WAREHOUSE, null, USER, false, AT);
        gone.releaseMakeUp(USER, AT.plusSeconds(60));
        gone.makeUpHandedOver(UUID.randomUUID());
        assertThatThrownBy(() -> gone.cancelMakeUp(AT.plusSeconds(120))).isInstanceOf(IllegalStateException.class);
    }
}
