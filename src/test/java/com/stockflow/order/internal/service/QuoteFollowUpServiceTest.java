package com.stockflow.order.internal.service;

import com.stockflow.customer.api.Responsible;
import com.stockflow.customer.api.ResponsibleKind;
import com.stockflow.customer.api.ResponsibleSales;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.order.internal.domain.QuoteFollowUpTimes;
import com.stockflow.order.internal.domain.SalesFollowUps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Quote follow-up A3: a sent quote left unanswered is told to whoever looks after its customer once, and again with the
 * Sales Managers at twice the line - one key per sending and stage, so the hourly run tells nobody twice.
 */
class QuoteFollowUpServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-21T03:00:00Z");

    private final SalesFollowUps followUps = mock(SalesFollowUps.class);
    private final Inbox inbox = mock(Inbox.class);
    private final SalesStaff salesStaff = mock(SalesStaff.class);
    private final ResponsibleSales responsible = mock(ResponsibleSales.class);
    private final Map<UUID, Responsible> lookedAfter = new HashMap<>();
    private final UUID sales = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID customer = UUID.randomUUID();
    private final QuoteFollowUpTimes times = new QuoteFollowUpTimes(Duration.ofDays(3), Duration.ofDays(3));

    @BeforeEach
    void setUp() {
        lookedAfter.put(customer, new Responsible(customer, ResponsibleKind.OWNER, sales, sales, List.of()));
        when(responsible.responsibleFor(anyCollection(), any())).thenAnswer(call -> {
            Map<UUID, Responsible> answer = new HashMap<>();
            for (Object id : (Collection<?>) call.getArgument(0)) {
                if (lookedAfter.containsKey(id)) {
                    answer.put((UUID) id, lookedAfter.get(id));
                }
            }
            return answer;
        });
        when(inbox.post(any(), any())).thenReturn(1);
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
    }

    private QuoteFollowUpService service() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return new QuoteFollowUpService(followUps, times, inbox, new SalesRecipients(responsible, clock), salesStaff,
                clock);
    }

    private SalesFollowUps.UnansweredQuote quote(UUID customerId, Duration age, int revision) {
        return new SalesFollowUps.UnansweredQuote(UUID.randomUUID(), "BG-261214-0001", customerId, revision,
                NOW.minus(age), NOW.plus(Duration.ofDays(20)));
    }

    @Test
    @DisplayName("past three days: the owner is told, keyed by quote and revision; past six: owner and Sales Managers")
    void firstAndSecond() {
        SalesFollowUps.UnansweredQuote fourDays = quote(customer, Duration.ofDays(4), 2);
        SalesFollowUps.UnansweredQuote sevenDays = quote(customer, Duration.ofDays(7), 1);
        when(followUps.unansweredQuotes(eq(NOW.minus(Duration.ofDays(3))), eq(NOW), anyInt()))
                .thenReturn(List.of(fourDays, sevenDays));
        when(followUps.unansweredQuotes(eq(NOW.minus(Duration.ofDays(6))), eq(NOW), anyInt()))
                .thenReturn(List.of(sevenDays));

        QuoteFollowUpService.Reminded reminded = service().remindUnanswered();

        assertThat(reminded).isEqualTo(new QuoteFollowUpService.Reminded(2, 1, 3));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> to = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, times(3)).post(to.capture(), told.capture());
        assertThat(told.getAllValues()).extracting(InboxMessage::dedupeKey).containsExactly(
                "quote-unanswered:" + fourDays.quoteId() + ":r2",
                "quote-unanswered:" + sevenDays.quoteId() + ":r1",
                "quote-unanswered-again:" + sevenDays.quoteId() + ":r1");
        assertThat(to.getAllValues().get(0)).containsExactly(sales);
        assertThat(to.getAllValues().get(2)).containsExactly(sales, manager);
        assertThat(told.getAllValues().get(0).title()).contains("BG-261214-0001").contains("3 ngày");
        assertThat(told.getAllValues().get(2).title()).contains("6 ngày");
        assertThat(told.getAllValues()).allSatisfy(message -> {
            assertThat(message.category()).isEqualTo(SalesFollowUpService.CATEGORY);
            assertThat(message.link()).startsWith("/admin/quotes/");
            assertThat(message.sourceType()).isEqualTo("QUOTE");
        });
    }

    @Test
    @DisplayName("a customer with no active owner: the managers are told, marked \"cần phân công\"")
    void needsAssignment() {
        UUID orphan = UUID.randomUUID();
        lookedAfter.put(orphan, new Responsible(orphan, ResponsibleKind.MANAGERS, null, null, List.of(manager)));
        SalesFollowUps.UnansweredQuote waiting = quote(orphan, Duration.ofDays(4), 1);
        when(followUps.unansweredQuotes(eq(NOW.minus(Duration.ofDays(3))), eq(NOW), anyInt()))
                .thenReturn(List.of(waiting));

        service().remindUnanswered();

        ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(manager)), told.capture());
        assertThat(told.getValue().body()).contains("Cần phân công");
    }

    @Test
    @DisplayName("nothing waiting: nothing read about who looks after whom, nothing posted")
    void nothingWaiting() {
        assertThat(service().remindUnanswered()).isEqualTo(new QuoteFollowUpService.Reminded(0, 0, 0));
        verify(inbox, never()).post(any(), any());
        verify(responsible, never()).responsibleFor(anyCollection(), any());
    }
}
