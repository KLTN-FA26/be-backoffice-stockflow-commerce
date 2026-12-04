package com.stockflow.notification.internal.service;

import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Sales hear of a project's quote request - the only quote request since the owner's decision of 2026-12-01 - and
 * since 2026-11-28 only whoever looks after the customer hears: the owner or the cover, else the Sales Managers marked
 * "cần phân công" (14 §4.1 step 1, 00 §6); never every holder of the right. What the notice says is
 * {@code DesignProjectNotificationTest}'s subject.
 */
class DesignQuoteRequestNotificationListenerTest {

    private final NotificationSender sender = mock(NotificationSender.class);
    private final SalesNotices sales = mock(SalesNotices.class);
    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffNotices notices = mock(StaffNotices.class);
    private final DesignQuoteRequestNotificationListener listener =
            new DesignQuoteRequestNotificationListener(sender, sales, notices);

    {
        when(sales.audiences()).thenReturn(audiences);
    }

    private static DesignProjectQuoteRequested requested() {
        return new DesignProjectQuoteRequested(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                List.of(new DesignProjectQuoteRequested.Line(UUID.randomUUID(), "CUP12-0312345678-01", 20)), null,
                Instant.parse("2026-11-08T03:00:00Z"));
    }

    @Test
    @DisplayName("Audit Q4: a merge ask has its own notice - it names the quote, says it blocks sending and approval, "
            + "and opens that quote")
    void aMergeAskNamesItsQuote() {
        UUID quoteId = UUID.randomUUID();
        var ask = new DesignProjectQuoteRequested(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                List.of(new DesignProjectQuoteRequested.Line(UUID.randomUUID(), "CUP12-0312345678-01", 4)), null,
                Instant.parse("2026-11-08T03:00:00Z"), null, quoteId, null, null, "QT-20261108-0001");

        InboxMessage message = DesignQuoteRequestNotificationListener.message(ask);

        org.assertj.core.api.Assertions.assertThat(message.category()).isEqualTo("QUOTE_MERGE_ASK");
        org.assertj.core.api.Assertions.assertThat(message.link()).isEqualTo("/admin/quotes/" + quoteId);
        org.assertj.core.api.Assertions.assertThat(message.title()).contains("QT-20261108-0001")
                .contains("chặn gửi");
        org.assertj.core.api.Assertions.assertThat(message.body()).contains("QT-20261108-0001")
                .contains("CUP12-0312345678-01 x4");
        org.assertj.core.api.Assertions.assertThat(DesignQuoteRequestNotificationListener.message(requested()).link())
                .as("an ordinary request still opens the request inbox")
                .isEqualTo(DesignQuoteRequestNotificationListener.PROJECT_LINK);
    }

    @Test
    @DisplayName("14 §4.1 step 1: a request of an owned customer goes to its owner only, unmarked")
    void theOwnerIsTold() {
        var request = requested();
        var owner = new StaffContact(UUID.randomUUID(), "owner@example.test");
        SalesAudience audience = new SalesAudience(List.of(owner.userId()), false);
        when(audiences.ofCustomer(request.customerId())).thenReturn(java.util.Optional.of(audience));
        when(sales.contacts(audience)).thenReturn(List.of(owner));

        listener.on(request);

        verify(notices).deliver(eq(List.of(owner)), argThat((InboxMessage m) -> !m.body().contains("Cần phân công")),
                any());
    }

    @Test
    @DisplayName("§10.2: a request of a customer with no owner reaches the Sales Managers only, marked 'cần phân công'")
    void anUnownedCustomersRequestGoesToTheManagersMarked() {
        var request = requested();
        var manager = new StaffContact(UUID.randomUUID(), "manager@example.test");
        SalesAudience audience = new SalesAudience(List.of(manager.userId()), true);
        when(audiences.ofCustomer(request.customerId())).thenReturn(java.util.Optional.of(audience));
        when(sales.contacts(audience)).thenReturn(List.of(manager));

        listener.on(request);

        verify(notices).deliver(eq(List.of(manager)), argThat((InboxMessage m) -> m.body().contains("Cần phân công")),
                any());
    }

    @Test
    void nobodyToTellTellsNobody() {
        when(audiences.ofCustomer(any())).thenReturn(java.util.Optional.empty());

        listener.on(requested());

        verify(notices, never()).deliver(any(), any(), any());
    }
}
