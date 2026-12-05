package com.stockflow.payment.internal.service;

import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.contracts.PaymentDueAtPacking;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentMilestone;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PackingCustomerPaymentListenerTest {
    @Test
    void onlyTheReadyBatchIsRemindedEvenIfItsReleaseListenerIsStillQueued() {
        UUID order = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        UUID batch = UUID.randomUUID();
        Installment ready = before(order, customer, batch, 1);
        Installment later = before(order, customer, UUID.randomUUID(), 2);
        InstallmentBook book = mock(InstallmentBook.class);
        when(book.ofOrder(order)).thenReturn(List.of(ready, later));
        List<Object> published = new ArrayList<>();
        var listener = new PackingCustomerPaymentListener(book, published::add,
                mock(com.stockflow.payment.internal.repository.HandoverGrantRepository.class));
        var event = new PaymentDueAtPacking(UUID.randomUUID(), order, "SO-TEST", UUID.randomUUID(), "SHIP-TEST",
                UUID.randomUUID(), null, BigDecimal.TEN, "VND", Instant.parse("2026-12-05T03:00:00Z"), batch);
        listener.on(event);
        listener.on(event);
        assertThat(published).hasSize(2);
        assertThat(published.getFirst()).isEqualTo(published.getLast());
        var reminder = (InstallmentReminderDue) published.getFirst();
        assertThat(reminder.installmentId()).isEqualTo(ready.id());
        assertThat(reminder.deliveryBatchSeq()).isEqualTo(1);
        assertThat(reminder.kind()).isEqualTo("PACKING");
        assertThat(ready.reachedAt()).isNull();
        assertThat(ready.dueDate()).isNull();
    }

    @Test
    void aShipmentWithoutBatchRemindsOnlyTheInstallmentsWithoutBatch() {
        UUID order = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        Installment whole = before(order, customer, null, 1);
        Installment batched = before(order, customer, UUID.randomUUID(), 2);
        InstallmentBook book = mock(InstallmentBook.class);
        when(book.ofOrder(order)).thenReturn(List.of(whole, batched));
        List<Object> published = new ArrayList<>();
        var listener = new PackingCustomerPaymentListener(book, published::add,
                mock(com.stockflow.payment.internal.repository.HandoverGrantRepository.class));
        listener.on(new PaymentDueAtPacking(UUID.randomUUID(), order, "SO-TEST", UUID.randomUUID(), "SHIP-TEST",
                UUID.randomUUID(), null, BigDecimal.TEN, "VND", Instant.parse("2026-12-05T03:00:00Z"), null));
        assertThat(published).singleElement()
                .extracting(e -> ((InstallmentReminderDue) e).installmentId()).isEqualTo(whole.id());
    }

    @Test
    void aGrantedBatchWordsOnlyItsOwnInstallmentsAsDeliverableBeforePayment() {
        UUID order = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        UUID batch = UUID.randomUUID();
        Installment own = before(order, customer, batch, 1);
        Installment wholeOrder = before(order, customer, null, 2);
        InstallmentBook book = mock(InstallmentBook.class);
        when(book.ofOrder(order)).thenReturn(List.of(own, wholeOrder));
        var grants = mock(com.stockflow.payment.internal.repository.HandoverGrantRepository.class);
        when(grants.liveBatches(order)).thenReturn(java.util.Set.of(batch));
        List<Object> published = new ArrayList<>();
        new PackingCustomerPaymentListener(book, published::add, grants).on(new PaymentDueAtPacking(UUID.randomUUID(),
                order, "SO-TEST", UUID.randomUUID(), "SHIP-TEST", UUID.randomUUID(), null, BigDecimal.TEN, "VND",
                Instant.parse("2026-12-05T03:00:00Z"), batch));
        assertThat(published).hasSize(2);
        var byId = published.stream().map(e -> (InstallmentReminderDue) e)
                .collect(java.util.stream.Collectors.toMap(InstallmentReminderDue::installmentId, e -> e));
        assertThat(byId.get(own.id()).handoverGranted()).isTrue();
        assertThat(byId.get(wholeOrder.id()).handoverGranted()).isFalse();
    }

    private static Installment before(UUID order, UUID customer, UUID batch, int seq) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), order, customer, "HD-TEST", "SO-TEST",
                seq, "Before delivery", InstallmentMilestone.BEFORE_DELIVERY, batch, seq, BigDecimal.TEN, "VND", null);
    }
}
