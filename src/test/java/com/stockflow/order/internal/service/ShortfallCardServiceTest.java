package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import com.stockflow.order.internal.domain.ShortfallCards;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GT-43 (owner 14/12/2026; 17 §4.16 steps 72-74): only Sales choose how a shortfall is put right, and they carry it out
 * in the same call - on a card waiting for them a direction is required, one of those the card shows (the next batch
 * named as the option names it); an answered card (REDUCE by the threshold or past the day) is carried out as it is. What
 * is refused is refused before anything is written. The writes themselves are ShortfallCardIntegrationTest's.
 */
class ShortfallCardServiceTest {

    private static final Instant AT = Instant.parse("2026-12-14T03:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID SALES = UUID.randomUUID();
    private static final UUID BATCH_1 = UUID.randomUUID();

    private final OrderRepository orders = mock(OrderRepository.class);
    private final ShortfallCards cards = mock(ShortfallCards.class);
    private final DeliveryBatchService batches = mock(DeliveryBatchService.class);
    private final Order order = mock(Order.class);
    private final ShortfallCardService service = new ShortfallCardService(orders, cards,
            mock(SalesContractRepository.class), new ContractProperties(2, 0, 12, 8), batches,
            mock(OrderEventPublisher.class), new ObjectMapper(), Clock.fixed(AT, ZoneOffset.UTC));

    @BeforeEach
    void setUp() {
        when(orders.findByIdForUpdate(new OrderId(ORDER))).thenReturn(Optional.of(order));
        when(order.id()).thenReturn(new OrderId(ORDER));
    }

    /** A card of 5 missing cartons out of 100: SENT above a 2% threshold, ANSWERED (UNDER_THRESHOLD) under a 10% one. */
    private ShortfallCard card(int thresholdPercent) {
        ShortfallCard card = ShortfallCard.drawUp(UUID.randomUUID(), "SO-1-GT1", ORDER, UUID.randomUUID(), BATCH_1,
                LocalDate.of(2026, 12, 13), 100, List.of(new ShortfallCard.Line(UUID.randomUUID(), "SKU-1", 20, 15, 5,
                        List.of("MISSING"))), thresholdPercent, 7, AT);
        when(cards.find(card.id())).thenReturn(Optional.of(card));
        return card;
    }

    private ErrorCode refused(ShortfallCard card, ShortfallCard.Choice choice, UUID target) {
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> service.execute(ORDER, card.id(), card.version(), choice, target, SALES, false));
        assertThat(e).as("refused").isNotNull();
        verify(cards, never()).save(any());
        verify(cards, never()).saveReduction(any());
        return e.errorCode();
    }

    @Test
    @DisplayName("a card waiting for Sales is carried out with a direction")
    void aDirectionIsRequired() {
        assertThat(refused(card(2), null, null)).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("the next batch is named with MAKE_UP_WITH_NEXT_BATCH, and only then")
    void theBatchWithTheNextBatchOnly() {
        ShortfallCard card = card(2);
        assertThat(refused(card, ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, null))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refused(card, ShortfallCard.Choice.MAKE_UP_SEPARATE, UUID.randomUUID()))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("with the next batch: only while one is left unreleased, and only the one the option names")
    void theNextBatchAsTheOptionNamesIt() {
        ShortfallCard card = card(2);
        when(batches.nextUnreleasedAfter(order, BATCH_1)).thenReturn(Optional.empty());
        assertThat(refused(card, ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, UUID.randomUUID()))
                .isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
        DeliveryBatch next = new DeliveryBatch(UUID.randomUUID(), 2, null, null, List.of());
        when(batches.nextUnreleasedAfter(order, BATCH_1)).thenReturn(Optional.of(next));
        assertThat(refused(card, ShortfallCard.Choice.MAKE_UP_WITH_NEXT_BATCH, UUID.randomUUID()))
                .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_NEXT);
    }

    @Test
    @DisplayName("an answered card is carried out as it is: another direction, or a batch, is refused")
    void anAnsweredCardAsItIs() {
        ShortfallCard card = card(10);
        assertThat(card.status()).isEqualTo(ShortfallCard.Status.ANSWERED);
        assertThat(card.choiceSource()).isEqualTo(ShortfallCard.ChoiceSource.UNDER_THRESHOLD);
        assertThat(refused(card, ShortfallCard.Choice.MAKE_UP_SEPARATE, null))
                .isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
        assertThat(refused(card, ShortfallCard.Choice.REDUCE, UUID.randomUUID()))
                .isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
    }

    @Test
    @DisplayName("a card no longer live is not carried out")
    void notLive() {
        ShortfallCard card = card(2);
        card.supersede(UUID.randomUUID(), AT);
        assertThat(refused(card, ShortfallCard.Choice.REDUCE, null))
                .isEqualTo(ErrorCode.SHORTFALL_CARD_NOT_ACTIONABLE);
    }

    @Test
    @DisplayName("on the version read")
    void onTheVersionRead() {
        ShortfallCard card = card(2);
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> service.execute(ORDER, card.id(), card.version() + 1, ShortfallCard.Choice.REDUCE, null, SALES,
                        false));
        assertThat(e.errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
    }
}
