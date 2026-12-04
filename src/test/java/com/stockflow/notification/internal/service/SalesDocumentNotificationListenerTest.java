package com.stockflow.notification.internal.service;

import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Flow audit 2026-12-03 round 3, G1: the customer hears - bell and e-mail - when Sales send them a quote, a
 * supplementary quote or the contract to sign, and of nothing else a quote or a contract does.
 */
class SalesDocumentNotificationListenerTest {

    private static final Instant AT = Instant.parse("2026-12-04T03:00:00Z");

    private final CustomerDirectory customers = mock(CustomerDirectory.class);
    private final Inbox inbox = mock(Inbox.class);
    private final CustomerEmailDelivery delivery = mock(CustomerEmailDelivery.class);
    private final CustomerEmailComposer wording = new CustomerEmailComposer(EmailFixtures.properties());
    private final SalesDocumentEmailComposer composer = new SalesDocumentEmailComposer(wording, "https://shop.test/");
    private final SalesDocumentNotificationListener listener =
            new SalesDocumentNotificationListener(customers, inbox, composer, delivery);

    private final UUID customer = UUID.randomUUID();
    private final UUID account = UUID.randomUUID();

    {
        when(customers.portalAccount(customer)).thenReturn(Optional.of(account));
        when(inbox.post(any(), any())).thenReturn(1);
    }

    private QuoteStatusChanged quote(String number, String from, String to) {
        return new QuoteStatusChanged(UUID.randomUUID(), number, customer, 2, from, to, UUID.randomUUID(), AT);
    }

    private SalesContractStatusChanged contract(String status) {
        return new SalesContractStatusChanged(UUID.randomUUID(), "HD-20261204-0001", UUID.randomUUID(),
                "SO-20261204-0001", customer, status, UUID.randomUUID(), AT);
    }

    @Test
    @DisplayName("a quote sent: a bell to the quote's storefront page, once per sending, and its e-mail with the link")
    void aQuoteSentIsTold() {
        QuoteStatusChanged sent = quote("QT-20261204-0001", "DRAFT", "SENT");
        listener.on(sent);

        ArgumentCaptor<InboxMessage> bell = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(account)), bell.capture());
        assertThat(bell.getValue().link()).isEqualTo("/account/quotes/" + sent.quoteId());
        assertThat(bell.getValue().category()).isEqualTo(SalesDocumentNotificationListener.QUOTE_CATEGORY);
        assertThat(bell.getValue().title()).contains("QT-20261204-0001").contains("Báo giá");
        assertThat(bell.getValue().dedupeKey()).isEqualTo("customer-quote:" + sent.quoteId() + ":sent:"
                + AT.toEpochMilli());

        ArgumentCaptor<CustomerMessage> mail = ArgumentCaptor.forClass(CustomerMessage.class);
        verify(delivery).deliver(mail.capture());
        assertThat(mail.getValue().templateCode()).isEqualTo(SalesDocumentEmailComposer.QUOTE_SENT);
        assertThat(mail.getValue().customerId()).isEqualTo(customer);
        assertThat(mail.getValue().reference()).contains(sent.quoteId().toString());
        EmailContent content = mail.getValue().draft().write("Cong ty A");
        assertThat(content.subject()).contains("QT-20261204-0001");
        assertThat(content.facts()).extracting(EmailContent.Fact::value)
                .contains("https://shop.test/account/quotes/" + sent.quoteId());
    }

    @Test
    @DisplayName("a supplementary quote sent (number -BSn) says so, in the bell and the e-mail")
    void aSupplementSaysSo() {
        QuoteStatusChanged sent = quote("QT-20261204-0001-BS1", "DRAFT", "SENT");
        listener.on(sent);

        ArgumentCaptor<InboxMessage> bell = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(account)), bell.capture());
        assertThat(bell.getValue().title()).contains("bổ sung").contains("QT-20261204-0001-BS1");
        assertThat(bell.getValue().link()).isEqualTo("/account/quotes/" + sent.quoteId());
        ArgumentCaptor<CustomerMessage> mail = ArgumentCaptor.forClass(CustomerMessage.class);
        verify(delivery).deliver(mail.capture());
        assertThat(mail.getValue().templateCode()).isEqualTo(SalesDocumentEmailComposer.SUPPLEMENT_SENT);
        assertThat(SalesDocumentEmailComposer.supplement("QT-20261204-0001")).isFalse();
        assertThat(SalesDocumentEmailComposer.supplement("QT-20261204-0001-BS12")).isTrue();
    }

    @Test
    @DisplayName("a contract sent for signing: a bell to the order's storefront page, where it is signed, and its e-mail")
    void aContractSentIsTold() {
        SalesContractStatusChanged sent = contract("SENT");
        listener.on(sent);

        ArgumentCaptor<InboxMessage> bell = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(account)), bell.capture());
        assertThat(bell.getValue().link()).isEqualTo("/account/orders/" + sent.orderId());
        assertThat(bell.getValue().title()).contains("HD-20261204-0001").contains("SO-20261204-0001");
        assertThat(bell.getValue().dedupeKey()).startsWith("customer-contract:" + sent.contractId() + ":sent:");
        ArgumentCaptor<CustomerMessage> mail = ArgumentCaptor.forClass(CustomerMessage.class);
        verify(delivery).deliver(mail.capture());
        assertThat(mail.getValue().templateCode()).isEqualTo(SalesDocumentEmailComposer.CONTRACT_SENT);
        assertThat(mail.getValue().draft().write(null).facts()).extracting(EmailContent.Fact::value)
                .contains("https://shop.test/account/orders/" + sent.orderId(), "SO-20261204-0001");
    }

    @Test
    @DisplayName("every other move - the customer's own, or one ending what they were asked - tells them nothing")
    void otherMovesTellNothing() {
        listener.on(quote("QT-20261204-0001", "SENT", "ACCEPTED"));
        listener.on(quote("QT-20261204-0001", "SENT", "CHANGES_REQUESTED"));
        listener.on(quote("QT-20261204-0001", "SENT", "DRAFT"));
        listener.on(quote("QT-20261204-0001", "SENT", "EXPIRED"));
        listener.on(contract("CUSTOMER_SIGNED"));
        listener.on(contract("SIGNED"));
        listener.on(contract("CANCELLED"));

        verifyNoInteractions(inbox, delivery);
        assertThat(composer.quoteSent(quote("QT-1", "SENT", "ACCEPTED"))).isEmpty();
        assertThat(composer.contractSent(contract("SIGNED"))).isEmpty();
    }

    @Test
    @DisplayName("a customer with no portal account gets no bell, still the e-mail; with no storefront origin the "
            + "e-mail says where to look instead of a link")
    void noAccountNoBellNoOriginNoLink() {
        when(customers.portalAccount(customer)).thenReturn(Optional.empty());
        QuoteStatusChanged sent = quote("QT-20261204-0002", "DRAFT", "SENT");
        listener.on(sent);
        verify(inbox, never()).post(any(), any());
        verify(delivery).deliver(any());

        var bare = new SalesDocumentEmailComposer(wording, "");
        EmailContent content = bare.quoteSent(sent).orElseThrow().draft().write(null);
        assertThat(content.facts()).extracting(EmailContent.Fact::value)
                .noneMatch(value -> value.contains("/account/quotes/"));
        assertThat(content.outro()).anyMatch(line -> line.contains("Báo giá"));
    }
}
