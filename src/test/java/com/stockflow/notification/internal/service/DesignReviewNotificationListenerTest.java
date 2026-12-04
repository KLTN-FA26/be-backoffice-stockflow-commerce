package com.stockflow.notification.internal.service;

import com.stockflow.contracts.DesignBatchSubmittedForReview;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import java.time.Instant;
import java.util.List;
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
 * Who hears of designs waiting for review: whoever holds the right to review designs, system-wide, once per review
 * round - a design is submitted only through its project, one or more at a time (kltn-docs 12 BR-19, 2026-12-01);
 * never a design's name, which the customer typed. The inbox and the mail transport are mocks.
 */
class DesignReviewNotificationListenerTest {

    private final IdentityService identity = mock(IdentityService.class);
    private final Inbox inbox = mock(Inbox.class);
    private final DesignReviewNotificationListener listener = new DesignReviewNotificationListener(
            new NotificationSender(new SmtpEmailTransport(mock(JavaMailSender.class)), "noreply@stockflow.local"),
            new StaffDirectory(identity), new StaffNotices(inbox));

    /** One design alone: still a round of the project, as every submission is now. */
    private final DesignBatchSubmittedForReview event = new DesignBatchSubmittedForReview(UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), List.of(UUID.randomUUID()), Instant.parse("2026-11-08T03:00:00Z"));

    @Test
    void theReviewersAreToldOncePerRound() {
        UUID coordinator = UUID.randomUUID();
        when(identity.notificationRecipientsHolding("design-designs:APPROVE", null))
                .thenReturn(List.of(new StaffContact(coordinator, "coordinator@example.com")));
        when(inbox.post(any(), any())).thenReturn(1);

        listener.on(event);

        var message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(coordinator)), message.capture());
        assertThat(message.getValue().category()).isEqualTo("DESIGN_REVIEW");
        assertThat(message.getValue().title()).isEqualTo("Dự án thiết kế chờ duyệt: 1 bản");
        assertThat(message.getValue().link()).isEqualTo("/admin/design-review-rounds/" + event.roundId());
        assertThat(message.getValue().sourceType()).isEqualTo("DESIGN_REVIEW_ROUND");
        assertThat(message.getValue().sourceId()).isEqualTo(event.roundId().toString());
        assertThat(message.getValue().dedupeKey()).isEqualTo("design-review-round:" + event.roundId());
    }

    @Test
    void nobodyToTellIsLoggedNotThrown() {
        when(identity.notificationRecipientsHolding("design-designs:APPROVE", null)).thenReturn(List.of());

        listener.on(event);

        verify(inbox, never()).post(any(), any());
    }
}
