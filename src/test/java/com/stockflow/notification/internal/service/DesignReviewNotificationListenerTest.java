package com.stockflow.notification.internal.service;

import com.stockflow.contracts.DesignBatchSubmittedForReview;
import com.stockflow.contracts.DesignsForwardedForReview;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who hears of designs waiting for review (design-3d-print plan §11): a submitted round reaches whoever looks after the
 * customer - the Sales Managers, marked, when nobody does - and designs Sales forward reach whoever holds the right to
 * review designs, system-wide, with a line to the customer. Once per round, once per forward; never a design's name,
 * which the customer typed. The inbox and the mail transport are mocks.
 */
class DesignReviewNotificationListenerTest {

    private final IdentityService identity = mock(IdentityService.class);
    private final Inbox inbox = mock(Inbox.class);
    private final SalesNotices sales = mock(SalesNotices.class);
    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final DesignReviewNotificationListener listener = new DesignReviewNotificationListener(
            new NotificationSender(new SmtpEmailTransport(mock(JavaMailSender.class)), "noreply@stockflow.local"),
            new StaffDirectory(identity), new StaffNotices(inbox), sales, inbox);

    {
        when(sales.audiences()).thenReturn(audiences);
    }

    /** One design alone: still a round of the project, as every submission is now. */
    private final DesignBatchSubmittedForReview submitted = new DesignBatchSubmittedForReview(UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), List.of(UUID.randomUUID()), Instant.parse("2026-11-08T03:00:00Z"));

    private final DesignsForwardedForReview forwarded = new DesignsForwardedForReview(UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), List.of(UUID.randomUUID(), UUID.randomUUID()),
            UUID.randomUUID(), Instant.parse("2026-11-08T04:00:00Z"));

    @Test
    void aSubmittedRoundReachesTheCustomersSalesperson() {
        UUID owner = UUID.randomUUID();
        SalesAudience audience = new SalesAudience(List.of(owner), false);
        when(audiences.ofCustomer(submitted.customerId())).thenReturn(Optional.of(audience));
        when(sales.contacts(audience)).thenReturn(List.of(new StaffContact(owner, "sale@example.com")));
        when(inbox.post(any(), any())).thenReturn(1);

        listener.on(submitted);

        var message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(owner)), message.capture());
        assertThat(message.getValue().category()).isEqualTo("DESIGN_REVIEW");
        assertThat(message.getValue().title()).isEqualTo("Khách gửi duyệt 1 bản thiết kế");
        assertThat(message.getValue().body()).doesNotContain("Cần phân công");
        assertThat(message.getValue().link()).isEqualTo("/admin/design-sales-reviews/" + submitted.roundId());
        assertThat(message.getValue().dedupeKey()).isEqualTo("design-sales-review-round:" + submitted.roundId());
        verify(identity, never()).notificationRecipientsHolding(any(), any());
    }

    @Test
    void aRoundOfACustomerNobodyLooksAfterReachesTheManagersMarked() {
        UUID manager = UUID.randomUUID();
        SalesAudience audience = new SalesAudience(List.of(manager), true);
        when(audiences.ofCustomer(submitted.customerId())).thenReturn(Optional.of(audience));
        when(sales.contacts(audience)).thenReturn(List.of(new StaffContact(manager, "manager@example.com")));
        when(inbox.post(any(), any())).thenReturn(1);

        listener.on(submitted);

        var message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(manager)), message.capture());
        assertThat(message.getValue().body()).contains("Cần phân công");
    }

    @Test
    void forwardedDesignsReachTheReviewersAndTheCustomer() {
        UUID coordinator = UUID.randomUUID();
        when(identity.notificationRecipientsHolding("design-designs:APPROVE", null))
                .thenReturn(List.of(new StaffContact(coordinator, "coordinator@example.com")));
        when(inbox.post(any(), any())).thenReturn(1);

        listener.on(forwarded);

        var message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(coordinator)), message.capture());
        assertThat(message.getValue().title()).isEqualTo("Dự án thiết kế chờ duyệt: 2 bản");
        assertThat(message.getValue().link()).isEqualTo("/admin/design-review-rounds/" + forwarded.roundId());
        assertThat(message.getValue().sourceType()).isEqualTo("DESIGN_REVIEW_ROUND");
        assertThat(message.getValue().dedupeKey()).isEqualTo("design-review-round:" + forwarded.roundId() + ":"
                + forwarded.forwardedAt().toEpochMilli());
        var told = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(forwarded.ownerUserId())), told.capture());
        assertThat(told.getValue().category()).isEqualTo("DESIGN_DECISION");
        assertThat(told.getValue().link()).isEqualTo("/design-projects/" + forwarded.projectId());
    }

    @Test
    void nobodyToTellIsLoggedNotThrown() {
        when(audiences.ofCustomer(submitted.customerId())).thenReturn(Optional.empty());
        when(identity.notificationRecipientsHolding("design-designs:APPROVE", null)).thenReturn(List.of());

        listener.on(submitted);
        verify(inbox, never()).post(any(), any());

        listener.on(forwarded);
        verify(inbox).post(eq(List.of(forwarded.ownerUserId())), any());
    }
}
