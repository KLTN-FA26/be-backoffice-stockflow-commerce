package com.stockflow.notification.internal.service;

import com.stockflow.common.events.PendingPublicationReader;
import com.stockflow.common.events.PendingPublicationReader.PendingPublication;
import com.stockflow.contracts.OrderPlaced;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.events.core.EventSerializer;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.notification.internal.service.EmailFixtures.placed;
import static com.stockflow.notification.internal.service.EmailFixtures.properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The retry job: bounded pages of incomplete publications, each handed back to the listener unless still waiting. */
class CustomerEmailRetryTest {

    private static final Instant NOW = Instant.parse("2026-10-24T08:00:00Z");

    private final PendingPublicationReader reader = mock(PendingPublicationReader.class);
    private final EventSerializer serializer = mock(EventSerializer.class);
    private final OrderNotificationListener listener = mock(OrderNotificationListener.class);
    private final ReturnNotificationListener returns = mock(ReturnNotificationListener.class);
    private final CustomerEmailLog log = mock(CustomerEmailLog.class);
    private final EInvoiceIssuedNotificationListener einvoices = mock(EInvoiceIssuedNotificationListener.class);
    private final com.stockflow.notification.api.EInvoiceDirectory einvoiceDirectory =
            mock(com.stockflow.notification.api.EInvoiceDirectory.class);
    private final EInvoiceErrorNoticeNotificationListener errorNotices = mock(EInvoiceErrorNoticeNotificationListener.class);
    private final CustomerEmailComposer composer = new CustomerEmailComposer(properties());

    private CustomerEmailRetry retry() {
        return new CustomerEmailRetry(reader, serializer, listener, returns, composer, einvoices,
                new EInvoiceEmailComposer(einvoiceDirectory, composer), errorNotices,
                mock(SampleRoundNotificationListener.class), mock(SampleRoundEmailComposer.class),
                mock(SalesDocumentNotificationListener.class), mock(SalesDocumentEmailComposer.class), log,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("a failed return message is retried through the return listener, under that listener's own id")
    void returnMessagesAreRetriedToo() {
        var event = new com.stockflow.contracts.ReturnClosed(UUID.randomUUID(), "RMA-20261025-0001", UUID.randomUUID(),
                "SO-20261024-0001", UUID.randomUUID(), "EXPIRED", false, null, NOW);
        String type = com.stockflow.contracts.ReturnClosed.class.getName();
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(type), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of(new PendingPublication(new UUID(0, 9), "expired")));
        when(serializer.deserialize("expired", com.stockflow.contracts.ReturnClosed.class)).thenReturn(event);

        retry().retry();

        verify(reader).page(eq(type), org.mockito.ArgumentMatchers.contains("ReturnNotificationListener"), any(),
                nullable(UUID.class), eq(CustomerEmailRetry.PAGE));
        verify(returns).on(event);
    }

    @Test
    @DisplayName("WF-05 E5: a failed e-invoice mail is retried through its own listener once due, and passed over "
            + "inside its back-off - asking which message the event calls for reads no invoice and no file")
    void einvoiceMailIsRetriedToo() {
        var due = new com.stockflow.contracts.EInvoiceIssued(UUID.randomUUID(), "EINV-20261112-0001",
                UUID.randomUUID(), "SO-20261101-0007", UUID.randomUUID(), UUID.randomUUID(), NOW);
        var waiting = new com.stockflow.contracts.EInvoiceIssued(UUID.randomUUID(), "EINV-20261112-0002",
                UUID.randomUUID(), "SO-20261101-0008", UUID.randomUUID(), UUID.randomUUID(), NOW);
        String type = com.stockflow.contracts.EInvoiceIssued.class.getName();
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(type), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of(new PendingPublication(new UUID(0, 5), "due"),
                        new PendingPublication(new UUID(0, 6), "waiting")));
        when(serializer.deserialize("due", com.stockflow.contracts.EInvoiceIssued.class)).thenReturn(due);
        when(serializer.deserialize("waiting", com.stockflow.contracts.EInvoiceIssued.class)).thenReturn(waiting);
        when(log.waiting("customer-mail:einvoice.issued:" + waiting.einvoiceId(), NOW)).thenReturn(true);

        retry().retry();

        verify(reader).page(eq(type), org.mockito.ArgumentMatchers.contains("EInvoiceIssuedNotificationListener"),
                any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE));
        verify(einvoices).on(due);
        verify(einvoices, never()).on(waiting);
        verify(log).lease("customer-mail:einvoice.issued:" + due.einvoiceId(), NOW.plus(CustomerEmailRetry.LEASE));
        org.mockito.Mockito.verifyNoInteractions(einvoiceDirectory);
    }

    @Test
    @DisplayName("audit r2 M-1: an invoice mail sent again at staff's request is retried like the first, under its "
            + "own reference, reading no invoice to ask which message it is")
    void einvoiceMailSentAgainIsRetriedToo() {
        var again = new com.stockflow.contracts.EInvoiceMailRequested(UUID.randomUUID(), "EINV-20261112-0001",
                UUID.randomUUID(), "SO-20261101-0007", UUID.randomUUID(), NOW, UUID.randomUUID());
        String type = com.stockflow.contracts.EInvoiceMailRequested.class.getName();
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(type), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of(new PendingPublication(new UUID(0, 7), "again")));
        when(serializer.deserialize("again", com.stockflow.contracts.EInvoiceMailRequested.class)).thenReturn(again);

        retry().retry();

        verify(einvoices).on(again);
        verify(log).lease("customer-mail:einvoice.resent:" + again.einvoiceId() + ":" + NOW.getEpochSecond(),
                NOW.plus(CustomerEmailRetry.LEASE));
        org.mockito.Mockito.verifyNoInteractions(einvoiceDirectory);
    }

    @Test
    @DisplayName("WF-05 item b: a failed error-notice mail is retried through its own listener, keyed by the notice")
    void errorNoticeMailIsRetriedToo() {
        var due = new com.stockflow.contracts.EInvoiceErrorNoticeRecorded(UUID.randomUUID(), UUID.randomUUID(),
                "EINV-20261112-0001", UUID.randomUUID(), "SO-20261101-0007", UUID.randomUUID(), NOW);
        var waiting = new com.stockflow.contracts.EInvoiceErrorNoticeRecorded(UUID.randomUUID(), UUID.randomUUID(),
                "EINV-20261112-0002", UUID.randomUUID(), "SO-20261101-0008", UUID.randomUUID(), NOW);
        String type = com.stockflow.contracts.EInvoiceErrorNoticeRecorded.class.getName();
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(type), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of(new PendingPublication(new UUID(0, 7), "due"),
                        new PendingPublication(new UUID(0, 8), "waiting")));
        when(serializer.deserialize("due", com.stockflow.contracts.EInvoiceErrorNoticeRecorded.class))
                .thenReturn(due);
        when(serializer.deserialize("waiting", com.stockflow.contracts.EInvoiceErrorNoticeRecorded.class))
                .thenReturn(waiting);
        when(log.waiting("customer-mail:einvoice.error-notice:" + waiting.noticeId(), NOW)).thenReturn(true);

        retry().retry();

        verify(reader).page(eq(type),
                org.mockito.ArgumentMatchers.contains("EInvoiceErrorNoticeNotificationListener"), any(),
                nullable(UUID.class), eq(CustomerEmailRetry.PAGE));
        verify(errorNotices).on(due);
        verify(errorNotices, never()).on(waiting);
        org.mockito.Mockito.verifyNoInteractions(einvoiceDirectory);
    }

    @Test
    @DisplayName("a message inside its back-off is passed over; the others go back to the listener's proxy")
    void dispatchesWhatIsDue() {
        OrderPlaced due = placed(UUID.randomUUID(), null);
        OrderPlaced waiting = placed(UUID.randomUUID(), null);
        Map<String, OrderPlaced> events = Map.of("due", due, "waiting", waiting);
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(OrderPlaced.class.getName()), anyString(), eq(NOW.minusSeconds(60)), nullable(UUID.class),
                eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of(new PendingPublication(new UUID(0, 1), "due"),
                        new PendingPublication(new UUID(0, 2), "waiting")));
        when(serializer.deserialize(anyString(), eq(OrderPlaced.class)))
                .thenAnswer(call -> events.get(call.<String>getArgument(0)));
        when(log.waiting("customer-mail:order.placed:" + waiting.orderId(), NOW)).thenReturn(true);

        retry().retry();

        verify(listener).on(due);
        verify(listener, never()).on(waiting);
        // Leased before it is handed over (review of #195, N5): a send still queued behind the rate limiter at the
        // next run is not handed over a second time.
        verify(log).lease("customer-mail:order.placed:" + due.orderId(), NOW.plus(CustomerEmailRetry.LEASE));
        verify(log, never()).lease(org.mockito.ArgumentMatchers.eq("customer-mail:order.placed:" + waiting.orderId()),
                any());
    }

    @Test
    @DisplayName("the position in a long backlog is kept between runs and wraps to the start at its end")
    void pagesThroughTheBacklog() {
        var pending = new ArrayList<PendingPublication>();
        for (int i = 1; i <= 120; i++) {
            pending.add(new PendingPublication(new UUID(0, i), Integer.toString(i)));
        }
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        when(reader.page(eq(OrderPlaced.class.getName()), anyString(), any(), nullable(UUID.class),
                eq(CustomerEmailRetry.PAGE))).thenAnswer(call -> {
                    UUID after = call.getArgument(3);
                    return pending.stream().filter(p -> after == null || p.id().compareTo(after) > 0)
                            .limit(CustomerEmailRetry.PAGE).toList();
                });
        var visited = new ArrayList<String>();
        when(serializer.deserialize(anyString(), eq(OrderPlaced.class))).thenAnswer(call -> {
            visited.add(call.getArgument(0));
            return placed(UUID.randomUUID(), null);
        });

        CustomerEmailRetry job = retry();
        for (int run = 0; run < 4; run++) {
            job.retry();
        }

        assertThat(visited.subList(0, 120)).doesNotHaveDuplicates().hasSize(120);
        assertThat(visited.subList(120, 170)).isEqualTo(visited.subList(0, 50));
    }

    @Test
    @DisplayName("nothing pending: nothing dispatched")
    void idle() {
        when(reader.page(anyString(), anyString(), any(), nullable(UUID.class), eq(CustomerEmailRetry.PAGE)))
                .thenReturn(List.of());
        retry().retry();
        verify(listener, never()).on(any(OrderPlaced.class));
    }
}
