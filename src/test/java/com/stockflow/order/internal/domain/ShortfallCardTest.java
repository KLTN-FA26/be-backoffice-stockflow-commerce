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
 * P7b (17 §4.16, §5.8; GT-18 ... GT-28 as the owner changed them on 11/12/2026): the "Giao thiếu N thùng" card - the
 * threshold rounded down, under it REDUCE chosen for the customer, a contract from before the rule never reduced by
 * itself, the choice made once, carried out once, superseded or expired by a correction.
 * {@code ck_delivery_shortfall_card_*} and {@code check_delivery_shortfall_card} say it again.
 */
class ShortfallCardTest {

    private static final Instant AT = Instant.parse("2026-12-12T03:00:00Z");
    private static final LocalDate DELIVERED = LocalDate.of(2026, 12, 12);
    private static final UUID SALES_USER = UUID.randomUUID();

    private static ShortfallCard card(int shipmentCartons, int missing, Integer percent) {
        return ShortfallCard.drawUp(UUID.randomUUID(), "SO-1-GT1", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), DELIVERED, shipmentCartons, List.of(new ShortfallCard.Line(UUID.randomUUID(),
                        "SKU-1", missing + 10, 10, missing, List.of("WET"))), percent, 7, AT);
    }

    @Test
    @DisplayName("GT-18 (q2): the threshold is the contract's tolerance of the shipment's cartons, rounded down")
    void thresholdRoundedDown() {
        assertThat(ShortfallCard.thresholdCartons(99, 2)).isEqualTo(1);
        assertThat(ShortfallCard.thresholdCartons(49, 2)).isZero();
        assertThat(ShortfallCard.thresholdCartons(250, 5)).isEqualTo(12);
    }

    @Test
    @DisplayName("At or under the threshold: ANSWERED, REDUCE chosen for the customer (UNDER_THRESHOLD)")
    void underTheThreshold() {
        ShortfallCard card = card(100, 2, 2);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.ANSWERED);
        assertThat(card.choice()).isEqualTo(ShortfallCard.Choice.REDUCE);
        assertThat(card.choiceSource()).isEqualTo(ShortfallCard.ChoiceSource.UNDER_THRESHOLD);
        assertThat(card.aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Above the threshold: SENT to the customer, due the delivery day plus the contract's days")
    void aboveTheThreshold() {
        ShortfallCard card = card(100, 3, 2);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.SENT);
        assertThat(card.chooseDueOn()).isEqualTo(DELIVERED.plusDays(7));
        assertThat(card.options(2)).extracting(ShortfallCard.Option::choice).containsExactly(
                ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, ShortfallCard.Choice.MAKE_UP_SEPARATE,
                ShortfallCard.Choice.REDUCE);
        assertThat(card.options(null).getFirst().available()).as("no batch left").isFalse();
        assertThat(card.options(null).get(1).available()).as("q2: separately always").isTrue();
    }

    @Test
    @DisplayName("GT-27: a contract from before the rule has no threshold and is never reduced by itself")
    void legacyContract() {
        ShortfallCard card = card(100, 1, null);
        assertThat(card.legacyContract()).isTrue();
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.SENT);
        assertThat(card.expiresToReduce(DELIVERED.plusDays(30))).isFalse();
        assertThat(card.overdueForSales(DELIVERED.plusDays(8))).isTrue();
        assertThatThrownBy(() -> card.expireToReduce(AT)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("GT-19: past the day to choose a card under the rule has REDUCE pre-selected for Sales")
    void expiresToReduce() {
        ShortfallCard card = card(100, 5, 2);
        assertThat(card.expiresToReduce(DELIVERED.plusDays(7))).as("the last day is in time").isFalse();
        assertThat(card.expiresToReduce(DELIVERED.plusDays(8))).isTrue();
        card.expireToReduce(AT);
        assertThat(card.choiceSource()).isEqualTo(ShortfallCard.ChoiceSource.EXPIRED);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.ANSWERED);
    }

    @Test
    @DisplayName("GT-43: Sales choose once (SALES, who and when); the next batch needs one left; then carry it out once")
    void chooseThenExecute() {
        ShortfallCard card = card(100, 5, 2);
        assertThatThrownBy(() -> card.chooseForSales(ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, SALES_USER, null,
                "{}", AT)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
        UUID batch = UUID.randomUUID();
        card.chooseForSales(ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, SALES_USER, batch, "{\"choice\":1}", AT);
        assertThat(card.targetBatchId()).isEqualTo(batch);
        assertThat(card.choiceSource()).isEqualTo(ShortfallCard.ChoiceSource.SALES);
        assertThat(card.chosenBy()).isEqualTo(SALES_USER);
        assertThat(card.chosenAt()).isEqualTo(AT);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.ANSWERED);
        assertThatThrownBy(() -> card.chooseForSales(ShortfallCard.Choice.REDUCE, SALES_USER, null, "{}", AT))
                .as("the choice is made once").isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> card.execute(UUID.randomUUID(), UUID.randomUUID(), false, AT))
                .as("a make-up makes no reduction").isInstanceOf(IllegalArgumentException.class);
        card.execute(null, UUID.randomUUID(), true, AT);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.EXECUTED);
        assertThat(card.onBehalf()).isTrue();
        assertThatThrownBy(() -> card.execute(null, UUID.randomUUID(), false, AT))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("A correction supersedes a live card, or expires it; a closed card is neither")
    void supersededOrExpired() {
        ShortfallCard card = card(100, 5, 2);
        assertThat(card.sameShortfall(card.lines())).isTrue();
        UUID next = UUID.randomUUID();
        card.supersede(next, AT);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.SUPERSEDED);
        assertThat(card.supersededById()).isEqualTo(next);
        assertThatThrownBy(() -> card.expire(AT)).isInstanceOf(IllegalStateException.class);
        ShortfallCard other = card(100, 2, 2);
        other.expire(AT);
        assertThat(other.status()).isEqualTo(ShortfallCard.Status.EXPIRED);
    }
}
