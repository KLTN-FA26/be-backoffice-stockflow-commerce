package com.stockflow.notification.internal.service;

import com.stockflow.contracts.OrderAmended;
import com.stockflow.contracts.QuoteMergeAskDecided;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The bells of a merge ask's decision and of an order a supplementary quote amended (flow audit 2026-12-03 §4, §6.4;
 * design §9): who hears, what the bell says, and that no typed text (the decline reason) reaches it.
 */
class QuoteAmendmentNotificationListenerTest {

    private final CustomerDirectory customers = mock(CustomerDirectory.class);
    private final Inbox inbox = mock(Inbox.class);
    private final SalesNotices sales = mock(SalesNotices.class);
    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffNotices notices = mock(StaffNotices.class);
    private final NotificationSender sender = mock(NotificationSender.class);
    private final QuoteAmendmentNotificationListener listener =
            new QuoteAmendmentNotificationListener(customers, inbox, sales, notices, sender);

    private final UUID customer = UUID.randomUUID();
    private final UUID account = UUID.randomUUID();
    private final StaffContact owner = new StaffContact(UUID.randomUUID(), "owner@example.test");

    {
        when(sales.audiences()).thenReturn(audiences);
        when(customers.portalAccount(customer)).thenReturn(Optional.of(account));
        SalesAudience audience = new SalesAudience(List.of(owner.userId()), false);
        when(audiences.ofCustomer(customer)).thenReturn(Optional.of(audience));
        when(sales.contacts(audience)).thenReturn(List.of(owner));
        when(inbox.post(any(), any())).thenReturn(1);
    }

    private QuoteMergeAskDecided decided(String outcome) {
        return new QuoteMergeAskDecided(UUID.randomUUID(), UUID.randomUUID(), customer, UUID.randomUUID(),
                UUID.randomUUID(), outcome, UUID.randomUUID(), false, Instant.parse("2026-12-03T03:00:00Z"));
    }

    @Test
    @DisplayName("§4.4: absorbed or declined, the customer hears on the portal - Sales do not; the bell leads to the "
            + "project and is deduplicated per decision")
    void theCustomerHearsOfTheDecision() {
        QuoteMergeAskDecided absorbed = decided("ABSORBED");
        listener.on(absorbed);
        listener.on(decided("DECLINED"));

        ArgumentCaptor<InboxMessage> told = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, org.mockito.Mockito.times(2)).post(eq(List.of(account)), told.capture());
        assertThat(told.getAllValues()).extracting(InboxMessage::category)
                .containsOnly(QuoteAmendmentNotificationListener.MERGE_CATEGORY);
        assertThat(told.getAllValues().getFirst().link()).isEqualTo("/design-projects/" + absorbed.projectId());
        assertThat(told.getAllValues().getFirst().dedupeKey()).contains(absorbed.requestId().toString())
                .contains("ABSORBED");
        assertThat(told.getAllValues().get(0).title()).isNotEqualTo(told.getAllValues().get(1).title());
        verify(notices, never()).deliver(any(), any(), any());
    }

    @Test
    @DisplayName("§4.5: an ask the customer withdrew is Sales' news, not the customer's")
    void aWithdrawalIsTheSalesNews() {
        listener.on(decided("WITHDRAWN"));

        verify(notices).deliver(eq(List.of(owner)), any(), any());
        verify(inbox, never()).post(any(), any());
    }

    @Test
    @DisplayName("A customer with no portal account is not told, and nothing fails")
    void noPortalAccountNoBell() {
        when(customers.portalAccount(customer)).thenReturn(Optional.empty());

        listener.on(decided("DECLINED"));

        verify(inbox, never()).post(any(), any());
    }

    @Test
    @DisplayName("§6.4: an amended order is told to the customer and to whoever looks after them, naming the order and "
            + "the supplement, and the contract's new revision")
    void anAmendedOrderIsToldToBoth() {
        UUID order = UUID.randomUUID();
        UUID supplement = UUID.randomUUID();
        OrderAmended amended = new OrderAmended(order, "SO-20261203-000001", customer, supplement,
                "QT-20261203-0001-BS1", UUID.randomUUID(), 2, new BigDecimal("1000000"), new BigDecimal("1200000"),
                UUID.randomUUID(), Instant.parse("2026-12-03T03:00:00Z"));

        listener.on(amended);

        ArgumentCaptor<InboxMessage> customerBell = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(account)), customerBell.capture());
        assertThat(customerBell.getValue().title()).contains("SO-20261203-000001").contains("QT-20261203-0001-BS1");
        assertThat(customerBell.getValue().body()).contains("2");
        assertThat(customerBell.getValue().link()).isEqualTo("/orders/" + order);
        assertThat(customerBell.getValue().dedupeKey()).isEqualTo("order-amended:" + supplement + ":customer");

        ArgumentCaptor<InboxMessage> salesBell = ArgumentCaptor.forClass(InboxMessage.class);
        verify(notices).deliver(eq(List.of(owner)), salesBell.capture(), any());
        assertThat(salesBell.getValue().link()).isEqualTo("/admin/orders/" + order);
        assertThat(salesBell.getValue().dedupeKey()).isEqualTo("order-amended:" + supplement + ":sales");
    }

    @Test
    @DisplayName("§6.4: an order amended before it had a contract says only that the order changed")
    void anOrderWithoutContract() {
        OrderAmended amended = new OrderAmended(UUID.randomUUID(), "SO-1", customer, UUID.randomUUID(), "QT-1-BS1",
                null, null, BigDecimal.ONE, BigDecimal.TEN, UUID.randomUUID(), Instant.now());

        assertThat(QuoteAmendmentNotificationListener.amendedForCustomer(amended).body())
                .isNotEqualTo(QuoteAmendmentNotificationListener.amendedForCustomer(new OrderAmended(
                        amended.orderId(), "SO-1", customer, amended.supplementQuoteId(), "QT-1-BS1",
                        UUID.randomUUID(), 3, BigDecimal.ONE, BigDecimal.TEN, UUID.randomUUID(), Instant.now()))
                        .body());
    }
}
